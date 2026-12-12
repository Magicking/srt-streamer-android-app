package app.srtstreamer.recording

import app.srtstreamer.core.model.EncodedFrame
import app.srtstreamer.core.model.TrackType
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** A copy of an [EncodedFrame] that outlives the encoder callback. */
internal class QueuedFrame(
    val track: TrackType,
    val data: ByteArray,
    val ptsUs: Long,
    val isKeyFrame: Boolean,
    val isConfig: Boolean,
)

/**
 * Bounded hand-off between encoder threads and the writer thread.
 *
 * [offer] never blocks on the consumer. When the queue is full the incoming frame is dropped:
 * an audio frame on its own, a video frame together with every following video frame up to the
 * next keyframe, so what remains is always decodable. Config frames are always accepted.
 */
internal class FrameQueue(private val maxFrames: Int, private val maxBytes: Long) {
    private val lock = ReentrantLock()
    private val notEmpty = lock.newCondition()
    private val frames = ArrayDeque<QueuedFrame>()
    private var bytes = 0L
    private var closed = false
    private var dropVideoUntilKeyFrame = false

    @Volatile var droppedVideoFrames = 0L
        private set

    @Volatile var droppedAudioFrames = 0L
        private set

    /** Copies and enqueues [frame]. Returns false when it was dropped or the queue is closed. */
    fun offer(frame: EncodedFrame): Boolean {
        val size = frame.data.remaining()
        lock.withLock {
            if (closed) return false
            if (!frame.isConfig) {
                val full = frames.size >= maxFrames || bytes + size > maxBytes
                if (frame.track == TrackType.VIDEO) {
                    if (full || (dropVideoUntilKeyFrame && !frame.isKeyFrame)) {
                        dropVideoUntilKeyFrame = true
                        droppedVideoFrames++
                        return false
                    }
                    dropVideoUntilKeyFrame = false
                } else if (full) {
                    droppedAudioFrames++
                    return false
                }
            }
            val copy = ByteArray(size)
            frame.data.duplicate().get(copy)
            frames.addLast(QueuedFrame(frame.track, copy, frame.ptsUs, frame.isKeyFrame, frame.isConfig))
            bytes += size
            notEmpty.signalAll()
            return true
        }
    }

    /** Blocks until a frame is available. Returns null once the queue is closed and drained. */
    fun take(): QueuedFrame? {
        lock.withLock {
            while (frames.isEmpty()) {
                if (closed) return null
                notEmpty.await()
            }
            return removeFirstLocked()
        }
    }

    /** Non-blocking [take]. */
    fun poll(): QueuedFrame? = lock.withLock { if (frames.isEmpty()) null else removeFirstLocked() }

    private fun removeFirstLocked(): QueuedFrame {
        val frame = frames.removeFirst()
        bytes -= frame.data.size
        return frame
    }

    /** Stops accepting frames. Frames already queued can still be taken unless [discardPending]. */
    fun close(discardPending: Boolean = false) {
        lock.withLock {
            closed = true
            if (discardPending) {
                frames.clear()
                bytes = 0
            }
            notEmpty.signalAll()
        }
    }

    val size: Int get() = lock.withLock { frames.size }
}
