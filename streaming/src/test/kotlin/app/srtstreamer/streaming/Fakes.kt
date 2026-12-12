package app.srtstreamer.streaming

import android.view.Surface
import app.srtstreamer.core.model.AudioInput
import app.srtstreamer.core.model.AudioLevel
import app.srtstreamer.core.model.Clock
import app.srtstreamer.core.model.EncodedFrame
import app.srtstreamer.core.model.FrameSink
import app.srtstreamer.core.model.Resolution
import app.srtstreamer.core.model.SrtSettings
import app.srtstreamer.core.model.SrtStats
import app.srtstreamer.core.model.StreamError
import app.srtstreamer.core.model.StreamEvent
import app.srtstreamer.core.model.StreamState
import app.srtstreamer.core.model.StreamStats
import app.srtstreamer.core.model.StreamTransport
import app.srtstreamer.core.model.TrackType
import app.srtstreamer.core.model.TransportException
import app.srtstreamer.core.model.TransportState
import app.srtstreamer.media.audio.AudioCaptureState
import app.srtstreamer.media.audio.AudioEffectsAvailability
import app.srtstreamer.media.camera.CameraState
import app.srtstreamer.media.camera.FpsRange
import app.srtstreamer.media.camera.LensCapabilities
import app.srtstreamer.media.camera.LensFacing
import app.srtstreamer.media.camera.ModeSupport
import app.srtstreamer.media.camera.PixelSize
import app.srtstreamer.media.camera.SensorTimestampSource
import app.srtstreamer.media.encoder.AudioAacConfig
import app.srtstreamer.recording.RecorderState
import app.srtstreamer.recording.RecordingConfig
import java.nio.ByteBuffer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext

internal class FakeClock(var nowNs: Long = 1_000_000_000L) : Clock {
    override fun nanoTime(): Long = nowNs

    fun advanceMs(ms: Long) {
        nowNs += ms * 1_000_000L
    }
}

/**
 * Each connect takes the next entry of [connectScript]: an error to fail with, [HANG] to wait
 * until cancelled, or nothing left to connect at once.
 */
internal class ScriptedTransport : StreamTransport {
    override val connectionState = MutableStateFlow(TransportState.DISCONNECTED)
    val connectScript = ArrayDeque<StreamError>()
    val sent = ArrayList<ByteArray>()
    var connectCalls = 0
    var closeCalls = 0
    var statsCalls = 0
    var statsValue: SrtStats? = SrtStats()

    /** The next send fails with this. */
    var failNextSend: StreamError? = null

    /** When set, sends ignore cancellation and only return (failing) once [close] is called, as libsrt does. */
    var blockSends = false
    private var blocked: CompletableDeferred<Unit>? = null
    val isSendBlocked: Boolean get() = blocked != null

    override suspend fun connect(settings: SrtSettings) {
        connectCalls++
        connectionState.value = TransportState.CONNECTING
        val step = connectScript.removeFirstOrNull()
        if (step != null) {
            try {
                if (step === HANG) awaitCancellation()
            } finally {
                connectionState.value = TransportState.DISCONNECTED
            }
            throw TransportException(step)
        }
        connectionState.value = TransportState.CONNECTED
    }

    override suspend fun send(packet: ByteArray, offset: Int, length: Int) {
        if (blockSends) {
            val gate = CompletableDeferred<Unit>().also { blocked = it }
            withContext(NonCancellable) { gate.await() }
            blocked = null
            throw TransportException(StreamError.ConnectionLost)
        }
        failNextSend?.let {
            failNextSend = null
            connectionState.value = TransportState.DISCONNECTED
            throw TransportException(it)
        }
        sent += packet.copyOfRange(offset, offset + length)
    }

    override fun stats(): SrtStats? {
        statsCalls++
        return statsValue
    }

    override suspend fun close() {
        closeCalls++
        connectionState.value = TransportState.DISCONNECTED
        blocked?.complete(Unit)
    }

    companion object {
        val HANG: StreamError = StreamError.Unknown("hang")
    }
}

