package app.srtstreamer.streaming

import android.view.Surface
import app.srtstreamer.core.model.VideoCodec
import app.srtstreamer.core.model.AppSettings
import app.srtstreamer.core.model.AudioInput
import app.srtstreamer.core.model.AudioLevel
import app.srtstreamer.core.model.Clock
import app.srtstreamer.core.model.FrameSink
import app.srtstreamer.core.model.OrientationLock
import app.srtstreamer.core.model.Resolution
import app.srtstreamer.core.model.StreamError
import app.srtstreamer.core.model.StreamEvent
import app.srtstreamer.core.model.StreamTransport
import app.srtstreamer.media.audio.AudioCaptureState
import app.srtstreamer.media.audio.AudioEffectsAvailability
import app.srtstreamer.media.camera.CameraOrientation
import app.srtstreamer.media.camera.CameraState
import app.srtstreamer.media.camera.LensCapabilities
import app.srtstreamer.media.camera.LensFacing
import app.srtstreamer.media.camera.PixelSize
import app.srtstreamer.media.camera.StreamOrientation
import app.srtstreamer.recording.RecorderState
import app.srtstreamer.recording.RecordingConfig
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

// The engine's view of everything that needs a device. Production implementations are in
// AndroidPorts.kt and AndroidMediaPipeline.kt; unit tests substitute fakes.

/** The parts of `CameraController` the engine drives itself (the encoder target is the pipeline's). */
internal interface CameraPort {
    val state: StateFlow<CameraState>
    val errors: SharedFlow<StreamError>
    val zoomRatio: StateFlow<Float>
    val torchEnabled: StateFlow<Boolean>

    /** Binder calls; not for the main thread. */
    fun queryCapabilities(): Map<LensFacing, LensCapabilities>

    fun start(facing: LensFacing, fps: Int)

    fun stop()

    fun setPreviewSurface(surface: Surface?)

    /** [displayRotation] is a `Surface.ROTATION_*` value (0..3). */
    fun focusAt(x: Float, y: Float, displayRotation: Int)

    fun setZoom(ratio: Float)

    fun setTorch(on: Boolean)
}

/** The parts of `AudioCapture` that are not tied to one session. */
internal interface AudioPort {
    val state: StateFlow<AudioCaptureState>
    val level: StateFlow<AudioLevel>
    val isMuted: StateFlow<Boolean>
    val events: SharedFlow<StreamEvent>
    val availableInputs: Flow<Set<AudioInput>>
    val effects: AudioEffectsAvailability

    fun setMuted(muted: Boolean)

    fun setInput(input: AudioInput)

    fun setEffects(noiseSuppression: Boolean, echoCancellation: Boolean, autoGainControl: Boolean)
}

internal interface RecorderPort : FrameSink {
    val state: StateFlow<RecorderState>
    val events: SharedFlow<StreamEvent>

    fun start(config: RecordingConfig): Boolean

    /** Returns once the file is finalized. */
    suspend fun stop()
}

internal interface ServicePort {
    /** Starts the foreground service. Returns the reason when the system refuses. */
    fun start(audioOnly: Boolean): StreamError?

    fun stop()
}

internal interface NetworkPort {
    /** [onAvailable] is called (on any thread) whenever a default network becomes available. */
    fun register(onAvailable: () -> Unit)

    fun unregister()
}

internal class PipelineException(val error: StreamError, cause: Throwable? = null) : Exception(error.toString(), cause)

internal fun interface MediaPipelineFactory {
    /**
     * Builds and starts capture and encoders for one session, delivering frames to [sink].
     * [onError] reports failures after this returns, from any thread. Blocks for codec setup.
     *
     * @throws PipelineException when something cannot be set up; nothing is left running.
     */
    fun create(plan: SessionPlan, sink: FrameSink, onError: (StreamError) -> Unit): MediaPipeline
}

internal class EnginePorts(
    val camera: CameraPort,
    val audio: AudioPort,
    val recorder: RecorderPort,
    val service: ServicePort,
    val network: NetworkPort,
    val pipelines: MediaPipelineFactory,
    val transportFactory: () -> StreamTransport,
    val clock: Clock = Clock.SYSTEM,
    /** `SystemClock.elapsedRealtime()`. */
    val elapsedRealtimeMs: () -> Long,
    val log: (message: String, error: Throwable?) -> Unit = { _, _ -> },
    /** Codecs the device can encode; enumerates the codec list, so called off main and cached. */
    val videoCodecs: () -> Set<VideoCodec> = { setOf(VideoCodec.H264) },
)

/** How the video of one session is laid out. Fixed from start to stop. */
internal data class VideoPlan(
    /** The lens the session starts on. */
    val lens: LensCapabilities,
    val displayRotationDegrees: Int,
    val orientation: StreamOrientation,
    /**
     * Whether a GL stage sits between camera and encoder. Decided once: it is used when any lens
     * of the device would need rotating, so that a lens switch never has to add or remove it
     * under a running encoder.
     */
    val useRotator: Boolean,
) {
    /** The encoded picture: upright, so recordings need no rotation hint. */
    val encodedSize: PixelSize get() = orientation.uprightSize
}

internal data class SessionPlan(val settings: AppSettings, val video: VideoPlan?)

internal object StreamGeometry {
    fun bufferSize(resolution: Resolution) = PixelSize(resolution.width, resolution.height)

    fun normalizeRotation(degrees: Int): Int {
        val quarter = Math.floorMod(Math.round(degrees / 90f), 4)
        return quarter * 90
    }

    fun orientation(lens: LensCapabilities, displayRotationDegrees: Int, resolution: Resolution): StreamOrientation =
        CameraOrientation.streamOrientation(
            lens.sensorOrientation, displayRotationDegrees, lens.facing, bufferSize(resolution),
        )

    /**
     * The display rotation the stream is laid out for. AUTO follows the display. A lock keeps the
     * display's rotation when that already gives the locked shape and otherwise takes the first
     * rotation that does, so it works whether or not the UI also locks the activity.
     */
    fun streamRotation(lock: OrientationLock, displayRotationDegrees: Int, lens: LensCapabilities, resolution: Resolution): Int {
        if (lock == OrientationLock.AUTO) return displayRotationDegrees
        val wantPortrait = lock == OrientationLock.PORTRAIT
        return listOf(displayRotationDegrees, 0, 90, 270, 180).firstOrNull { rotation ->
            val size = orientation(lens, rotation, resolution).uprightSize
            (size.height > size.width) == wantPortrait
        } ?: displayRotationDegrees
    }

    fun plan(
        settings: AppSettings,
        lens: LensCapabilities,
        allLenses: Collection<LensCapabilities>,
        displayRotationDegrees: Int,
    ): VideoPlan {
        val resolution = settings.video.resolution
        val rotation = streamRotation(settings.orientationLock, displayRotationDegrees, lens, resolution)
        val needsRotation = (allLenses + lens).any {
            CameraOrientation.relativeRotation(it.sensorOrientation, rotation, it.facing) != 0
        }
        return VideoPlan(lens, rotation, orientation(lens, rotation, resolution), needsRotation)
    }

    /** Whether a running session laid out by [plan] can move to [other] without reconfiguring the encoder. */
    fun canSwitchTo(plan: VideoPlan, other: LensCapabilities, settings: AppSettings): Boolean {
        val video = settings.video
        if (!other.isSupported(video.resolution, video.fps)) return false
        val orientation = orientation(other, plan.displayRotationDegrees, video.resolution)
        return orientation.uprightSize == plan.encodedSize && (plan.useRotator || orientation.bufferRotationDegrees == 0)
    }
}
