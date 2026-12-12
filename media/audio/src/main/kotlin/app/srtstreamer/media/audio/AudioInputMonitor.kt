package app.srtstreamer.media.audio

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import app.srtstreamer.core.model.AudioInput
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged

/**
 * Which of the three inputs have a device attached right now. Usable with or without a capture
 * running, so the settings screen can show it.
 *
 * Presence only: a Bluetooth headset is listed even when `BLUETOOTH_CONNECT` has not been granted,
 * so the UI knows there is something to ask the permission for.
 */
class AudioInputMonitor(context: Context) {
    private val audioManager = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    /** One binder call; fine anywhere, but prefer [availableInputs] on the main thread. */
    fun current(): Set<AudioInput> = AudioInputSelector.available(audioManager.inputDevices())

    /**
     * Cold flow: emits the current set on collection, then again whenever it changes. The device
     * callback is registered while the flow is collected and removed when collection ends.
     */
    fun availableInputs(): Flow<Set<AudioInput>> = callbackFlow {
        val callback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                trySend(current())
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                trySend(current())
            }
        }
        // Registration itself reports the devices already present through onAudioDevicesAdded.
        audioManager.registerAudioDeviceCallback(callback, Handler(Looper.getMainLooper()))
        trySend(current())
        awaitClose { audioManager.unregisterAudioDeviceCallback(callback) }
    }.conflate().distinctUntilChanged()
}

internal fun AudioManager.inputDevices(): List<AudioInputDevice> =
    getDevices(AudioManager.GET_DEVICES_INPUTS).map { AudioInputDevice(it.id, it.type) }
