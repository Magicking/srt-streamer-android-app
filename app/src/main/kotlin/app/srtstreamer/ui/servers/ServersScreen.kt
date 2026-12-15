package app.srtstreamer.ui.servers

import android.content.ContentResolver
import android.net.Uri
import androidx.annotation.StringRes
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.DragIndicator
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material.icons.filled.FileUpload
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import app.srtstreamer.R
import app.srtstreamer.ui.resolve
import java.io.IOException
import kotlinx.coroutines.launch
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState

private const val JSON_MIME = "application/json"

/** Larger files are not profile exports; refusing them keeps a wrong pick from filling memory. */
private const val MAX_IMPORT_BYTES = 1 shl 20

/** Everything the servers screen can ask for. */
class ServersCallbacks(
    val onBack: () -> Unit = {},
    val onAdd: () -> Unit = {},
    val onImport: () -> Unit = {},
    val onExportAll: () -> Unit = {},
    val onOpen: (String) -> Unit = {},
    val onSelect: (String) -> Unit = {},
    val onDuplicate: (String) -> Unit = {},
    val onExport: (String) -> Unit = {},
    val onRequestDelete: (String) -> Unit = {},
    val onConfirmDelete: () -> Unit = {},
    val onDismissDelete: () -> Unit = {},
    val onConfirmExport: () -> Unit = {},
    val onDismissExport: () -> Unit = {},
    val onDragStart: (String) -> Unit = {},
    val onDragMove: (String, String) -> Unit = { _, _ -> },
    val onDragEnd: () -> Unit = {},
    val onMoveBy: (String, Int) -> Unit = { _, _ -> },
    val onAbout: () -> Unit = {},
)

@Composable
fun ServersRoute(viewModel: ServersViewModel, onBack: () -> Unit, onOpenSettings: (String) -> Unit, onAbout: () -> Unit = {}) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val resources = LocalResources.current
    val contentResolver = LocalContext.current.contentResolver
    val lifecycleOwner = LocalLifecycleOwner.current
    val newServerName = stringResource(R.string.servers_new_name)

    val openDocument = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) viewModel.importFrom { contentResolver.readText(uri) }
    }
    val createDocument = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(JSON_MIME)) { uri ->
        if (uri == null) viewModel.exportCancelled() else viewModel.exportTo { text -> contentResolver.writeText(uri, text) }
    }

    LaunchedEffect(viewModel, lifecycleOwner, resources) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            launch { viewModel.messages.collect { launch { snackbarHostState.showSnackbar(it.resolve(resources)) } } }
            viewModel.effects.collect { effect ->
                when (effect) {
                    is ServersEffect.OpenSettings -> onOpenSettings(effect.profileId)
                    is ServersEffect.CreateExportFile -> createDocument.launch(effect.suggestedFileName)
                }
            }
        }
    }

    ServersScreenContent(
        state = state,
        snackbarHostState = snackbarHostState,
        callbacks = ServersCallbacks(
            onAbout = onAbout,
            onBack = onBack,
            onAdd = { viewModel.add(newServerName) },
            // Some file managers label JSON as plain text or binary, so anything can be picked.
            onImport = { openDocument.launch(arrayOf(JSON_MIME, "*/*")) },
            onExportAll = { viewModel.requestExport(null) },
            onOpen = viewModel::openSettings,
            onSelect = viewModel::select,
            onDuplicate = viewModel::duplicate,
            onExport = viewModel::requestExport,
            onRequestDelete = viewModel::requestDelete,
            onConfirmDelete = viewModel::confirmDelete,
            onDismissDelete = viewModel::dismissDelete,
            onConfirmExport = viewModel::confirmExportWarning,
            onDismissExport = viewModel::dismissExportWarning,
            onDragStart = viewModel::onDragStart,
            onDragMove = viewModel::onDragMove,
            onDragEnd = viewModel::onDragEnd,
            onMoveBy = viewModel::moveBy,
        ),
    )
}

