package app.srtstreamer.core.settings

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import app.srtstreamer.core.model.AppSettings
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

/**
 * The saved servers ("profiles"), each with a full [AppSettings], and which one is active.
 *
 * Stored in the app's settings DataStore as two keys: a JSON array of profiles ([ProfileJson]) and
 * the active profile's id. Settings saved by versions before profiles existed (one preference per
 * field) are read as a single profile named "Default"; the first write converts the file and
 * removes the old keys. Reading never throws for bad stored data.
 *
 * Every write is one atomic DataStore edit. Nothing here validates settings; callers run
 * [SettingsValidator] before starting a stream.
 */
class ProfilesRepository(
    private val dataStore: DataStore<Preferences>,
    private val newId: () -> String = { UUID.randomUUID().toString() },
) {
    /** Current profiles, then every change. */
    val state: Flow<ProfilesState> = dataStore.data
        .catch { e -> if (e is IOException) emit(emptyPreferences()) else throw e }
        .map { read(it) }
        .distinctUntilChanged()

    /** Settings of the active profile, then every change. */
    val activeSettings: Flow<AppSettings> = state.map { it.active.settings }.distinctUntilChanged()

    /** Settings of profile [id], or null while it does not exist. */
    fun settingsOf(id: String): Flow<AppSettings?> = state.map { it.byId(id)?.settings }.distinctUntilChanged()

    /**
     * Replaces the settings of profile [id] with [transform] of the current ones and returns the
     * result, or null when there is no such profile. [transform] may run more than once.
     */
    suspend fun update(id: String, transform: (AppSettings) -> AppSettings): AppSettings? {
        var updated: AppSettings? = null
        edit { st ->
            val p = st.byId(id) ?: return@edit st
            val s = transform(p.settings)
            updated = s
            st.copy(profiles = st.profiles.map { if (it.id == id) it.copy(settings = s) else it })
        }
        return updated
    }

    /** Settings of the active profile, as [update]. */
    suspend fun updateActive(transform: (AppSettings) -> AppSettings): AppSettings {
        var updated: AppSettings? = null
        edit { st ->
            val active = st.active
            val s = transform(active.settings)
            updated = s
            st.copy(profiles = st.profiles.map { if (it.id == active.id) it.copy(settings = s) else it })
        }
        return updated!!
    }

    suspend fun rename(id: String, name: String): RenameResult {
        val clean = ProfileNames.normalize(name)
        var result = RenameResult.NOT_FOUND
        edit { st ->
            result = when {
                st.byId(id) == null -> RenameResult.NOT_FOUND
                clean.isEmpty() -> RenameResult.BLANK
                ProfileNames.isTaken(clean, st.profiles, exceptId = id) -> RenameResult.TAKEN
                else -> RenameResult.OK
            }
            if (result != RenameResult.OK) return@edit st
            st.copy(profiles = st.profiles.map { if (it.id == id) it.copy(name = clean) else it })
        }
        return result
    }

    /** Appends a profile (name made unique) and returns it. It does not become active. */
    suspend fun add(name: String, settings: AppSettings = AppSettings()): ServerProfile {
        lateinit var added: ServerProfile
        edit { st ->
            added = ServerProfile(newId(), ProfileNames.unique(name, st.profiles), settings)
            st.copy(profiles = st.profiles + added)
        }
        return added
    }

    /** Copies profile [id] right after itself as "name copy", or returns null if it is gone. */
    suspend fun duplicate(id: String): ServerProfile? {
        var copy: ServerProfile? = null
        edit { st ->
            val index = st.profiles.indexOfFirst { it.id == id }
            if (index < 0) return@edit st
            val source = st.profiles[index]
            val c = ServerProfile(newId(), ProfileNames.unique("${source.name} copy", st.profiles), source.settings)
            copy = c
            st.copy(profiles = st.profiles.toMutableList().apply { add(index + 1, c) })
        }
        return copy
    }

    /**
     * Deletes profile [id]. Refused (returns false) for the last remaining profile. Deleting the
     * active profile makes the one now at its position active (the previous one if it was last).
     */
    suspend fun delete(id: String): Boolean {
        var deleted = false
        edit { st ->
            val index = st.profiles.indexOfFirst { it.id == id }
            if (index < 0 || st.profiles.size == 1) return@edit st
            deleted = true
            val rest = st.profiles.filterNot { it.id == id }
            val activeId = if (st.active.id == id) rest[index.coerceAtMost(rest.lastIndex)].id else st.active.id
            ProfilesState(rest, activeId)
        }
        return deleted
    }

    /**
     * Moves profile [id] to position [to] in the current list (clamped). Going by id, not by
     * index, keeps a move right even if the list changed since the caller looked at it.
     */
    suspend fun moveTo(id: String, to: Int) {
        edit { st ->
            val from = st.profiles.indexOfFirst { it.id == id }
            if (from < 0) return@edit st
            val target = to.coerceIn(0, st.profiles.lastIndex)
            if (target == from) return@edit st
            val list = st.profiles.toMutableList()
            list.add(target, list.removeAt(from))
            st.copy(profiles = list)
        }
    }

    /** Moves the profile at [from] to [to] (indices in the current list). */
    suspend fun move(from: Int, to: Int) {
        edit { st ->
            if (from !in st.profiles.indices || to !in st.profiles.indices || from == to) return@edit st
            val list = st.profiles.toMutableList()
            list.add(to, list.removeAt(from))
            st.copy(profiles = list)
        }
    }

    /** Makes profile [id] active. Returns false if it does not exist. */
    suspend fun select(id: String): Boolean {
        var found = false
        edit { st ->
            found = st.byId(id) != null
            if (found) st.copy(activeId = id) else st
        }
        return found
    }

    /** JSON export of the given profiles, in list order; all profiles when [ids] is null. */
    suspend fun exportJson(ids: Set<String>? = null): String {
        val st = current()
        return ProfileJson.encodeExport(st.profiles.filter { ids == null || it.id in ids })
    }

    /**
     * Appends every profile in an export. Names that clash get " (2)" and so on; a blank name
     * becomes "Imported". Throws [ProfileImportException] when [text] is not a readable export.
     */
    suspend fun importJson(text: String): ImportResult {
        val decoded = ProfileJson.decodeExport(text)
        val added = ArrayList<ServerProfile>()
        edit { st ->
            added.clear()
            var list = st.profiles
            for (entry in decoded.entries) {
                val p = ServerProfile(newId(), ProfileNames.unique(entry.name.ifBlank { "Imported" }, list), entry.settings)
                added += p
                list = list + p
            }
            st.copy(profiles = list)
        }
        return ImportResult(added.toList(), decoded.skipped)
    }

    private suspend fun current(): ProfilesState = state.first()

    private suspend fun edit(transform: (ProfilesState) -> ProfilesState) {
        dataStore.edit { prefs ->
            preserveUnreadable(prefs)
            val next = transform(read(prefs))
            write(prefs, next)
        }
    }

    companion object {
        internal val PROFILES = stringPreferencesKey("profiles_json")
        internal val ACTIVE = stringPreferencesKey("active_profile_id")

        /**
         * Where a stored profile list that could not be read is kept before anything is written
         * over it, so a bug or a bad file never silently destroys the user's servers.
         */
        internal val UNREADABLE_BACKUP = stringPreferencesKey("profiles_json_unreadable")

        internal fun preserveUnreadable(prefs: MutablePreferences) {
            val raw = prefs[PROFILES] ?: return
            val readable = try {
                ProfileJson.decodeStore(raw).isNotEmpty()
            } catch (e: Exception) {
                false
            }
            if (!readable && prefs[UNREADABLE_BACKUP] == null) prefs[UNREADABLE_BACKUP] = raw
        }

        /** Id of the profile made from pre-profile settings or from defaults on a fresh install. */
        const val DEFAULT_ID = "default"
        const val DEFAULT_NAME = "Default"

        /** Repository over the app's settings file. Any [Context] will do. */
        fun create(context: Context): ProfilesRepository = ProfilesRepository(context.applicationContext.settingsDataStore)

        internal fun read(prefs: Preferences): ProfilesState {
            val stored = prefs[PROFILES]?.let { text ->
                try {
                    ProfileJson.decodeStore(text).distinctBy { it.id }
                } catch (e: Exception) {
                    null
                }
            }
            val profiles = if (stored.isNullOrEmpty()) {
                // Before profiles: one preference per field. A fresh file reads as defaults.
                listOf(ServerProfile(DEFAULT_ID, DEFAULT_NAME, prefs.toAppSettings()))
            } else {
                stored
            }
            val activeId = prefs[ACTIVE]?.takeIf { id -> profiles.any { it.id == id } } ?: profiles.first().id
            return ProfilesState(profiles, activeId)
        }

        internal fun write(prefs: MutablePreferences, state: ProfilesState) {
            prefs[PROFILES] = ProfileJson.encodeStore(state.profiles)
            prefs[ACTIVE] = state.active.id
            // Drop the pre-profile keys: they now live inside a profile.
            for (key in SettingsMapper.toMap(AppSettings()).keys) {
                prefs.asMap().keys.filter { it.name == key }.forEach { prefs.remove(it) }
            }
        }
    }
}
