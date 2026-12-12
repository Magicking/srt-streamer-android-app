package app.srtstreamer.streaming

import app.srtstreamer.core.model.Clock
import app.srtstreamer.core.model.StreamTransport
import app.srtstreamer.core.model.TrackType
import app.srtstreamer.media.tsmux.TsChunkSink
import kotlinx.coroutines.channels.Channel

/** One SRT payload waiting to be sent. Pooled: give it back with [SendQueue.recycle]. */
internal class TsChunk(val data: ByteArray) {
    var length = 0
    var enqueuedNs = 0L

    /** First chunk of a media frame; used to count the frames a flush throws away. */
    var startsFrame = false
}

/**
 * Bounded hand-off between the muxer (encoder threads) and the single sender coroutine.
 *
 * Admission is decided per frame, not per chunk: the caller brackets each `muxer.onFrame` with
 * [beginFrame] and [endFrame] (under one lock of its own, so frames do not interleave) and skips
 * the muxer when [beginFrame] returns false. A frame that was admitted is queued whole, so the
 * bound can be exceeded by at most one frame and the receiver never gets half a PES.
 *
 * Policy:
 * - While the link is down ([close]) every frame is dropped and counted.
 * - When the oldest queued chunk is older than [maxAgeNs], or more than [maxBytes] are queued,
 *   the sender is not keeping up. Everything queued is discarded (it would arrive too late to be
 *   played anyway), and video is held back until the next keyframe, which [onOverflow] is
 *   expected to request. Audio is admitted again at once, so an overflow costs a short audio gap
 *   and a video freeze until the keyframe, never a stream of undecodable frames.
 * - After [open] (link up) video likewise starts at a keyframe.
 *
 * [onChunk] and [beginFrame] take a short lock and never block on the consumer.
 *
 * @param onOverflow called on the producer thread, outside the queue lock, after a flush. Must
 *   not block.
 */
internal class SendQueue(
    private val hasVideo: Boolean,
    private val clock: Clock,
    private val maxBytes: Int,
    private val maxAgeNs: Long = DEFAULT_MAX_AGE_NS,
    private val onOverflow: () -> Unit = {},
) : TsChunkSink {

    private enum class Frame { NONE, ADMITTED, DROPPED }

    private val lock = Any()
    private val chunks = ArrayDeque<TsChunk>()
    private val pool = ArrayDeque<TsChunk>()
    private val maxPooled = maxBytes / StreamTransport.MAX_PAYLOAD_BYTES + 64
    private val signal = Channel<Unit>(Channel.CONFLATED)

    private var bytes = 0
    private var open = false
    private var awaitingKeyFrame = hasVideo
    private var frame = Frame.NONE
    private var nextChunkStartsFrame = false

    /** Track whose drops are counted: video, or audio in audio-only mode. */
    private val countedTrack = if (hasVideo) TrackType.VIDEO else TrackType.AUDIO

    /**
     * Frames of [countedTrack] dropped here: during an outage, by a flush, or while waiting for
     * a keyframe. Audio dropped alongside video is not counted, to match the stats overlay.
     */
    @Volatile
    var droppedFrames = 0L
        private set

    /** How many times the queue was flushed because the sender fell behind. */
    @Volatile
    var overflows = 0L
        private set

    val queuedBytes: Int get() = synchronized(lock) { bytes }
    val queuedChunks: Int get() = synchronized(lock) { chunks.size }

    /** Link is up: start admitting frames (video from the next keyframe). */
    fun open() {
        synchronized(lock) {
            open = true
            awaitingKeyFrame = hasVideo
        }
    }

    /** Link is down: discard what is queued and drop frames until [open]. */
    fun close() {
        synchronized(lock) {
            open = false
            flushLocked()
        }
    }

    /** Decides whether the frame about to be muxed is sent. Config frames do not come here. */
    fun beginFrame(track: TrackType, isKeyFrame: Boolean): Boolean {
        var overflowed = false
        val admitted = synchronized(lock) {
            if (!open) {
                if (track == countedTrack) droppedFrames++
                frame = Frame.DROPPED
                return@synchronized false
            }
            val head = chunks.firstOrNull()
            if (head != null && (bytes > maxBytes || clock.nanoTime() - head.enqueuedNs > maxAgeNs)) {
                flushLocked()
                overflows++
                awaitingKeyFrame = hasVideo
                overflowed = true
            }
            if (track == TrackType.VIDEO && awaitingKeyFrame) {
                if (!isKeyFrame) {
                    droppedFrames++
                    frame = Frame.DROPPED
                    return@synchronized false
                }
                awaitingKeyFrame = false
            }
            frame = Frame.ADMITTED
            nextChunkStartsFrame = track == countedTrack
            true
        }
        if (overflowed) onOverflow()
        return admitted
    }

    fun endFrame() {
        synchronized(lock) {
            frame = Frame.NONE
            nextChunkStartsFrame = false
        }
    }

    /** Copies one muxer chunk into the queue. Chunks outside a frame (PAT/PMT) pass while open. */
    override fun onChunk(buffer: ByteArray, offset: Int, length: Int) {
        if (length <= 0 || length > StreamTransport.MAX_PAYLOAD_BYTES) return
        synchronized(lock) {
            if (!open || frame == Frame.DROPPED) return
            val chunk = pool.removeLastOrNull() ?: TsChunk(ByteArray(StreamTransport.MAX_PAYLOAD_BYTES))
            System.arraycopy(buffer, offset, chunk.data, 0, length)
            chunk.length = length
            chunk.enqueuedNs = clock.nanoTime()
            chunk.startsFrame = nextChunkStartsFrame
            nextChunkStartsFrame = false
            chunks.addLast(chunk)
            bytes += length
        }
        signal.trySend(Unit)
    }

    /** Suspends until a chunk is available. Single consumer. */
    suspend fun take(): TsChunk {
        while (true) {
            val chunk = synchronized(lock) {
                chunks.removeFirstOrNull()?.also { bytes -= it.length }
            }
            if (chunk != null) return chunk
            signal.receive()
        }
    }

    fun recycle(chunk: TsChunk) {
        synchronized(lock) {
            if (pool.size < maxPooled) pool.addLast(chunk)
        }
    }

    private fun flushLocked() {
        var frames = 0L
        for (chunk in chunks) {
            if (chunk.startsFrame) frames++
            if (pool.size < maxPooled) pool.addLast(chunk)
        }
        chunks.clear()
        bytes = 0
        droppedFrames += frames
    }

    companion object {
        const val DEFAULT_MAX_AGE_NS = 1_500_000_000L
        private const val MIN_BYTES = 256 * 1024

        /** Two seconds of stream at the configured rates, TS overhead included. */
        fun maxBytesFor(videoBitrateBps: Int, audioBitrateBps: Int): Int {
            val bytesPerSecond = (videoBitrateBps.toLong() + audioBitrateBps) / 8
            return (bytesPerSecond * 2 * 11 / 10).coerceIn(MIN_BYTES.toLong(), 16L * 1024 * 1024).toInt()
        }
    }
}
