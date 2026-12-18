package app.srtstreamer.streaming

import android.content.Context
import android.os.SystemClock
import android.util.Log
import app.srtstreamer.core.model.Clock
import app.srtstreamer.media.audio.AudioCapture
import app.srtstreamer.media.camera.CameraController
import app.srtstreamer.media.encoder.VideoEncoder
import app.srtstreamer.recording.Mp4Recorder
import app.srtstreamer.transport.srt.SrtTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/** The engine instance, for [StreamingService]. Null until the UI has asked for it in this process. */
internal object EngineHolder {
    @Volatile
    var engine: DefaultStreamingEngine? = null
}

internal fun createEngine(context: Context): StreamingEngine {
    val appContext = context.applicationContext
    // One clock for the session timebase and for the camera's sensor timestamp offset.
    val clock = Clock.SYSTEM
    val camera = CameraController(appContext, clock)
    val capture = AudioCapture(appContext)
    val ports = EnginePorts(
        camera = CameraControllerPort(camera),
        audio = AudioCapturePort(appContext, capture),
        recorder = Mp4RecorderPort(Mp4Recorder(appContext)),
        service = AndroidServicePort(appContext),
        network = ConnectivityNetworkPort(appContext),
        pipelines = AndroidMediaPipelineFactory(camera, capture, clock),
        transportFactory = { SrtTransport() },
        clock = clock,
        elapsedRealtimeMs = { SystemClock.elapsedRealtime() },
        log = { message, error -> Log.w("StreamingEngine", message, error) },
        videoCodecs = { VideoEncoder.supportedCodecs() },
    )
    // Control operations run one at a time on an IO thread: they block for codec setup and
    // teardown and for camera binder calls. The sender and the ticker run on Default.
    val control = Dispatchers.IO.limitedParallelism(1)
    return DefaultStreamingEngine(
        ports = ports,
        scope = CoroutineScope(SupervisorJob() + control),
        sessionContext = Dispatchers.Default,
    ).also {
        EngineHolder.engine = it
        EngineLog.attach(it, CoroutineScope(SupervisorJob() + Dispatchers.Default))
    }
}
