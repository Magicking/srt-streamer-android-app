package app.srtstreamer.media.encoder

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import app.srtstreamer.core.model.EncodedFrame
import app.srtstreamer.core.model.FrameSink
import app.srtstreamer.core.model.TrackType
import app.srtstreamer.core.model.VideoCodec
import app.srtstreamer.core.sync.PtsNormalizer
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * H.264 encoder over MediaCodec with surface input, for one streaming session.
 *
 * Lifecycle: [configure], hand [inputSurface] to the camera, [start], then [stop] and [release].
 * An instance is not reused after [stop]. Every method is safe from any thread. Output is
 * delivered to [sink] on the encoder's own thread: the codec config first (`isConfig`), then
 * Annex B access units with PTS on the session clock.
 *
 * @param normalizer the session's normalizer for the video track.
 * @param errorListener told once when the codec fails while running; called on the encoder thread.
 * @param timestampOffsetNs see [setTimestampOffsetNs].
 */
class VideoEncoder(
    private val sink: FrameSink,
    normalizer: PtsNormalizer,
    private val errorListener: ErrorListener,
    timestampOffsetNs: Long = 0L,
) {
    fun interface ErrorListener {
        fun onVideoEncoderError(error: VideoEncoderException)
    }

    private enum class State { IDLE, CONFIGURED, STARTED, STOPPED, RELEASED }

    private val lock = Any()
    private val timestamps = VideoTimestampConverter(normalizer, timestampOffsetNs)

    @Volatile
    private var state = State.IDLE

    // Written under [lock]; the codec thread reads them only while STARTED.
    private var codec: MediaCodec? = null
    private var surface: Surface? = null
    private var thread: HandlerThread? = null
    @Volatile
    private var handler: Handler? = null
    private var bitrateRange: IntRange = 1..Int.MAX_VALUE

    @Volatile
    private var gapCounter: VideoFrameGapCounter? = null

    // Codec thread only.
    private var lastConfig: ByteBuffer? = null

    // Set by configure, read on the codec thread afterwards.
    @Volatile
    private var codecType: VideoCodec = VideoCodec.H264
    private var warnedNoConfig = false
    private var errorReported = false

    private val framesOut = AtomicLong()
    private val bytesOut = AtomicLong()
    private val keyFramesOut = AtomicLong()
    private val malformedFrames = AtomicLong()

    /** What [configure] chose, or null before it. */
    @Volatile
    var info: VideoEncoderInfo? = null
        private set

    /** The surface the camera (or a [VideoSurfaceRotator]) renders into. Valid from [configure] until [release]. */
    val inputSurface: Surface
        get() = synchronized(lock) { checkNotNull(surface) { "configure() has not succeeded or the encoder is released" } }

    val stats: VideoEncoderStats
        get() = VideoEncoderStats(
            framesOut = framesOut.get(),
            bytesOut = bytesOut.get(),
            keyFramesOut = keyFramesOut.get(),
            droppedFrames = gapCounter?.total ?: 0L,
            malformedFrames = malformedFrames.get(),
        )

    /**
     * Picks an encoder and configures it; blocks for the codec allocation (tens of milliseconds).
     *
     * @throws VideoEncoderUnsupportedException when no encoder for the codec takes the size and rate.
     * @throws VideoEncoderException when a capable encoder exists but could not be set up.
     * @throws IllegalStateException when called twice.
     */
    fun configure(config: VideoEncoderConfig) {
        synchronized(lock) {
            check(state == State.IDLE) { "configure() in state $state" }
            val candidates = candidatesFor(config.width, config.height, config.fps, config.codec)
            if (candidates.isEmpty()) {
                throw VideoEncoderUnsupportedException(
                    config.width, config.height, config.fps,
                    "no ${config.codec} encoder supports ${config.width}x${config.height} at ${config.fps} fps",
                )
            }
            codecType = config.codec
            val codecThread = HandlerThread("VideoEncoder").apply { start() }
            val codecHandler = Handler(codecThread.looper)
            var lastFailure: Exception? = null
            for (candidate in candidates) {
                for (attempt in attemptsFor(candidate, config)) {
                    var created: MediaCodec? = null
                    try {
                        created = MediaCodec.createByCodecName(candidate.info.name)
                        created.setCallback(callback, codecHandler)
                        created.configure(attempt.format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                        surface = created.createInputSurface()
                        codec = created
                        thread = codecThread
                        handler = codecHandler
                        bitrateRange = candidate.bitrateRange
                        gapCounter = VideoFrameGapCounter(config.fps)
                        info = VideoEncoderInfo(
                            codecName = candidate.info.name,
                            hardwareAccelerated = candidate.hardware,
                            profile = attempt.profile,
                            constantBitrate = attempt.constantBitrate,
                            bitrateBps = attempt.bitrateBps,
                        )
                        state = State.CONFIGURED
                        Log.i(TAG, "configured ${info}")
                        return
                    } catch (e: IOException) {
                        lastFailure = e
                    } catch (e: RuntimeException) {
                        // IllegalArgumentException, IllegalStateException and CodecException.
                        lastFailure = e
                    }
                    Log.w(TAG, "${candidate.info.name} rejected profile ${attempt.profile}, hints ${attempt.hints}", lastFailure)
                    try {
                        created?.release()
                    } catch (e: RuntimeException) {
                        Log.w(TAG, "releasing a rejected codec failed", e)
                    }
                }
            }
            codecThread.quitSafely()
            val detail = "could not configure a ${config.codec} encoder for ${config.width}x${config.height} at ${config.fps} fps: $lastFailure"
            // If only the lenient check let a candidate through, the size is the likely cause.
            throw if (candidates.any { it.strict }) {
                VideoEncoderException(detail, lastFailure)
            } else {
                VideoEncoderUnsupportedException(config.width, config.height, config.fps, detail, lastFailure)
            }
        }
    }

    /** Starts encoding whatever arrives on [inputSurface]. */
    fun start() {
        synchronized(lock) {
            check(state == State.CONFIGURED) { "start() in state $state" }
            try {
                checkNotNull(codec).start()
            } catch (e: RuntimeException) {
                throw VideoEncoderException("encoder did not start: $e", e)
            }
            state = State.STARTED
        }
    }

    /**
     * Changes the target bitrate without restarting the codec. Clamped to the codec's range.
     * No-op unless started. Returns the bitrate applied, or 0 when nothing was done.
     */
    fun setBitrate(bitrateBps: Int): Int = synchronized(lock) {
        if (state != State.STARTED) return 0
        val clamped = bitrateBps.coerceIn(bitrateRange.first, bitrateRange.last)
        if (setParameter(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, clamped)) clamped else 0
    }

    /** Asks for an IDR frame as soon as possible. No-op unless started. */
    fun requestKeyFrame() {
        synchronized(lock) {
            if (state == State.STARTED) setParameter(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
        }
    }

    /**
     * Sets the nanoseconds to add to the camera's sensor timestamps to land on the session clock.
     * Call it with the new lens's offset when the camera is switched; the gap in frames around
     * the switch is then not counted as dropped.
     */
    fun setTimestampOffsetNs(offsetNs: Long) {
        timestamps.offsetToSessionClockNs = offsetNs
        handler?.post { gapCounter?.discontinuity() } ?: gapCounter?.discontinuity()
    }

    /**
     * Stops the codec. Idempotent. No frame reaches the sink after this returns, unless the codec
     * thread failed to stop within the timeout, in which case a last frame may still arrive.
     */
    fun stop() = onCodecThread { stopLocked() }

    /** Stops if needed and frees the codec, the input surface and the thread. Idempotent. */
    fun release() = onCodecThread {
        stopLocked()
        if (state == State.RELEASED) return@onCodecThread
        state = State.RELEASED
        try {
            codec?.release()
        } catch (e: RuntimeException) {
            Log.w(TAG, "codec release failed", e)
        }
        surface?.release()
        codec = null
        surface = null
        handler = null
        thread?.quitSafely()
        thread = null
    }

    private fun stopLocked() {
        if (state != State.STARTED && state != State.CONFIGURED) return
        val wasStarted = state == State.STARTED
        state = State.STOPPED
        if (!wasStarted) return
        try {
            codec?.stop()
        } catch (e: RuntimeException) {
            Log.w(TAG, "codec stop failed", e)
        }
    }

    /**
     * Runs [block] under [lock] on the codec thread, so that it never overlaps an output callback
     * that is still reading a codec buffer, and waits for it. Runs inline when already there or
     * when there is no thread.
     */
    private fun onCodecThread(block: () -> Unit) {
        val locked = Runnable { synchronized(lock) { block() } }
        val codecThread: HandlerThread?
        val codecHandler: Handler?
        synchronized(lock) {
            codecThread = thread
            codecHandler = handler
        }
        if (codecThread == null || codecHandler == null || Thread.currentThread() === codecThread) {
            locked.run()
            return
        }
        val done = CountDownLatch(1)
        val posted = codecHandler.post {
            try {
                locked.run()
            } finally {
                done.countDown()
            }
        }
        if (!posted) {
            locked.run()
        } else if (!done.await(STOP_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
            Log.w(TAG, "encoder thread is busy; stop continues in the background")
        }
    }

    private fun setParameter(key: String, value: Int): Boolean = try {
        checkNotNull(codec).setParameters(Bundle().apply { putInt(key, value) })
        true
    } catch (e: RuntimeException) {
        Log.w(TAG, "setParameters($key) failed", e)
        false
    }

    // ---- Codec thread ----

    private val callback = object : MediaCodec.Callback() {
        override fun onInputBufferAvailable(codec: MediaCodec, index: Int) = Unit // Surface input.

        override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
            if (state != State.STARTED) return
            try {
                val config = VideoBitstream.configToAnnexB(format.getByteBuffer("csd-0"), format.getByteBuffer("csd-1"), codecType)
                if (config != null) emitConfig(config)
            } catch (e: RuntimeException) {
                reportError("codec config could not be delivered: $e", e)
            }
        }

        override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, bufferInfo: MediaCodec.BufferInfo) {
            if (state != State.STARTED) return // stop() discards the codec's buffers.
            try {
                val buffer = codec.getOutputBuffer(index)
                if (buffer != null && bufferInfo.size > 0) {
                    buffer.limit(bufferInfo.offset + bufferInfo.size).position(bufferInfo.offset)
                    if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                        onConfigBuffer(buffer)
                    } else {
                        onMediaBuffer(buffer, bufferInfo)
                    }
                }
            } catch (e: MediaCodec.CodecException) {
                reportError("encoder output failed: ${e.diagnosticInfo}", e)
            } catch (e: RuntimeException) {
                reportError("video frame could not be delivered: $e", e)
            } finally {
                try {
                    codec.releaseOutputBuffer(index, false)
                } catch (e: RuntimeException) {
                    if (state == State.STARTED) Log.w(TAG, "releaseOutputBuffer failed", e)
                }
            }
        }

        override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
            if (e.isTransient) {
                Log.w(TAG, "transient codec error: ${e.diagnosticInfo}")
                return
            }
            reportError("encoder error: ${e.diagnosticInfo}", e)
        }
    }

    private fun reportError(detail: String, cause: Throwable) {
        if (state != State.STARTED || errorReported) return
        errorReported = true
        Log.e(TAG, detail, cause)
        errorListener.onVideoEncoderError(VideoEncoderException(detail, cause))
    }

    private fun onConfigBuffer(buffer: ByteBuffer) {
        val config = when (VideoBitstream.detectFraming(buffer)) {
            VideoBitstream.Framing.ANNEX_B -> buffer
            VideoBitstream.Framing.AVCC -> VideoBitstream.avccToAnnexB(buffer)
            VideoBitstream.Framing.UNKNOWN -> VideoBitstream.configToAnnexB(buffer, null, codecType) ?: return
        }
        emitConfig(config)
    }

    /** Sends the codec config unless it is the one already sent. */
    private fun emitConfig(annexB: ByteBuffer) {
        if (lastConfig?.let { it.duplicate() == annexB.slice() } == true) return
        val copy = ByteBuffer.allocate(annexB.remaining())
        copy.put(annexB.duplicate()).flip()
        lastConfig = copy
        sink.onFrame(
            EncodedFrame(
                track = TrackType.VIDEO,
                data = copy.asReadOnlyBuffer(),
                ptsUs = timestamps.lastPtsUs,
                isConfig = true,
            ),
        )
    }

    private fun onMediaBuffer(buffer: ByteBuffer, bufferInfo: MediaCodec.BufferInfo) {
        // MediaCodec AVC and HEVC encoders emit Annex B; the conversion is for the odd one that does not.
        val data = when (VideoBitstream.detectFraming(buffer)) {
            VideoBitstream.Framing.ANNEX_B -> buffer
            VideoBitstream.Framing.AVCC -> VideoBitstream.avccToAnnexB(buffer)
            VideoBitstream.Framing.UNKNOWN -> {
                malformedFrames.incrementAndGet()
                return
            }
        }
        val keyFrame = bufferInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
        if (lastConfig == null) {
            // No csd in the output format and no config buffer: take the in-band parameter sets.
            val inBand = if (keyFrame) VideoBitstream.extractParameterSets(data, codecType) else null
            if (inBand != null) {
                emitConfig(inBand)
            } else if (!warnedNoConfig) {
                warnedNoConfig = true
                Log.w(TAG, "media frame before any codec config")
            }
        }
        gapCounter?.onFrame(bufferInfo.presentationTimeUs)
        val ptsUs = timestamps.toSessionPtsUs(bufferInfo.presentationTimeUs)
        val size = data.remaining()
        sink.onFrame(EncodedFrame(TrackType.VIDEO, data, ptsUs, ptsUs, isKeyFrame = keyFrame))
        framesOut.incrementAndGet()
        bytesOut.addAndGet(size.toLong())
        if (keyFrame) keyFramesOut.incrementAndGet()
    }

    // ---- Codec selection ----

    private class Candidate(
        val info: MediaCodecInfo,
        val capabilities: MediaCodecInfo.CodecCapabilities,
        val hardware: Boolean,
        /** False when only the swapped size passed the capability check. */
        val strict: Boolean,
        val bitrateRange: IntRange,
    )

    private class Attempt(
        val format: MediaFormat,
        val profile: Int,
        val hints: Boolean,
        val constantBitrate: Boolean,
        val bitrateBps: Int,
    )

    private fun attemptsFor(candidate: Candidate, config: VideoEncoderConfig): List<Attempt> {
        val listed = candidate.capabilities.profileLevels.orEmpty()
        val profiles = when (config.codec) {
            VideoCodec.H264 -> VideoAvcProfiles.preferenceOrder(listed.map { it.profile })
            VideoCodec.H265 -> VideoHevcProfiles.preferenceOrder(listed.map { it.profile })
        }
        // An HEVC encoder that lists profiles but not Main would pick its own (Main 10, say);
        // skip it rather than send something other than 8-bit Main.
        if (config.codec == VideoCodec.H265 && listed.isNotEmpty() && profiles.isEmpty()) return emptyList()
        val cbr = candidate.capabilities.encoderCapabilities
            ?.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR) == true
        val bitrate = config.bitrateBps.coerceIn(candidate.bitrateRange.first, candidate.bitrateRange.last)

        fun format(profile: Int, hints: Boolean): MediaFormat =
            MediaFormat.createVideoFormat(mimeOf(config.codec), config.width, config.height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, config.fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, config.keyframeIntervalSec)
                setInteger(
                    MediaFormat.KEY_BITRATE_MODE,
                    if (cbr) MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR else MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR,
                )
                if (profile != 0) {
                    val maxLevel = listed
                        .filter { it.profile == profile }
                        // HEVC level constants interleave Main and High tier; only Main tier counts.
                        .filter { config.codec != VideoCodec.H265 || VideoHevcProfiles.isMainTier(it.level) }
                        .maxOfOrNull { it.level } ?: 0
                    val required = when (config.codec) {
                        VideoCodec.H264 -> VideoAvcProfiles.requiredLevel(config.width, config.height, config.fps, bitrate, profile)
                        VideoCodec.H265 -> VideoHevcProfiles.requiredLevel(config.width, config.height, config.fps, bitrate)
                    }
                    setInteger(MediaFormat.KEY_PROFILE, profile)
                    // Capping at the codec's highest level is the same rule for both codecs.
                    setInteger(MediaFormat.KEY_LEVEL, VideoAvcProfiles.levelToRequest(required, maxLevel))
                }
                if (hints) {
                    setInteger(MediaFormat.KEY_PRIORITY, 0) // Real time.
                    setInteger(MediaFormat.KEY_LATENCY, 1) // One frame in, one frame out.
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                        setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1)
                    }
                }
            }

        // Each profile with the low-latency hints, then the codec's default profile, then the
        // bare minimum in case a hint is what the codec objects to.
        return profiles.map { Attempt(format(it, true), it, true, cbr, bitrate) } +
            Attempt(format(0, true), 0, true, cbr, bitrate) +
            Attempt(format(0, false), 0, false, cbr, bitrate)
    }

    companion object {
        private const val TAG = "VideoEncoder"
        private fun mimeOf(codec: VideoCodec): String = when (codec) {
            VideoCodec.H264 -> MediaFormat.MIMETYPE_VIDEO_AVC
            VideoCodec.H265 -> MediaFormat.MIMETYPE_VIDEO_HEVC
        }
        private const val STOP_TIMEOUT_MS = 3_000L

        /**
         * Whether some encoder for [codec] on the device takes this size and rate with surface
         * input. Enumerates the codec list: tens of milliseconds, keep off the main thread.
         */
        fun isSupported(width: Int, height: Int, fps: Int, codec: VideoCodec = VideoCodec.H264): Boolean =
            candidatesFor(width, height, fps, codec).isNotEmpty()

        /**
         * Codecs this device can encode from a surface at all, whatever the size. H.264 is in the
         * set on every real device. Enumerates the codec list; keep off the main thread.
         */
        fun supportedCodecs(): Set<VideoCodec> = VideoCodec.entries.filterTo(LinkedHashSet()) { codec ->
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
                info.isEncoder && info.supportedTypes.any { it.equals(mimeOf(codec), ignoreCase = true) } &&
                    runCatching {
                        MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface in
                            info.getCapabilitiesForType(mimeOf(codec)).colorFormats
                    }.getOrDefault(false)
            }
        }

        /** Capable encoders, hardware first, in platform order within each group. */
        private fun candidatesFor(width: Int, height: Int, fps: Int, codec: VideoCodec): List<Candidate> {
            val mime = mimeOf(codec)
            val result = ArrayList<Candidate>()
            for (codecInfo in MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos) {
                if (!codecInfo.isEncoder) continue
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && codecInfo.isAlias) continue
                val type = codecInfo.supportedTypes.firstOrNull { it.equals(mime, ignoreCase = true) } ?: continue
                val capabilities = try {
                    codecInfo.getCapabilitiesForType(type)
                } catch (e: IllegalArgumentException) {
                    continue
                }
                val video = capabilities.videoCapabilities ?: continue
                if (MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface !in capabilities.colorFormats) continue
                val strict = sizeAndRateSupported(video, width, height, fps)
                // Some encoders describe themselves in landscape only yet take the portrait size.
                if (!strict && !(width < height && sizeAndRateSupported(video, height, width, fps))) continue
                val range = video.bitrateRange
                result += Candidate(
                    info = codecInfo,
                    capabilities = capabilities,
                    hardware = isHardware(codecInfo),
                    strict = strict,
                    bitrateRange = (range?.lower ?: 1).coerceAtLeast(1)..(range?.upper ?: Int.MAX_VALUE),
                )
            }
            return result.sortedWith(compareByDescending<Candidate> { it.hardware }.thenByDescending { it.strict })
        }

        private fun sizeAndRateSupported(video: MediaCodecInfo.VideoCapabilities, width: Int, height: Int, fps: Int): Boolean = try {
            video.areSizeAndRateSupported(width, height, fps.toDouble())
        } catch (e: IllegalArgumentException) {
            false
        }

        private fun isHardware(info: MediaCodecInfo): Boolean {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) return info.isHardwareAccelerated
            val name = info.name.lowercase()
            return !(name.startsWith("omx.google.") || name.startsWith("c2.android.") || name.contains(".sw."))
        }
    }
}
