package app.srtstreamer.data

import app.srtstreamer.core.model.AppSettings
import app.srtstreamer.core.settings.SettingsRepository
import kotlinx.coroutines.flow.Flow

/** The part of [SettingsRepository] the UI uses, as an interface so ViewModels run in JVM tests. */
interface SettingsStore {
    val settings: Flow<AppSettings>

    /** Atomically replaces the stored settings with [transform] of the current ones. */
    suspend fun update(transform: (AppSettings) -> AppSettings): AppSettings
}

class RepositorySettingsStore(private val repository: SettingsRepository) : SettingsStore {
    override val settings: Flow<AppSettings> get() = repository.settings

    override suspend fun update(transform: (AppSettings) -> AppSettings): AppSettings =
        repository.update(transform)
}
