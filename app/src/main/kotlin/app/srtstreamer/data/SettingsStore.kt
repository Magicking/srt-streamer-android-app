package app.srtstreamer.data

import app.srtstreamer.core.model.AppSettings
import app.srtstreamer.core.settings.ImportResult
import app.srtstreamer.core.settings.ProfilesRepository
import app.srtstreamer.core.settings.ProfilesState
import app.srtstreamer.core.settings.RenameResult
import app.srtstreamer.core.settings.ServerProfile
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filterNotNull

/** One profile's settings, as an interface so ViewModels run in JVM tests with a fake. */
interface SettingsStore {
    val settings: Flow<AppSettings>

    /** Atomically replaces the stored settings with [transform] of the current ones. */
    suspend fun update(transform: (AppSettings) -> AppSettings): AppSettings
}

/** The list of server profiles. Mirrors [ProfilesRepository]; see it for the rules. */
interface ProfileStore {
    val state: Flow<ProfilesState>

    /** Settings of whichever profile is active at the time of each read or write. */
    val active: SettingsStore

    /** Settings of profile [id]. The flow emits nothing while the profile does not exist. */
    fun settingsFor(id: String): SettingsStore

    suspend fun rename(id: String, name: String): RenameResult
    suspend fun add(name: String, settings: AppSettings = AppSettings()): ServerProfile
    suspend fun duplicate(id: String): ServerProfile?
    suspend fun delete(id: String): Boolean
    /** Moves profile [id] to position [to]; by id, so a list change meanwhile cannot move the wrong one. */
    suspend fun moveTo(id: String, to: Int)
    suspend fun select(id: String): Boolean
    suspend fun exportJson(ids: Set<String>? = null): String

    /** Throws [app.srtstreamer.core.settings.ProfileImportException] for unreadable text. */
    suspend fun importJson(text: String): ImportResult
}

class RepositoryProfileStore(private val repository: ProfilesRepository) : ProfileStore {
    override val state: Flow<ProfilesState> get() = repository.state

    override val active: SettingsStore = object : SettingsStore {
        override val settings: Flow<AppSettings> get() = repository.activeSettings
        override suspend fun update(transform: (AppSettings) -> AppSettings) = repository.updateActive(transform)
    }

    override fun settingsFor(id: String): SettingsStore = object : SettingsStore {
        override val settings: Flow<AppSettings> get() = repository.settingsOf(id).filterNotNull()

        // A deleted profile has nothing to update; hand back the would-be value unchanged.
        override suspend fun update(transform: (AppSettings) -> AppSettings): AppSettings =
            repository.update(id, transform) ?: transform(AppSettings())
    }

    override suspend fun rename(id: String, name: String) = repository.rename(id, name)
    override suspend fun add(name: String, settings: AppSettings) = repository.add(name, settings)
    override suspend fun duplicate(id: String) = repository.duplicate(id)
    override suspend fun delete(id: String) = repository.delete(id)
    override suspend fun moveTo(id: String, to: Int) = repository.moveTo(id, to)
    override suspend fun select(id: String) = repository.select(id)
    override suspend fun exportJson(ids: Set<String>?) = repository.exportJson(ids)
    override suspend fun importJson(text: String) = repository.importJson(text)
}