internal class FakeMediaPipeline : MediaPipeline {
    override var audioLevel = AudioLevel()
    var keyFrameRequests = 0
    val bitrates = ArrayList<Int>()
    var counters = MediaCounters()
    var detached = false
    var released = false

    /** What [setVideoBitrate] answers; null echoes the request. */
    var appliedBitrate: Int? = null

    override fun requestKeyFrame() {
        keyFrameRequests++
    }

    override fun setVideoBitrate(bitrateBps: Int): Int {
        bitrates += bitrateBps
        return appliedBitrate ?: bitrateBps
    }

    override fun counters(): MediaCounters = counters

    override fun detach() {
        detached = true
    }

    override suspend fun release() {
        check(detached) { "released before detach" }
        released = true
    }
}

internal class FakeRateControl(var next: Int) : RateControl {
    override var lastLossPercent = 0f
    var updates = 0
    var reconnects = 0

    override fun update(stats: SrtStats, nowNs: Long): Int {
        updates++
        return next
    }

    override fun onReconnect(nowNs: Long) {
        reconnects++
    }
}

internal class RecordingCallbacks : StreamSession.Callbacks {
    val states = ArrayList<StreamState>()
    val stats = ArrayList<StreamStats>()
    val events = ArrayList<StreamEvent>()
    val fatal = ArrayList<StreamError>()

    override fun onState(state: StreamState) {
        states += state
    }

    override fun onStats(stats: StreamStats) {
        this.stats += stats
    }

    override fun onEvent(event: StreamEvent) {
        events += event
    }

    override fun onFatal(error: StreamError) {
        fatal += error
    }
}

internal object Frames {
    fun audioConfig() = EncodedFrame(TrackType.AUDIO, ByteBuffer.wrap(AudioAacConfig.build(48_000, 2)), 0, isConfig = true)

    fun audio(ptsUs: Long, size: Int = 200) =
        EncodedFrame(TrackType.AUDIO, ByteBuffer.wrap(ByteArray(size) { 0x11 }), ptsUs, isKeyFrame = true)

    fun videoConfig() = EncodedFrame(
        TrackType.VIDEO,
        ByteBuffer.wrap(byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0, 0x1f, 0, 0, 0, 1, 0x68, 0xce.toByte(), 0x3c, 0x80.toByte())),
        0,
        isConfig = true,
    )

    fun video(ptsUs: Long, key: Boolean, size: Int = 600): EncodedFrame {
        val data = ByteArray(size) { 0x22 }
        byteArrayOf(0, 0, 0, 1, if (key) 0x65 else 0x41).copyInto(data)
        return EncodedFrame(TrackType.VIDEO, ByteBuffer.wrap(data), ptsUs, isKeyFrame = key)
    }

    fun pid(packet: ByteArray, offset: Int = 0): Int =
        ((packet[offset + 1].toInt() and 0x1F) shl 8) or (packet[offset + 2].toInt() and 0xFF)
}

internal fun lens(
    facing: LensFacing,
    sensorOrientation: Int = if (facing == LensFacing.BACK) 90 else 270,
    resolutions: List<Resolution> = listOf(Resolution.HD_720, Resolution.FHD_1080),
) = LensCapabilities(
    cameraId = if (facing == LensFacing.BACK) "0" else "1",
    facing = facing,
    sensorOrientation = sensorOrientation,
    timestampSource = SensorTimestampSource.UNKNOWN,
    modes = resolutions.map { ModeSupport(it, 30, FpsRange(30, 30)) },
    minZoomRatio = 1f,
    maxZoomRatio = 8f,
    hasFlash = facing == LensFacing.BACK,
    maxAfRegions = 1,
    maxAeRegions = 1,
    activeArraySize = PixelSize(4000, 3000),
)

