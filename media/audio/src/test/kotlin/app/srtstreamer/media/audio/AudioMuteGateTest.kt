package app.srtstreamer.media.audio

import app.srtstreamer.core.model.InterruptionReason
import app.srtstreamer.core.model.StreamEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioMuteGateTest {
    private val events = ArrayList<StreamEvent>()
    private val gate = AudioMuteGate { events.add(it) }

    @Test
    fun startsOpen() {
        assertFalse(gate.isSilenced)
        assertFalse(gate.isUserMuted)
        assertFalse(gate.isInterrupted)
    }

    @Test
    fun userMuteSilencesWithoutEvents() {
        gate.setUserMuted(true)
        assertTrue(gate.isSilenced)
        gate.setUserMuted(false)
        assertFalse(gate.isSilenced)
        assertTrue(events.isEmpty())
    }

    @Test
    fun interruptionSilencesAndEmitsOnce() {
        gate.setCause(InterruptionCause.PHONE_CALL, true)
        gate.setCause(InterruptionCause.PHONE_CALL, true)
        assertTrue(gate.isSilenced)
        assertEquals(listOf<StreamEvent>(StreamEvent.AudioInterrupted(InterruptionReason.PHONE_CALL)), events)

        gate.setCause(InterruptionCause.PHONE_CALL, false)
        gate.setCause(InterruptionCause.PHONE_CALL, false)
        assertFalse(gate.isSilenced)
        assertEquals(
            listOf(StreamEvent.AudioInterrupted(InterruptionReason.PHONE_CALL), StreamEvent.AudioResumed),
            events,
        )
    }

    @Test
    fun overlappingCausesAreOneInterruption() {
        gate.setCause(InterruptionCause.FOCUS_LOST, true)
        gate.setCause(InterruptionCause.PHONE_CALL, true)
        gate.setCause(InterruptionCause.CLIENT_SILENCED, true)
        gate.setCause(InterruptionCause.FOCUS_LOST, false)
        gate.setCause(InterruptionCause.CLIENT_SILENCED, false)
        assertTrue(gate.isSilenced)
        assertEquals(listOf<StreamEvent>(StreamEvent.AudioInterrupted(InterruptionReason.FOCUS_LOST)), events)

        gate.setCause(InterruptionCause.PHONE_CALL, false)
        assertFalse(gate.isSilenced)
        assertEquals(2, events.size)
        assertEquals(StreamEvent.AudioResumed, events[1])
    }

    @Test
    fun resumeDoesNotUnmuteUserMute() {
        gate.setUserMuted(true)
        gate.setCause(InterruptionCause.PHONE_CALL, true)
        gate.setCause(InterruptionCause.PHONE_CALL, false)
        assertEquals(StreamEvent.AudioResumed, events.last())
        assertTrue(gate.isSilenced)
        assertTrue(gate.isUserMuted)
        gate.setUserMuted(false)
        assertFalse(gate.isSilenced)
    }

    @Test
    fun unmuteDuringInterruptionStaysSilentUntilResume() {
        gate.setUserMuted(true)
        gate.setCause(InterruptionCause.FOCUS_LOST, true)
        gate.setUserMuted(false)
        assertTrue(gate.isSilenced)
        gate.setCause(InterruptionCause.FOCUS_LOST, false)
        assertFalse(gate.isSilenced)
    }

    @Test
    fun muteDuringInterruptionOutlivesIt() {
        gate.setCause(InterruptionCause.FOCUS_LOST, true)
        gate.setUserMuted(true)
        gate.setCause(InterruptionCause.FOCUS_LOST, false)
        assertTrue(gate.isSilenced)
        assertEquals(2, events.size)
    }

    @Test
    fun reasonOverrideIsReported() {
        gate.setCause(InterruptionCause.FOCUS_LOST, true, InterruptionReason.PHONE_CALL)
        assertEquals(listOf<StreamEvent>(StreamEvent.AudioInterrupted(InterruptionReason.PHONE_CALL)), events)
    }

    @Test
    fun defaultReasons() {
        assertEquals(InterruptionReason.MIC_TAKEN_BY_OTHER_APP, InterruptionCause.CLIENT_SILENCED.defaultReason)
        assertEquals(InterruptionReason.MIC_TAKEN_BY_OTHER_APP, InterruptionCause.RECORD_DOWN.defaultReason)
        assertEquals(InterruptionReason.FOCUS_LOST, InterruptionCause.FOCUS_LOST.defaultReason)
        assertEquals(InterruptionReason.PHONE_CALL, InterruptionCause.PHONE_CALL.defaultReason)
    }

    @Test
    fun clearingACauseThatWasNeverSetEmitsNothing() {
        gate.setCause(InterruptionCause.RECORD_DOWN, false)
        assertTrue(events.isEmpty())
    }

    @Test
    fun secondInterruptionEmitsAgain() {
        repeat(2) {
            gate.setCause(InterruptionCause.CLIENT_SILENCED, true)
            gate.setCause(InterruptionCause.CLIENT_SILENCED, false)
        }
        assertEquals(4, events.size)
    }

    @Test
    fun resetDropsInterruptionsSilentlyAndKeepsUserMute() {
        gate.setUserMuted(true)
        gate.setCause(InterruptionCause.PHONE_CALL, true)
        events.clear()
        gate.resetInterruptions()
        assertTrue(events.isEmpty())
        assertFalse(gate.isInterrupted)
        assertTrue(gate.isSilenced)
        // A cause after the reset is a new interruption.
        gate.setCause(InterruptionCause.PHONE_CALL, true)
        assertEquals(1, events.size)
    }

    @Test
    fun callModes() {
        assertFalse(AudioModes.isInCall(0))
        assertFalse(AudioModes.isInCall(AudioModes.MODE_RINGTONE))
        assertTrue(AudioModes.isCallRelated(AudioModes.MODE_RINGTONE))
        assertTrue(AudioModes.isInCall(AudioModes.MODE_IN_CALL))
        assertTrue(AudioModes.isInCall(AudioModes.MODE_IN_COMMUNICATION))
        assertTrue(AudioModes.isInCall(AudioModes.MODE_CALL_SCREENING))
        assertFalse(AudioModes.isCallRelated(0))
        assertFalse(AudioModes.isInCall(-2)) // MODE_INVALID
    }
}
