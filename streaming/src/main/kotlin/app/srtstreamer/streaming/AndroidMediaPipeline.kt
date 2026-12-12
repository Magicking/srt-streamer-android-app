package app.srtstreamer.streaming

import android.util.Log
import android.view.Surface
import app.srtstreamer.core.model.AudioLevel
import app.srtstreamer.core.model.Clock
import app.srtstreamer.core.model.FrameSink
import app.srtstreamer.core.model.StreamError
import app.srtstreamer.core.sync.PtsNormalizer
import app.srtstreamer.core.sync.SessionTimebase
import app.srtstreamer.media.audio.AudioCapture
import app.srtstreamer.media.audio.PcmSink
import app.srtstreamer.media.camera.CameraController
import app.srtstreamer.media.camera.CameraState
import app.srtstreamer.media.camera.LensFacing
import app.srtstreamer.media.encoder.AudioEncoder
import app.srtstreamer.media.encoder.VideoEncoder
import app.srtstreamer.media.encoder.VideoEncoderConfig
import app.srtstreamer.media.encoder.VideoEncoderException
import app.srtstreamer.media.encoder.VideoSurfaceRotator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal class AndroidMediaPipelineFactory(
    private val camera: CameraController,
    private val capture: AudioCapture,
    private val clock: Clock,
) : MediaPipelineFactory {
    override fun create(plan: SessionPlan, sink: FrameSink, onError: (StreamError) -> Unit): MediaPipeline {
        val pipeline = AndroidMediaPipeline(plan, camera, capture, clock, sink, onError)
        try {
            pipeline.start()
        } catch (e: Throwable) {
            // Any failure, not only the expected ones: a codec or surface call can throw a plain
            // RuntimeException, and the half-started pipeline must not outlive this call.
            pipeline.detach()
            pipeline.releaseNow()
            throw e
        }
        return pipeline
    }
}

/**
 * Microphone, camera target and the two encoders of one session.
 *
 * The [SessionTimebase], the video [PtsNormalizer] (the audio encoder makes its own from the same
 * timebase) and both encoders are created here once and are never touched by a reconnect or a
 * bitrate change. [camera] must have been constructed with the same [clock].
 *
 * Video path: camera -> encoder input surface when the picture needs no rotation on any lens,
 * else camera -> [VideoSurfaceRotator] -> encoder. Either way the encoder is configured with the
 * upright size.
 */
internal class AndroidMediaPipeline(
    private val plan: SessionPlan,
    private val camera: CameraController,
    private val capture: AudioCapture,
    clock: Clock,
    private val sink: FrameSink,
    private val onError: (StreamError) -> Unit,
) : MediaPipeline {
    private val settings = plan.settings
    private val timebase = SessionTimebase(clock)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val audioEncoder = AudioEncoder(settings.audio, timebase, sink, onError)
    private var videoEncoder: VideoEncoder? = null
    private var rotator: VideoSurfaceRotator? = null

    @Volatile
    private var released = false

    override val audioLevel: AudioLevel get() = capture.level.value

    fun start() {
        audioEncoder.start()?.let { throw PipelineException(it) }
        plan.video?.let { startVideo(it) }
        capture.start(settings.audio, timebase, PcmSink { pcm, sampleCount, ptsUs -> audioEncoder.encode(pcm, sampleCount, ptsUs) })
    }

    private fun startVideo(video: VideoPlan) {
        val resolution = settings.video.resolution
        val reportError = { e: VideoEncoderException -> onError(e.toStreamError(resolution)) }
        val encoder = VideoEncoder(
            sink = sink,
            normalizer = PtsNormalizer(timebase),
            errorListener = VideoEncoder.ErrorListener { reportError(it) },
            timestampOffsetNs = camera.timestampOffsetNs(video.lens),
        )
        videoEncoder = encoder
        val cameraTarget: Surface
        try {
            val size = video.encodedSize
            encoder.configure(VideoEncoderConfig.from(settings.video, size.width, size.height))
            cameraTarget = if (video.useRotator) {
                val buffers = video.orientation.cameraBufferSize
                VideoSurfaceRotator(
                    output = encoder.inputSurface,
                    inputWidth = buffers.width,
                    inputHeight = buffers.height,
                    outputWidth = size.width,
                    outputHeight = size.height,
                    rotationDegrees = video.orientation.textureRotationDegrees,
                    mirror = video.orientation.textureNeedsUnmirror,
                    onError = reportError,
                ).also { rotator = it }.start()
            } else {
                encoder.inputSurface
            }
            encoder.start()
        } catch (e: VideoEncoderException) {
            throw PipelineException(e.toStreamError(resolution), e)
        } catch (e: IllegalStateException) {
            throw PipelineException(StreamError.EncoderFailure(e.toString()), e)
        }
        camera.setEncoderSurface(cameraTarget)

        scope.launch {
            var lensId = video.lens.cameraId
            var wasOpened = false
            var wasAttached = false
            camera.state.collect { state ->
                val opened = state as? CameraState.Opened
                if (opened != null) {
                    if (!wasOpened || opened.lens.cameraId != lensId) {
                        // A lens switch, or the camera coming back after an eviction: frames
                        // resume on a possibly different sensor clock, and the gap before them
                        // is not a run of dropped frames.
                        lensId = opened.lens.cameraId
                        encoder.setTimestampOffsetNs(camera.timestampOffsetNs(opened.lens))
                        // The texture rotation depends on the display rotation only, which is
                        // fixed for the session; the mirroring follows the lens.
                        rotator?.setTransform(video.orientation.textureRotationDegrees, opened.lens.facing == LensFacing.FRONT)
                    }
                    if (opened.encoderAttached && !wasAttached) encoder.requestKeyFrame()
                }
                wasOpened = opened != null
                wasAttached = opened?.encoderAttached == true
            }
        }
    }

    override fun requestKeyFrame() {
        videoEncoder?.requestKeyFrame()
    }

    override fun setVideoBitrate(bitrateBps: Int): Int = videoEncoder?.setBitrate(bitrateBps) ?: 0

    override fun counters(): MediaCounters {
        val video = videoEncoder?.stats
        return MediaCounters(
            videoFrames = video?.framesOut ?: 0,
            videoBytes = video?.bytesOut ?: 0,
            audioBytes = audioEncoder.bytesOut,
            // The encoder's count comes from gaps in the sensor timestamps, so frames the camera
            // dropped are already in it; adding the camera's own counter would count them twice.
            droppedFrames = video?.droppedFrames ?: 0,
        )
    }

    override fun detach() {
        scope.cancel()
        capture.stop()
        if (videoEncoder != null) camera.setEncoderSurface(null)
    }

    override suspend fun release() {
        if (videoEncoder != null) {
            // Detaching is asynchronous on the camera thread. Freeing the encoder's surface
            // while a capture session still writes into it is a camera device error, so wait
            // for the session without it (or for the camera to be closed).
            val detached = withTimeoutOrNull(DETACH_TIMEOUT_MS) {
                camera.state.first { it !is CameraState.Opened || !it.encoderAttached }
            }
            if (detached == null) Log.w(TAG, "camera still holds the encoder surface; releasing anyway")
        }
        releaseNow()
    }

    fun releaseNow() {
        if (released) return
        released = true
        rotator?.release()
        rotator = null
        videoEncoder?.let {
            it.stop()
            it.release()
        }
        videoEncoder = null
        audioEncoder.stop()
    }

    private companion object {
        const val TAG = "MediaPipeline"
        const val DETACH_TIMEOUT_MS = 1_500L
    }
}
