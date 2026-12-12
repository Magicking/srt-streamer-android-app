package app.srtstreamer.fake

import android.view.Surface
import app.srtstreamer.core.model.AppSettings
import app.srtstreamer.core.model.AudioInput
import app.srtstreamer.core.model.AudioLevel
import app.srtstreamer.core.model.Resolution
import app.srtstreamer.core.model.StreamError
import app.srtstreamer.core.model.StreamEvent
import app.srtstreamer.core.model.StreamState
import app.srtstreamer.core.model.StreamStats
import app.srtstreamer.core.model.VideoSettings
import app.srtstreamer.core.settings.SettingsValidator
import app.srtstreamer.media.audio.AudioEffectsAvailability
import app.srtstreamer.media.camera.FpsRange
import app.srtstreamer.media.camera.LensCapabilities
import app.srtstreamer.media.camera.LensFacing
import app.srtstreamer.media.camera.ModeSupport
import app.srtstreamer.media.camera.ModeUnsupportedReason
import app.srtstreamer.media.camera.PixelSize
import app.srtstreamer.media.camera.SensorTimestampSource
import app.srtstreamer.streaming.CameraUiState
import app.srtstreamer.streaming.StreamingEngine
import kotlin.math.abs
import kotlin.math.sin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Stand-in for the real engine in unit tests and Compose previews. It follows the documented
 * contract of [StreamingEngine] and records what was asked of it.
 *
 * Without a [scope] nothing happens by itself: [start] goes to Connecting and the test moves the
 * state with [goLive], [fail], [reconnecting] and [emit]. With a [scope] a started stream goes
 * live after [connectDelayMs] and then produces changing statistics and audio levels.
 */
