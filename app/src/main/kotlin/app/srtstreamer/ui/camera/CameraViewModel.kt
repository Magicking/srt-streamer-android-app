package app.srtstreamer.ui.camera

import android.view.Surface
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.srtstreamer.R
import app.srtstreamer.core.model.AppSettings
import app.srtstreamer.core.model.AudioLevel
import app.srtstreamer.core.model.SettingsProblem
import app.srtstreamer.core.model.StreamState
import app.srtstreamer.core.model.StreamStats
import app.srtstreamer.data.ProfileStore
import app.srtstreamer.streaming.CameraUiState
import app.srtstreamer.streaming.StreamingEngine
import app.srtstreamer.ui.UiText
import app.srtstreamer.ui.eventMessage
import app.srtstreamer.ui.permissions.AppPermission
import app.srtstreamer.ui.servers.ServerSummary
import app.srtstreamer.ui.servers.summaries
import app.srtstreamer.ui.uiText
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class CameraScreenState(
    /** Null until the stored settings have been read. */
    val settings: AppSettings? = null,
    val status: StatusUi = StatusUi.Idle,
    /** Connecting, live or reconnecting. */
    val streamActive: Boolean = false,
    val camera: CameraUiState = CameraUiState(),
    val muted: Boolean = false,
    val recording: Boolean = false,
    val statsVisible: Boolean = false,
    /** Set when Start was refused because of these; the screen offers to open settings. */
    val startProblems: List<SettingsProblem> = emptyList(),
    /** Every profile in list order, for the server picker. Empty until read. */
    val servers: List<ServerSummary> = emptyList(),
    /** The server picker sheet is open. Never true while a stream is active. */
    val serverSheetOpen: Boolean = false,
) {
    val audioOnly: Boolean get() = settings?.audioOnly == true

    /** The profile Start uses. */
    val activeServer: ServerSummary? get() = servers.firstOrNull { it.active }

    /** Switching mid-stream would not apply to the running stream, so the picker is locked. */
    val serverPickerEnabled: Boolean get() = !streamActive && servers.isNotEmpty()
}

sealed interface CameraEffect {
    /** Ask the system for these, then call [CameraViewModel.onPermissionsResult]. */
    data class RequestPermissions(val permissions: Set<AppPermission>) : CameraEffect
}

