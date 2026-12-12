package app.srtstreamer.media.audio

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioRecord
import android.os.Build
import android.os.Handler
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import app.srtstreamer.core.model.AudioInput
import app.srtstreamer.core.model.StreamEvent

/**
 * Input routing for one capture session: follows device changes, applies the preferred device to
 * the live [AudioRecord], and brings the Bluetooth audio link up and down.
 *
 * The recorder is always opened at the stream's sample rate and channel count, whatever the
 * device; the platform converts (a Bluetooth SCO microphone is 8 or 16 kHz mono and is resampled
 * and duplicated to both channels by the audio server). That is what lets every route change
 * here, including a fallback, happen on the running recorder with `setPreferredDevice`.
 *
 * Device and Bluetooth callbacks arrive on [handler]; [attachRecord] and [detachRecord] come from
 * the capture thread. Everything is serialized on this object's monitor.
 */
internal class AudioRouting(
    private val context: Context,
    private val audioManager: AudioManager,
    private val handler: Handler,
    initialInput: AudioInput,
    private val emit: (StreamEvent) -> Unit,
) {
    private enum class Link { OFF, PENDING, ON }

    private val router = AudioInputRouter(initialInput)
    private var record: AudioRecord? = null
    private var devices: Array<AudioDeviceInfo> = emptyArray()
    private var preferredDeviceId: Int? = null
    private var started = false

    private var link = Link.OFF
    private var communicationDeviceId: Int? = null
    private var scoStarted = false
    private var scoReceiverRegistered = false

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) = onDevicesChanged()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) = onDevicesChanged()
    }

    private val scoReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val state = intent?.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, AudioManager.SCO_AUDIO_STATE_ERROR)
            onScoState(state ?: return)
        }
    }

    private val scoTimeout = Runnable { onScoTimeout() }

    /** Resolves the initial route and starts following device changes. Makes binder calls. */
    @Synchronized
    fun start() {
        if (started) return
        started = true
        reroute()
        audioManager.registerAudioDeviceCallback(deviceCallback, handler)
    }

    /** Stops following devices and undoes everything Bluetooth. */
    @Synchronized
    fun stop() {
        if (!started) return
        started = false
        try {
            audioManager.unregisterAudioDeviceCallback(deviceCallback)
        } catch (e: RuntimeException) {
            Log.w(TAG, "unregisterAudioDeviceCallback failed", e)
        }
        tearDownBluetooth()
        record = null
    }

    /** A new recorder is up: route it. */
    @Synchronized
    fun attachRecord(record: AudioRecord) {
        this.record = record
        applyPreferredDevice()
    }

    @Synchronized
    fun detachRecord() {
        record = null
    }

    /** User asked for another input while running. Returns at once; the work runs on [handler]. */
    fun requestInput(input: AudioInput) {
        handler.post {
            synchronized(this) {
                if (!started) return@post
                router.request(input)
                reroute()
            }
        }
    }

    @Synchronized
    private fun onDevicesChanged() {
        if (started) reroute()
    }

    private fun reroute() {
        devices = try {
            audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
        } catch (e: RuntimeException) {
            Log.w(TAG, "getDevices failed", e)
            emptyArray()
        }
        val list = devices.map { AudioInputDevice(it.id, it.type) }
        val permitted = bluetoothPermitted()
        var selection = router.route(list, permitted)

        if (selection.input == AudioInput.BLUETOOTH) {
            val device = devices.firstOrNull { it.id == selection.deviceId }
            when (if (device != null) bringUpBluetooth(device) else Link.OFF) {
                Link.ON -> Unit
                Link.PENDING -> {
                    // SCO is connecting. Capture from the built-in mic until it is up; the
                    // outcome (connected, failed, timed out) comes back through onScoState.
                    preferredDeviceId = AudioInputSelector.select(AudioInput.BUILT_IN, list).deviceId
                    applyPreferredDevice()
                    return
                }
                Link.OFF -> {
                    tearDownBluetooth()
                    router.bluetoothFailed()
                    selection = router.route(list, permitted)
                }
            }
        } else {
            tearDownBluetooth()
        }

        preferredDeviceId = selection.deviceId
        applyPreferredDevice()
        router.report(selection.input)?.let(emit)
    }

    private fun applyPreferredDevice() {
        val record = record ?: return
        val id = preferredDeviceId
        val device = if (id != null) devices.firstOrNull { it.id == id } else null
        try {
            // null hands routing back to the platform default.
            record.setPreferredDevice(device)
        } catch (e: RuntimeException) {
            Log.w(TAG, "setPreferredDevice failed", e)
        }
    }

    private fun bluetoothPermitted(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    // --- Bluetooth audio link ---------------------------------------------------------------

    private fun bringUpBluetooth(device: AudioDeviceInfo): Link {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (link == Link.ON && communicationDeviceId == device.id) return Link.ON
                if (!Api31.setCommunicationDevice(audioManager, device)) return Link.OFF
                communicationDeviceId = device.id
                link = Link.ON
                return Link.ON
            }
            return bringUpLegacySco()
        } catch (e: RuntimeException) {
            // SecurityException when BLUETOOTH_CONNECT is revoked under us, or a vendor quirk.
            Log.w(TAG, "Bluetooth audio link could not be started", e)
            return Link.OFF
        }
    }

    @Suppress("DEPRECATION")
    private fun bringUpLegacySco(): Link {
        if (link != Link.OFF) return link
        if (!audioManager.isBluetoothScoAvailableOffCall) return Link.OFF
        if (!scoReceiverRegistered) {
            // Sticky broadcast: the current state is delivered right after registration.
            ContextCompat.registerReceiver(
                context,
                scoReceiver,
                IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED),
                null,
                handler,
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            scoReceiverRegistered = true
        }
        audioManager.startBluetoothSco()
        scoStarted = true
        if (audioManager.isBluetoothScoOn) {
            link = Link.ON
        } else {
            link = Link.PENDING
            handler.postDelayed(scoTimeout, SCO_CONNECT_TIMEOUT_MS)
        }
        return link
    }

    @Suppress("DEPRECATION")
    private fun tearDownBluetooth() {
        handler.removeCallbacks(scoTimeout)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (communicationDeviceId != null) Api31.clearCommunicationDevice(audioManager)
            } else if (scoStarted) {
                audioManager.stopBluetoothSco()
            }
        } catch (e: RuntimeException) {
            Log.w(TAG, "Bluetooth audio link could not be stopped", e)
        }
        if (scoReceiverRegistered) {
            try {
                context.unregisterReceiver(scoReceiver)
            } catch (e: RuntimeException) {
                Log.w(TAG, "unregisterReceiver failed", e)
            }
            scoReceiverRegistered = false
        }
        communicationDeviceId = null
        scoStarted = false
        link = Link.OFF
    }

    @Synchronized
    private fun onScoState(state: Int) {
        if (!started || !scoStarted) return
        when (state) {
            AudioManager.SCO_AUDIO_STATE_CONNECTED -> if (link != Link.ON) {
                handler.removeCallbacks(scoTimeout)
                link = Link.ON
                reroute()
            }
            // While still connecting, DISCONNECTED is just the sticky initial state and ERROR may
            // be stale too; the timeout covers a link that never comes up.
            AudioManager.SCO_AUDIO_STATE_DISCONNECTED, AudioManager.SCO_AUDIO_STATE_ERROR ->
                if (link == Link.ON) bluetoothLost()
        }
    }

    @Synchronized
    private fun onScoTimeout() {
        if (started && link == Link.PENDING) bluetoothLost()
    }

    private fun bluetoothLost() {
        tearDownBluetooth()
        router.bluetoothFailed()
        reroute()
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private object Api31 {
        /**
         * [input] is the headset's microphone; the communication device API wants the headset's
         * output side, so look that up by type and, where there are several, by address.
         */
        fun setCommunicationDevice(audioManager: AudioManager, input: AudioDeviceInfo): Boolean {
            val candidates = audioManager.availableCommunicationDevices.filter { it.type == input.type }
            val device = candidates.firstOrNull { it.address == input.address } ?: candidates.firstOrNull()
            return device != null && audioManager.setCommunicationDevice(device)
        }

        fun clearCommunicationDevice(audioManager: AudioManager) = audioManager.clearCommunicationDevice()
    }

    companion object {
        private const val TAG = "AudioRouting"
        const val SCO_CONNECT_TIMEOUT_MS = 6_000L
    }
}
