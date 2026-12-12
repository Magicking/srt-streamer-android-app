package app.srtstreamer.core.sync

import app.srtstreamer.core.model.TrackType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AvDriftMeterTest {
    private val videoIntervalUs = 33_333L
    private val audioIntervalUs = 21_333L

    /**
     * Delivers frames to the meter in arrival order for [durationUs]. Both tracks arrive on their
     * own cadence; audio carries a PTS that is [audioLeadUs] ahead of its arrival time.
     */
    private fun run(meter: AvDriftMeter, startUs: Long, durationUs: Long, audioLeadUs: Long) {
        var nextVideo = startUs
        var nextAudio = startUs + 5_000L
        val end = startUs + durationUs
        while (nextVideo < end || nextAudio < end) {
            if (nextAudio <= nextVideo) {
                meter.onAudioPts(nextAudio + audioLeadUs)
                nextAudio += audioIntervalUs
            } else {
                meter.onVideoPts(nextVideo)
                nextVideo += videoIntervalUs
            }
        }
    }

    @Test
    fun `reports zero until both tracks have been seen`() {
        val meter = AvDriftMeter()
        assertEquals(0f, meter.driftMs, 0f)
        meter.onAudioPts(1_000L)
        meter.onAudioPts(22_333L)
        assertEquals(0f, meter.driftMs, 0f)
    }

    @Test
    fun `tracks in sync read close to zero despite different frame rates`() {
        val meter = AvDriftMeter()
        run(meter, 0L, 20_000_000L, audioLeadUs = 0L)
        assertEquals(0f, meter.driftMs, 3f)
    }

    @Test
    fun `audio leading reads positive`() {
        val meter = AvDriftMeter()
        run(meter, 0L, 20_000_000L, audioLeadUs = 80_000L)
        assertEquals(80f, meter.driftMs, 3f)
    }

    @Test
    fun `video leading reads negative`() {
        val meter = AvDriftMeter()
        run(meter, 0L, 20_000_000L, audioLeadUs = -120_000L)
        assertEquals(-120f, meter.driftMs, 3f)
    }

    @Test
    fun `a change in offset is followed smoothly`() {
        val meter = AvDriftMeter()
        run(meter, 0L, 10_000_000L, audioLeadUs = 0L)
        val before = meter.driftMs
        run(meter, 10_000_000L, 200_000L, audioLeadUs = 100_000L)
        val shortlyAfter = meter.driftMs
        run(meter, 10_200_000L, 10_000_000L, audioLeadUs = 100_000L)
        assertTrue("should not jump: $before -> $shortlyAfter", shortlyAfter > before && shortlyAfter < 50f)
        assertEquals(100f, meter.driftMs, 3f)
    }

    @Test
    fun `an unsmoothed meter reports the latest sample`() {
        val meter = AvDriftMeter(alpha = 1.0)
        meter.onFrame(TrackType.VIDEO, 0L)
        meter.onFrame(TrackType.AUDIO, 50_000L)
        assertEquals(50f, meter.driftMs, 0.001f)
        meter.onFrame(TrackType.VIDEO, 70_000L)
        assertEquals(-20f, meter.driftMs, 0.001f)
    }

    @Test
    fun `reset clears history`() {
        val meter = AvDriftMeter()
        run(meter, 0L, 5_000_000L, audioLeadUs = 60_000L)
        meter.reset()
        assertEquals(0f, meter.driftMs, 0f)
        run(meter, 0L, 20_000_000L, audioLeadUs = 0L)
        assertEquals(0f, meter.driftMs, 3f)
    }
}
