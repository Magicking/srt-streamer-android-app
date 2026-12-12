package app.srtstreamer.media.audio

import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AudioEffect
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.util.Log

/** Which capture effects this device implements. The UI disables the toggle of a missing one. */
data class AudioEffectsAvailability(
    val noiseSuppression: Boolean,
    val echoCancellation: Boolean,
    val autoGainControl: Boolean,
)

/**
 * The three pre-processing effects of one record session. Each is created when the device has it
 * and then switched with `setEnabled`, so toggling never needs the recorder to restart.
 *
 * Thread-safe.
 */
internal class AudioEffectsController {
    private var noiseSuppressor: AudioEffect? = null
    private var echoCanceler: AudioEffect? = null
    private var gainControl: AudioEffect? = null

    @Synchronized
    fun attach(audioSessionId: Int, noiseSuppression: Boolean, echoCancellation: Boolean, autoGainControl: Boolean) {
        release()
        noiseSuppressor = create("NoiseSuppressor") {
            if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(audioSessionId) else null
        }
        echoCanceler = create("AcousticEchoCanceler") {
            if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(audioSessionId) else null
        }
        gainControl = create("AutomaticGainControl") {
            if (AutomaticGainControl.isAvailable()) AutomaticGainControl.create(audioSessionId) else null
        }
        apply(noiseSuppression, echoCancellation, autoGainControl)
    }

    @Synchronized
    fun apply(noiseSuppression: Boolean, echoCancellation: Boolean, autoGainControl: Boolean) {
        enable(noiseSuppressor, noiseSuppression)
        enable(echoCanceler, echoCancellation)
        enable(gainControl, autoGainControl)
    }

    @Synchronized
    fun release() {
        for (effect in arrayOf(noiseSuppressor, echoCanceler, gainControl)) {
            try {
                effect?.release()
            } catch (e: RuntimeException) {
                Log.w(TAG, "effect release failed", e)
            }
        }
        noiseSuppressor = null
        echoCanceler = null
        gainControl = null
    }

    private fun create(name: String, factory: () -> AudioEffect?): AudioEffect? =
        try {
            factory()
        } catch (e: RuntimeException) {
            Log.w(TAG, "$name could not be created", e)
            null
        }

    private fun enable(effect: AudioEffect?, enabled: Boolean) {
        if (effect == null) return
        try {
            if (effect.enabled != enabled) effect.enabled = enabled
        } catch (e: RuntimeException) {
            Log.w(TAG, "effect setEnabled($enabled) failed", e)
        }
    }

    companion object {
        private const val TAG = "AudioEffects"

        fun availability(): AudioEffectsAvailability = AudioEffectsAvailability(
            noiseSuppression = safe { NoiseSuppressor.isAvailable() },
            echoCancellation = safe { AcousticEchoCanceler.isAvailable() },
            autoGainControl = safe { AutomaticGainControl.isAvailable() },
        )

        private inline fun safe(block: () -> Boolean): Boolean =
            try {
                block()
            } catch (e: RuntimeException) {
                false
            }
    }
}
