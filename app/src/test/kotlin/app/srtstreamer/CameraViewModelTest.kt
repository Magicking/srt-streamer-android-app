package app.srtstreamer

import app.cash.turbine.test
import app.srtstreamer.core.model.AudioInput
import app.srtstreamer.core.model.SettingsProblem
import app.srtstreamer.core.model.StreamError
import app.srtstreamer.core.model.StreamEvent
import app.srtstreamer.core.model.StreamState
import app.srtstreamer.core.model.SrtMode
import app.srtstreamer.core.settings.ServerProfile
import app.srtstreamer.fake.FakeStreamingEngine
import app.srtstreamer.ui.ErrorFix
import app.srtstreamer.ui.camera.CameraEffect
import app.srtstreamer.ui.camera.CameraViewModel
import app.srtstreamer.ui.camera.NormalizedPoint
import app.srtstreamer.ui.camera.StatusUi
import app.srtstreamer.ui.permissions.AppPermission.BLUETOOTH
import app.srtstreamer.ui.permissions.AppPermission.CAMERA
import app.srtstreamer.ui.permissions.AppPermission.MICROPHONE
import app.srtstreamer.ui.permissions.AppPermission.NOTIFICATIONS
import app.srtstreamer.ui.uiText
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CameraViewModelTest {
    @get:Rule
    val mainRule = MainDispatcherRule()

    private val engine = FakeStreamingEngine()
    private val profiles = FakeProfileStore()
    private var now = 50_000L
    private val granted = setOf(CAMERA, MICROPHONE, NOTIFICATIONS)

    private fun TestScope.viewModel(sdkInt: Int = 34): CameraViewModel =
        CameraViewModel(engine, profiles, sdkInt) { now }.also { vm ->
            // The screen is always collecting; `state.value` is only current while someone is.
            backgroundScope.launch { vm.state.collect { } }
        }

    private fun test(body: suspend TestScope.() -> Unit) = runTest(mainRule.dispatcher) { body() }

    @Test
    fun stateReflectsSettingsAndEngine() = test {
        val vm = viewModel()
        assertEquals(validSettings, vm.state.value.settings)
        assertEquals(StatusUi.Idle, vm.state.value.status)
        assertFalse(vm.state.value.streamActive)

        engine.startPreview(validSettings)
        engine.setMuted(true)
        assertTrue(vm.state.value.camera.isOpen)
        assertTrue(vm.state.value.muted)

        profiles.setActiveSettings(validSettings.copy(audioOnly = true))
        assertTrue(vm.state.value.audioOnly)
    }

    @Test
    fun startWithEverythingGrantedStartsTheEngine() = test {
        val vm = viewModel()
        vm.onStartClicked(granted)
        assertEquals(listOf(validSettings), engine.startedWith)
        assertEquals(StatusUi.Connecting, vm.state.value.status)
        assertTrue(vm.state.value.streamActive)

        engine.goLive()
        assertEquals(StatusUi.Live(0), vm.state.value.status)

        vm.onStopClicked()
        assertEquals(StatusUi.Idle, vm.state.value.status)
        assertEquals(1, engine.stopCount)
    }

    @Test
    fun invalidSettingsBlockTheStartAndAreReported() = test {
        profiles.setActiveSettings(validSettings.copy(srt = validSettings.srt.copy(host = "", latencyMs = 1)))
        val vm = viewModel()
        vm.effects.test {
            vm.onStartClicked(emptySet())
            assertEquals(listOf(SettingsProblem.HOST_EMPTY, SettingsProblem.LATENCY_OUT_OF_RANGE), vm.state.value.startProblems)
            assertTrue(engine.startedWith.isEmpty())
            expectNoEvents()
        }
        vm.dismissStartProblems()
        assertTrue(vm.state.value.startProblems.isEmpty())
    }

    @Test
    fun missingPermissionsAreRequestedBeforeStarting() = test {
        val vm = viewModel()
        vm.effects.test {
            vm.onStartClicked(emptySet())
            assertEquals(CameraEffect.RequestPermissions(setOf(CAMERA, MICROPHONE, NOTIFICATIONS)), awaitItem())
            assertTrue(engine.startedWith.isEmpty())

            vm.onPermissionsResult(setOf(CAMERA, MICROPHONE))
            assertEquals(1, engine.startedWith.size)
            expectNoEvents()
        }
    }

    @Test
    fun refusedNotificationsDoNotStopTheStreamAndAreNotAskedAgain() = test {
        val vm = viewModel()
        vm.effects.test {
            vm.onStartClicked(setOf(CAMERA, MICROPHONE))
            assertEquals(CameraEffect.RequestPermissions(setOf(NOTIFICATIONS)), awaitItem())
            vm.onPermissionsResult(setOf(CAMERA, MICROPHONE))
            assertEquals(1, engine.startedWith.size)

            vm.onStopClicked()
            vm.onStartClicked(setOf(CAMERA, MICROPHONE))
            assertEquals(2, engine.startedWith.size)
            expectNoEvents()
        }
    }

    @Test
    fun refusedRequiredPermissionKeepsTheStreamStoppedAndSaysSo() = test {
        val vm = viewModel()
        vm.messages.test {
            vm.effects.test {
                vm.onStartClicked(setOf(MICROPHONE, NOTIFICATIONS))
                assertEquals(CameraEffect.RequestPermissions(setOf(CAMERA)), awaitItem())
                vm.onPermissionsResult(setOf(MICROPHONE, NOTIFICATIONS))
                expectNoEvents()
            }
            assertEquals(uiText(R.string.start_blocked_permissions), awaitItem())
        }
        assertTrue(engine.startedWith.isEmpty())

        // A new tap asks again rather than staying blocked.
        vm.effects.test {
            vm.onStartClicked(setOf(MICROPHONE, NOTIFICATIONS))
            assertEquals(CameraEffect.RequestPermissions(setOf(CAMERA)), awaitItem())
        }
    }

    @Test
    fun audioOnlyStartsWithoutTheCameraPermission() = test {
        profiles.setActiveSettings(validSettings.copy(audioOnly = true))
        val vm = viewModel(sdkInt = 30)
        vm.onStartClicked(setOf(MICROPHONE))
        assertEquals(1, engine.startedWith.size)
    }

    @Test
    fun bluetoothInputAsksForBluetoothOnceButStartsAnyway() = test {
        profiles.setActiveSettings(validSettings.copy(audio = validSettings.audio.copy(input = AudioInput.BLUETOOTH)))
        val vm = viewModel()
        vm.effects.test {
            vm.onStartClicked(granted)
            assertEquals(CameraEffect.RequestPermissions(setOf(BLUETOOTH)), awaitItem())
            vm.onPermissionsResult(granted)
            assertEquals(1, engine.startedWith.size)
        }
    }

    @Test
    fun strayPermissionResultDoesNothing() = test {
        val vm = viewModel()
        vm.onPermissionsResult(granted)
        assertTrue(engine.startedWith.isEmpty())
    }

    @Test
    fun startIsIgnoredWhileAStreamIsActive() = test {
        val vm = viewModel()
        vm.onStartClicked(granted)
        vm.onStartClicked(granted)
        assertEquals(1, engine.startedWith.size)
    }

    @Test
    fun errorIsShownCanBeDismissedAndComesBackForANewFailure() = test {
        val vm = viewModel()
        vm.onStartClicked(granted)
        engine.fail(StreamError.ConnectionTimeout)
        assertEquals(StatusUi.Error(uiText(R.string.error_connection_timeout), ErrorFix.SETTINGS), vm.state.value.status)
        assertFalse(vm.state.value.streamActive)

        vm.dismissError()
        assertEquals(StatusUi.Idle, vm.state.value.status)

        // Retry: same failure again must be visible again.
        vm.onStartClicked(granted)
        assertEquals(StatusUi.Connecting, vm.state.value.status)
        engine.fail(StreamError.ConnectionTimeout)
        assertTrue(vm.state.value.status is StatusUi.Error)
    }

    @Test
    fun reconnectingCarriesAttemptDeadlineAndCause() = test {
        val vm = viewModel()
        vm.onStartClicked(granted)
        engine.goLive()
        now = 60_000
        engine.reconnecting(attempt = 2, nextRetryInMs = 8_000, cause = StreamError.ConnectionLost)
        assertEquals(StatusUi.Reconnecting(2, 68_000, uiText(R.string.error_connection_lost)), vm.state.value.status)
        assertTrue(vm.state.value.streamActive)

        // Unrelated changes must not move the deadline.
        now = 63_000
        vm.toggleStats()
        vm.toggleMute()
        assertEquals(68_000, (vm.state.value.status as StatusUi.Reconnecting).retryAtElapsedMs)
        assertTrue(vm.state.value.statsVisible)
    }

    @Test
    fun engineEventsBecomeMessages() = test {
        val vm = viewModel()
        vm.messages.test {
            engine.emit(StreamEvent.RecordingSaved("clip.mp4"))
            assertEquals(uiText(R.string.event_recording_saved, "clip.mp4"), awaitItem())
            engine.emit(StreamEvent.AudioResumed)
            assertEquals(uiText(R.string.event_audio_resumed), awaitItem())
        }
    }

    @Test
    fun muteTorchRecordingAndCameraSwitchGoToTheEngine() = test {
        val vm = viewModel()
        engine.startPreview(validSettings)
        vm.toggleMute()
        assertTrue(engine.isMuted.value)
        vm.toggleMute()
        assertFalse(engine.isMuted.value)

        vm.toggleTorch()
        assertTrue(vm.state.value.camera.torchOn)
        vm.switchCamera()
        assertFalse(vm.state.value.camera.torchAvailable)

        vm.toggleRecording()
        assertFalse("no recording while idle", vm.state.value.recording)
        vm.onStartClicked(granted)
        vm.toggleRecording()
        assertTrue(vm.state.value.recording)
        vm.toggleRecording()
        assertFalse(vm.state.value.recording)
    }

    @Test
    fun pinchAccumulatesAndStaysInRange() = test {
        val vm = viewModel()
        vm.onPinch(2f)
        assertTrue("no zoom range before the camera is open", engine.zoomRequests.isEmpty())

        engine.startPreview(validSettings)
        vm.onPinch(2f)
        vm.onPinch(2f)
        vm.onPinch(4f)
        assertEquals(listOf(2f, 4f, 8f), engine.zoomRequests)
        vm.onPinch(0.01f)
        assertEquals(1f, vm.state.value.camera.zoomRatio, 0f)
        vm.onPinch(3f)
        vm.resetZoom()
        assertEquals(1f, engine.zoomRequests.last(), 0f)
    }

    @Test
    fun focusOnlyWhenTheCameraCanFocus() = test {
        val vm = viewModel()
        vm.focusAt(NormalizedPoint(0.2f, 0.8f))
        assertTrue(engine.focusPoints.isEmpty())
        engine.startPreview(validSettings)
        vm.focusAt(NormalizedPoint(0.2f, 0.8f))
        assertEquals(listOf(0.2f to 0.8f), engine.focusPoints)
    }

    @Test
    fun leavingTheForegroundReleasesSurfaceThenPreview() = test {
        val vm = viewModel()
        vm.startPreview(validSettings)
        vm.leaveForeground()
        assertEquals(listOf(validSettings), engine.previewStartedWith)
        assertNull(engine.surfaces.single())
        assertEquals(1, engine.stopPreviewCount)
        assertFalse(vm.state.value.camera.isOpen)
    }

    @Test
    fun simulatedEngineGoesLiveAndProducesStatsAndLevels() = test {
        val simulated = FakeStreamingEngine(scope = backgroundScope)
        val vm = CameraViewModel(simulated, profiles, 34) { now }
        backgroundScope.launch { vm.state.collect { } }
        vm.onStartClicked(granted)
        assertEquals(StatusUi.Connecting, vm.state.value.status)
        advanceTimeBy(3_000)
        assertTrue(vm.state.value.status is StatusUi.Live)
        assertTrue(vm.stats.value.durationMs >= 2_000)
        assertTrue(vm.audioLevel.value.rmsDb > -90f)
        assertEquals(validSettings.video.bitrateBps, vm.stats.value.videoTargetBitrateBps)

        simulated.connectFailure = StreamError.ConnectionTimeout
        vm.onStopClicked()
        vm.onStartClicked(granted)
        advanceTimeBy(1_000)
        assertEquals(StreamState.Error(StreamError.ConnectionTimeout), simulated.state.value)
    }

    // Server chip and picker

    private val twoServers = FakeProfileStore.of(
        ServerProfile("a", "Studio", validSettings),
        ServerProfile("b", "Field", validSettings.copy(srt = validSettings.srt.copy(host = "field.example.com", port = 7001))),
        ServerProfile("c", "Laptop", validSettings.copy(srt = validSettings.srt.copy(mode = SrtMode.LISTENER))),
        activeId = "a",
    )

    private fun TestScope.pickerViewModel(): CameraViewModel =
        CameraViewModel(engine, twoServers, 34) { now }.also { vm -> backgroundScope.launch { vm.state.collect { } } }

    @Test
    fun chipShowsTheActiveServerAndTheSheetListsAllInOrder() = test {
        val vm = pickerViewModel()
        assertEquals("Studio", vm.state.value.activeServer?.name)
        assertEquals(listOf("Studio", "Field", "Laptop"), vm.state.value.servers.map { it.name })
        assertEquals(listOf(true, false, false), vm.state.value.servers.map { it.active })
        assertTrue(vm.state.value.serverPickerEnabled)

        vm.openServerSheet()
        assertTrue(vm.state.value.serverSheetOpen)
        vm.closeServerSheet()
        assertFalse(vm.state.value.serverSheetOpen)
    }

    @Test
    fun choosingAServerMakesItActiveAndStartUsesIt() = test {
        val vm = pickerViewModel()
        vm.openServerSheet()
        vm.selectServer("b")
        assertFalse(vm.state.value.serverSheetOpen)
        assertEquals("b", twoServers.current.activeId)
        assertEquals("Field", vm.state.value.activeServer?.name)

        vm.onStartClicked(granted)
        assertEquals("field.example.com", engine.startedWith.single().srt.host)
    }

    @Test
    fun chipIsDisabledAndTheSheetCannotOpenWhileStreaming() = test {
        val vm = pickerViewModel()
        vm.onStartClicked(granted)
        assertFalse(vm.state.value.serverPickerEnabled)

        vm.openServerSheet()
        assertFalse(vm.state.value.serverSheetOpen)
        vm.selectServer("b")
        assertEquals("a", twoServers.current.activeId)
        assertTrue(twoServers.selects.isEmpty())

        vm.onStopClicked()
        assertTrue(vm.state.value.serverPickerEnabled)
    }

    @Test
    fun anOpenSheetClosesWhenAStreamStarts() = test {
        val vm = pickerViewModel()
        vm.openServerSheet()
        engine.start(validSettings)
        assertFalse(vm.state.value.serverSheetOpen)
        engine.stop()
        assertFalse("it does not pop up again", vm.state.value.serverSheetOpen)
    }
}
