package app.srtstreamer.ui.camera

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.QueryStats
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import app.srtstreamer.R
import app.srtstreamer.core.model.AudioLevel
import app.srtstreamer.core.model.SettingsProblem
import app.srtstreamer.core.model.StreamStats
import app.srtstreamer.ui.ErrorFix
import app.srtstreamer.ui.permissions.AppPermission
import app.srtstreamer.ui.permissions.PermissionController
import app.srtstreamer.ui.permissions.PermissionStatus
import app.srtstreamer.ui.permissions.requiredPermissions
import app.srtstreamer.ui.problemMessage
import app.srtstreamer.ui.resolve
import app.srtstreamer.ui.theme.StreamColors
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Shown instead of the viewfinder while a required permission is missing. */
data class PermissionPrompt(val missing: Set<AppPermission>, val blocked: Boolean)

class CameraCallbacks(
    val onStart: () -> Unit = {},
    val onStop: () -> Unit = {},
    val onDismissError: () -> Unit = {},
    val onDismissStartProblems: () -> Unit = {},
    val onOpenSettings: () -> Unit = {},
    val onOpenAppSettings: () -> Unit = {},
    val onGrantPermissions: () -> Unit = {},
    val onToggleMute: () -> Unit = {},
    val onToggleRecording: () -> Unit = {},
    val onToggleTorch: () -> Unit = {},
    val onSwitchCamera: () -> Unit = {},
    val onResetZoom: () -> Unit = {},
    val onToggleStats: () -> Unit = {},
    val onOpenServerSheet: () -> Unit = {},
    val onCloseServerSheet: () -> Unit = {},
    val onSelectServer: (String) -> Unit = {},
    val onManageServers: () -> Unit = {},
)

@Composable
fun CameraRoute(
    viewModel: CameraViewModel,
    permissions: PermissionController,
    onOpenSettings: (profileId: String) -> Unit,
    onOpenServers: () -> Unit,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val audioLevel = viewModel.audioLevel.collectAsStateWithLifecycle()
    val stats = viewModel.stats.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val resources = LocalResources.current
    val lifecycleOwner = LocalLifecycleOwner.current

    LaunchedEffect(viewModel, lifecycleOwner, resources) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            // One coroutine per message: showSnackbar suspends until dismissed, and must not hold up the collector.
            launch { viewModel.messages.collect { launch { snackbarHostState.showSnackbar(it.resolve(resources)) } } }
            viewModel.effects.collect { effect ->
                when (effect) {
                    is CameraEffect.RequestPermissions ->
                        permissions.request(effect.permissions) { granted -> viewModel.onPermissionsResult(granted) }
                }
            }
        }
    }

    // Permissions needed before anything useful can be shown.
    val settings = state.settings
    val missing = if (settings == null) emptySet() else
        requiredPermissions(settings.audioOnly).filterTo(LinkedHashSet()) { permissions.status(it) != PermissionStatus.GRANTED }
    val prompt = if (missing.isEmpty()) null else
        PermissionPrompt(missing, blocked = missing.any { permissions.status(it) == PermissionStatus.BLOCKED })
    var askedOnEntry by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(missing) {
        // First visit: ask straight away, unless the system wants the reason explained first.
        if (!askedOnEntry && missing.isNotEmpty() && missing.all { permissions.status(it) == PermissionStatus.REQUESTABLE }) {
            askedOnEntry = true
            permissions.request(missing)
        }
    }

    // Preview follows the screen: open while started, closed on stop. A running stream is unaffected.
    val canPreview = settings != null && !settings.audioOnly && permissions.status(AppPermission.CAMERA) == PermissionStatus.GRANTED
    val surfaceRef = remember { PreviewSurfaceRef() }
    var started by remember { mutableStateOf(false) }
    LifecycleStartEffect(viewModel) {
        started = true
        surfaceRef.current?.takeIf { it.isValid }?.let(viewModel::setPreviewSurface)
        onStopOrDispose {
            started = false
            viewModel.leaveForeground()
        }
    }
    // Re-issued when the stream ends too, so the camera stays open for the viewfinder afterwards.
    LaunchedEffect(started, canPreview, settings?.video?.resolution, settings?.video?.fps, state.streamActive) {
        if (started && canPreview) viewModel.startPreview(settings)
    }

    val ticking = state.status is StatusUi.Live || state.status is StatusUi.Reconnecting
    val nowMs by produceState(SystemClock.elapsedRealtime(), ticking) {
        while (ticking) {
            value = SystemClock.elapsedRealtime()
            delay(250)
        }
    }

    val callbacks = CameraCallbacks(
        onStart = { viewModel.onStartClicked(permissions.granted()) },
        onStop = viewModel::onStopClicked,
        onDismissError = viewModel::dismissError,
        onDismissStartProblems = viewModel::dismissStartProblems,
        onOpenSettings = {
            viewModel.dismissStartProblems()
            state.activeServer?.let { onOpenSettings(it.id) }
        },
        onOpenAppSettings = permissions::openAppSettings,
        onGrantPermissions = { if (prompt?.blocked == true) permissions.openAppSettings() else permissions.request(missing) },
        onToggleMute = viewModel::toggleMute,
        onToggleRecording = viewModel::toggleRecording,
        onToggleTorch = viewModel::toggleTorch,
        onSwitchCamera = viewModel::switchCamera,
        onResetZoom = viewModel::resetZoom,
        onToggleStats = viewModel::toggleStats,
        onOpenServerSheet = viewModel::openServerSheet,
        onCloseServerSheet = viewModel::closeServerSheet,
        onSelectServer = viewModel::selectServer,
        onManageServers = {
            viewModel.closeServerSheet()
            onOpenServers()
        },
    )

    CameraScreenContent(
        state = state,
        audioLevel = { audioLevel.value },
        stats = { stats.value },
        nowMs = { nowMs },
        permissionPrompt = prompt,
        snackbarHostState = snackbarHostState,
        callbacks = callbacks,
    ) {
        Viewfinder(
            camera = state.camera,
            surfaceRef = surfaceRef,
            onSurface = viewModel::setPreviewSurface,
            onFocus = viewModel::focusAt,
            onPinch = viewModel::onPinch,
        )
    }
}