class FakeStreamingEngine(
    private val scope: CoroutineScope? = null,
    private val elapsedRealtimeMs: () -> Long = { 0L },
) : StreamingEngine {

    override val state = MutableStateFlow<StreamState>(StreamState.Idle)
    override val stats = MutableStateFlow(StreamStats())
    override val isMuted = MutableStateFlow(false)
    override val events = MutableSharedFlow<StreamEvent>(extraBufferCapacity = 16)
    override val audioLevel = MutableStateFlow(AudioLevel())
    override val camera = MutableStateFlow(CameraUiState())
    override val availableAudioInputs = MutableStateFlow(setOf(AudioInput.BUILT_IN))
    override var audioEffects = AudioEffectsAvailability(noiseSuppression = true, echoCancellation = true, autoGainControl = false)
    override val isRecording = MutableStateFlow(false)

    // Knobs
    var capabilities: Map<LensFacing, LensCapabilities> = mapOf(
        LensFacing.BACK to fakeLens(LensFacing.BACK),
        LensFacing.FRONT to fakeLens(LensFacing.FRONT, unsupported = setOf(Resolution.UHD_4K to 30, Resolution.UHD_4K to 60, Resolution.UHD_4K to 24)),
    )
    var capabilitiesFailure: Exception? = null
    var connectDelayMs = 400L
    var connectFailure: StreamError? = null

    // Record of calls
    val startedWith = mutableListOf<AppSettings>()
    val previewStartedWith = mutableListOf<AppSettings>()
    val liveSettingsApplied = mutableListOf<AppSettings>()
    val surfaces = mutableListOf<Surface?>()
    val focusPoints = mutableListOf<Pair<Float, Float>>()
    val zoomRequests = mutableListOf<Float>()
    var stopCount = 0
    var stopPreviewCount = 0
    var lastDisplayRotation = 0

    private var streamJob: Job? = null
    private var streamSettings: AppSettings? = null

    override suspend fun cameraCapabilities(): Map<LensFacing, LensCapabilities> {
        capabilitiesFailure?.let { throw it }
        return capabilities
    }

    override fun start(settings: AppSettings) {
        if (state.value.isActive) return
        startedWith += settings
        val problems = SettingsValidator.validate(settings)
        if (problems.isNotEmpty()) {
            state.value = StreamState.Error(StreamError.InvalidSettings(problems))
            return
        }
        streamSettings = settings
        state.value = StreamState.Connecting
        streamJob = scope?.launch {
            delay(connectDelayMs)
            val failure = connectFailure
            if (failure != null) {
                fail(failure)
                return@launch
            }
            goLive()
            if (settings.recordLocally) startRecording()
            simulate(settings)
        }
    }

    override fun stop() {
        stopCount++
        streamJob?.cancel()
        streamJob = null
        if (isRecording.value) stopRecording()
        state.value = StreamState.Idle
        audioLevel.value = AudioLevel()
        stats.value = StreamStats()
    }

    override fun setMuted(muted: Boolean) {
        isMuted.value = muted
        if (muted) audioLevel.value = AudioLevel()
    }

    override fun startPreview(settings: AppSettings) {
        previewStartedWith += settings
        val portrait = lastDisplayRotation == 0 || lastDisplayRotation == 180
        camera.update {
            it.copy(
                isOpen = true,
                canSwitch = capabilities.size > 1,
                minZoom = 1f,
                maxZoom = 8f,
                torchAvailable = it.facing == LensFacing.BACK,
                canFocus = true,
                previewAspectRatio = if (portrait) 9f / 16f else 16f / 9f,
                previewBufferWidth = 1920,
                previewBufferHeight = 1080,
            )
        }
    }

    override fun stopPreview() {
        stopPreviewCount++
        if (!state.value.isActive) camera.update { it.copy(isOpen = false, torchOn = false) }
    }

    override fun setPreviewSurface(surface: Surface?) {
        surfaces += surface
    }

    override fun setDisplayRotation(degrees: Int) {
        lastDisplayRotation = degrees
    }

    override fun switchCamera() {
        camera.update {
            val facing = if (it.facing == LensFacing.BACK) LensFacing.FRONT else LensFacing.BACK
            it.copy(facing = facing, zoomRatio = 1f, torchAvailable = facing == LensFacing.BACK, torchOn = false)
        }
    }

    override fun setZoom(ratio: Float) {
        zoomRequests += ratio
        camera.update { it.copy(zoomRatio = ratio.coerceIn(it.minZoom, it.maxZoom)) }
    }

    override fun setTorch(on: Boolean) {
        camera.update { it.copy(torchOn = on && it.torchAvailable) }
    }

    override fun focusAt(x: Float, y: Float) {
        focusPoints += x to y
    }

    override fun applyLiveSettings(settings: AppSettings) {
        liveSettingsApplied += settings
    }

    override fun startRecording() {
        if (!state.value.isActive || isRecording.value) return
        isRecording.value = true
        events.tryEmit(StreamEvent.RecordingStarted(RECORDING_NAME))
    }

    override fun stopRecording() {
        if (!isRecording.value) return
        isRecording.value = false
        events.tryEmit(StreamEvent.RecordingSaved(RECORDING_NAME))
    }

    // Test controls

    fun goLive() {
        state.value = StreamState.Live(elapsedRealtimeMs())
    }

    fun fail(error: StreamError) {
        streamJob?.cancel()
        isRecording.value = false
        state.value = StreamState.Error(error)
    }

    fun reconnecting(attempt: Int, nextRetryInMs: Long, cause: StreamError = StreamError.ConnectionLost) {
        state.value = StreamState.Reconnecting(attempt, nextRetryInMs, cause)
    }

    fun emit(event: StreamEvent) {
        check(events.tryEmit(event)) { "event buffer full" }
    }

    private suspend fun simulate(settings: AppSettings) {
        var tick = 0L
        while (true) {
            delay(LEVEL_INTERVAL_MS)
            tick++
            val swing = abs(sin(tick / 4.0)).toFloat()
            val rms = if (isMuted.value) AudioLevel.SILENCE_DB else -42f + 30f * swing
            val level = AudioLevel(rmsDb = rms, peakDb = if (isMuted.value) AudioLevel.SILENCE_DB else rms + 6f)
            audioLevel.value = level
            if (tick % (1000 / LEVEL_INTERVAL_MS) == 0L) {
                val seconds = tick * LEVEL_INTERVAL_MS / 1000
                val target = settings.video.bitrateBps
                stats.value = StreamStats(
                    videoBitrateBps = if (settings.audioOnly) 0 else (target * (0.9 + 0.1 * swing)).toInt(),
                    videoTargetBitrateBps = if (settings.audioOnly) 0 else target,
                    audioBitrateBps = settings.audio.bitrateBps,
                    fps = if (settings.audioOnly) 0f else settings.video.fps - swing,
                    rttMs = 18.0 + 10 * swing,
                    packetLossPercent = 0.3f * swing,
                    retransmittedPackets = seconds / 5,
                    droppedFrames = seconds / 30,
                    audioLevel = level,
                    avDriftMs = 4f * (swing - 0.5f),
                    durationMs = seconds * 1000,
                    isRecording = isRecording.value,
                )
            }
        }
    }

    companion object {
        const val RECORDING_NAME = "SRT_20260101_120000.mp4"
        private const val LEVEL_INTERVAL_MS = 50L

        /** A lens that supports every mode except those in [unsupported]. */
        fun fakeLens(facing: LensFacing, unsupported: Set<Pair<Resolution, Int>> = emptySet()): LensCapabilities =
            LensCapabilities(
                cameraId = if (facing == LensFacing.BACK) "0" else "1",
                facing = facing,
                sensorOrientation = if (facing == LensFacing.BACK) 90 else 270,
                timestampSource = SensorTimestampSource.REALTIME,
                modes = Resolution.entries.flatMap { resolution ->
                    VideoSettings.FPS_OPTIONS.map { fps ->
                        if (resolution to fps in unsupported) {
                            ModeSupport(resolution, fps, null, ModeUnsupportedReason.SIZE_UNAVAILABLE)
                        } else {
                            ModeSupport(resolution, fps, FpsRange(fps, fps))
                        }
                    }
                },
                minZoomRatio = 1f,
                maxZoomRatio = 8f,
                hasFlash = facing == LensFacing.BACK,
                maxAfRegions = 1,
                maxAeRegions = 1,
                activeArraySize = PixelSize(4000, 3000),
            )
    }
}