private fun ContentResolver.readText(uri: Uri): String {
    val stream = openInputStream(uri) ?: throw IOException("cannot open $uri")
    val bytes = stream.use { it.readNBytesCompat(MAX_IMPORT_BYTES + 1) }
    if (bytes.size > MAX_IMPORT_BYTES) throw IOException("file too large")
    return bytes.decodeToString()
}

/** `InputStream.readNBytes` needs API 33 on Android. */
private fun java.io.InputStream.readNBytesCompat(limit: Int): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (out.size() < limit) {
        val n = read(buffer, 0, minOf(buffer.size, limit - out.size()))
        if (n < 0) break
        out.write(buffer, 0, n)
    }
    return out.toByteArray()
}

private fun ContentResolver.writeText(uri: Uri, text: String) {
    // "wt" truncates, so overwriting a longer file leaves no stale tail.
    val stream = openOutputStream(uri, "wt") ?: throw IOException("cannot open $uri")
    stream.use { it.write(text.encodeToByteArray()) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ServersScreenContent(state: ServersUiState, snackbarHostState: SnackbarHostState, callbacks: ServersCallbacks) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.servers_title)) },
                navigationIcon = {
                    IconButton(onClick = callbacks.onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.action_back))
                    }
                },
                actions = {
                    IconButton(onClick = callbacks.onImport) {
                        Icon(Icons.Filled.FileDownload, contentDescription = stringResource(R.string.servers_action_import))
                    }
                    IconButton(onClick = callbacks.onExportAll, enabled = state.loaded) {
                        Icon(Icons.Filled.FileUpload, contentDescription = stringResource(R.string.servers_action_export_all))
                    }
                    IconButton(onClick = callbacks.onAdd, enabled = state.loaded) {
                        Icon(Icons.Filled.Add, contentDescription = stringResource(R.string.servers_action_add))
                    }
                    IconButton(onClick = callbacks.onAbout) {
                        Icon(Icons.Outlined.Info, contentDescription = stringResource(R.string.about_title))
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        contentWindowInsets = WindowInsets.safeDrawing,
    ) { padding ->
        if (!state.loaded) {
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            return@Scaffold
        }
        Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.TopCenter) {
            ServerList(state, callbacks, Modifier.widthIn(max = 640.dp).fillMaxSize())
        }
    }

    state.pendingDelete?.let { server ->
        AlertDialog(
            onDismissRequest = callbacks.onDismissDelete,
            title = { Text(stringResource(R.string.servers_delete_title, server.name)) },
            text = {
                Text(stringResource(if (server.active) R.string.servers_delete_body_active else R.string.servers_delete_body))
            },
            confirmButton = {
                TextButton(onClick = callbacks.onConfirmDelete) {
                    Text(stringResource(R.string.servers_action_delete), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = callbacks.onDismissDelete) { Text(stringResource(R.string.action_cancel)) } },
        )
    }

    state.exportWarning?.let {
        AlertDialog(
            onDismissRequest = callbacks.onDismissExport,
            title = { Text(stringResource(R.string.servers_export_warning_title)) },
            text = { Text(stringResource(R.string.servers_export_warning_body)) },
            confirmButton = { TextButton(onClick = callbacks.onConfirmExport) { Text(stringResource(R.string.servers_action_export)) } },
            dismissButton = { TextButton(onClick = callbacks.onDismissExport) { Text(stringResource(R.string.action_cancel)) } },
        )
    }
}

private const val BANNER_KEY = "live-banner"

