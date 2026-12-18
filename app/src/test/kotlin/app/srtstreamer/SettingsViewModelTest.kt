package app.srtstreamer

import app.srtstreamer.core.model.AppSettings
import app.srtstreamer.core.model.AudioInput
import app.srtstreamer.core.model.OrientationLock
import app.srtstreamer.core.model.Resolution
import app.srtstreamer.core.model.SettingsProblem
import app.srtstreamer.core.model.SrtKeyLength
import app.srtstreamer.core.model.SrtMode
import app.srtstreamer.core.settings.RenameResult
import app.srtstreamer.core.settings.ServerProfile
import app.srtstreamer.data.ProfileStore
import app.srtstreamer.fake.FakeStreamingEngine
import app.srtstreamer.media.camera.LensFacing
import app.srtstreamer.ui.SettingsField
import app.srtstreamer.ui.settings.BandwidthUnit
import app.srtstreamer.ui.settings.FieldError
import app.srtstreamer.ui.settings.SettingsUiState
import app.srtstreamer.ui.settings.SettingsViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsViewModelTest {
    @get:Rule
    val mainRule = MainDispatcherRule()

    private val engine = FakeStreamingEngine()
    private val profiles = FakeProfileStore()

    private fun TestScope.viewModel(profileId: String = "default"): SettingsViewModel =
        SettingsViewModel(engine, profiles, profileId, saveScope = backgroundScope, ioDispatcher = mainRule.dispatcher).also { vm ->
            backgroundScope.launch { vm.state.collect { } }
        }

    private fun test(body: suspend TestScope.() -> Unit) = runTest(mainRule.dispatcher) { body() }

    private val SettingsViewModel.ui: SettingsUiState get() = state.value!!
    private val stored: AppSettings get() = profiles.settingsOf("default")

    @Test
    fun loadsStoredSettingsIntoTheDraft() = test {
        val vm = viewModel()
        assertEquals(validSettings, vm.ui.settings)
        assertEquals("receiver.example.com", vm.ui.draft.host)
        assertEquals("9000", vm.ui.draft.port)
        assertEquals("4000", vm.ui.draft.videoBitrateKbps)
        assertEquals("0", vm.ui.draft.maxBandwidth)
        assertTrue(vm.ui.errors.isEmpty())
        assertFalse(vm.ui.streamActive)
        assertTrue(profiles.updates.isEmpty())
    }

    @Test
    fun codecChoiceIsSavedAndDeviceCodecsAreReported() = test {
        val vm = viewModel()
        // The fake engine reports the default: H.264 only.
        assertEquals(setOf(app.srtstreamer.core.model.VideoCodec.H264), vm.ui.videoCodecs)
        vm.setVideoCodec(app.srtstreamer.core.model.VideoCodec.H265)
        assertEquals(app.srtstreamer.core.model.VideoCodec.H265, stored.video.codec)
        assertEquals(app.srtstreamer.core.model.VideoCodec.H265, vm.ui.settings.video.codec)
    }

    @Test
    fun validTextIsSavedAsItIsTyped() = test {
        val vm = viewModel()
        vm.onTextChange(SettingsField.PORT, "7001")
        vm.onTextChange(SettingsField.HOST, "10.0.0.2")
        vm.onTextChange(SettingsField.LATENCY, "300")
        vm.onTextChange(SettingsField.VIDEO_BITRATE, "6000")
        vm.onTextChange(SettingsField.KEYFRAME_INTERVAL, "4")
        vm.onTextChange(SettingsField.STREAM_ID, "cam1")
        vm.onTextChange(SettingsField.PASSPHRASE, "sixteen-chars-ok")
        assertEquals(7001, stored.srt.port)
        assertEquals("10.0.0.2", stored.srt.host)
        assertEquals(300, stored.srt.latencyMs)
        assertEquals(6_000_000, stored.video.bitrateBps)
        assertEquals(4, stored.video.keyframeIntervalSec)
        assertEquals("cam1", stored.srt.streamId)
        assertEquals("sixteen-chars-ok", stored.srt.passphrase)
        assertTrue(vm.ui.unsaved.isEmpty())
    }

    @Test
    fun invalidTextIsNotSavedAndIsFlagged() = test {
        val vm = viewModel()
        vm.onTextChange(SettingsField.PORT, "70000")
        assertEquals(9000, stored.srt.port)
        assertEquals("70000", vm.ui.draft.port)
        assertEquals(FieldError.Invalid(SettingsProblem.PORT_OUT_OF_RANGE), vm.ui.errors[SettingsField.PORT])
        assertEquals(setOf(SettingsField.PORT), vm.ui.unsaved)

        vm.onTextChange(SettingsField.PORT, "")
        assertEquals(FieldError.NotANumber, vm.ui.errors[SettingsField.PORT])
        assertEquals(9000, stored.srt.port)

        vm.onTextChange(SettingsField.PORT, "7000")
        assertEquals(7000, stored.srt.port)
        assertTrue(vm.ui.errors.isEmpty())
        assertTrue(vm.ui.unsaved.isEmpty())
    }

    @Test
    fun aFieldInErrorDoesNotHoldBackOtherFields() = test {
        val vm = viewModel()
        vm.onTextChange(SettingsField.PASSPHRASE, "short")
        vm.onTextChange(SettingsField.LATENCY, "500")
        assertEquals("", stored.srt.passphrase)
        assertEquals(500, stored.srt.latencyMs)
        assertEquals(setOf(SettingsField.PASSPHRASE), vm.ui.unsaved)
    }

    @Test
    fun discardRestoresStoredValuesOfUnsavedFieldsOnly() = test {
        val vm = viewModel()
        vm.onTextChange(SettingsField.LATENCY, "500")
        vm.onTextChange(SettingsField.PORT, "0")
        vm.onTextChange(SettingsField.MAX_BANDWIDTH, "abc")
        vm.discardUnsaved()
        assertEquals("9000", vm.ui.draft.port)
        assertEquals("0", vm.ui.draft.maxBandwidth)
        assertEquals("500", vm.ui.draft.latencyMs)
        assertTrue(vm.ui.unsaved.isEmpty())
        assertTrue(vm.ui.errors.isEmpty())
    }

    @Test
    fun bandwidthIsConvertedFromTheChosenUnit() = test {
        val vm = viewModel()
        vm.onTextChange(SettingsField.MAX_BANDWIDTH, "2.5")
        assertEquals(2_500_000L, stored.srt.maxBandwidthBps)
        vm.onBandwidthUnitChange(BandwidthUnit.KBPS)
        assertEquals(2_500L, stored.srt.maxBandwidthBps)
        vm.onTextChange(SettingsField.MAX_BANDWIDTH, "0")
        assertEquals(0L, stored.srt.maxBandwidthBps)
    }

    @Test
    fun listenerModeMakesTheHostOptional() = test {
        val vm = viewModel()
        vm.onTextChange(SettingsField.HOST, "")
        assertEquals("receiver.example.com", stored.srt.host)
        assertNotNull(vm.ui.errors[SettingsField.HOST])

        vm.setMode(SrtMode.LISTENER)
        assertEquals(SrtMode.LISTENER, stored.srt.mode)
        assertNull(vm.ui.errors[SettingsField.HOST])
        // The typed (empty) host becomes valid and is saved with the next edit.
        vm.onTextChange(SettingsField.HOST, "")
        assertEquals("", stored.srt.host)
    }

    @Test
    fun choicesAndSwitchesAreSavedAtOnce() = test {
        val vm = viewModel()
        vm.setKeyLength(SrtKeyLength.AES_256)
        vm.setResolution(Resolution.HD_720)
        vm.setFps(60)
        vm.setAdaptiveBitrate(false)
        vm.setAudioOnly(true)
        vm.setSampleRate(44_100)
        vm.setChannelCount(1)
        vm.setAudioBitrate(96_000)
        vm.setAudioInput(AudioInput.WIRED_OR_USB)
        vm.setNoiseSuppression(true)
        vm.setEchoCancellation(true)
        vm.setAutoGainControl(true)
        vm.setRecordLocally(true)
        vm.setOrientationLock(OrientationLock.LANDSCAPE)

        val s = stored
        assertEquals(SrtKeyLength.AES_256, s.srt.keyLength)
        assertEquals(Resolution.HD_720, s.video.resolution)
        assertEquals(60, s.video.fps)
        assertFalse(s.adaptiveBitrate)
        assertTrue(s.audioOnly)
        assertEquals(44_100, s.audio.sampleRate)
        assertEquals(1, s.audio.channelCount)
        assertEquals(96_000, s.audio.bitrateBps)
        assertEquals(AudioInput.WIRED_OR_USB, s.audio.input)
        assertTrue(s.audio.noiseSuppression && s.audio.echoCancellation && s.audio.autoGainControl)
        assertTrue(s.recordLocally)
        assertEquals(OrientationLock.LANDSCAPE, s.orientationLock)
        assertEquals(s, vm.ui.settings)
        assertTrue("nothing is pushed to an idle engine", engine.liveSettingsApplied.isEmpty())
    }

    @Test
    fun whileLiveOnlyLiveSettingsChangeAndTheyAreAppliedToTheEngine() = test {
        val vm = viewModel()
        engine.start(validSettings)
        engine.goLive()
        assertTrue(vm.ui.streamActive)

        vm.setResolution(Resolution.HD_720)
        vm.setAudioOnly(true)
        vm.setOrientationLock(OrientationLock.PORTRAIT)
        vm.onTextChange(SettingsField.PORT, "7001")
        vm.onBandwidthUnitChange(BandwidthUnit.KBPS)
        assertEquals(validSettings, stored)
        assertEquals("9000", vm.ui.draft.port)
        assertTrue(engine.liveSettingsApplied.isEmpty())

        vm.setAudioInput(AudioInput.BLUETOOTH)
        vm.setNoiseSuppression(true)
        assertEquals(AudioInput.BLUETOOTH, stored.audio.input)
        assertTrue(stored.audio.noiseSuppression)
        assertEquals(2, engine.liveSettingsApplied.size)
        assertEquals(stored, engine.liveSettingsApplied.last())

        engine.stop()
        assertFalse(vm.ui.streamActive)
        vm.setResolution(Resolution.HD_720)
        assertEquals(Resolution.HD_720, stored.video.resolution)
    }

    @Test
    fun cameraCapabilitiesBecomeTheSupportTable() = test {
        val vm = viewModel()
        val support = vm.ui.modeSupport!!
        assertEquals(2, support.lensCount)
        assertEquals(LensFacing.BACK, support.onlyLens(Resolution.UHD_4K, 30))
        assertTrue(support.isSupported(Resolution.FHD_1080, 60))
    }

    @Test
    fun capabilityFailureLeavesEverythingSelectable() = test {
        engine.capabilitiesFailure = IllegalStateException("no camera service")
        val vm = viewModel()
        assertNull(vm.ui.modeSupport)
    }

    @Test
    fun connectedInputsAndEffectsComeFromTheEngine() = test {
        val vm = viewModel()
        assertEquals(setOf(AudioInput.BUILT_IN), vm.ui.connectedInputs)
        engine.availableAudioInputs.value = setOf(AudioInput.BUILT_IN, AudioInput.BLUETOOTH)
        assertEquals(setOf(AudioInput.BUILT_IN, AudioInput.BLUETOOTH), vm.ui.connectedInputs)
        assertFalse(vm.ui.effects.autoGainControl)
        assertTrue(vm.ui.effects.noiseSuppression)
    }

    // Profiles

    private fun twoProfiles(): FakeProfileStore = FakeProfileStore.of(
        ServerProfile("a", "Studio", validSettings),
        ServerProfile("b", "Field", validSettings.copy(srt = validSettings.srt.copy(host = "field.example.com"))),
        activeId = "a",
    )

    private fun TestScope.viewModelOf(store: FakeProfileStore, profileId: String): SettingsViewModel =
        SettingsViewModel(engine, store, profileId, saveScope = backgroundScope, ioDispatcher = mainRule.dispatcher).also { vm ->
            backgroundScope.launch { vm.state.collect { } }
            backgroundScope.launch { vm.profileDeleted.collect { } }
        }

    @Test
    fun editsTheGivenProfileOnly() = test {
        val store = twoProfiles()
        val vm = viewModelOf(store, "b")
        assertEquals("Field", vm.ui.profileName)
        assertEquals("Field", vm.ui.draft.name)
        assertEquals("field.example.com", vm.ui.draft.host)
        assertFalse(vm.ui.isActiveProfile)

        vm.onTextChange(SettingsField.PORT, "7001")
        assertEquals(7001, store.settingsOf("b").srt.port)
        assertEquals(9000, store.settingsOf("a").srt.port)
    }

    @Test
    fun nameIsRenamedThroughTheStore() = test {
        val store = twoProfiles()
        val vm = viewModelOf(store, "b")
        vm.onTextChange(SettingsField.NAME, "Field kit")
        assertEquals("Field kit", store.current.byId("b")!!.name)
        assertEquals("Field kit", vm.ui.profileName)
        assertNull(vm.ui.errors[SettingsField.NAME])
        assertTrue(vm.ui.unsaved.isEmpty())
    }

    @Test
    fun blankNameIsAnUnsavedError() = test {
        val store = twoProfiles()
        val vm = viewModelOf(store, "b")
        vm.onTextChange(SettingsField.NAME, "   ")
        assertEquals("Field", store.current.byId("b")!!.name)
        assertEquals(FieldError.NameBlank, vm.ui.errors[SettingsField.NAME])
        assertEquals(setOf(SettingsField.NAME), vm.ui.unsaved)

        vm.discardUnsaved()
        assertEquals("Field", vm.ui.draft.name)
        assertTrue(vm.ui.unsaved.isEmpty())
    }

    @Test
    fun takenNameIsAnErrorIgnoringCase() = test {
        val store = twoProfiles()
        val vm = viewModelOf(store, "b")
        vm.onTextChange(SettingsField.NAME, "studio")
        assertEquals("Field", store.current.byId("b")!!.name)
        assertEquals(FieldError.NameTaken, vm.ui.errors[SettingsField.NAME])
        assertEquals(setOf(SettingsField.NAME), vm.ui.unsaved)

        vm.onTextChange(SettingsField.NAME, "Studio 2")
        assertEquals("Studio 2", store.current.byId("b")!!.name)
        assertNull(vm.ui.errors[SettingsField.NAME])
    }

    @Test
    fun theStoreRefusingANameIsShownAsTheError() = test {
        val store = twoProfiles()
        // The name is free when typed, but the store refuses it (taken in the meantime).
        val racing = object : ProfileStore by store {
            override suspend fun rename(id: String, name: String) = RenameResult.TAKEN
        }
        val vm = SettingsViewModel(engine, racing, "b", saveScope = backgroundScope, ioDispatcher = mainRule.dispatcher)
        backgroundScope.launch { vm.state.collect { } }
        vm.onTextChange(SettingsField.NAME, "Free name")
        assertEquals(FieldError.NameTaken, vm.ui.errors[SettingsField.NAME])
        assertEquals("Field", store.current.byId("b")!!.name)
    }

    @Test
    fun aNonActiveProfileIsFullyEditableDuringAStream() = test {
        val store = twoProfiles()
        val vm = viewModelOf(store, "b")
        engine.start(validSettings)
        engine.goLive()
        assertTrue(vm.ui.streamActive)
        assertFalse(vm.ui.liveRestricted)

        vm.setResolution(Resolution.HD_720)
        vm.onTextChange(SettingsField.PORT, "7001")
        vm.setAudioInput(AudioInput.WIRED_OR_USB)
        vm.setNoiseSuppression(true)
        val b = store.settingsOf("b")
        assertEquals(Resolution.HD_720, b.video.resolution)
        assertEquals(7001, b.srt.port)
        assertEquals(AudioInput.WIRED_OR_USB, b.audio.input)
        assertTrue(b.audio.noiseSuppression)
        assertTrue("the running stream belongs to another profile", engine.liveSettingsApplied.isEmpty())
        assertEquals(validSettings, store.settingsOf("a"))
    }

    @Test
    fun theActiveProfileIsStillRestrictedDuringAStream() = test {
        val store = twoProfiles()
        val vm = viewModelOf(store, "a")
        engine.start(validSettings)
        engine.goLive()
        assertTrue(vm.ui.liveRestricted)

        vm.setResolution(Resolution.HD_720)
        vm.onTextChange(SettingsField.PORT, "7001")
        assertEquals(validSettings, store.settingsOf("a"))
        assertEquals("9000", vm.ui.draft.port)

        vm.setEchoCancellation(true)
        assertTrue(store.settingsOf("a").audio.echoCancellation)
        assertEquals(listOf(store.settingsOf("a")), engine.liveSettingsApplied)

        // The name is not a stream setting and stays editable.
        vm.onTextChange(SettingsField.NAME, "Main")
        assertEquals("Main", store.current.byId("a")!!.name)
    }

    @Test
    fun becomingActiveDuringTheScreenTurnsTheRestrictionOn() = test {
        val store = twoProfiles()
        val vm = viewModelOf(store, "b")
        store.select("b")
        engine.start(validSettings)
        assertTrue(vm.ui.liveRestricted)
        vm.setFps(60)
        assertEquals(30, store.settingsOf("b").video.fps)
    }

    @Test
    fun deletingTheProfileIsReported() = test {
        val store = twoProfiles()
        val vm = viewModelOf(store, "b")
        assertFalse(vm.profileDeleted.value)
        store.delete("b")
        assertTrue(vm.profileDeleted.value)
    }
}
