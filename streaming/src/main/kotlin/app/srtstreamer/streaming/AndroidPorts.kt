package app.srtstreamer.streaming

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.util.Log
import android.view.Surface
import androidx.core.content.ContextCompat
import app.srtstreamer.core.model.AudioInput
import app.srtstreamer.core.model.AudioLevel
import app.srtstreamer.core.model.EncodedFrame
import app.srtstreamer.core.model.StreamError
import app.srtstreamer.core.model.StreamEvent
import app.srtstreamer.media.audio.AudioCapture
import app.srtstreamer.media.audio.AudioCaptureState
import app.srtstreamer.media.audio.AudioEffectsAvailability
import app.srtstreamer.media.audio.AudioInputMonitor
import app.srtstreamer.media.camera.CameraController
import app.srtstreamer.media.camera.CameraState
import app.srtstreamer.media.camera.LensCapabilities
import app.srtstreamer.media.camera.LensFacing
import app.srtstreamer.recording.Mp4Recorder
import app.srtstreamer.recording.RecorderState
import app.srtstreamer.recording.RecordingConfig
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

internal class CameraControllerPort(private val controller: CameraController) : CameraPort {
    override val state: StateFlow<CameraState> get() = controller.state
    override val errors: SharedFlow<StreamError> get() = controller.errors
    override val zoomRatio: StateFlow<Float> get() = controller.zoomRatio
    override val torchEnabled: StateFlow<Boolean> get() = controller.torchEnabled

    override fun queryCapabilities(): Map<LensFacing, LensCapabilities> = controller.queryCapabilities()

    override fun start(facing: LensFacing, fps: Int) = controller.start(facing, fps)

    override fun stop() = controller.stop()

    override fun setPreviewSurface(surface: Surface?) = controller.setPreviewSurface(surface)

    override fun focusAt(x: Float, y: Float, displayRotation: Int) = controller.focusAt(x, y, displayRotation)

    override fun setZoom(ratio: Float) = controller.setZoom(ratio)

    override fun setTorch(on: Boolean) = controller.setTorch(on)
}

internal class AudioCapturePort(context: Context, private val capture: AudioCapture) : AudioPort {
    override val state: StateFlow<AudioCaptureState> get() = capture.state
    override val level: StateFlow<AudioLevel> get() = capture.level
    override val isMuted: StateFlow<Boolean> get() = capture.isMuted
    override val events: SharedFlow<StreamEvent> get() = capture.events
    override val availableInputs: Flow<Set<AudioInput>> = AudioInputMonitor(context).availableInputs()
    override val effects: AudioEffectsAvailability = AudioCapture.effectsAvailability()

    override fun setMuted(muted: Boolean) = capture.setMuted(muted)

    override fun setInput(input: AudioInput) = capture.setInput(input)

    override fun setEffects(noiseSuppression: Boolean, echoCancellation: Boolean, autoGainControl: Boolean) =
        capture.setEffects(noiseSuppression, echoCancellation, autoGainControl)
}

internal class Mp4RecorderPort(private val recorder: Mp4Recorder) : RecorderPort {
    override val state: StateFlow<RecorderState> get() = recorder.state
    override val events: SharedFlow<StreamEvent> get() = recorder.events

    override fun start(config: RecordingConfig): Boolean = recorder.start(config)

    override suspend fun stop() = recorder.stop()

    override fun onFrame(frame: EncodedFrame) = recorder.onFrame(frame)
}

/**
 * Starts [StreamingService]. Stopping is the service's own business: it watches the engine's
 * state and leaves the foreground when the stream is no longer active. Stopping it from here
 * could hit a service that has been asked to start but has not yet called `startForeground`,
 * which the system answers by killing the app.
 */
internal class AndroidServicePort(private val context: Context) : ServicePort {
    override fun start(audioOnly: Boolean): StreamError? = try {
        ContextCompat.startForegroundService(context, StreamingService.startIntent(context, audioOnly))
        null
    } catch (e: SecurityException) {
        Log.w(TAG, "foreground service start refused", e)
        StreamError.PermissionDenied
    } catch (e: IllegalStateException) {
        // ForegroundServiceStartNotAllowedException (API 31+): the app is not in the foreground.
        Log.w(TAG, "foreground service start not allowed", e)
        StreamError.Unknown("foreground service not allowed: ${e.message}")
    }

    override fun stop() = Unit

    private companion object {
        const val TAG = "StreamingServicePort"
    }
}

internal class ConnectivityNetworkPort(context: Context) : NetworkPort {
    private val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
    private var callback: ConnectivityManager.NetworkCallback? = null

    @Synchronized
    override fun register(onAvailable: () -> Unit) {
        unregister()
        val created = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = onAvailable()
        }
        try {
            manager?.registerDefaultNetworkCallback(created)
            callback = created
        } catch (e: RuntimeException) {
            Log.w(TAG, "network callback not registered", e)
        }
    }

    @Synchronized
    override fun unregister() {
        val registered = callback ?: return
        callback = null
        try {
            manager?.unregisterNetworkCallback(registered)
        } catch (e: RuntimeException) {
            Log.w(TAG, "network callback not unregistered", e)
        }
    }

    private companion object {
        const val TAG = "NetworkPort"
    }
}
