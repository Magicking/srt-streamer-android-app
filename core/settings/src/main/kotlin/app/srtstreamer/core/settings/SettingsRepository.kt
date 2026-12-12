package app.srtstreamer.core.settings

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import app.srtstreamer.core.model.AppSettings
import java.io.IOException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

private val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "app_settings",
    // A file that cannot be parsed is replaced, so settings can be saved again afterwards.
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

/**
 * Persistent [AppSettings]. Reading never throws for bad stored data: see [SettingsMapper] for the
 * per-field fallback, and a file that cannot be read at all yields the defaults. The store from
 * [create] also replaces a corrupt file; a store passed to the constructor needs its own
 * corruption handler for [update] to succeed over a corrupt file.
 *
 * Nothing here validates; callers run [SettingsValidator] before starting a stream.
 */
class SettingsRepository(private val dataStore: DataStore<Preferences>) {

    /** Current settings, then every change. */
    val settings: Flow<AppSettings> = dataStore.data
        .catch { e -> if (e is IOException) emit(emptyPreferences()) else throw e }
        .map { it.toAppSettings() }
        .distinctUntilChanged()

    /**
     * Atomically replaces the stored settings with [transform] of the current ones and returns the
     * result. [transform] may run more than once and must be free of side effects.
     */
    suspend fun update(transform: (AppSettings) -> AppSettings): AppSettings {
        lateinit var updated: AppSettings
        dataStore.edit { prefs ->
            updated = transform(prefs.toAppSettings())
            prefs.putAppSettings(updated)
        }
        return updated
    }

    companion object {
        /** Repository over the app's single settings file. Any [Context] will do. */
        fun create(context: Context): SettingsRepository =
            SettingsRepository(context.applicationContext.settingsDataStore)
    }
}

internal fun Preferences.toAppSettings(): AppSettings {
    val entries = asMap()
    val flat = HashMap<String, Any?>(entries.size * 2)
    for ((key, value) in entries) flat[key.name] = value
    return SettingsMapper.fromMap(flat)
}

internal fun MutablePreferences.putAppSettings(settings: AppSettings) {
    for ((name, value) in SettingsMapper.toMap(settings)) {
        when (value) {
            is Int -> this[intPreferencesKey(name)] = value
            is Long -> this[longPreferencesKey(name)] = value
            is Boolean -> this[booleanPreferencesKey(name)] = value
            is String -> this[stringPreferencesKey(name)] = value
            else -> error("Unsupported settings value type for $name")
        }
    }
}
