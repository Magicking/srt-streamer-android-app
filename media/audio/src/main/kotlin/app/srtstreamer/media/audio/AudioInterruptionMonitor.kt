package app.srtstreamer.media.audio

import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.AudioRecordingConfiguration
import android.os.Build
import android.os.Handler
import android.util.Log
import androidx.annotation.RequiresApi
import app.srtstreamer.core.model.InterruptionReason
import java.util.concurrent.Executor

/** Audio mode classification, kept free of Android types so it can be unit tested. */
object AudioModes {
    // android.media.AudioManager.MODE_* values.
    const val MODE_RINGTONE = 1
    const val MODE_IN_CALL = 2
    const val MODE_IN_COMMUNICATION = 3
    const val MODE_CALL_SCREENING = 4
    const val MODE_CALL_REDIRECT = 5
    const val MODE_COMMUNICATION_REDIRECT = 6

    /** A telephony or VoIP call is established: the microphone belongs to it. */
    fun isInCall(mode: Int): Boolean =
        mode == MODE_IN_CALL || mode == MODE_IN_COMMUNICATION || mode == MODE_CALL_SCREENING ||
            mode == MODE_CALL_REDIRECT || mode == MODE_COMMUNICATION_REDIRECT

    /** In a call or ringing: whatever else just happened, the user will call it a phone call. */
    fun isCallRelated(mode: Int): Boolean = mode == MODE_RINGTONE || isInCall(mode)
}

/**
 * Watches the three signals that say the microphone is not ours for a while and feeds them to the
 * [AudioMuteGate]:
 *  - audio focus (transient loss, or a request the system delayed);
 *  - audio mode, for calls, without needing `READ_PHONE_STATE`: a listener on API 31+, a poll
 *    every [MODE_POLL_MS] below;
 *  - the recording configuration of our own record session being silenced by the system
 *    (API 29+), which is how Android tells a capture client that a call or a higher-priority
 *    recorder has taken the input.
 *
 * All callbacks run on [handler]. [start] and [stop] make binder calls; keep them off the main
 * thread.
 */
