package app.srtstreamer

import app.srtstreamer.core.model.AppSettings
import app.srtstreamer.core.settings.ImportResult
import app.srtstreamer.core.settings.ProfileJson
import app.srtstreamer.core.settings.ProfileNames
import app.srtstreamer.core.settings.ProfilesState
import app.srtstreamer.core.settings.RenameResult
import app.srtstreamer.core.settings.ServerProfile
import app.srtstreamer.data.ProfileStore
import app.srtstreamer.data.SettingsStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull

/**
 * In-memory [ProfileStore] following the rules of `ProfilesRepository`, with a record of calls.
 * Import and export use the real [ProfileJson].
 */
class FakeProfileStore(
    initial: ProfilesState = ProfilesState(listOf(ServerProfile("default", "Default", validSettings)), "default"),
) : ProfileStore {
    override val state = MutableStateFlow(initial)

    val current: ProfilesState get() = state.value
    val moves = mutableListOf<Pair<Int, Int>>()
    val renames = mutableListOf<Pair<String, String>>()
    val selects = mutableListOf<String>()
    val deletes = mutableListOf<String>()
    val exports = mutableListOf<Set<String>?>()

    /** Settings writes per profile id. */
    val updates = mutableMapOf<String, Int>()
    private var nextId = 1

    fun settingsOf(id: String): AppSettings = current.byId(id)!!.settings

    /** Replaces the active profile's settings, as an outside change would. */
    fun setActiveSettings(settings: AppSettings) = edit { st ->
        st.copy(profiles = st.profiles.map { if (it.id == st.active.id) it.copy(settings = settings) else it })
    }

    private fun edit(transform: (ProfilesState) -> ProfilesState) {
        state.value = transform(state.value)
    }

    private fun storeFor(resolveId: () -> String?): SettingsStore = object : SettingsStore {
        override val settings: Flow<AppSettings> =
            state.mapNotNull { st -> resolveId()?.let { st.byId(it)?.settings } }.distinctUntilChanged()

        override suspend fun update(transform: (AppSettings) -> AppSettings): AppSettings {
            val id = resolveId()
            val profile = id?.let { current.byId(it) } ?: return transform(AppSettings())
            updates[profile.id] = (updates[profile.id] ?: 0) + 1
            val s = transform(profile.settings)
            edit { st -> st.copy(profiles = st.profiles.map { if (it.id == profile.id) it.copy(settings = s) else it }) }
            return s
        }
    }

    override val active: SettingsStore = object : SettingsStore {
        private val inner = storeFor { current.active.id }
        override val settings: Flow<AppSettings> = state.map { it.active.settings }.distinctUntilChanged()
        override suspend fun update(transform: (AppSettings) -> AppSettings) = inner.update(transform)
    }

    override fun settingsFor(id: String): SettingsStore = storeFor { id }

    override suspend fun rename(id: String, name: String): RenameResult {
        renames += id to name
        val clean = ProfileNames.normalize(name)
        val result = when {
            current.byId(id) == null -> RenameResult.NOT_FOUND
            clean.isEmpty() -> RenameResult.BLANK
            ProfileNames.isTaken(clean, current.profiles, exceptId = id) -> RenameResult.TAKEN
            else -> RenameResult.OK
        }
        if (result == RenameResult.OK) edit { st -> st.copy(profiles = st.profiles.map { if (it.id == id) it.copy(name = clean) else it }) }
        return result
    }

    private fun newId() = "p${nextId++}"

    override suspend fun add(name: String, settings: AppSettings): ServerProfile {
        val added = ServerProfile(newId(), ProfileNames.unique(name, current.profiles), settings)
        edit { it.copy(profiles = it.profiles + added) }
        return added
    }

    override suspend fun duplicate(id: String): ServerProfile? {
        val index = current.profiles.indexOfFirst { it.id == id }
        if (index < 0) return null
        val source = current.profiles[index]
        val copy = ServerProfile(newId(), ProfileNames.unique("${source.name} copy", current.profiles), source.settings)
        edit { it.copy(profiles = it.profiles.toMutableList().apply { add(index + 1, copy) }) }
        return copy
    }

    override suspend fun delete(id: String): Boolean {
        deletes += id
        val st = current
        val index = st.profiles.indexOfFirst { it.id == id }
        if (index < 0 || st.profiles.size == 1) return false
        val rest = st.profiles.filterNot { it.id == id }
        val activeId = if (st.active.id == id) rest[index.coerceAtMost(rest.lastIndex)].id else st.active.id
        state.value = ProfilesState(rest, activeId)
        return true
    }

    override suspend fun moveTo(id: String, to: Int) {
        edit { st ->
            val from = st.profiles.indexOfFirst { it.id == id }
            moves += from to to
            if (from < 0 || to !in st.profiles.indices || from == to) return@edit st
            st.copy(profiles = st.profiles.toMutableList().apply { add(to, removeAt(from)) })
        }
    }

    override suspend fun select(id: String): Boolean {
        selects += id
        if (current.byId(id) == null) return false
        edit { it.copy(activeId = id) }
        return true
    }

    override suspend fun exportJson(ids: Set<String>?): String {
        exports += ids
        return ProfileJson.encodeExport(current.profiles.filter { ids == null || it.id in ids })
    }

    override suspend fun importJson(text: String): ImportResult {
        val decoded = ProfileJson.decodeExport(text)
        val added = ArrayList<ServerProfile>()
        var list = current.profiles
        for (entry in decoded.entries) {
            val p = ServerProfile(newId(), ProfileNames.unique(entry.name.ifBlank { "Imported" }, list), entry.settings)
            added += p
            list = list + p
        }
        edit { it.copy(profiles = list) }
        return ImportResult(added, decoded.skipped)
    }

    companion object {
        fun of(vararg profiles: ServerProfile, activeId: String = profiles.first().id) =
            FakeProfileStore(ProfilesState(profiles.toList(), activeId))
    }
}
