package app.srtstreamer

import app.srtstreamer.core.model.AudioInput
import app.srtstreamer.core.model.SettingsProblem
import app.srtstreamer.core.model.SrtMode
import app.srtstreamer.ui.camera.StartDecision
import app.srtstreamer.ui.camera.decideStart
import app.srtstreamer.ui.permissions.AppPermission.BLUETOOTH
import app.srtstreamer.ui.permissions.AppPermission.CAMERA
import app.srtstreamer.ui.permissions.AppPermission.MICROPHONE
import app.srtstreamer.ui.permissions.AppPermission.NOTIFICATIONS
import app.srtstreamer.ui.permissions.PermissionStatus
import app.srtstreamer.ui.permissions.isRuntimeOn
import app.srtstreamer.ui.permissions.optionalStartPermissions
import app.srtstreamer.ui.permissions.requiredPermissions
import app.srtstreamer.ui.permissions.statusAfterRequest
import app.srtstreamer.ui.permissions.statusOnRefresh
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PermissionLogicTest {
    @Test
    fun audioOnlyNeedsOnlyTheMicrophone() {
        assertEquals(setOf(MICROPHONE), requiredPermissions(audioOnly = true))
        assertEquals(setOf(CAMERA, MICROPHONE), requiredPermissions(audioOnly = false))
    }

    @Test
    fun runtimePermissionsDependOnApiLevel() {
        assertTrue(CAMERA.isRuntimeOn(26))
        assertFalse(BLUETOOTH.isRuntimeOn(30))
        assertTrue(BLUETOOTH.isRuntimeOn(31))
        assertFalse(NOTIFICATIONS.isRuntimeOn(32))
        assertTrue(NOTIFICATIONS.isRuntimeOn(33))
    }

    @Test
    fun optionalPermissionsFollowApiLevelAndInput() {
        val bluetooth = validSettings.copy(audio = validSettings.audio.copy(input = AudioInput.BLUETOOTH))
        assertEquals(emptySet<Any>(), optionalStartPermissions(bluetooth, sdkInt = 30))
        assertEquals(setOf(BLUETOOTH), optionalStartPermissions(bluetooth, sdkInt = 31))
        assertEquals(setOf(NOTIFICATIONS, BLUETOOTH), optionalStartPermissions(bluetooth, sdkInt = 34))
        assertEquals(setOf(NOTIFICATIONS), optionalStartPermissions(validSettings, sdkInt = 34))
    }

    @Test
    fun requestOutcomes() {
        assertEquals(PermissionStatus.GRANTED, statusAfterRequest(granted = true, rationaleBefore = false, rationaleAfter = false, elapsedMs = 2_000))
        // First denial: the system now wants a rationale.
        assertEquals(PermissionStatus.RATIONALE, statusAfterRequest(false, rationaleBefore = false, rationaleAfter = true, elapsedMs = 2_000))
        // Second denial: the rationale flag drops, the dialog will not come back.
        assertEquals(PermissionStatus.BLOCKED, statusAfterRequest(false, rationaleBefore = true, rationaleAfter = false, elapsedMs = 2_000))
        // Already denied for good: answered without a dialog.
        assertEquals(PermissionStatus.BLOCKED, statusAfterRequest(false, rationaleBefore = false, rationaleAfter = false, elapsedMs = 40))
        // Dialog shown and dismissed without an answer.
        assertEquals(PermissionStatus.REQUESTABLE, statusAfterRequest(false, rationaleBefore = false, rationaleAfter = false, elapsedMs = 2_000))
    }

    @Test
    fun refreshKeepsABlockUntilTheGrantAppears() {
        assertEquals(PermissionStatus.BLOCKED, statusOnRefresh(granted = false, rationale = false, previous = PermissionStatus.BLOCKED))
        assertEquals(PermissionStatus.GRANTED, statusOnRefresh(granted = true, rationale = false, previous = PermissionStatus.BLOCKED))
        assertEquals(PermissionStatus.REQUESTABLE, statusOnRefresh(granted = false, rationale = false, previous = null))
        assertEquals(PermissionStatus.RATIONALE, statusOnRefresh(granted = false, rationale = true, previous = PermissionStatus.REQUESTABLE))
        assertEquals(PermissionStatus.REQUESTABLE, statusOnRefresh(granted = false, rationale = false, previous = PermissionStatus.GRANTED))
    }
}