internal class AudioInterruptionMonitor(
    private val audioManager: AudioManager,
    private val handler: Handler,
    private val gate: AudioMuteGate,
) {
    private var started = false
    private var modeListener: Any? = null

    @Volatile
    private var recordSessionId = NO_SESSION

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change -> onFocusChange(change) }

    // Holding focus is what makes other apps' music pause while we are live, which is what a
    // camera app wants: it would otherwise be recorded off the speaker. There is no "recording"
    // usage; USAGE_MEDIA with a long-lived AUDIOFOCUS_GAIN is what the platform's own camera and
    // recorder apps use.
    private val focusRequest: AudioFocusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build(),
        )
        .setAcceptsDelayedFocusGain(true)
        .setOnAudioFocusChangeListener(focusListener, handler)
        .build()

    private val recordingCallback = object : AudioManager.AudioRecordingCallback() {
        override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>?) {
            onRecordingConfigs(configs ?: emptyList())
        }
    }

    private val modePoll = object : Runnable {
        override fun run() {
            synchronized(this@AudioInterruptionMonitor) {
                if (!started) return
                onMode(currentMode())
                handler.postDelayed(this, MODE_POLL_MS)
            }
        }
    }

    @Synchronized
    fun start() {
        if (started) return
        started = true
        gate.resetInterruptions()

        val mode = currentMode()
        onMode(mode)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            modeListener = guarded("addOnModeChangedListener") {
                Api31.addModeListener(audioManager, { handler.post(it) }) { onModeFromListener(it) }
            }
        } else {
            handler.postDelayed(modePoll, MODE_POLL_MS)
        }

        guarded("registerAudioRecordingCallback") {
            audioManager.registerAudioRecordingCallback(recordingCallback, handler)
        }

        val result = guarded("requestAudioFocus") { audioManager.requestAudioFocus(focusRequest) }
        // DELAYED: something that cannot be interrupted (a call) holds focus; GAIN follows later.
        // FAILED is not treated as an interruption: capture works without focus, we merely do not
        // get other apps to pause.
        if (result == AudioManager.AUDIOFOCUS_REQUEST_DELAYED) {
            gate.setCause(InterruptionCause.FOCUS_LOST, true, focusReason(mode))
        }
    }

    @Synchronized
    fun stop() {
        if (!started) return
        started = false
        handler.removeCallbacks(modePoll)
        guarded("abandonAudioFocusRequest") { audioManager.abandonAudioFocusRequest(focusRequest) }
        guarded("unregisterAudioRecordingCallback") { audioManager.unregisterAudioRecordingCallback(recordingCallback) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val listener = modeListener
            if (listener != null) guarded("removeOnModeChangedListener") { Api31.removeModeListener(audioManager, listener) }
        }
        modeListener = null
        recordSessionId = NO_SESSION
        gate.resetInterruptions()
    }

    /**
     * Tells the monitor which record session is ours ([NO_SESSION] when the recorder is down) and
     * re-reads the recording configurations on [handler].
     */
    fun setRecordSession(audioSessionId: Int) {
        recordSessionId = audioSessionId
        handler.post {
            val configs = guarded("getActiveRecordingConfigurations") { audioManager.activeRecordingConfigurations }
            if (configs != null) onRecordingConfigs(configs)
        }
    }

    @Synchronized
    private fun onFocusChange(change: Int) {
        if (!started) return
        when (change) {
            AudioManager.AUDIOFOCUS_GAIN -> gate.setCause(InterruptionCause.FOCUS_LOST, false)
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT ->
                gate.setCause(InterruptionCause.FOCUS_LOST, true, focusReason(currentMode()))
            // Permanent loss: another app started playback of its own and no GAIN will follow.
            // The microphone is still ours, so the stream keeps its audio; if that app is a call
            // the mode and silencing signals cover it.
            AudioManager.AUDIOFOCUS_LOSS -> gate.setCause(InterruptionCause.FOCUS_LOST, false)
            // LOSS_TRANSIENT_CAN_DUCK is about playback volume; nothing to do for a recorder.
        }
    }

    @Synchronized
    private fun onModeFromListener(mode: Int) {
        if (started) onMode(mode)
    }

    private fun onMode(mode: Int) {
        gate.setCause(InterruptionCause.PHONE_CALL, AudioModes.isInCall(mode))
    }

    @Synchronized
    private fun onRecordingConfigs(configs: List<AudioRecordingConfiguration>) {
        if (!started) return
        val session = recordSessionId
        var silenced = false
        if (session != NO_SESSION && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            for (config in configs) {
                if (config.clientAudioSessionId == session && Api29.isSilenced(config)) silenced = true
            }
        }
        val reason = if (AudioModes.isCallRelated(currentMode())) {
            InterruptionReason.PHONE_CALL
        } else {
            InterruptionReason.MIC_TAKEN_BY_OTHER_APP
        }
        gate.setCause(InterruptionCause.CLIENT_SILENCED, silenced, reason)
    }

    private fun focusReason(mode: Int): InterruptionReason =
        if (AudioModes.isCallRelated(mode)) InterruptionReason.PHONE_CALL else InterruptionReason.FOCUS_LOST

    private fun currentMode(): Int = guarded("getMode") { audioManager.mode } ?: AudioManager.MODE_NORMAL

    private inline fun <T> guarded(what: String, block: () -> T): T? =
        try {
            block()
        } catch (e: RuntimeException) {
            Log.w(TAG, "$what failed", e)
            null
        }

    @RequiresApi(Build.VERSION_CODES.Q)
    private object Api29 {
        fun isSilenced(config: AudioRecordingConfiguration): Boolean = config.isClientSilenced
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private object Api31 {
        fun addModeListener(audioManager: AudioManager, executor: Executor, onMode: (Int) -> Unit): Any {
            val listener = AudioManager.OnModeChangedListener { mode -> onMode(mode) }
            audioManager.addOnModeChangedListener(executor, listener)
            return listener
        }

        fun removeModeListener(audioManager: AudioManager, listener: Any) {
            audioManager.removeOnModeChangedListener(listener as AudioManager.OnModeChangedListener)
        }
    }

    companion object {
        private const val TAG = "AudioInterruption"
        const val NO_SESSION = -1
        const val MODE_POLL_MS = 500L
    }
}
