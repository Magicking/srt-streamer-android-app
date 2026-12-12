package app.srtstreamer.media.encoder

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import app.srtstreamer.core.model.AudioSettings
import app.srtstreamer.core.model.EncodedFrame
import app.srtstreamer.core.model.FrameSink
import app.srtstreamer.core.model.StreamError
import app.srtstreamer.core.model.TrackType
import app.srtstreamer.core.sync.PtsNormalizer
import app.srtstreamer.core.sync.SessionTimebase
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * AAC-LC encoder: 16-bit PCM buffers in from the capture thread, [EncodedFrame]s out to a
 * [FrameSink] on the encoder's own thread.
 *
 * The codec runs in asynchronous mode. Its callback keeps a queue of free input buffers; [encode]
 * takes one, waiting at most [inputWaitMs], and drops the PCM buffer if none turns up, so a
 * struggling codec costs audio but never holds up capture.
 *
 * Output order: the AudioSpecificConfig as an `isConfig` frame, then raw access units (no ADTS).
 * Frame data is the codec's own buffer and is only valid during the sink call.
 *
 * Timestamps: when [mapPtsFromInput] is set and every input is exactly one AAC frame (1024 frames
 * of PCM), each access unit carries the PTS of the PCM buffer it was made from, taken from a FIFO
 * rather than from the codec. AAC-LC is one access unit per 1024 input frames, in order, so this
 * is the same value a codec that honours input timestamps reports, and it stays right on codecs
 * that honour only the first timestamp and count samples from there (which would lose every gap
 * and every clock correction the capture side makes). Otherwise the codec's `presentationTimeUs`
 * is used. Either way nothing is shifted for encoder delay, and the result goes through a
 * [PtsNormalizer] so it is strictly increasing.
 *
 * @param onError called once per start, on the encoder thread or the thread calling [encode],
 *   when the codec fails after starting. The encoder is unusable until stopped and started again.
 */
