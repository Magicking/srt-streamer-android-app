package app.srtstreamer.streaming

import android.view.Surface
import app.srtstreamer.core.model.VideoCodec
import app.srtstreamer.core.model.AppSettings
import app.srtstreamer.core.model.AudioInput
import app.srtstreamer.core.model.AudioLevel
import app.srtstreamer.core.model.Resolution
import app.srtstreamer.core.model.StreamError
import app.srtstreamer.core.model.StreamEvent
import app.srtstreamer.core.model.StreamState
import app.srtstreamer.core.model.StreamStats
import app.srtstreamer.core.settings.SettingsValidator
import app.srtstreamer.media.audio.AudioCaptureState
import app.srtstreamer.media.audio.AudioEffectsAvailability
import app.srtstreamer.media.camera.CameraOrientation
import app.srtstreamer.media.camera.CameraState
import app.srtstreamer.media.camera.LensCapabilities
import app.srtstreamer.media.camera.LensFacing
import app.srtstreamer.recording.RecorderState
import app.srtstreamer.recording.RecordingConfig
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** What [cameraUiState] needs besides the camera's own flows. */
internal data class CameraUiInputs(
    val facing: LensFacing = LensFacing.BACK,
    val displayRotationDegrees: Int = 0,
    val resolution: Resolution = Resolution.FHD_1080,
    val capabilities: Map<LensFacing, LensCapabilities> = emptyMap(),
    /** False while a video stream runs on a layout the other lens cannot take over. */
    val switchAllowed: Boolean = true,
)

internal fun cameraUiState(camera: CameraState, zoom: Float, torchOn: Boolean, inputs: CameraUiInputs): CameraUiState {
    val opened = camera as? CameraState.Opened
    val lens = opened?.lens ?: inputs.capabilities[inputs.facing]
    val preview = lens?.recommendedPreviewSize(inputs.resolution)
    val upright = if (lens != null && preview != null) {
        CameraOrientation.rotatedSize(
            preview,
            CameraOrientation.relativeRotation(lens.sensorOrientation, inputs.displayRotationDegrees, lens.facing),
        )
    } else {
        null
    }
    return CameraUiState(
        isOpen = opened != null && (opened.previewAttached || opened.encoderAttached),
        facing = lens?.facing ?: inputs.facing,
        canSwitch = inputs.capabilities.size > 1 && inputs.switchAllowed,
        zoomRatio = zoom,
        minZoom = lens?.minZoomRatio ?: 1f,
        maxZoom = lens?.maxZoomRatio ?: 1f,
        torchAvailable = lens?.hasFlash == true,
        torchOn = torchOn,
        canFocus = lens?.supportsTapToFocus == true,
        previewAspectRatio = if (upright != null && upright.height > 0) upright.width.toFloat() / upright.height else 0f,
        previewBufferWidth = preview?.width ?: 0,
        previewBufferHeight = preview?.height ?: 0,
    )
}

/**
 * The engine behind [StreamingEngine].
 *
 * Every operation that changes what is running (start, stop, preview, lens switch, recording,
 * and the internal reactions to link changes and failures) is queued and executed by a single
 * coroutine in [scope], one after the other, so none of them can interleave. [scope] must run on
 * a dispatcher where blocking for codec setup and teardown is acceptable. The session's own
 * coroutines (sender, ticker) run in [scope] plus [sessionContext], so a control operation that
 * blocks does not stall the sender.
 *
 * Pass-through controls (surface, zoom, torch, focus, mute, live audio settings) go straight to
 * the camera and microphone objects, which are thread-safe and non-blocking themselves.
 */
