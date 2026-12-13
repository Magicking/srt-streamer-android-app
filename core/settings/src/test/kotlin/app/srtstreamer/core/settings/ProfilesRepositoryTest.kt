package app.srtstreamer.core.settings

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import app.srtstreamer.core.model.AppSettings
import app.srtstreamer.core.model.Resolution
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
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProfilesRepositoryTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private var ids = 0

    private fun withRepo(
        file: File = File(tmp.root, "settings.preferences_pb"),
        block: suspend CoroutineScope.(ProfilesRepository, DataStore<Preferences>) -> Unit,
    ) = runBlocking {
        val job = Job()
        val store = PreferenceDataStoreFactory.create(scope = CoroutineScope(Dispatchers.IO + job)) { file }
        try {
            withTimeout(30_000) { block(ProfilesRepository(store) { "id${++ids}" }, store) }
        } finally {
            job.cancelAndJoin()
        }
    }

    private val lan = AppSettings().let { it.copy(srt = it.srt.copy(host = "192.168.1.10", port = 9000)) }
    private val cloud = AppSettings().let {
        it.copy(
            srt = it.srt.copy(host = "srt.example.net", mode = SrtMode.CALLER, passphrase = "correcthorse42"),
            video = it.video.copy(resolution = Resolution.HD_720),
        )
    }

    @Test
    fun `a fresh store has one default profile`() = withRepo { repo, _ ->
        val st = repo.state.first()
        assertEquals(1, st.profiles.size)
        assertEquals(ProfilesRepository.DEFAULT_NAME, st.active.name)
        assertEquals(AppSettings(), st.active.settings)
    }

    @Test
    fun `pre-profile settings become the Default profile and the old keys go on first write`() =
        withRepo { repo, store ->
            store.edit {
                it[stringPreferencesKey(Keys.SRT_HOST)] = "old.example"
                it[intPreferencesKey(Keys.SRT_PORT)] = 7001
            }
            val migrated = repo.state.first().active
            assertEquals("old.example", migrated.settings.srt.host)
            assertEquals(7001, migrated.settings.srt.port)

            repo.add("Other")
            val prefs = store.data.first()
            assertNull(prefs[stringPreferencesKey(Keys.SRT_HOST)])
            assertEquals("old.example", repo.state.first().byId(ProfilesRepository.DEFAULT_ID)!!.settings.srt.host)
        }

    @Test
    fun `profiles survive reopening the file`() {
        val file = File(tmp.root, "persist.preferences_pb")
        withRepo(file) { repo, _ ->
            val a = repo.add("LAN", lan)
            repo.select(a.id)
        }
        withRepo(file) { repo, _ ->
            val st = repo.state.first()
            assertEquals(listOf("Default", "LAN"), st.profiles.map { it.name })
            assertEquals("LAN", st.active.name)
            assertEquals(lan, st.active.settings)
        }
    }

    @Test
    fun `update changes only the named profile`() = withRepo { repo, _ ->
        val a = repo.add("LAN", lan)
        repo.update(a.id) { it.copy(audioOnly = true) }
        val st = repo.state.first()
        assertTrue(st.byId(a.id)!!.settings.audioOnly)
        assertFalse(st.byId(ProfilesRepository.DEFAULT_ID)!!.settings.audioOnly)
        assertNull(repo.update("missing") { it })
    }

    @Test
    fun `updateActive and activeSettings follow selection`() = withRepo { repo, _ ->
        val a = repo.add("Cloud", cloud)
        repo.select(a.id)
        assertEquals(cloud, repo.activeSettings.first())
        repo.updateActive { it.copy(recordLocally = true) }
        assertTrue(repo.state.first().byId(a.id)!!.settings.recordLocally)
        assertFalse(repo.select("missing"))
    }

    @Test
    fun `names are unique and trimmed`() = withRepo { repo, _ ->
        assertEquals("default (2)", repo.add("default").name) // clash is case-insensitive, casing kept
        val b = repo.add("  LAN  ")
        assertEquals("LAN", b.name)
        assertEquals(RenameResult.TAKEN, repo.rename(b.id, "DEFAULT"))
        assertEquals(RenameResult.BLANK, repo.rename(b.id, "   "))
        assertEquals(RenameResult.OK, repo.rename(b.id, "lan"))
        assertEquals(RenameResult.NOT_FOUND, repo.rename("missing", "x"))
    }

    @Test
    fun `duplicate inserts a copy right after the source`() = withRepo { repo, _ ->
        val a = repo.add("LAN", lan)
        repo.add("Cloud", cloud)
        val copy = repo.duplicate(a.id)!!
        assertEquals("LAN copy", copy.name)
        assertEquals(lan, copy.settings)
        assertEquals(listOf("Default", "LAN", "LAN copy", "Cloud"), repo.state.first().profiles.map { it.name })
        assertEquals("LAN copy (2)", repo.duplicate(a.id)!!.name)
    }

    @Test
    fun `the last profile cannot be deleted`() = withRepo { repo, _ ->
        assertFalse(repo.delete(ProfilesRepository.DEFAULT_ID))
        assertEquals(1, repo.state.first().profiles.size)
    }

    @Test
    fun `deleting the active profile activates its neighbour`() = withRepo { repo, _ ->
        val a = repo.add("A")
        val b = repo.add("B")
        repo.select(a.id)
        assertTrue(repo.delete(a.id))
        assertEquals(b.id, repo.state.first().activeId)
        repo.select(b.id)
        assertTrue(repo.delete(b.id)) // was last: the previous one takes over
        assertEquals(ProfilesRepository.DEFAULT_ID, repo.state.first().activeId)
    }

    @Test
    fun `move reorders and ignores bad indices`() = withRepo { repo, _ ->
        repo.add("A")
        repo.add("B")
        repo.move(2, 0)
        assertEquals(listOf("B", "Default", "A"), repo.state.first().profiles.map { it.name })
        repo.move(0, 9)
        assertEquals(listOf("B", "Default", "A"), repo.state.first().profiles.map { it.name })
    }

    @Test
    fun `export then import round-trips with fresh ids and unique names`() = withRepo { repo, _ ->
        val a = repo.add("LAN", lan)
        val c = repo.add("Cloud", cloud)
        val json = repo.exportJson(setOf(a.id, c.id))
        assertTrue(json.contains("\"format\""))
        assertFalse(json.contains(a.id))

        val result = repo.importJson(json)
        assertEquals(0, result.skipped)
        assertEquals(listOf("LAN (2)", "Cloud (2)"), result.added.map { it.name })
        assertEquals(listOf(lan, cloud), result.added.map { it.settings })
        assertTrue(result.added.none { it.id == a.id || it.id == c.id })
        assertEquals(5, repo.state.first().profiles.size)
    }

    @Test(expected = ProfileImportException::class)
    fun `importing garbage fails clearly and changes nothing`() = withRepo { repo, _ ->
        try {
            repo.importJson("not json")
        } finally {
            assertEquals(1, repo.state.first().profiles.size)
        }
    }

    @Test
    fun `concurrent writes are not lost`() = withRepo { repo, _ ->
        (1..20).map { n -> async { repo.add("P$n") } }.awaitAll()
        assertEquals(21, repo.state.first().profiles.size)
    }

    @Test
    fun `a corrupt profiles value falls back and is backed up before the next write`() = withRepo { repo, store ->
        store.edit { it[ProfilesRepository.PROFILES] = "{oops" }
        assertEquals(ProfilesRepository.DEFAULT_NAME, repo.state.first().active.name)
        repo.add("New")
        assertEquals("{oops", store.data.first()[ProfilesRepository.UNREADABLE_BACKUP])
        repo.add("Newer") // a later write does not replace the original backup
        assertEquals("{oops", store.data.first()[ProfilesRepository.UNREADABLE_BACKUP])
    }

    @Test
    fun `moveTo goes by id and clamps the target`() = withRepo { repo, _ ->
        val a = repo.add("A")
        repo.add("B")
        repo.moveTo(a.id, 0)
        assertEquals(listOf("A", "Default", "B"), repo.state.first().profiles.map { it.name })
        repo.moveTo(a.id, 99)
        assertEquals(listOf("Default", "B", "A"), repo.state.first().profiles.map { it.name })
        repo.moveTo("missing", 0)
        assertEquals(listOf("Default", "B", "A"), repo.state.first().profiles.map { it.name })
    }
}