@Composable
private fun ServerList(state: ServersUiState, callbacks: ServersCallbacks, modifier: Modifier) {
    val listState = rememberLazyListState()
    val haptics = LocalHapticFeedback.current
    val reorderState = rememberReorderableLazyListState(listState) { from, to ->
        val fromId = from.key as? String
        val toId = to.key as? String
        if (fromId != null && toId != null && fromId != BANNER_KEY && toId != BANNER_KEY) callbacks.onDragMove(fromId, toId)
    }
    LazyColumn(
        state = listState,
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (state.streamActive) {
            item(key = BANNER_KEY) {
                Surface(color = MaterialTheme.colorScheme.primaryContainer, shape = RoundedCornerShape(16.dp)) {
                    Text(
                        stringResource(R.string.servers_live_banner),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.fillMaxWidth().padding(16.dp),
                    )
                }
            }
        }
        items(state.servers, key = { it.id }) { server ->
            ReorderableItem(reorderState, key = server.id) { dragging ->
                val index = state.servers.indexOf(server)
                ServerRow(
                    server = server,
                    state = state,
                    callbacks = callbacks,
                    dragging = dragging,
                    canMoveUp = index > 0,
                    canMoveDown = index < state.servers.lastIndex,
                    dragHandle = {
                        // The handle carries no click: dragging starts on touch, and a tap does nothing.
                        Box(
                            Modifier
                                .draggableHandle(
                                    onDragStarted = {
                                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                        callbacks.onDragStart(server.id)
                                    },
                                    onDragStopped = { callbacks.onDragEnd() },
                                )
                                .size(48.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                Icons.Filled.DragIndicator,
                                contentDescription = stringResource(R.string.servers_drag_handle),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun ServerRow(
    server: ServerSummary,
    state: ServersUiState,
    callbacks: ServersCallbacks,
    dragging: Boolean,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    dragHandle: @Composable () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val activeLabel = stringResource(R.string.servers_active)
    val moveUp = stringResource(R.string.servers_action_move_up)
    val moveDown = stringResource(R.string.servers_action_move_down)
    Surface(
        color = if (server.active) colors.surfaceContainerHigh else colors.surfaceContainerLow,
        shape = RoundedCornerShape(20.dp),
        border = if (server.active) BorderStroke(1.5.dp, colors.primary) else null,
        shadowElevation = if (dragging) 8.dp else 0.dp,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .clickable(onClickLabel = stringResource(R.string.servers_action_edit)) { callbacks.onOpen(server.id) }
                .semantics {
                    if (server.active) stateDescription = activeLabel
                    customActions = buildList {
                        if (canMoveUp) add(CustomAccessibilityAction(moveUp) { callbacks.onMoveBy(server.id, -1); true })
                        if (canMoveDown) add(CustomAccessibilityAction(moveDown) { callbacks.onMoveBy(server.id, 1); true })
                    }
                }
                .heightIn(min = 72.dp)
                .padding(start = 4.dp, end = 4.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            dragHandle()
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        server.name,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = if (server.active) FontWeight.SemiBold else FontWeight.Normal,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (server.active) ActiveBadge(activeLabel)
                }
                Text(
                    addressText(server.address),
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                ModeHint(server, color = colors.onSurfaceVariant)
            }
            RowMenu(server, state, callbacks)
        }
    }
}

@Composable
private fun ActiveBadge(label: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(Icons.Filled.CheckCircle, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(16.dp))
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary, maxLines = 1)
    }
}

@Composable
private fun RowMenu(server: ServerSummary, state: ServersUiState, callbacks: ServersCallbacks) {
    var open by rememberSaveable { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }) {
            Icon(Icons.Filled.MoreVert, contentDescription = stringResource(R.string.servers_action_more, server.name))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            val close = { open = false }
            MenuItem(R.string.servers_action_edit, close) { callbacks.onOpen(server.id) }
            MenuItem(R.string.servers_action_set_active, close, enabled = state.canSelect(server)) { callbacks.onSelect(server.id) }
            MenuItem(R.string.servers_action_duplicate, close) { callbacks.onDuplicate(server.id) }
            MenuItem(R.string.servers_action_export, close) { callbacks.onExport(server.id) }
            MenuItem(R.string.servers_action_delete, close, enabled = state.canDelete(server)) { callbacks.onRequestDelete(server.id) }
        }
    }
}

@Composable
private fun MenuItem(@StringRes label: Int, close: () -> Unit, enabled: Boolean = true, action: () -> Unit) {
    DropdownMenuItem(
        text = { Text(stringResource(label)) },
        enabled = enabled,
        onClick = {
            close()
            action()
        },
    )
}