internal class FakeCamera(var lenses: Map<LensFacing, LensCapabilities>) : CameraPort {
    override val state = MutableStateFlow<CameraState>(CameraState.Closed)
    override val errors = MutableSharedFlow<StreamError>(extraBufferCapacity = 8)
    override val zoomRatio = MutableStateFlow(1f)
    override val torchEnabled = MutableStateFlow(false)
    val calls = ArrayList<String>()
    var running = false

    override fun queryCapabilities(): Map<LensFacing, LensCapabilities> = lenses

    override fun start(facing: LensFacing, fps: Int) {
        calls += "start($facing,$fps)"
        running = true
        state.value = CameraState.Opened(lenses.getValue(facing), FpsRange(fps, fps), previewAttached = true, encoderAttached = false)
    }

    override fun stop() {
        calls += "stop"
        running = false
        state.value = CameraState.Closed
    }

    override fun setPreviewSurface(surface: Surface?) {
        calls += "preview(${surface != null})"
    }

    override fun focusAt(x: Float, y: Float, displayRotation: Int) {
        calls += "focus($displayRotation)"
    }

    override fun setZoom(ratio: Float) {
        zoomRatio.value = ratio
    }

    override fun setTorch(on: Boolean) {
        torchEnabled.value = on
    }
}

internal class FakeAudio : AudioPort {
    override val state = MutableStateFlow<AudioCaptureState>(AudioCaptureState.Idle)
    override val level = MutableStateFlow(AudioLevel())
    override val isMuted = MutableStateFlow(false)
    override val events = MutableSharedFlow<StreamEvent>(extraBufferCapacity = 8)
    override val availableInputs = MutableStateFlow(setOf(AudioInput.BUILT_IN))
    override val effects = AudioEffectsAvailability(noiseSuppression = true, echoCancellation = false, autoGainControl = true)
    val calls = ArrayList<String>()

    override fun setMuted(muted: Boolean) {
        isMuted.value = muted
    }

    override fun setInput(input: AudioInput) {
        calls += "input($input)"
    }

    override fun setEffects(noiseSuppression: Boolean, echoCancellation: Boolean, autoGainControl: Boolean) {
        calls += "effects($noiseSuppression,$echoCancellation,$autoGainControl)"
    }
}

internal class FakeRecorder : RecorderPort {
    override val state = MutableStateFlow<RecorderState>(RecorderState.Idle)
    override val events = MutableSharedFlow<StreamEvent>(extraBufferCapacity = 8)
    val configs = ArrayList<RecordingConfig>()
    val frames = ArrayList<EncodedFrame>()
    var stops = 0

    override fun start(config: RecordingConfig): Boolean {
        if (state.value is RecorderState.Recording) return false
        configs += config
        state.value = RecorderState.Recording("rec.mp4")
        return true
    }

    override suspend fun stop() {
        stops++
        state.value = RecorderState.Idle
    }

    override fun onFrame(frame: EncodedFrame) {
        frames += frame
    }
}

internal class FakeService : ServicePort {
    var startError: StreamError? = null
    val starts = ArrayList<Boolean>()
    var stops = 0
    val running: Boolean get() = starts.size > stops

    override fun start(audioOnly: Boolean): StreamError? {
        startError?.let { return it }
        starts += audioOnly
        return null
    }

    override fun stop() {
        stops++
    }
}

internal class FakeNetwork : NetworkPort {
    var onAvailable: (() -> Unit)? = null

    override fun register(onAvailable: () -> Unit) {
        this.onAvailable = onAvailable
    }

    override fun unregister() {
        onAvailable = null
    }
}

internal class FakePipelines : MediaPipelineFactory {
    var failWith: StreamError? = null
    val plans = ArrayList<SessionPlan>()
    val pipelines = ArrayList<FakeMediaPipeline>()
    var sink: FrameSink? = null
    var onError: ((StreamError) -> Unit)? = null

    override fun create(plan: SessionPlan, sink: FrameSink, onError: (StreamError) -> Unit): MediaPipeline {
        failWith?.let { throw PipelineException(it) }
        plans += plan
        this.sink = sink
        this.onError = onError
        return FakeMediaPipeline().also { pipelines += it }
    }
}
