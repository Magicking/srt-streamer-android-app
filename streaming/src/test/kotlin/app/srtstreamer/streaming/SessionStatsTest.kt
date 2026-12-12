package app.srtstreamer.streaming

import app.srtstreamer.core.model.AudioLevel
import app.srtstreamer.core.model.SrtStats
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionStatsTest {
    private val second = 1_000_000_000L

    @Test
    fun `rates are counter deltas over the elapsed time`() {
        val aggregator = StatsAggregator(startNs = 0)
        val first = aggregator.sample(second, MediaCounters(30, 500_000, 16_000, 0), 0, SrtStats(rttMs = 20.0), StatsInputs())
        assertEquals(4_000_000, first.videoBitrateBps)
        assertEquals(128_000, first.audioBitrateBps)
        assertEquals(30f, first.fps, 0.001f)
        assertEquals(20.0, first.rttMs, 0.0)

        // Two seconds later: 30 more frames is 15 fps, 250 kB is 1 Mbit/s.
        val second = aggregator.sample(3 * second, MediaCounters(60, 750_000, 48_000, 0), 0, SrtStats(), StatsInputs())
        assertEquals(1_000_000, second.videoBitrateBps)
        assertEquals(128_000, second.audioBitrateBps)
        assertEquals(15f, second.fps, 0.001f)
    }

    @Test
    fun `no elapsed time and counters going backwards give zero, not garbage`() {
        val aggregator = StatsAggregator(startNs = 0)
        aggregator.sample(second, MediaCounters(30, 500_000, 16_000), 0, null, StatsInputs())
        val same = aggregator.sample(second, MediaCounters(60, 900_000, 32_000), 0, null, StatsInputs())
        assertEquals(0, same.videoBitrateBps)
        val backwards = aggregator.sample(2 * second, MediaCounters(0, 0, 0), 0, null, StatsInputs())
        assertEquals(0, backwards.videoBitrateBps)
        assertEquals(0f, backwards.fps, 0f)
    }

    @Test
    fun `dropped frames add encoder and queue drops`() {
        val stats = StatsAggregator(0).sample(second, MediaCounters(droppedFrames = 4), 7, null, StatsInputs())
        assertEquals(11, stats.droppedFrames)
    }

    @Test
    fun `retransmits accumulate across connections`() {
        val aggregator = StatsAggregator(0)
        fun sample(t: Long, srt: SrtStats?) = aggregator.sample(t * second, MediaCounters(), 0, srt, StatsInputs(lossPercent = 3f))
        assertEquals(10, sample(1, SrtStats(packetsRetransmitted = 10)).retransmittedPackets)
        assertEquals(25, sample(2, SrtStats(packetsRetransmitted = 25)).retransmittedPackets)
        // Link down: the total stays, link figures read zero.
        val down = sample(3, null)
        assertEquals(25, down.retransmittedPackets)
        assertEquals(0f, down.packetLossPercent, 0f)
        assertEquals(0.0, down.rttMs, 0.0)
        // New connection, counters from zero.
        val up = sample(4, SrtStats(packetsRetransmitted = 2, rttMs = 30.0))
        assertEquals(27, up.retransmittedPackets)
        assertEquals(3f, up.packetLossPercent, 0f)
    }

    @Test
    fun `pass-through inputs are copied`() {
        val inputs = StatsInputs(3_000_000, 1.5f, AudioLevel(-20f, -10f), 12.5f, 42_000, true)
        val stats = StatsAggregator(0).sample(second, MediaCounters(), 0, SrtStats(), inputs)
        assertEquals(3_000_000, stats.videoTargetBitrateBps)
        assertEquals(1.5f, stats.packetLossPercent, 0f)
        assertEquals(AudioLevel(-20f, -10f), stats.audioLevel)
        assertEquals(12.5f, stats.avDriftMs, 0f)
        assertEquals(42_000, stats.durationMs)
        assertTrue(stats.isRecording)
    }

    @Test
    fun `bitrate events - direction changes and the return to target pass, a run of steps is thinned`() {
        val throttle = BitrateEventThrottle(targetBitrateBps = 4_000_000, minIntervalNs = 10 * second)
        assertTrue(throttle.shouldEmit(3_000_000, lowered = true, nowNs = 0))
        assertFalse(throttle.shouldEmit(2_400_000, lowered = true, nowNs = 2 * second))
        assertTrue(throttle.shouldEmit(2_500_000, lowered = false, nowNs = 8 * second))
        assertFalse(throttle.shouldEmit(2_600_000, lowered = false, nowNs = 10 * second))
        assertFalse(throttle.shouldEmit(2_700_000, lowered = false, nowNs = 12 * second))
        assertTrue(throttle.shouldEmit(3_000_000, lowered = false, nowNs = 18 * second))
        assertTrue(throttle.shouldEmit(4_000_000, lowered = false, nowNs = 20 * second))
        assertTrue(throttle.shouldEmit(3_400_000, lowered = true, nowNs = 21 * second))
    }
}
