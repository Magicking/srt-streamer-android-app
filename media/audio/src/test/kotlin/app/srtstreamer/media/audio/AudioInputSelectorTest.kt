package app.srtstreamer.media.audio

import app.srtstreamer.core.model.AudioInput
import app.srtstreamer.core.model.StreamEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AudioInputSelectorTest {
    private val mic = AudioInputDevice(1, AudioInputSelector.TYPE_BUILTIN_MIC)
    private val backMic = AudioInputDevice(2, AudioInputSelector.TYPE_BUILTIN_MIC)
    private val wired = AudioInputDevice(10, AudioInputSelector.TYPE_WIRED_HEADSET)
    private val usb = AudioInputDevice(11, AudioInputSelector.TYPE_USB_HEADSET)
    private val sco = AudioInputDevice(20, AudioInputSelector.TYPE_BLUETOOTH_SCO)
    private val ble = AudioInputDevice(21, AudioInputSelector.TYPE_BLE_HEADSET)
    private val telephony = AudioInputDevice(30, 18) // TYPE_TELEPHONY
    private val fm = AudioInputDevice(31, 16) // TYPE_FM_TUNER

    @Test
    fun classify() {
        assertEquals(AudioInput.BUILT_IN, AudioInputSelector.classify(mic.type))
        assertEquals(AudioInput.WIRED_OR_USB, AudioInputSelector.classify(wired.type))
        assertEquals(AudioInput.WIRED_OR_USB, AudioInputSelector.classify(usb.type))
        assertEquals(AudioInput.WIRED_OR_USB, AudioInputSelector.classify(AudioInputSelector.TYPE_USB_DEVICE))
        assertEquals(AudioInput.BLUETOOTH, AudioInputSelector.classify(sco.type))
        assertEquals(AudioInput.BLUETOOTH, AudioInputSelector.classify(ble.type))
        assertNull(AudioInputSelector.classify(telephony.type))
        assertNull(AudioInputSelector.classify(fm.type))
    }

    @Test
    fun available() {
        assertEquals(emptySet<AudioInput>(), AudioInputSelector.available(emptyList()))
        assertEquals(setOf(AudioInput.BUILT_IN), AudioInputSelector.available(listOf(mic, backMic, telephony)))
        assertEquals(
            setOf(AudioInput.BUILT_IN, AudioInput.WIRED_OR_USB, AudioInput.BLUETOOTH),
            AudioInputSelector.available(listOf(sco, usb, mic)),
        )
        assertEquals(setOf(AudioInput.BLUETOOTH), AudioInputSelector.available(listOf(ble)))
    }

    @Test
    fun builtInAloneIsLeftToThePlatform() {
        assertEquals(
            AudioInputSelection(AudioInput.BUILT_IN, null, fellBack = false),
            AudioInputSelector.select(AudioInput.BUILT_IN, listOf(mic, backMic, telephony)),
        )
    }

    @Test
    fun builtInIsPinnedWhenAHeadsetIsPresent() {
        assertEquals(
            AudioInputSelection(AudioInput.BUILT_IN, mic.id, fellBack = false),
            AudioInputSelector.select(AudioInput.BUILT_IN, listOf(wired, mic, backMic)),
        )
    }

    @Test
    fun wiredPrefersUsbHeadset() {
        assertEquals(
            AudioInputSelection(AudioInput.WIRED_OR_USB, usb.id, fellBack = false),
            AudioInputSelector.select(AudioInput.WIRED_OR_USB, listOf(mic, wired, usb)),
        )
        assertEquals(
            AudioInputSelection(AudioInput.WIRED_OR_USB, wired.id, fellBack = false),
            AudioInputSelector.select(AudioInput.WIRED_OR_USB, listOf(mic, wired)),
        )
    }

    @Test
    fun missingWiredFallsBackToBuiltIn() {
        assertEquals(
            AudioInputSelection(AudioInput.BUILT_IN, null, fellBack = true),
            AudioInputSelector.select(AudioInput.WIRED_OR_USB, listOf(mic)),
        )
        // With a Bluetooth headset around, the built-in mic has to be pinned.
        assertEquals(
            AudioInputSelection(AudioInput.BUILT_IN, mic.id, fellBack = true),
            AudioInputSelector.select(AudioInput.WIRED_OR_USB, listOf(mic, sco)),
        )
    }

    @Test
    fun bluetoothSelectedWhenPresentAndPermitted() {
        assertEquals(
            AudioInputSelection(AudioInput.BLUETOOTH, sco.id, fellBack = false),
            AudioInputSelector.select(AudioInput.BLUETOOTH, listOf(mic, ble, sco)),
        )
        assertEquals(
            AudioInputSelection(AudioInput.BLUETOOTH, ble.id, fellBack = false),
            AudioInputSelector.select(AudioInput.BLUETOOTH, listOf(mic, ble)),
        )
    }

    @Test
    fun bluetoothWithoutPermissionFallsBack() {
        assertEquals(
            AudioInputSelection(AudioInput.BUILT_IN, mic.id, fellBack = true),
            AudioInputSelector.select(AudioInput.BLUETOOTH, listOf(mic, sco), bluetoothPermitted = false),
        )
    }

    @Test
    fun noDevicesAtAllStillAnswersBuiltIn() {
        assertEquals(
            AudioInputSelection(AudioInput.BUILT_IN, null, fellBack = true),
            AudioInputSelector.select(AudioInput.BLUETOOTH, emptyList()),
        )
    }

    // --- AudioInputRouter ---

    @Test
    fun routerReportsNothingWhenTheRequestedInputIsThere() {
        val router = AudioInputRouter(AudioInput.WIRED_OR_USB)
        val selection = router.route(listOf(mic, wired), bluetoothPermitted = true)
        assertEquals(AudioInput.WIRED_OR_USB, selection.input)
        assertNull(router.report(selection.input))
    }

    @Test
    fun routerFallsBackAtStartWhenInputIsMissing() {
        val router = AudioInputRouter(AudioInput.WIRED_OR_USB)
        val selection = router.route(listOf(mic), bluetoothPermitted = true)
        assertEquals(AudioInputSelection(AudioInput.BUILT_IN, null, fellBack = true), selection)
        assertEquals(StreamEvent.AudioInputChanged(AudioInput.BUILT_IN, fellBack = true), router.report(selection.input))
        // Reported once.
        assertNull(router.report(router.route(listOf(mic), true).input))
    }

    @Test
    fun routerFallsBackWhenHeadsetIsUnpluggedAndDoesNotSwitchBack() {
        val router = AudioInputRouter(AudioInput.WIRED_OR_USB)
        assertNull(router.report(router.route(listOf(mic, wired), true).input))

        val unplugged = router.route(listOf(mic), true)
        assertEquals(AudioInput.BUILT_IN, unplugged.input)
        assertEquals(true, unplugged.fellBack)
        assertEquals(StreamEvent.AudioInputChanged(AudioInput.BUILT_IN, fellBack = true), router.report(unplugged.input))

        val replugged = router.route(listOf(mic, wired), true)
        assertEquals(AudioInputSelection(AudioInput.BUILT_IN, mic.id, fellBack = true), replugged)
        assertNull(router.report(replugged.input))
        assertEquals(AudioInput.WIRED_OR_USB, router.requested)
        assertEquals(AudioInput.BUILT_IN, router.target)
    }

    @Test
    fun routerSwitchesBackOnExplicitRequest() {
        val router = AudioInputRouter(AudioInput.WIRED_OR_USB)
        router.report(router.route(listOf(mic), true).input)
        router.request(AudioInput.WIRED_OR_USB)
        val selection = router.route(listOf(mic, wired), true)
        assertEquals(AudioInputSelection(AudioInput.WIRED_OR_USB, wired.id, fellBack = false), selection)
        assertEquals(StreamEvent.AudioInputChanged(AudioInput.WIRED_OR_USB, fellBack = false), router.report(selection.input))
    }

    @Test
    fun routerAnswersARequestThatCannotBeMetEvenIfNothingChanges() {
        val router = AudioInputRouter(AudioInput.BUILT_IN)
        assertNull(router.report(router.route(listOf(mic), true).input))
        router.request(AudioInput.BLUETOOTH)
        val selection = router.route(listOf(mic), true)
        assertEquals(AudioInput.BUILT_IN, selection.input)
        assertEquals(StreamEvent.AudioInputChanged(AudioInput.BUILT_IN, fellBack = true), router.report(selection.input))
    }

    @Test
    fun routerBluetoothLinkFailureFallsBackAndSticks() {
        val router = AudioInputRouter(AudioInput.BLUETOOTH)
        val devices = listOf(mic, sco)
        assertEquals(AudioInput.BLUETOOTH, router.route(devices, true).input)
        router.bluetoothFailed()
        val selection = router.route(devices, true)
        assertEquals(AudioInputSelection(AudioInput.BUILT_IN, mic.id, fellBack = true), selection)
        assertEquals(StreamEvent.AudioInputChanged(AudioInput.BUILT_IN, fellBack = true), router.report(selection.input))
    }

    @Test
    fun routerBluetoothWithoutPermissionFallsBack() {
        val router = AudioInputRouter(AudioInput.BLUETOOTH)
        val selection = router.route(listOf(mic, sco), bluetoothPermitted = false)
        assertEquals(AudioInput.BUILT_IN, selection.input)
        assertEquals(true, selection.fellBack)
        // Granting the permission later does not switch a live stream on its own.
        assertEquals(AudioInput.BUILT_IN, router.route(listOf(mic, sco), bluetoothPermitted = true).input)
    }

    @Test
    fun routerUserSwitchToBuiltInIsNotAFallback() {
        val router = AudioInputRouter(AudioInput.WIRED_OR_USB)
        router.report(router.route(listOf(mic, wired), true).input)
        router.request(AudioInput.BUILT_IN)
        val selection = router.route(listOf(mic, wired), true)
        assertEquals(AudioInputSelection(AudioInput.BUILT_IN, mic.id, fellBack = false), selection)
        assertEquals(StreamEvent.AudioInputChanged(AudioInput.BUILT_IN, fellBack = false), router.report(selection.input))
    }
}