/**
 * Stateless screen. The overlay is laid out over the viewfinder and takes pointer input only on
 * its buttons and cards, so the picture stays tappable everywhere else.
 */
@Composable
fun CameraScreenContent(
    state: CameraScreenState,
    audioLevel: () -> AudioLevel,
    stats: () -> StreamStats,
    nowMs: () -> Long,
    permissionPrompt: PermissionPrompt?,
    snackbarHostState: SnackbarHostState,
    callbacks: CameraCallbacks,
    viewfinder: @Composable () -> Unit,
) {
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        when {
            state.settings == null || permissionPrompt != null -> Unit
            state.audioOnly -> AudioOnlyBackdrop()
            else -> viewfinder()
        }

        BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).padding(12.dp)) {
            val landscape = maxWidth > maxHeight
            val info: @Composable (Modifier) -> Unit = { modifier ->
                Column(modifier) {
                    TopBar(state, nowMs, stats, callbacks)
                    MeterSlot(state, audioLevel, hasMicrophone = permissionPrompt?.missing?.contains(AppPermission.MICROPHONE) != true)
                    Box(Modifier.weight(1f).fillMaxWidth().padding(top = 8.dp)) {
                        if (state.statsVisible) {
                            StatsOverlay(stats(), state.recording, Modifier.align(Alignment.TopStart), codec = state.settings?.video?.codec?.takeIf { !state.audioOnly })
                        }
                        if (permissionPrompt != null) {
                            PermissionPanel(permissionPrompt, callbacks, Modifier.align(Alignment.Center))
                        }
                        Column(
                            modifier = Modifier.align(Alignment.BottomCenter),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            StatusCard(state.status, callbacks)
                            val camera = state.camera
                            if (permissionPrompt == null && !state.audioOnly && camera.isOpen && camera.maxZoom > camera.minZoom) {
                                ZoomPill(camera.zoomRatio, callbacks.onResetZoom)
                            }
                        }
                    }
                }
            }
            if (landscape) {
                Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    info(Modifier.weight(1f).fillMaxHeight())
                    Column(
                        modifier = Modifier.fillMaxHeight(),
                        verticalArrangement = Arrangement.SpaceBetween,
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Controls(state, callbacks, reversed = true)
                    }
                }
            } else {
                Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    info(Modifier.weight(1f).fillMaxWidth())
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Controls(state, callbacks, reversed = false)
                    }
                }
            }
        }

        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(bottom = 104.dp),
        )
    }

    if (state.startProblems.isNotEmpty()) {
        StartProblemsDialog(state.startProblems, callbacks)
    }

    if (state.serverSheetOpen) {
        ServerSheet(state.servers, callbacks)
    }
}