class AudioEncoder(
    private val settings: AudioSettings,
    timebase: SessionTimebase,
    private val sink: FrameSink,
    private val onError: (StreamError.EncoderFailure) -> Unit,
    private val framesPerBuffer: Int = AudioAacConfig.SAMPLES_PER_FRAME,
    private val inputWaitMs: Long = DEFAULT_INPUT_WAIT_MS,
    private val mapPtsFromInput: Boolean = true,
) {
    private class Active(val codec: MediaCodec, val thread: HandlerThread) {
        val freeInputs = ArrayBlockingQueue<Int>(64)
        val inputPts = AudioPtsQueue()
        val failed = AtomicBoolean(false)

        /** Cleared for good by the first input that is not exactly one AAC frame. */
        @Volatile
        var wholeFrames = true
        var configSent = false // encoder thread only

        /** Held while an output buffer is in use, so [stop] cannot free the codec under it. */
        val outputLock = Any()
    }

    private val lock = Any()

    @Volatile
    private var active: Active? = null

    private val normalizer = PtsNormalizer(timebase)
    private val channelCount = if (settings.channelCount >= 2) 2 else 1
    private val maxInputBytes = framesPerBuffer * channelCount * BYTES_PER_SAMPLE

    private val framesOutCount = AtomicLong()
    private val bytesOutCount = AtomicLong()
    private val droppedCount = AtomicLong()

    /** Access units delivered since construction (config frames not counted). */
    val framesOut: Long get() = framesOutCount.get()

    /** Payload bytes of those access units. Sample twice to get the actual audio bitrate. */
    val bytesOut: Long get() = bytesOutCount.get()

    /** PCM buffers given to [encode] that did not reach the codec. */
    val droppedInputBuffers: Long get() = droppedCount.get()

    /** The AudioSpecificConfig last sent to the sink, or null before the first one. */
    @Volatile
    var audioSpecificConfig: ByteArray? = null
        private set

    val isStarted: Boolean get() = active != null

    /**
     * Creates and starts the codec. Returns null on success or when already started, the failure
     * otherwise. Blocks for the time the codec takes to start (tens of milliseconds); not for the
     * main thread.
     */
    fun start(): StreamError.EncoderFailure? {
        synchronized(lock) {
            if (active != null) return null
            var codec: MediaCodec? = null
            val thread = HandlerThread("aac-encoder")
            try {
                thread.start()
                codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
                val a = Active(codec, thread)
                codec.setCallback(Callback(a), Handler(thread.looper))
                codec.configure(buildFormat(), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                active = a
                codec.start()
                return null
            } catch (e: Exception) {
                Log.e(TAG, "AAC encoder could not be started", e)
                active = null
                releaseQuietly(codec)
                thread.quitSafely()
                return StreamError.EncoderFailure("AAC encoder start failed: ${describe(e)}")
            }
        }
    }

    /**
     * Queues one PCM buffer: [sampleCount] 16-bit samples (samples, not frames) from [pcm], whose
     * first frame is at [ptsUs] on the session clock. The data is copied before returning.
     *
     * Returns false when the buffer was dropped: not started, no free codec input buffer within
     * [inputWaitMs], or larger than the configured input size.
     */
    fun encode(pcm: ShortArray, sampleCount: Int, ptsUs: Long): Boolean {
        val a = active
        if (a == null || a.failed.get() || sampleCount <= 0) {
            if (a != null) droppedCount.incrementAndGet()
            return false
        }
        val index: Int? = try {
            a.freeInputs.poll(inputWaitMs, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        }
        if (index == null) {
            droppedCount.incrementAndGet()
            return false
        }
        synchronized(lock) {
            if (active !== a) return false
            try {
                val input = a.codec.getInputBuffer(index)
                val bytes = sampleCount * BYTES_PER_SAMPLE
                if (input == null || input.capacity() < bytes) {
                    a.freeInputs.offer(index)
                    droppedCount.incrementAndGet()
                    return false
                }
                if (sampleCount != framesPerBuffer * channelCount || framesPerBuffer != AudioAacConfig.SAMPLES_PER_FRAME) {
                    a.wholeFrames = false
                }
                input.clear()
                input.order(ByteOrder.nativeOrder()).asShortBuffer().put(pcm, 0, sampleCount)
                a.inputPts.push(ptsUs)
                try {
                    a.codec.queueInputBuffer(index, 0, bytes, ptsUs, 0)
                } catch (e: RuntimeException) {
                    a.inputPts.removeNewest()
                    throw e
                }
                return true
            } catch (e: RuntimeException) {
                droppedCount.incrementAndGet()
                fail(a, "AAC encoder input failed: ${describe(e)}", e)
                return false
            }
        }
    }

    /** Stops and releases the codec. Safe to call repeatedly and from any thread. */
    fun stop() {
        val a: Active
        synchronized(lock) {
            a = active ?: return
            active = null
        }
        // Waits for an output callback in flight: the sink may still be reading the codec's buffer.
        synchronized(a.outputLock) {
            try {
                a.codec.stop()
            } catch (e: RuntimeException) {
                Log.w(TAG, "MediaCodec.stop failed", e)
            }
            releaseQuietly(a.codec)
        }
        a.thread.quitSafely()
        a.freeInputs.clear()
        a.inputPts.clear()
    }

    /** Same as [stop]: the encoder holds nothing once stopped. */
    fun release() = stop()

    private fun buildFormat(): MediaFormat =
        MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, settings.sampleRate, channelCount).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, settings.bitrateBps)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxInputBytes)
            setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
        }

    private fun fail(a: Active, detail: String, cause: Throwable?) {
        if (active !== a || !a.failed.compareAndSet(false, true)) return
        Log.e(TAG, detail, cause)
        onError(StreamError.EncoderFailure(detail))
    }

    private fun releaseQuietly(codec: MediaCodec?) {
        try {
            codec?.release()
        } catch (e: RuntimeException) {
            Log.w(TAG, "MediaCodec.release failed", e)
        }
    }

    private fun describe(e: Throwable): String {
        val diagnostic = (e as? MediaCodec.CodecException)?.diagnosticInfo
        return listOfNotNull(e.javaClass.simpleName, e.message, diagnostic).joinToString(": ")
    }

    private inner class Callback(private val a: Active) : MediaCodec.Callback() {
        override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {
            if (active === a) a.freeInputs.offer(index)
        }

        override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) =
            synchronized(a.outputLock) { handleOutput(codec, index, info) }

        private fun handleOutput(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            if (active !== a) return
            try {
                try {
                    val data = codec.getOutputBuffer(index)
                    if (data != null && info.size > 0) {
                        data.position(info.offset)
                        data.limit(info.offset + info.size)
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                            sendConfig(data)
                        } else {
                            sendAccessUnit(data, info)
                        }
                    }
                } finally {
                    codec.releaseOutputBuffer(index, false)
                }
            } catch (e: IllegalStateException) {
                // stop() ran while this callback was in flight (CodecException is one of these
                // too, and a real one also arrives through onError).
                if (active === a) fail(a, "AAC encoder output failed: ${describe(e)}", e)
            }
        }

        override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
            synchronized(a.outputLock) {
                if (active !== a) return
                val csd = try {
                    format.getByteBuffer("csd-0")
                } catch (e: RuntimeException) {
                    null
                }
                if (csd != null && csd.remaining() > 0) sendConfig(csd.duplicate())
            }
        }

        override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
            fail(a, "AAC encoder error: ${describe(e)}", e)
        }

        /** Sends the config once; the codec offers it both as csd-0 and as a flagged buffer. */
        private fun sendConfig(data: ByteBuffer) {
            if (a.configSent) return
            a.configSent = true
            val copy = ByteArray(data.remaining())
            data.get(copy)
            audioSpecificConfig = copy
            deliver(EncodedFrame(TrackType.AUDIO, ByteBuffer.wrap(copy), ptsUs = 0L, isConfig = true))
        }

        private fun sendAccessUnit(data: ByteBuffer, info: MediaCodec.BufferInfo) {
            if (!a.configSent) {
                // No codec is known to skip the config, but the muxer cannot write a single
                // frame without it, and for AAC-LC it follows from the settings alone.
                sendConfig(ByteBuffer.wrap(AudioAacConfig.build(settings.sampleRate, channelCount)))
            }
            val inputPts = a.inputPts.poll()
            val rawPts = if (mapPtsFromInput && a.wholeFrames && inputPts != AudioPtsQueue.EMPTY) {
                inputPts
            } else {
                info.presentationTimeUs
            }
            val pts = normalizer.normalizeSessionUs(rawPts)
            val size = data.remaining()
            deliver(EncodedFrame(TrackType.AUDIO, data, ptsUs = pts, isKeyFrame = true))
            framesOutCount.incrementAndGet()
            bytesOutCount.addAndGet(size.toLong())
        }

        private fun deliver(frame: EncodedFrame) {
            try {
                sink.onFrame(frame)
            } catch (e: Exception) {
                Log.e(TAG, "frame sink threw", e)
            }
        }
    }

    companion object {
        private const val TAG = "AudioEncoder"
        private const val BYTES_PER_SAMPLE = 2

        /** Half a buffer duration at 48 kHz: long enough for a busy codec, too short to stall capture. */
        const val DEFAULT_INPUT_WAIT_MS = 10L
    }
}
