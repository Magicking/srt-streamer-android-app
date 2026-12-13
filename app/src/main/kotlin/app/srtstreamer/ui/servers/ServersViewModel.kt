package app.srtstreamer.ui.servers

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.srtstreamer.R
import app.srtstreamer.core.settings.ProfileImportException
import app.srtstreamer.data.ProfileStore
import app.srtstreamer.streaming.StreamingEngine
import app.srtstreamer.ui.UiText
import app.srtstreamer.ui.pluralText
import app.srtstreamer.ui.uiText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What an export covers: every profile ([ids] null) or the listed ones. */
data class ExportScope(val ids: Set<String>?, val suggestedFileName: String)

data class ServersUiState(
    /** In list order. Empty only until the profiles have been read. */
    val servers: List<ServerSummary> = emptyList(),
    val streamActive: Boolean = false,
    /** Asking to confirm deleting this one. */
    val pendingDelete: ServerSummary? = null,
    /** Showing the plain-text passphrase warning before this export. */
    val exportWarning: ExportScope? = null,
) {
    val loaded: Boolean get() = servers.isNotEmpty()

    /** Switching mid-stream would not apply, so only an idle app can change the active profile. */
    fun canSelect(server: ServerSummary): Boolean = !server.active && !streamActive

    /** The last profile always stays; the streaming one cannot go while it streams. */
    fun canDelete(server: ServerSummary): Boolean = servers.size > 1 && !(server.active && streamActive)
}

sealed interface ServersEffect {
    data class OpenSettings(val profileId: String) : ServersEffect

    /** Ask the user where to save; then call [ServersViewModel.exportTo] or [ServersViewModel.exportCancelled]. */
    data class CreateExportFile(val suggestedFileName: String) : ServersEffect
}

/**
 * The servers screen: the profile list and every list operation. Store writes run in [saveScope],
 * which outlives the screen; file reads and writes run on [ioDispatcher].
 *
 * Dragging shows the new order locally while the finger moves and stores it with a single
 * [ProfileStore.move] when the drag ends.
 */