@Composable
private fun TopBar(state: CameraScreenState, nowMs: () -> Long, stats: () -> StreamStats, callbacks: CameraCallbacks) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        StatusChip(state.status, nowMs, statsDurationMs = { stats().durationMs })
        if (state.recording) RecordingBadge()
        // Takes the free width; the chip shrinks, then drops its address, before anything else moves.
        Box(Modifier.weight(1f)) {
            state.activeServer?.let { ServerChip(it, enabled = state.serverPickerEnabled, onClick = callbacks.onOpenServerSheet) }
        }
        OverlayIconButton(
            icon = Icons.Filled.QueryStats,
            contentDescription = stringResource(if (state.statsVisible) R.string.action_hide_stats else R.string.action_show_stats),
            onClick = callbacks.onToggleStats,
            containerColor = if (state.statsVisible) Color.White else StreamColors.Scrim,
            contentColor = if (state.statsVisible) Color.Black else StreamColors.OnScrim,
        )
        OverlayIconButton(Icons.Filled.Settings, stringResource(R.string.action_open_settings), callbacks.onOpenSettings)
    }
}

@Composable
private fun RecordingBadge() {
    Text(
        text = stringResource(R.string.badge_recording),
        color = Color.White,
        style = MaterialTheme.typography.labelMedium,
        modifier = Modifier.background(StreamColors.Scrim, RoundedCornerShape(50)).padding(horizontal = 10.dp, vertical = 6.dp),
    )
}

/**
 * The meter reads its level here, so 15 updates a second recompose only this slot. It is shown
 * while a stream is active (the engine's microphone is open) and whenever the engine reports sound.
 */
@Composable
private fun MeterSlot(state: CameraScreenState, audioLevel: () -> AudioLevel, hasMicrophone: Boolean) {
    if (!hasMicrophone) return
    val level = audioLevel()
    val micOpen = state.streamActive || level.peakDb > AudioLevel.SILENCE_DB
    if (micOpen) {
        VuMeter(level, state.muted, Modifier.padding(top = 8.dp).widthIn(max = 360.dp).fillMaxWidth())
    }
}

/** The five thumb controls, main button in the middle. Missing ones keep their place so nothing jumps. */
@Composable
private fun Controls(state: CameraScreenState, callbacks: CameraCallbacks, reversed: Boolean) {
    val camera = state.camera
    val cameraControls = !state.audioOnly && camera.isOpen
    val slots: List<@Composable () -> Unit> = listOf(
        { MuteButton(state.muted, callbacks.onToggleMute) },
        { if (cameraControls && camera.canSwitch) SwitchCameraButton(callbacks.onSwitchCamera) else ControlPlaceholder() },
        {
            StartStopButton(
                streamActive = state.streamActive,
                enabled = state.settings != null,
                onClick = if (state.streamActive) callbacks.onStop else callbacks.onStart,
            )
        },
        { if (cameraControls && camera.torchAvailable) TorchButton(camera.torchOn, callbacks.onToggleTorch) else ControlPlaceholder() },
        { if (state.streamActive) RecordButton(state.recording, callbacks.onToggleRecording) else ControlPlaceholder() },
    )
    for (slot in if (reversed) slots.reversed() else slots) slot()
}