class StartDecisionTest {
    private val all = setOf(CAMERA, MICROPHONE, NOTIFICATIONS, BLUETOOTH)

    @Test
    fun invalidSettingsWinOverEverything() {
        val settings = validSettings.copy(srt = validSettings.srt.copy(host = "", port = 0))
        assertEquals(
            StartDecision.Invalid(listOf(SettingsProblem.HOST_EMPTY, SettingsProblem.PORT_OUT_OF_RANGE)),
            decideStart(settings, granted = emptySet(), sdkInt = 34, alreadyAsked = emptySet()),
        )
    }

    @Test
    fun listenerDoesNotNeedAHost() {
        val settings = validSettings.copy(srt = validSettings.srt.copy(host = "", mode = SrtMode.LISTENER))
        assertEquals(StartDecision.Start, decideStart(settings, all, 34, emptySet()))
    }

    @Test
    fun everythingGrantedStarts() = assertEquals(StartDecision.Start, decideStart(validSettings, all, 34, emptySet()))

    @Test
    fun missingRequiredPermissionsAreRequestedWithTheOptionalOnes() {
        assertEquals(
            StartDecision.Request(setOf(CAMERA, MICROPHONE, NOTIFICATIONS)),
            decideStart(validSettings, emptySet(), 34, emptySet()),
        )
        assertEquals(StartDecision.Request(setOf(MICROPHONE)), decideStart(validSettings, setOf(CAMERA), 30, emptySet()))
    }

    @Test
    fun audioOnlyDoesNotAskForTheCamera() {
        val settings = validSettings.copy(audioOnly = true)
        assertEquals(StartDecision.Request(setOf(MICROPHONE)), decideStart(settings, emptySet(), 30, emptySet()))
        assertEquals(StartDecision.Start, decideStart(settings, setOf(MICROPHONE), 30, emptySet()))
    }

    @Test
    fun notificationsAreAskedOnceAndNeverBlock() {
        val granted = setOf(CAMERA, MICROPHONE)
        assertEquals(StartDecision.Request(setOf(NOTIFICATIONS)), decideStart(validSettings, granted, 33, emptySet()))
        assertEquals(StartDecision.Start, decideStart(validSettings, granted, 33, alreadyAsked = setOf(NOTIFICATIONS)))
        assertEquals(StartDecision.Start, decideStart(validSettings, granted, 32, emptySet()))
    }

    @Test
    fun bluetoothIsAskedOnlyForTheBluetoothInput() {
        val granted = setOf(CAMERA, MICROPHONE, NOTIFICATIONS)
        val bluetooth = validSettings.copy(audio = validSettings.audio.copy(input = AudioInput.BLUETOOTH))
        assertEquals(StartDecision.Start, decideStart(validSettings, granted, 34, emptySet()))
        assertEquals(StartDecision.Request(setOf(BLUETOOTH)), decideStart(bluetooth, granted, 34, emptySet()))
        assertEquals(StartDecision.Start, decideStart(bluetooth, granted, 34, setOf(BLUETOOTH)))
        assertEquals(StartDecision.Start, decideStart(bluetooth, granted, 30, emptySet()))
    }

    @Test
    fun refusedRequiredPermissionBlocksTheStart() {
        assertEquals(
            StartDecision.Blocked(setOf(CAMERA)),
            decideStart(validSettings, setOf(MICROPHONE), 34, alreadyAsked = setOf(CAMERA, MICROPHONE, NOTIFICATIONS)),
        )
    }
}
