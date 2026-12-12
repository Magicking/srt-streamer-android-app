package app.srtstreamer.media.audio

import app.srtstreamer.core.model.AudioInput
import app.srtstreamer.core.model.StreamEvent

/** An input device as the selector sees it: the platform id and the platform device type. */
data class AudioInputDevice(val id: Int, val type: Int)

/**
 * Result of routing a request against the devices present.
 *
 * @param input what capture is routed to.
 * @param deviceId device to pass to `setPreferredDevice`, or null to leave routing to the platform.
 * @param fellBack true when [input] is not what was asked for.
 */
data class AudioInputSelection(val input: AudioInput, val deviceId: Int?, val fellBack: Boolean)

/** Maps platform input devices onto the three inputs the app offers. Pure; no Android types. */
object AudioInputSelector {
    // android.media.AudioDeviceInfo.TYPE_* values, repeated here so this file has no Android
    // dependency at all. Order within each list is preference order.
    const val TYPE_WIRED_HEADSET = 3
    const val TYPE_LINE_ANALOG = 5
    const val TYPE_LINE_DIGITAL = 6
    const val TYPE_BLUETOOTH_SCO = 7
    const val TYPE_USB_DEVICE = 11
    const val TYPE_USB_ACCESSORY = 12
    const val TYPE_BUILTIN_MIC = 15
    const val TYPE_USB_HEADSET = 22
    const val TYPE_BLE_HEADSET = 26

    private val BUILT_IN_TYPES = intArrayOf(TYPE_BUILTIN_MIC)
    private val WIRED_TYPES = intArrayOf(
        TYPE_USB_HEADSET, TYPE_USB_DEVICE, TYPE_WIRED_HEADSET, TYPE_USB_ACCESSORY, TYPE_LINE_ANALOG, TYPE_LINE_DIGITAL,
    )
    private val BLUETOOTH_TYPES = intArrayOf(TYPE_BLUETOOTH_SCO, TYPE_BLE_HEADSET)

    /** The input a platform device type belongs to, or null for types we do not capture from. */
    fun classify(type: Int): AudioInput? = when {
        type in BUILT_IN_TYPES -> AudioInput.BUILT_IN
        type in WIRED_TYPES -> AudioInput.WIRED_OR_USB
        type in BLUETOOTH_TYPES -> AudioInput.BLUETOOTH
        else -> null
    }

    /** Which inputs have at least one device present. */
    fun available(devices: List<AudioInputDevice>): Set<AudioInput> {
        val out = LinkedHashSet<AudioInput>()
        for (input in AudioInput.entries) {
            if (devices.any { classify(it.type) == input }) out.add(input)
        }
        return out
    }

    /** The preferred device for [input], or null when none is present. */
    fun deviceFor(input: AudioInput, devices: List<AudioInputDevice>): AudioInputDevice? {
        val types = when (input) {
            AudioInput.BUILT_IN -> BUILT_IN_TYPES
            AudioInput.WIRED_OR_USB -> WIRED_TYPES
            AudioInput.BLUETOOTH -> BLUETOOTH_TYPES
        }
        for (type in types) devices.firstOrNull { it.type == type }?.let { return it }
        return null
    }

    /**
     * Routes [requested] against [devices]. Falls back to the built-in microphone when the
     * requested input has no device, or is Bluetooth and [bluetoothPermitted] is false.
     *
     * For the built-in microphone the device is pinned only when some external input is present
     * (otherwise the platform would capture from the headset); with nothing external attached the
     * choice of microphone is left to the platform, which picks the one that suits the source.
     */
    fun select(
        requested: AudioInput,
        devices: List<AudioInputDevice>,
        bluetoothPermitted: Boolean = true,
    ): AudioInputSelection {
        if (requested != AudioInput.BUILT_IN) {
            val allowed = requested != AudioInput.BLUETOOTH || bluetoothPermitted
            val device = if (allowed) deviceFor(requested, devices) else null
            if (device != null) return AudioInputSelection(requested, device.id, fellBack = false)
        }
        val externalPresent = devices.any { classify(it.type).let { c -> c != null && c != AudioInput.BUILT_IN } }
        val builtIn = if (externalPresent) deviceFor(AudioInput.BUILT_IN, devices) else null
        return AudioInputSelection(AudioInput.BUILT_IN, builtIn?.id, fellBack = requested != AudioInput.BUILT_IN)
    }
}

/**
 * Routing policy on top of [AudioInputSelector]: remembers what the user asked for, makes a
 * fallback stick, and decides when an [StreamEvent.AudioInputChanged] is due.
 *
 * Once a request has fallen back to the built-in microphone it stays there even if the device
 * comes back: switching input under a live stream changes how the stream sounds, so that is left
 * to the user, who sees the input become available again and can ask for it with [request].
 *
 * Not thread-safe; the caller serializes.
 */
class AudioInputRouter(initial: AudioInput) {
    /** What the user last asked for. */
    var requested: AudioInput = initial
        private set

    /** What routing currently aims at: [requested] until a fallback, then the built-in mic. */
    var target: AudioInput = initial
        private set

    private var reported: AudioInput? = initial

    /** A new user request. The next [report] always produces an event, so the user gets an answer. */
    fun request(input: AudioInput) {
        requested = input
        target = input
        reported = null
    }

    /** Resolves the current target against [devices]. `fellBack` is relative to [requested]. */
    fun route(devices: List<AudioInputDevice>, bluetoothPermitted: Boolean): AudioInputSelection {
        val selection = AudioInputSelector.select(target, devices, bluetoothPermitted)
        target = selection.input
        return selection.copy(fellBack = selection.input != requested)
    }

    /** The Bluetooth audio link could not be brought up or dropped: give up on it. */
    fun bluetoothFailed() {
        if (target == AudioInput.BLUETOOTH) target = AudioInput.BUILT_IN
    }

    /** Call when capture is actually routed to [input]. Returns the event to emit, if any. */
    fun report(input: AudioInput): StreamEvent.AudioInputChanged? {
        if (input == reported) return null
        reported = input
        return StreamEvent.AudioInputChanged(input, fellBack = input != requested)
    }
}