/** Error with its way out, or the reason for a reconnect. Nothing for the other states. */
@Composable
private fun StatusCard(status: StatusUi, callbacks: CameraCallbacks) {
    when (status) {
        is StatusUi.Error -> Surface(
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            shape = RoundedCornerShape(20.dp),
            modifier = Modifier.widthIn(max = 420.dp),
        ) {
            Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 6.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Icon(Icons.Filled.ErrorOutline, contentDescription = null, tint = MaterialTheme.colorScheme.error)
                    Text(status.message.resolve(), style = MaterialTheme.typography.bodyMedium)
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = callbacks.onDismissError) { Text(stringResource(R.string.action_dismiss)) }
                    when (status.fix) {
                        ErrorFix.SETTINGS -> TextButton(onClick = callbacks.onOpenSettings) { Text(stringResource(R.string.action_settings)) }
                        ErrorFix.APP_PERMISSIONS -> TextButton(onClick = callbacks.onOpenAppSettings) { Text(stringResource(R.string.action_app_permissions)) }
                        ErrorFix.NONE -> Unit
                    }
                    TextButton(onClick = callbacks.onStart) { Text(stringResource(R.string.action_retry)) }
                }
            }
        }
        is StatusUi.Reconnecting -> Text(
            text = status.cause.resolve(),
            color = StreamColors.OnScrim,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier
                .widthIn(max = 420.dp)
                .background(StreamColors.Scrim, RoundedCornerShape(12.dp))
                .padding(horizontal = 12.dp, vertical = 8.dp),
        )
        StatusUi.Idle, StatusUi.Connecting, is StatusUi.Live -> Unit
    }
}

@Composable
private fun PermissionPanel(prompt: PermissionPrompt, callbacks: CameraCallbacks, modifier: Modifier = Modifier) {
    val camera = AppPermission.CAMERA in prompt.missing
    val microphone = AppPermission.MICROPHONE in prompt.missing
    val title = when {
        camera && microphone -> R.string.permission_title_camera_mic
        camera -> R.string.permission_title_camera
        else -> R.string.permission_title_mic
    }
    val body = when {
        prompt.blocked -> R.string.permission_body_blocked
        camera && microphone -> R.string.permission_body_camera_mic
        camera -> R.string.permission_body_camera
        else -> R.string.permission_body_mic
    }
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(24.dp),
        modifier = modifier.widthIn(max = 400.dp),
    ) {
        Column(
            modifier = Modifier.verticalScroll(rememberScrollState()).padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(Icons.Filled.Lock, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(36.dp))
            Text(stringResource(title), style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
            Text(
                stringResource(body),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            Button(onClick = callbacks.onGrantPermissions) {
                Text(stringResource(if (prompt.blocked) R.string.action_open_system_settings else R.string.action_allow_access))
            }
        }
    }
}

@Composable
private fun AudioOnlyBackdrop() {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(Color(0xFF10262B), Color.Black))),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.padding(32.dp)) {
            Icon(Icons.Filled.Mic, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(72.dp))
            Text(stringResource(R.string.audio_only_title), style = MaterialTheme.typography.headlineSmall, color = Color.White)
            Text(
                stringResource(R.string.audio_only_body),
                style = MaterialTheme.typography.bodyMedium,
                color = StreamColors.OnScrimMuted,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun StartProblemsDialog(problems: List<SettingsProblem>, callbacks: CameraCallbacks) {
    AlertDialog(
        onDismissRequest = callbacks.onDismissStartProblems,
        title = { Text(stringResource(R.string.start_problems_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.start_problems_intro))
                for (problem in problems) {
                    Text(stringResource(R.string.bullet_item, problemMessage(problem).resolve()))
                }
            }
        },
        confirmButton = { TextButton(onClick = callbacks.onOpenSettings) { Text(stringResource(R.string.action_open_settings)) } },
        dismissButton = { TextButton(onClick = callbacks.onDismissStartProblems) { Text(stringResource(R.string.action_cancel)) } },
    )
}