internal class DefaultStreamingEngine(
    private val ports: EnginePorts,
    private val scope: CoroutineScope,
    private val sessionContext: CoroutineContext = EmptyCoroutineContext,
) : StreamingEngine {

    private class Active(val plan: SessionPlan, val jobs: Job) {
        lateinit var session: StreamSession
        var pipeline: MediaPipeline? = null
    }

    private val ops = Channel<suspend () -> Unit>(Channel.UNLIMITED)

    private val _state = MutableStateFlow<StreamState>(StreamState.Idle)
    private val _stats = MutableStateFlow(StreamStats())
    private val _events = MutableSharedFlow<StreamEvent>(extraBufferCapacity = 32, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val _audioInterrupted = MutableStateFlow(false)
    private val uiInputs = MutableStateFlow(CameraUiInputs())

    override val state: StateFlow<StreamState> = _state.asStateFlow()
    override val stats: StateFlow<StreamStats> = _stats.asStateFlow()
    override val events: SharedFlow<StreamEvent> = _events.asSharedFlow()
    override val isMuted: StateFlow<Boolean> get() = ports.audio.isMuted
    override val audioLevel: StateFlow<AudioLevel> get() = ports.audio.level
    override val audioEffects: AudioEffectsAvailability get() = ports.audio.effects

    override val camera: StateFlow<CameraUiState> =
        combine(ports.camera.state, ports.camera.zoomRatio, ports.camera.torchEnabled, uiInputs, ::cameraUiState)
            .stateIn(scope, SharingStarted.Eagerly, CameraUiState())

    override val availableAudioInputs: StateFlow<Set<AudioInput>> =
        ports.audio.availableInputs.stateIn(scope, SharingStarted.Eagerly, emptySet())

    override val isRecording: StateFlow<Boolean> =
        ports.recorder.state.map { it is RecorderState.Recording }.stateIn(scope, SharingStarted.Eagerly, false)

    /** True between `AudioInterrupted` and `AudioResumed` of a running stream. For the notification. */
    val audioInterrupted: StateFlow<Boolean> = _audioInterrupted.asStateFlow()

    @Volatile
    private var capabilities: Map<LensFacing, LensCapabilities>? = null

    @Volatile
    private var videoCodecs: Set<VideoCodec>? = null

    private fun loadVideoCodecs(): Set<VideoCodec> {
        videoCodecs?.let { return it }
        return try {
            ports.videoCodecs().also { videoCodecs = it }
        } catch (e: RuntimeException) {
            // Not cached: a passing failure must not hide H.265 for the life of the process.
            ports.log("video codec query failed", e)
            setOf(VideoCodec.H264)
        }
    }

    @Volatile
    private var displayRotation = 0

    @Volatile
    private var active: Active? = null

    // Control coroutine only.
    private var facing = LensFacing.BACK
    private var previewWanted = false
    private var previewSettings: AppSettings? = null

    init {
        scope.launch {
            for (op in ops) {
                try {
                    op()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    ports.log("control operation failed", e)
                }
            }
        }
        scope.launch {
            ports.audio.events.collect { event ->
                when (event) {
                    is StreamEvent.AudioInterrupted -> _audioInterrupted.value = active != null
                    is StreamEvent.AudioResumed -> _audioInterrupted.value = false
                    else -> Unit
                }
                _events.emit(event)
            }
        }
        scope.launch { ports.recorder.events.collect { _events.emit(it) } }
        post {
            loadCapabilities()
            publishUi()
        }
    }

    private fun post(op: suspend () -> Unit) {
        ops.trySend(op)
    }

    // ---- StreamController ----

    override fun start(settings: AppSettings) = post { doStart(settings) }

    override fun stop() = post {
        val a = active
        if (a != null) {
            teardown(a, StreamState.Idle)
        } else if (_state.value is StreamState.Error) {
            _state.value = StreamState.Idle
        }
    }

    override fun setMuted(muted: Boolean) = ports.audio.setMuted(muted)

    // ---- Camera ----

    override suspend fun cameraCapabilities(): Map<LensFacing, LensCapabilities> =
        capabilities ?: scope.async { loadCapabilities() }.await()

    override suspend fun supportedVideoCodecs(): Set<VideoCodec> =
        videoCodecs ?: scope.async { loadVideoCodecs() }.await()

    override fun startPreview(settings: AppSettings) = post {
        previewWanted = true
        previewSettings = settings
        loadCapabilities()
        applyCameraDemand()
        publishUi()
    }

    override fun stopPreview() = post {
        previewWanted = false
        applyCameraDemand()
    }

    override fun setPreviewSurface(surface: Surface?) = ports.camera.setPreviewSurface(surface)

    override fun setDisplayRotation(degrees: Int) {
        val normalized = StreamGeometry.normalizeRotation(degrees)
        displayRotation = normalized
        uiInputs.update { it.copy(displayRotationDegrees = normalized) }
    }

    override fun switchCamera() = post {
        val lenses = loadCapabilities()
        val other = lenses[facing.opposite()] ?: return@post
        val video = active?.plan?.video
        if (video != null && !StreamGeometry.canSwitchTo(video, other, active!!.plan.settings)) return@post
        facing = other.facing
        // The pipeline of a running stream sees the new lens open and adjusts the rotator
        // transform and the encoder's timestamp offset itself.
        applyCameraDemand()
        publishUi()
    }

    override fun setZoom(ratio: Float) = ports.camera.setZoom(ratio)

    override fun setTorch(on: Boolean) = ports.camera.setTorch(on)

    override fun focusAt(x: Float, y: Float) = ports.camera.focusAt(x, y, displayRotation / 90)

    override fun applyLiveSettings(settings: AppSettings) {
        val audio = settings.audio
        ports.audio.setInput(audio.input)
        ports.audio.setEffects(audio.noiseSuppression, audio.echoCancellation, audio.autoGainControl)
    }

    // ---- Recording ----

    override fun startRecording() = post { doStartRecording() }

    override fun stopRecording() = post {
        active?.session?.detachRecorder()
        stopRecorder()
    }

    // ---- For the foreground service ----

    /** The service could not enter the foreground; without it the stream would die in the background. */
    fun onServiceFailure(error: StreamError) {
        // Captured now, so a Stop and Start queued meanwhile cannot get the new session killed.
        val failed = active
        post { if (failed != null && active === failed) teardown(failed, StreamState.Error(error)) }
    }

    // ---- Control coroutine ----

    private fun loadCapabilities(): Map<LensFacing, LensCapabilities> {
        capabilities?.let { return it }
        val loaded = try {
            ports.camera.queryCapabilities()
        } catch (e: RuntimeException) {
            ports.log("camera capabilities query failed", e)
            emptyMap()
        }
        // An empty answer means the camera service was unreachable: ask again next time.
        if (loaded.isNotEmpty()) capabilities = loaded
        return loaded
    }

    private suspend fun doStart(settings: AppSettings) {
        if (active != null) return
        val problems = SettingsValidator.validate(settings)
        if (problems.isNotEmpty()) {
            _state.value = StreamState.Error(StreamError.InvalidSettings(problems))
            return
        }
        var video: VideoPlan? = null
        if (!settings.audioOnly) {
            val lenses = loadCapabilities()
            val lens = lenses[facing] ?: lenses.values.firstOrNull()
            if (lens == null) {
                _state.value = StreamState.Error(StreamError.CameraUnavailable)
                return
            }
            facing = lens.facing
            if (settings.video.codec !in loadVideoCodecs()) {
                _state.value = StreamState.Error(StreamError.VideoCodecUnsupported(settings.video.codec))
                return
            }
            lens.errorFor(settings.video.resolution, settings.video.fps)?.let {
                _state.value = StreamState.Error(it)
                return
            }
            video = StreamGeometry.plan(settings, lens, lenses.values, displayRotation)
        }

        _state.value = StreamState.Connecting
        _audioInterrupted.value = false
        ports.service.start(settings.audioOnly)?.let {
            _state.value = StreamState.Error(it)
            return
        }

        val a = Active(SessionPlan(settings, video), Job(scope.coroutineContext.job))
        a.session = StreamSession(
            settings = settings,
            transport = ports.transportFactory(),
            scope = CoroutineScope(scope.coroutineContext + sessionContext),
            clock = ports.clock,
            elapsedRealtimeMs = ports.elapsedRealtimeMs,
            callbacks = object : StreamSession.Callbacks {
                override fun onState(state: StreamState) = post { if (active === a) _state.value = state }

                override fun onStats(stats: StreamStats) {
                    if (active === a) _stats.value = stats
                }

                override fun onEvent(event: StreamEvent) {
                    _events.tryEmit(event)
                }

                override fun onFatal(error: StreamError) = post { teardown(a, StreamState.Error(error)) }
            },
            isRecording = { ports.recorder.state.value is RecorderState.Recording },
        )
        active = a

        if (video != null) {
            // Subscribed before the camera is (re)started, so that only failures of this run are
            // seen. The state flow could still hold a failure from an earlier preview.
            scope.launch(a.jobs, start = CoroutineStart.UNDISPATCHED) {
                ports.camera.errors.collect { error -> post { onCameraError(a, error) } }
            }
            applyCameraDemand()
        }
        publishUi()

        try {
            a.pipeline = ports.pipelines.create(a.plan, a.session.frameSink) { error ->
                post { teardown(a, StreamState.Error(error)) }
            }
        } catch (e: PipelineException) {
            teardown(a, StreamState.Error(e.error))
            return
        } catch (e: RuntimeException) {
            ports.log("pipeline setup failed", e)
            teardown(a, StreamState.Error(StreamError.Unknown(e.toString())))
            return
        }
        scope.launch(a.jobs) {
            ports.audio.state.collect { captureState ->
                if (captureState is AudioCaptureState.Failed) post { teardown(a, StreamState.Error(captureState.error)) }
            }
        }
        a.session.start(a.pipeline!!)
        ports.network.register { a.session.retryNow() }
        if (settings.recordLocally) doStartRecording()
    }

    /**
     * A camera failure during a video stream. An eviction ([StreamError.CameraInUse]) is not the
     * end: the controller reopens the camera when it is free again, with the same encoder
     * surface, and meanwhile the session stays up on audio with the video track paused. Anything
     * else ends the stream.
     */
    private suspend fun onCameraError(a: Active, error: StreamError) {
        if (active !== a || error.recoverable) return
        teardown(a, StreamState.Error(error))
    }

    private fun doStartRecording() {
        val a = active ?: return
        if (a.pipeline == null || ports.recorder.state.value is RecorderState.Recording) return
        val video = a.plan.video
        val audio = a.plan.settings.audio
        val config = RecordingConfig(
            hasVideo = video != null,
            hasAudio = true,
            width = video?.encodedSize?.width ?: 0,
            height = video?.encodedSize?.height ?: 0,
            // Frames are encoded upright, so players must not rotate them again.
            rotationDegrees = 0,
            sampleRate = audio.sampleRate,
            channelCount = if (audio.channelCount >= 2) 2 else 1,
            videoCodec = a.plan.settings.video.codec,
        )
        if (ports.recorder.start(config)) a.session.attachRecorder(ports.recorder)
    }

    private suspend fun stopRecorder() {
        if (ports.recorder.state.value !is RecorderState.Recording) return
        // Finalizing is file I/O. If it takes longer than this the writer finishes on its own
        // thread from the copies it already holds; the encoders are free to go.
        guarded("recorder stop") { withTimeoutOrNull(RECORDER_STOP_TIMEOUT_MS) { ports.recorder.stop() } }
    }

    /** Ends [a] and releases everything it holds, then publishes [finalState]. */
    private suspend fun teardown(a: Active, finalState: StreamState) {
        if (active !== a) return
        active = null
        a.jobs.cancel()
        guarded("network unregister") { ports.network.unregister() }
        guarded("session stop") { a.session.stop() }
        stopRecorder()
        val pipeline = a.pipeline
        a.pipeline = null
        if (pipeline != null) guarded("pipeline detach") { pipeline.detach() }
        if (a.plan.video != null) guarded("camera") { applyCameraDemand() }
        if (pipeline != null) guarded("pipeline release") { pipeline.release() }
        guarded("service stop") { ports.service.stop() }
        _audioInterrupted.value = false
        _stats.value = StreamStats()
        publishUi()
        _state.value = finalState
    }

    /** The camera runs for a video stream or for a wanted preview, at the stream's rate when both. */
    private fun applyCameraDemand() {
        val stream = active?.plan?.takeIf { it.video != null }
        when {
            stream != null -> ports.camera.start(facing, stream.settings.video.fps)
            previewWanted -> ports.camera.start(facing, (previewSettings ?: AppSettings()).video.fps)
            else -> ports.camera.stop()
        }
    }

    private fun publishUi() {
        val a = active
        val video = a?.plan?.video
        val lenses = capabilities.orEmpty()
        val other = lenses[facing.opposite()]
        uiInputs.update {
            it.copy(
                facing = facing,
                resolution = (a?.plan?.settings?.takeIf { video != null } ?: previewSettings ?: AppSettings()).video.resolution,
                capabilities = lenses,
                switchAllowed = video == null || (other != null && StreamGeometry.canSwitchTo(video, other, a.plan.settings)),
            )
        }
    }

    private inline fun guarded(what: String, block: () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            ports.log("$what failed", e)
        }
    }

    companion object {
        const val RECORDER_STOP_TIMEOUT_MS = 5_000L
    }
}
