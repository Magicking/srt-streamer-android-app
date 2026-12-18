package app.srtstreamer.streaming

import android.content.Context
import android.view.Surface
import app.srtstreamer.core.model.AppSettings
import app.srtstreamer.core.model.AudioInput
import app.srtstreamer.core.model.AudioLevel
import app.srtstreamer.core.model.StreamController
import app.srtstreamer.core.model.VideoCodec
import app.srtstreamer.media.audio.AudioEffectsAvailability
import app.srtstreamer.media.camera.LensCapabilities
import app.srtstreamer.media.camera.LensFacing
import kotlinx.coroutines.flow.StateFlow

/**
 * The one object the UI talks to. It owns the camera, microphone, encoders, muxer, transport and
 * recorder, and lives for the whole process (see [Streaming.engine]), so it outlives activities
 * and keeps streaming while the app is in the background. While a stream is active the engine
 * keeps a foreground service running; the UI never starts or binds that service itself.
 *
 * All methods are safe to call from the main thread and return at once; outcomes arrive through
 * the flows. [state], [stats], [isMuted] and [events] come from [StreamController]. `stop()` also
 * clears an [app.srtstreamer.core.model.StreamState.Error] back to Idle.
 *
 * Two activities drive the camera:
 * - preview: [startPreview] opens the camera for the viewfinder while idle. [stopPreview] closes
 *   it unless a stream is running.
 * - streaming: [start] opens what it needs itself. A stream keeps running with no preview surface.
 */
interface StreamingEngine : StreamController {
    /** Level of the audio being sent (silence while muted). Updated about 15 times a second. */
    val audioLevel: StateFlow<AudioLevel>

    val camera: StateFlow<CameraUiState>

    /** Inputs present right now. Bluetooth is listed even when its permission is missing. */
    val availableAudioInputs: StateFlow<Set<AudioInput>>

    /** Which audio effects this device has. Constant for the process. */
    val audioEffects: AudioEffectsAvailability

    val isRecording: StateFlow<Boolean>

    /**
     * Video codecs this phone can encode. H.264 is always in the set; H.265 only when there is
     * an HEVC encoder. Enumerates the codec list once, then cached.
     */
    suspend fun supportedVideoCodecs(): Set<VideoCodec> = setOf(VideoCodec.H264)

    /** Per-lens support for each resolution and frame rate. Does binder calls; call off main. */
    suspend fun cameraCapabilities(): Map<LensFacing, LensCapabilities>

    /**
     * Opens the camera for the viewfinder using the resolution and frame rate in [settings]. The
     * lens is whichever was last chosen with [switchCamera] (back at first).
     * Needs the CAMERA permission. Calling it again applies changed settings. No effect on a
     * running stream, whose settings are fixed at [start].
     */
    fun startPreview(settings: AppSettings)

    /** Closes the camera if no stream is using it. */
    fun stopPreview()

    /**
     * The viewfinder surface, or null when it is destroyed or the UI leaves the foreground. Call
     * with null from `surfaceDestroyed` before returning.
     */
    fun setPreviewSurface(surface: Surface?)

    /**
     * Current display rotation in degrees (0, 90, 180, 270), as `Display.rotation` reports it.
     * The stream's orientation is taken from the latest value when [start] is called and stays
     * fixed until the stream stops.
     */
    fun setDisplayRotation(degrees: Int)

    fun switchCamera()

    /** Clamped to [CameraUiState.minZoom]..[CameraUiState.maxZoom]. */
    fun setZoom(ratio: Float)

    fun setTorch(on: Boolean)

    /** [x] and [y] are 0..1 across the whole upright picture, after undoing any centre-crop. */
    fun focusAt(x: Float, y: Float)

    /**
     * Applies the parts of [settings] that can change during a stream: audio input and the three
     * audio effect toggles. Everything else takes effect at the next [start].
     */
    fun applyLiveSettings(settings: AppSettings)

    /** Starts a local recording of the running stream. No effect when idle or already recording. */
    fun startRecording()

    fun stopRecording()
}

data class CameraUiState(
    /** True while the camera is open and delivering frames. */
    val isOpen: Boolean = false,
    val facing: LensFacing = LensFacing.BACK,
    val canSwitch: Boolean = false,
    val zoomRatio: Float = 1f,
    val minZoom: Float = 1f,
    val maxZoom: Float = 1f,
    val torchAvailable: Boolean = false,
    val torchOn: Boolean = false,
    val canFocus: Boolean = false,
    /**
     * Width over height of the upright preview picture, for sizing the viewfinder. 0 when unknown.
     */
    val previewAspectRatio: Float = 0f,
    /** Buffer size the preview surface should be set to (`SurfaceHolder.setFixedSize`). 0 when unknown. */
    val previewBufferWidth: Int = 0,
    val previewBufferHeight: Int = 0,
)

/** Entry point for the app module. */
object Streaming {
    @Volatile
    private var instance: StreamingEngine? = null

    /** The process-wide engine, created on first use. */
    fun engine(context: Context): StreamingEngine =
        instance ?: synchronized(this) {
            instance ?: createEngine(context.applicationContext).also { instance = it }
        }
}
