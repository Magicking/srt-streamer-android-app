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

internal val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "app_settings",
    // A file that cannot be parsed is replaced, so settings can be saved again afterwards.
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

/** Settings stored the pre-profiles way, one preference per field. Read only for migration. */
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