class ServersViewModel(
    private val profiles: ProfileStore,
    private val engine: StreamingEngine,
    private val saveScope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
) : ViewModel() {

    private data class Local(val pendingDeleteId: String? = null, val exportWarning: ExportScope? = null)

    private val local = MutableStateFlow(Local())

    /** Ids in the order shown during a drag, and until the drag's move has been stored. */
    private val dragOrder = MutableStateFlow<List<String>?>(null)
    private var dragId: String? = null
    private var dragFrom = -1
    private var dragGeneration = 0

    private var pendingExport: ExportScope? = null
    private var adding = false

    private val messageChannel = Channel<UiText>(Channel.BUFFERED)
    private val effectChannel = Channel<ServersEffect>(Channel.BUFFERED)

    /** Snackbar texts. */
    val messages: Flow<UiText> = messageChannel.receiveAsFlow()
    val effects: Flow<ServersEffect> = effectChannel.receiveAsFlow()

    val state: StateFlow<ServersUiState> = combine(profiles.state, engine.state, local, dragOrder) { profilesState, stream, local, order ->
        val summaries = profilesState.summaries()
        ServersUiState(
            servers = if (order == null) summaries else reorder(summaries, order),
            streamActive = stream.isActive,
            pendingDelete = summaries.firstOrNull { it.id == local.pendingDeleteId },
            exportWarning = local.exportWarning,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ServersUiState())

    private fun find(id: String): ServerSummary? = state.value.servers.firstOrNull { it.id == id }

    // Single profile

    fun select(id: String) {
        val server = find(id) ?: return
        if (server.active) return
        if (!state.value.canSelect(server)) {
            messageChannel.trySend(uiText(R.string.servers_switch_while_live))
            return
        }
        saveScope.launch {
            // Checked again here: Start may have been pressed since the tap.
            if (!engine.state.value.isActive) profiles.select(id)
        }
    }

    fun openSettings(id: String) {
        effectChannel.trySend(ServersEffect.OpenSettings(id))
    }

    /** Adds a profile with default settings and opens it. [name] is made unique. */
    fun add(name: String) {
        // A double tap must not create two profiles.
        if (adding) return
        adding = true
        saveScope.launch {
            try {
                val added = profiles.add(name)
                effectChannel.trySend(ServersEffect.OpenSettings(added.id))
            } finally {
                adding = false
            }
        }
    }

    fun duplicate(id: String) {
        saveScope.launch { profiles.duplicate(id) }
    }

    fun requestDelete(id: String) {
        val server = find(id) ?: return
        if (!state.value.canDelete(server)) {
            if (server.active && state.value.streamActive) messageChannel.trySend(uiText(R.string.servers_delete_while_live))
            return
        }
        local.update { it.copy(pendingDeleteId = id) }
    }

    fun dismissDelete() = local.update { it.copy(pendingDeleteId = null) }

    fun confirmDelete() {
        val server = state.value.pendingDelete
        local.update { it.copy(pendingDeleteId = null) }
        // Checked again: the stream may have started while the dialog was open.
        if (server == null || !state.value.canDelete(server)) return
        saveScope.launch {
            // The active profile must not go away under a stream that started meanwhile.
            val st = profiles.state.first()
            if (engine.state.value.isActive && st.active.id == server.id) return@launch
            profiles.delete(server.id)
        }
    }

    // Reordering

    fun onDragStart(id: String) {
        val order = state.value.servers.map { it.id }
        val index = order.indexOf(id)
        if (index < 0) return
        dragGeneration++
        dragId = id
        dragFrom = index
        dragOrder.value = order
    }

    /** The dragged row passed [toId]; only the shown order changes. */
    fun onDragMove(fromId: String, toId: String) {
        val order = dragOrder.value ?: return
        val from = order.indexOf(fromId)
        val to = order.indexOf(toId)
        if (from < 0 || to < 0 || from == to) return
        dragOrder.value = order.toMutableList().apply { add(to, removeAt(from)) }
    }

    /** Stores the drag's result with one move. Also call this when a drag is cancelled. */
    fun onDragEnd() {
        val id = dragId ?: return
        dragId = null
        val to = dragOrder.value?.indexOf(id) ?: -1
        val from = dragFrom
        val generation = dragGeneration
        if (to < 0 || to == from) {
            dragOrder.value = null
            return
        }
        saveScope.launch {
            try {
                profiles.moveTo(id, to)
            } finally {
                // Keep the local order until the stored one matches, so the row does not jump
                // back; cleared even when the move turned out to be a no-op.
                if (generation == dragGeneration) dragOrder.value = null
            }
        }
    }

    /** One step up (-1) or down (+1); for accessibility actions. Stored at once. */
    fun moveBy(id: String, delta: Int) {
        if (dragId != null) return
        val servers = state.value.servers
        val from = servers.indexOfFirst { it.id == id }
        val to = from + delta
        if (from < 0 || to !in servers.indices) return
        onDragStart(id)
        onDragMove(id, servers[to].id)
        onDragEnd()
    }

    // Export

    /** Export one profile, or all when [id] is null. Shows the passphrase warning first. */
    fun requestExport(id: String? = null) {
        val scope = if (id == null) {
            ExportScope(null, ALL_FILE_NAME)
        } else {
            val server = find(id) ?: return
            ExportScope(setOf(id), exportFileName(server.name))
        }
        local.update { it.copy(exportWarning = scope) }
    }

    fun dismissExportWarning() = local.update { it.copy(exportWarning = null) }

    fun confirmExportWarning() {
        val scope = local.value.exportWarning ?: return
        local.update { it.copy(exportWarning = null) }
        pendingExport = scope
        effectChannel.trySend(ServersEffect.CreateExportFile(scope.suggestedFileName))
    }

    fun exportCancelled() {
        pendingExport = null
    }

    /** Writes the confirmed export with [write], which is called on the I/O dispatcher. */
    fun exportTo(write: suspend (String) -> Unit) {
        val scope = pendingExport ?: return
        pendingExport = null
        saveScope.launch {
            try {
                // Counted from the store at export time: a profile deleted since the warning is
                // simply not in the file, and an export with nothing left is reported as failed.
                val count = profiles.state.first().profiles.count { scope.ids == null || it.id in scope.ids }
                if (count == 0) {
                    messageChannel.trySend(uiText(R.string.servers_export_failed))
                    return@launch
                }
                val text = profiles.exportJson(scope.ids)
                withContext(ioDispatcher) { write(text) }
                messageChannel.trySend(pluralText(R.plurals.servers_exported, count))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                messageChannel.trySend(uiText(R.string.servers_export_failed))
            }
        }
    }

    // Import

    /** Reads an export with [read], called on the I/O dispatcher, and appends its profiles. */
    fun importFrom(read: suspend () -> String) {
        saveScope.launch {
            val message = try {
                val text = withContext(ioDispatcher) { read() }
                val result = profiles.importJson(text)
                importMessage(result.added.size, result.skipped)
            } catch (e: CancellationException) {
                throw e
            } catch (e: ProfileImportException) {
                uiText(R.string.servers_import_failed, e.message.orEmpty())
            } catch (e: Exception) {
                uiText(R.string.servers_import_unreadable)
            }
            messageChannel.trySend(message)
        }
    }

    override fun onCleared() {
        messageChannel.close()
        effectChannel.close()
    }

    companion object {
        const val ALL_FILE_NAME = "srt-profiles.json"

        fun importMessage(added: Int, skipped: Int): UiText {
            val imported = pluralText(R.plurals.servers_imported, added)
            return if (skipped == 0) imported else uiText(R.string.two_sentences, imported, pluralText(R.plurals.servers_import_skipped, skipped))
        }

        /** `srt-profile-studio-a.json` for "Studio A"; plain ASCII so every file provider accepts it. */
        fun exportFileName(profileName: String): String {
            val slug = profileName.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(40).trim('-')
            return if (slug.isEmpty()) "srt-profile.json" else "srt-profile-$slug.json"
        }

        private fun reorder(summaries: List<ServerSummary>, order: List<String>): List<ServerSummary> {
            val byId = summaries.associateBy { it.id }
            val shown = order.mapNotNull { byId[it] }
            return shown + summaries.filter { it.id !in order }
        }
    }
}