/** The camera screen. It streams with the active profile of [profiles], read at each Start. */
class CameraViewModel(
    private val engine: StreamingEngine,
    private val profiles: ProfileStore,
    private val sdkInt: Int,
    private val elapsedRealtimeMs: () -> Long,
) : ViewModel() {

    private data class Local(
        val statsVisible: Boolean = false,
        val startProblems: List<SettingsProblem> = emptyList(),
        /** An error the user dismissed; hidden until the engine reports anything else. */
        val dismissedError: StreamState.Error? = null,
        val serverSheetOpen: Boolean = false,
    )

    private val local = MutableStateFlow(Local())
    private val ownMessages = Channel<UiText>(Channel.BUFFERED)
    private val effectChannel = Channel<CameraEffect>(Channel.BUFFERED)

    /** Optional permissions are asked for once per ViewModel; required ones once per Start tap. */
    private var optionalAsked = emptySet<AppPermission>()
    private var askedThisAttempt = emptySet<AppPermission>()
    private var pendingRequest = emptySet<AppPermission>()

    /** Pinch gestures build on this instead of the camera state, which lags behind the fingers. */
    private var zoomTarget: Float? = null

    private val engineState: Flow<Pair<StreamState, StatusUi>> = engine.state
        .onEach { state ->
            if (state !is StreamState.Error) local.update { it.copy(dismissedError = null) }
            // A stream starting closes the picker for good, not just while it runs.
            if (state.isActive) local.update { it.copy(serverSheetOpen = false) }
        }
        .map { it to it.toStatusUi(elapsedRealtimeMs()) }

    private val camera: Flow<CameraUiState> = engine.camera.onEach { new ->
        val target = zoomTarget
        if (target != null && (target < new.minZoom || target > new.maxZoom || !new.isOpen)) zoomTarget = null
    }

    val state: StateFlow<CameraScreenState> = combine(
        combine(profiles.state, engineState, camera, engine.isMuted, engine.isRecording) { profilesState, (raw, status), camera, muted, recording ->
            raw to CameraScreenState(
                settings = profilesState.active.settings,
                servers = profilesState.summaries(),
                status = status,
                streamActive = raw.isActive,
                camera = camera,
                muted = muted,
                recording = recording,
            )
        },
        local,
    ) { (raw, base), local ->
        base.copy(
            status = if (raw is StreamState.Error && raw == local.dismissedError) StatusUi.Idle else base.status,
            statsVisible = local.statsVisible,
            startProblems = local.startProblems,
            serverSheetOpen = local.serverSheetOpen && !base.streamActive,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), CameraScreenState())

    /** About 15 updates a second; collected only by the meter so the rest of the screen stays still. */
    val audioLevel: StateFlow<AudioLevel> get() = engine.audioLevel
    val stats: StateFlow<StreamStats> get() = engine.stats

    /** Snackbar texts: engine notices and the ViewModel's own. */
    val messages: Flow<UiText> = merge(engine.events.map(::eventMessage), ownMessages.receiveAsFlow())
    val effects: Flow<CameraEffect> = effectChannel.receiveAsFlow()

    // Stream

    /** Start or Retry. [granted] is what the app holds right now. */
    fun onStartClicked(granted: Set<AppPermission>) {
        askedThisAttempt = emptySet()
        proceedWithStart(granted)
    }

    fun onPermissionsResult(granted: Set<AppPermission>) {
        if (pendingRequest.isEmpty()) return
        askedThisAttempt = askedThisAttempt + pendingRequest
        optionalAsked = optionalAsked + pendingRequest.filter { it == AppPermission.NOTIFICATIONS || it == AppPermission.BLUETOOTH }
        pendingRequest = emptySet()
        proceedWithStart(granted)
    }

    private fun proceedWithStart(granted: Set<AppPermission>) {
        val settings = state.value.settings ?: return
        if (engine.state.value.isActive) return
        when (val decision = decideStart(settings, granted, sdkInt, askedThisAttempt + optionalAsked)) {
            is StartDecision.Invalid -> local.update { it.copy(startProblems = decision.problems) }
            is StartDecision.Request -> {
                pendingRequest = decision.permissions
                effectChannel.trySend(CameraEffect.RequestPermissions(decision.permissions))
            }
            is StartDecision.Blocked -> ownMessages.trySend(uiText(R.string.start_blocked_permissions))
            StartDecision.Start -> engine.start(settings)
        }
    }

    fun onStopClicked() = engine.stop()

    fun dismissStartProblems() = local.update { it.copy(startProblems = emptyList()) }

    /** Hides the error at once; `stop()` also returns the engine from Error to Idle. */
    fun dismissError() {
        val error = engine.state.value as? StreamState.Error ?: return
        local.update { it.copy(dismissedError = error) }
        engine.stop()
    }

    fun toggleMute() = engine.setMuted(!engine.isMuted.value)

    fun toggleRecording() {
        if (engine.isRecording.value) engine.stopRecording() else engine.startRecording()
    }

    fun toggleStats() = local.update { it.copy(statsVisible = !it.statsVisible) }

    // Server picker

    fun openServerSheet() {
        if (engine.state.value.isActive) return
        local.update { it.copy(serverSheetOpen = true) }
    }

    fun closeServerSheet() = local.update { it.copy(serverSheetOpen = false) }

    /** Makes [id] the active profile and closes the picker. Refused while a stream is active. */
    fun selectServer(id: String) {
        local.update { it.copy(serverSheetOpen = false) }
        if (engine.state.value.isActive) return
        viewModelScope.launch { if (!engine.state.value.isActive) profiles.select(id) }
    }

    // Camera

    fun startPreview(settings: AppSettings) = engine.startPreview(settings)

    fun leaveForeground() {
        engine.setPreviewSurface(null)
        engine.stopPreview()
    }

    fun setPreviewSurface(surface: Surface?) = engine.setPreviewSurface(surface)

    fun switchCamera() {
        zoomTarget = null
        engine.switchCamera()
    }

    fun toggleTorch() = engine.setTorch(!engine.camera.value.torchOn)

    fun onPinch(factor: Float) {
        val camera = engine.camera.value
        if (camera.maxZoom <= camera.minZoom) return
        val zoom = nextZoom(zoomTarget ?: camera.zoomRatio, factor, camera.minZoom, camera.maxZoom)
        zoomTarget = zoom
        engine.setZoom(zoom)
    }

    fun resetZoom() {
        val camera = engine.camera.value
        val zoom = nextZoom(1f, 1f, camera.minZoom, camera.maxZoom)
        zoomTarget = zoom
        engine.setZoom(zoom)
    }

    /** [point] is 0..1 across the upright picture. */
    fun focusAt(point: NormalizedPoint) {
        if (engine.camera.value.canFocus) engine.focusAt(point.x, point.y)
    }
}
