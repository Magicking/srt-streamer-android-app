package app.srtstreamer.media.audio

import app.srtstreamer.core.model.InterruptionReason
import app.srtstreamer.core.model.StreamEvent

/** What can take the microphone away from us. Several can be active at once. */
enum class InterruptionCause(val defaultReason: InterruptionReason) {
    /** Audio mode says a telephony or VoIP call is up. */
    PHONE_CALL(InterruptionReason.PHONE_CALL),

    /** Transient audio focus loss (or focus not yet granted). */
    FOCUS_LOST(InterruptionReason.FOCUS_LOST),

    /** The system reports our capture as silenced in favour of another client. */
    CLIENT_SILENCED(InterruptionReason.MIC_TAKEN_BY_OTHER_APP),

    /** The AudioRecord died or stalled and has not been reopened yet. */
    RECORD_DOWN(InterruptionReason.MIC_TAKEN_BY_OTHER_APP),
}

/**
 * Decides whether the PCM that reaches the encoder is replaced by silence.
 *
 * Two independent inputs: the user's mute, and the set of active interruption causes. The output
 * is silenced while either holds, so the end of an interruption never unmutes a user who muted.
 *
 * [StreamEvent.AudioInterrupted] is emitted once when the first cause becomes active (with that
 * cause's reason) and [StreamEvent.AudioResumed] once when the last one clears. User mute emits
 * nothing.
 *
 * Thread-safe. [isSilenced] is a plain volatile read for the capture thread. [onEvent] is called
 * with the gate's lock held and must not block.
 */
class AudioMuteGate(private val onEvent: (StreamEvent) -> Unit) {
    private var activeCauses = 0
    private var userMuted = false

    /** True when the encoder should get zeros instead of microphone audio. */
    @Volatile
    var isSilenced: Boolean = false
        private set

    val isUserMuted: Boolean @Synchronized get() = userMuted

    val isInterrupted: Boolean @Synchronized get() = activeCauses != 0

    @Synchronized
    fun setUserMuted(muted: Boolean) {
        userMuted = muted
        update()
    }

    /**
     * Marks [cause] active or cleared. [reason] is what the event reports if this call starts the
     * interruption; pass it when the caller knows better than the cause's default (focus lost
     * because the phone is ringing is a phone call to the user).
     */
    @Synchronized
    fun setCause(
        cause: InterruptionCause,
        active: Boolean,
        reason: InterruptionReason = cause.defaultReason,
    ) {
        val bit = 1 shl cause.ordinal
        val before = activeCauses
        activeCauses = if (active) before or bit else before and bit.inv()
        update()
        if (before == 0 && activeCauses != 0) onEvent(StreamEvent.AudioInterrupted(reason))
        if (before != 0 && activeCauses == 0) onEvent(StreamEvent.AudioResumed)
    }

    /** Drops all interruption causes without emitting anything. User mute is kept. */
    @Synchronized
    fun resetInterruptions() {
        activeCauses = 0
        update()
    }

    private fun update() {
        isSilenced = userMuted || activeCauses != 0
    }
}
