package app.srtstreamer.core.settings

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import app.srtstreamer.core.model.AppSettings
import app.srtstreamer.core.model.SrtMode
import app.srtstreamer.core.settings.SettingsMapper.Keys
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SettingsRepositoryTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val defaults = AppSettings()

    /** Opens a DataStore over [file], runs [block], then releases the file. */
    private fun withStore(file: File, block: suspend CoroutineScope.(DataStore<Preferences>) -> Unit) = runBlocking {
        val job = Job()
        val store = PreferenceDataStoreFactory.create(scope = CoroutineScope(Dispatchers.IO + job)) { file }
        try {
            withTimeout(30_000) { block(store) }
        } finally {
            job.cancelAndJoin()
        }
    }

    private fun file(name: String = "settings") = File(tmp.root, "$name.preferences_pb")

    @Test
    fun `a fresh store yields the defaults`() = withStore(file()) { store ->
        assertEquals(defaults, SettingsRepository(store).settings.first())
    }

    @Test
    fun `update persists and survives reopening the file`() {
        val file = file()
        withStore(file) { store ->
            val repository = SettingsRepository(store)
            val returned = repository.update { CUSTOM_SETTINGS }
            assertEquals(CUSTOM_SETTINGS, returned)
            assertEquals(CUSTOM_SETTINGS, repository.settings.first())
        }
        assertTrue(file.length() > 0)
        withStore(file) { store ->
            assertEquals(CUSTOM_SETTINGS, SettingsRepository(store).settings.first())
        }
    }

    @Test
    fun `update receives the current value`() = withStore(file()) { store ->
        val repository = SettingsRepository(store)
        repository.update { it.copy(srt = it.srt.copy(host = "a.example", port = 1234)) }
        val result = repository.update { it.copy(srt = it.srt.copy(mode = SrtMode.LISTENER)) }
        assertEquals("a.example", result.srt.host)
        assertEquals(1234, result.srt.port)
        assertEquals(SrtMode.LISTENER, result.srt.mode)
        assertEquals(result, repository.settings.first())
    }

    @Test
    fun `concurrent updates are not lost`() = withStore(file()) { store ->
        val repository = SettingsRepository(store)
        repository.update { it.copy(srt = it.srt.copy(port = 1000)) }
        List(50) { async(Dispatchers.Default) { repository.update { it.copy(srt = it.srt.copy(port = it.srt.port + 1)) } } }.awaitAll()
        assertEquals(1050, repository.settings.first().srt.port)
    }

    @Test
    fun `the flow emits the current value and then each change`() = withStore(file()) { store ->
        val repository = SettingsRepository(store)
        val ports = MutableStateFlow(emptyList<Int>())
        val collector = launch { repository.settings.collect { s -> ports.update { it + s.srt.port } } }
        ports.first { it == listOf(defaults.srt.port) }
        repository.update { it.copy(srt = it.srt.copy(port = 1111)) }
        ports.first { it == listOf(defaults.srt.port, 1111) }
        repository.update { it.copy(srt = it.srt.copy(port = 1111)) } // no change: no emission
        repository.update { it.copy(srt = it.srt.copy(port = 2222)) }
        ports.first { it == listOf(defaults.srt.port, 1111, 2222) }
        collector.cancel()
    }

    @Test
    fun `malformed stored values fall back to defaults instead of throwing`() = withStore(file()) { store ->
        store.edit { prefs ->
            prefs[stringPreferencesKey(Keys.SRT_HOST)] = "kept.example"
            prefs[stringPreferencesKey(Keys.SRT_MODE)] = "TELEPATHY" // unknown enum name
            prefs[stringPreferencesKey(Keys.VIDEO_RESOLUTION)] = "HD_720" // fine
            prefs[intPreferencesKey(Keys.SRT_PORT)] = 70_000 // out of range
            prefs[intPreferencesKey(Keys.VIDEO_BITRATE)] = -5 // out of range
            prefs[stringPreferencesKey(Keys.VIDEO_FPS)] = "sixty" // wrong type
            prefs[intPreferencesKey(Keys.SRT_MAX_BANDWIDTH)] = -1 // wrong type and out of range
            prefs[intPreferencesKey(Keys.AUDIO_ONLY)] = 1 // wrong type
            prefs[booleanPreferencesKey(Keys.RECORD_LOCALLY)] = true // fine
            prefs[stringPreferencesKey("left_over_from_another_version")] = "x"
        }
        val settings = SettingsRepository(store).settings.first()
        val expected = defaults.copy(
            video = defaults.video.copy(resolution = app.srtstreamer.core.model.Resolution.HD_720),
            srt = defaults.srt.copy(host = "kept.example"),
            recordLocally = true,
        )
        assertEquals(expected, settings)
    }

    @Test
    fun `updating over malformed values repairs them and leaves foreign keys alone`() = withStore(file()) { store ->
        val foreign = stringPreferencesKey("left_over_from_another_version")
        store.edit { prefs ->
            prefs[stringPreferencesKey(Keys.VIDEO_FPS)] = "sixty"
            prefs[stringPreferencesKey(Keys.SRT_MODE)] = "TELEPATHY"
            prefs[foreign] = "x"
        }
        val repository = SettingsRepository(store)
        val updated = repository.update { it.copy(audioOnly = true) }
        assertEquals(defaults.copy(audioOnly = true), updated)

        val stored = store.data.first()
        assertEquals(defaults.video.fps, stored[intPreferencesKey(Keys.VIDEO_FPS)])
        assertEquals(SrtMode.CALLER.name, stored[stringPreferencesKey(Keys.SRT_MODE)])
        assertEquals("x", stored[foreign])
    }

    @Test
    fun `a corrupt file yields the defaults`() {
        val file = file("corrupt")
        file.writeBytes(ByteArray(64) { 0xFF.toByte() })
        withStore(file) { store ->
            val repository = SettingsRepository(store)
            assertEquals(defaults, repository.settings.first())
        }
    }
}
