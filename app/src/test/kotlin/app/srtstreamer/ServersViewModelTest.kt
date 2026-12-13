package app.srtstreamer

import app.cash.turbine.test
import app.srtstreamer.core.model.AppSettings
import app.srtstreamer.core.model.SrtMode
import app.srtstreamer.core.model.SrtSettings
import app.srtstreamer.core.settings.ProfileJson
import app.srtstreamer.core.settings.ServerProfile
import app.srtstreamer.fake.FakeStreamingEngine
import app.srtstreamer.ui.pluralText
import app.srtstreamer.ui.servers.ExportScope
import app.srtstreamer.ui.servers.ServerAddress
import app.srtstreamer.ui.servers.ServersEffect
import app.srtstreamer.ui.servers.ServersUiState
import app.srtstreamer.ui.servers.ServersViewModel
import app.srtstreamer.ui.servers.hostPort
import app.srtstreamer.ui.uiText
import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ServersViewModelTest {
    @get:Rule
    val mainRule = MainDispatcherRule()

    private val engine = FakeStreamingEngine()

    private val studio = ServerProfile("a", "Studio", AppSettings(srt = SrtSettings(host = "ingest.example.com", port = 9000)))
    private val field = ServerProfile(
        "b",
        "Field",
        AppSettings(srt = SrtSettings(host = "2001:db8::7", port = 7001, passphrase = "correct horse battery")),
    )
    private val laptop = ServerProfile("c", "Laptop", AppSettings(srt = SrtSettings(mode = SrtMode.LISTENER, port = 9710)))
    private val store = FakeProfileStore.of(studio, field, laptop, activeId = "a")

    private fun TestScope.viewModel(profiles: FakeProfileStore = store): ServersViewModel =
        ServersViewModel(profiles, engine, saveScope = backgroundScope, ioDispatcher = mainRule.dispatcher).also { vm ->
            backgroundScope.launch { vm.state.collect { } }
        }

    private fun test(body: suspend TestScope.() -> Unit) = runTest(mainRule.dispatcher) { body() }

    private val ServersViewModel.ui: ServersUiState get() = state.value
    private val ServersViewModel.ids: List<String> get() = ui.servers.map { it.id }
    private val storedIds: List<String> get() = store.current.profiles.map { it.id }

    private fun goLive() {
        engine.start(studio.settings)
        engine.goLive()
    }

    // Mapping

    @Test
    fun listMapsEveryProfileInOrder() = test {
        val vm = viewModel()
        val (a, b, c) = vm.ui.servers
        assertEquals(listOf("Studio", "Field", "Laptop"), vm.ui.servers.map { it.name })

        assertEquals(ServerAddress.Remote("ingest.example.com", 9000), a.address)
        assertEquals(SrtMode.CALLER, a.mode)
        assertFalse(a.encrypted)
        assertTrue(a.active)

        assertEquals(ServerAddress.Remote("2001:db8::7", 7001), b.address)
        assertTrue("a passphrase shows the lock", b.encrypted)
        assertFalse(b.active)

        assertEquals(ServerAddress.Listening(9710), c.address)
        assertEquals(SrtMode.LISTENER, c.mode)
        assertFalse(c.active)
    }

    @Test
    fun callerWithoutHostIsShownAsSuch() = test {
        val vm = viewModel(FakeProfileStore.of(ServerProfile("x", "New", AppSettings(srt = SrtSettings(host = " ", port = 1234)))))
        assertEquals(ServerAddress.NoHost(1234), vm.ui.servers.single().address)
    }

    @Test
    fun hostPortBracketsIpv6() {
        assertEquals("ingest.example.com:9000", hostPort("ingest.example.com", 9000))
        assertEquals("10.0.0.2:9000", hostPort("10.0.0.2", 9000))
        assertEquals("[2001:db8::7]:7001", hostPort("2001:db8::7", 7001))
    }

    @Test
    fun activeMarkerFollowsTheStore() = test {
        val vm = viewModel()
        store.select("c")
        assertEquals(listOf(false, false, true), vm.ui.servers.map { it.active })
    }

    // Select

    @Test
    fun selectMakesTheProfileActive() = test {
        val vm = viewModel()
        vm.select("b")
        assertEquals("b", store.current.activeId)
        assertTrue(vm.ui.servers[1].active)
    }

    @Test
    fun selectIsRefusedWhileStreaming() = test {
        val vm = viewModel()
        goLive()
        assertFalse(vm.ui.canSelect(vm.ui.servers[1]))
        vm.messages.test {
            vm.select("b")
            assertEquals(uiText(R.string.servers_switch_while_live), awaitItem())
        }
        assertEquals("a", store.current.activeId)
        assertTrue(store.selects.isEmpty())
    }

    // Delete

    @Test
    fun deleteAsksFirstThenDeletes() = test {
        val vm = viewModel()
        vm.requestDelete("b")
        assertEquals("Field", vm.ui.pendingDelete?.name)
        assertEquals(storedIds, listOf("a", "b", "c"))

        vm.confirmDelete()
        assertNull(vm.ui.pendingDelete)
        assertEquals(listOf("a", "c"), storedIds)
    }

    @Test
    fun dismissingTheDeleteDialogKeepsTheProfile() = test {
        val vm = viewModel()
        vm.requestDelete("b")
        vm.dismissDelete()
        assertNull(vm.ui.pendingDelete)
        assertTrue(store.deletes.isEmpty())
    }

    @Test
    fun theLastProfileCannotBeDeleted() = test {
        val single = FakeProfileStore.of(studio)
        val vm = viewModel(single)
        assertFalse(vm.ui.canDelete(vm.ui.servers.single()))
        vm.requestDelete("a")
        assertNull(vm.ui.pendingDelete)
        vm.confirmDelete()
        assertTrue(single.deletes.isEmpty())
        assertEquals(1, single.current.profiles.size)
    }

    @Test
    fun deletingTheActiveProfileActivatesItsNeighbour() = test {
        val vm = viewModel()
        vm.requestDelete("a")
        vm.confirmDelete()
        assertEquals(listOf("b", "c"), storedIds)
        assertEquals("b", store.current.activeId)
        assertTrue(vm.ui.servers.first().active)
    }

    @Test
    fun theActiveProfileCannotBeDeletedWhileStreaming() = test {
        val vm = viewModel()
        goLive()
        assertFalse(vm.ui.canDelete(vm.ui.servers[0]))
        assertTrue("others can still go", vm.ui.canDelete(vm.ui.servers[1]))
        vm.messages.test {
            vm.requestDelete("a")
            assertEquals(uiText(R.string.servers_delete_while_live), awaitItem())
        }
        assertNull(vm.ui.pendingDelete)

        vm.requestDelete("b")
        vm.confirmDelete()
        assertEquals(listOf("a", "c"), storedIds)
    }

    @Test
    fun aStreamStartingWhileTheDialogIsOpenBlocksTheDelete() = test {
        val vm = viewModel()
        vm.requestDelete("a")
        goLive()
        vm.confirmDelete()
        assertTrue(store.deletes.isEmpty())
    }

    // Add and duplicate

    @Test
    fun addCreatesAUniquelyNamedProfileAndOpensIt() = test {
        val vm = viewModel()
        vm.effects.test {
            vm.add("Studio")
            val added = store.current.profiles.last()
            assertEquals("Studio (2)", added.name)
            assertEquals(AppSettings(), added.settings)
            assertEquals(ServersEffect.OpenSettings(added.id), awaitItem())
        }
        assertEquals("a", store.current.activeId)
    }

    @Test
    fun duplicateInsertsACopyAfterTheSource() = test {
        val vm = viewModel()
        vm.duplicate("b")
        assertEquals(listOf("Studio", "Field", "Field copy", "Laptop"), vm.ui.servers.map { it.name })
        assertEquals(field.settings, store.current.profiles[2].settings)
    }

    @Test
    fun everythingButSwitchingAndDeletingTheActiveOneWorksWhileStreaming() = test {
        val vm = viewModel()
        goLive()
        vm.duplicate("a")
        vm.effects.test {
            vm.add("Server")
            assertTrue(awaitItem() is ServersEffect.OpenSettings)
        }
        vm.onDragStart("c")
        vm.onDragMove("c", "a")
        vm.onDragEnd()
        assertEquals(5, store.current.profiles.size)
        assertEquals("c", storedIds.first())
        assertEquals("a", store.current.activeId)
    }

    // Reorder

    @Test
    fun dragShowsTheOrderLiveAndStoresOneMoveAtTheEnd() = test {
        val vm = viewModel()
        vm.onDragStart("a")
        vm.onDragMove("a", "b")
        assertEquals(listOf("b", "a", "c"), vm.ids)
        vm.onDragMove("a", "c")
        assertEquals(listOf("b", "c", "a"), vm.ids)
        assertTrue("nothing stored during the drag", store.moves.isEmpty())
        assertEquals(listOf("a", "b", "c"), storedIds)

        vm.onDragEnd()
        assertEquals(listOf(0 to 2), store.moves)
        assertEquals(listOf("b", "c", "a"), storedIds)
        assertEquals(listOf("b", "c", "a"), vm.ids)
    }

    @Test
    fun aDragEndingWhereItStartedStoresNothing() = test {
        val vm = viewModel()
        vm.onDragStart("b")
        vm.onDragMove("b", "c")
        vm.onDragMove("b", "c")
        assertEquals(listOf("a", "b", "c"), vm.ids)
        vm.onDragEnd()
        assertTrue(store.moves.isEmpty())
        assertEquals(listOf("a", "b", "c"), vm.ids)
    }

    @Test
    fun movesForUnknownRowsAndAfterTheDragAreIgnored() = test {
        val vm = viewModel()
        vm.onDragMove("a", "b")
        vm.onDragEnd()
        vm.onDragStart("a")
        vm.onDragMove("a", "live-banner")
        vm.onDragEnd()
        assertTrue(store.moves.isEmpty())
        assertEquals(listOf("a", "b", "c"), vm.ids)
    }

    @Test
    fun moveByStoresOneStep() = test {
        val vm = viewModel()
        vm.moveBy("c", -1)
        assertEquals(listOf(2 to 1), store.moves)
        assertEquals(listOf("a", "c", "b"), vm.ids)
        vm.moveBy("a", -1)
        assertEquals(1, store.moves.size)
    }

    // Import

    private val export = ProfileJson.encodeExport(listOf(ServerProfile("x", "Studio", AppSettings()), ServerProfile("y", "Remote", AppSettings())))

    @Test
    fun importAppendsAndReportsTheCount() = test {
        val vm = viewModel()
        vm.messages.test {
            vm.importFrom { export }
            assertEquals(pluralText(R.plurals.servers_imported, 2), awaitItem())
        }
        assertEquals(listOf("Studio", "Field", "Laptop", "Studio (2)", "Remote"), vm.ui.servers.map { it.name })
        assertEquals("a", store.current.activeId)
    }

    @Test
    fun importReportsSkippedEntries() = test {
        val vm = viewModel()
        val text = """{"format":"srt-streamer-profiles","version":1,"profiles":[{"name":"One"},42,"junk"]}"""
        vm.messages.test {
            vm.importFrom { text }
            assertEquals(
                uiText(R.string.two_sentences, pluralText(R.plurals.servers_imported, 1), pluralText(R.plurals.servers_import_skipped, 2)),
                awaitItem(),
            )
        }
        assertEquals("One", store.current.profiles.last().name)
    }

    @Test
    fun importErrorShowsTheReason() = test {
        val vm = viewModel()
        vm.messages.test {
            vm.importFrom { "not json" }
            assertEquals(uiText(R.string.servers_import_failed, "The file is not valid JSON."), awaitItem())
            vm.importFrom { """{"format":"something-else","profiles":[]}""" }
            assertEquals(uiText(R.string.servers_import_failed, "The file is not an SRT Streamer profile export."), awaitItem())
        }
        assertEquals(3, store.current.profiles.size)
    }

    @Test
    fun unreadableFileIsReported() = test {
        val vm = viewModel()
        vm.messages.test {
            vm.importFrom { throw IOException("gone") }
            assertEquals(uiText(R.string.servers_import_unreadable), awaitItem())
        }
    }

    // Export

    @Test
    fun exportAllWarnsThenAsksForAFileThenWrites() = test {
        val vm = viewModel()
        vm.requestExport(null)
        assertEquals(ExportScope(null, "srt-profiles.json"), vm.ui.exportWarning)

        var written: String? = null
        vm.effects.test {
            vm.confirmExportWarning()
            assertNull(vm.ui.exportWarning)
            assertEquals(ServersEffect.CreateExportFile("srt-profiles.json"), awaitItem())
        }
        vm.messages.test {
            vm.exportTo { written = it }
            assertEquals(pluralText(R.plurals.servers_exported, 3), awaitItem())
        }
        assertEquals(listOf<Set<String>?>(null), store.exports)
        assertEquals(listOf("Studio", "Field", "Laptop"), ProfileJson.decodeExport(written!!).entries.map { it.name })
    }

    @Test
    fun exportOneSuggestsItsName() = test {
        val vm = viewModel()
        vm.requestExport("b")
        assertEquals(ExportScope(setOf("b"), "srt-profile-field.json"), vm.ui.exportWarning)
        vm.confirmExportWarning()
        vm.exportTo { }
        assertEquals(listOf<Set<String>?>(setOf("b")), store.exports)
    }

    @Test
    fun nothingIsExportedWithoutPassingTheWarning() = test {
        val vm = viewModel()
        vm.exportTo { error("must not write") }
        vm.requestExport(null)
        vm.dismissExportWarning()
        assertNull(vm.ui.exportWarning)
        vm.exportTo { error("must not write") }
        assertTrue(store.exports.isEmpty())
    }

    @Test
    fun cancellingTheFilePickerDropsTheExport() = test {
        val vm = viewModel()
        vm.requestExport(null)
        vm.confirmExportWarning()
        vm.exportCancelled()
        vm.exportTo { error("must not write") }
        assertTrue(store.exports.isEmpty())
    }

    @Test
    fun writeFailureIsReported() = test {
        val vm = viewModel()
        vm.requestExport(null)
        vm.confirmExportWarning()
        vm.messages.test {
            vm.exportTo { throw IOException("disk full") }
            assertEquals(uiText(R.string.servers_export_failed), awaitItem())
        }
    }

    @Test
    fun exportFileNamesAreSafe() {
        assertEquals("srt-profile-studio-a.json", ServersViewModel.exportFileName("Studio A"))
        assertEquals("srt-profile-caf-1.json", ServersViewModel.exportFileName("Café #1"))
        assertEquals("srt-profile.json", ServersViewModel.exportFileName("日本"))
    }
}
