package app.srtstreamer.core.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PtsNormalizerTest {
    private val epochNs = 5_000_000_000L
    private val clock = FakeClock(epochNs)
    private val timebase = SessionTimebase(clock)

    @Test
    fun `timebase converts to microseconds since session start`() {
        assertEquals(epochNs, timebase.epochNs)
        assertEquals(0L, timebase.toSessionUs(epochNs))
        assertEquals(5_000L, timebase.toSessionUs(epochNs + 5_000_000L))
        assertEquals(-1L, timebase.toSessionUs(epochNs - 1L))
        clock.ns = epochNs + 2_500_000_000L
        assertEquals(2_500_000L, timebase.nowUs())
    }

    @Test
    fun `timebase offset maps a boot-time source onto the session clock`() {
        // The boot-time clock is 7 s ahead of the monotonic clock (time spent in deep sleep).
        val bootAheadNs = 7_000_000_000L
        val offset = SessionTimebase.offsetBetween(
            sessionClockNowNs = clock.ns,
            sourceClockNowNs = clock.ns + bootAheadNs,
        )
        assertEquals(-bootAheadNs, offset)

        val monotonicSensor = PtsNormalizer(timebase)
        val bootTimeSensor = PtsNormalizer(timebase)
        for (i in 1..10) {
            val captureNs = epochNs + i * 33_333_333L
            val a = monotonicSensor.normalize(captureNs, SessionTimebase.OFFSET_NONE)
            val b = bootTimeSensor.normalize(captureNs + bootAheadNs, offset)
            assertEquals(a, b)
            assertEquals(i * 33_333_333L / 1_000L, a)
        }
    }

    @Test
    fun `output is strictly increasing and backward jumps are clamped`() {
        val n = PtsNormalizer(timebase)
        assertEquals(-1L, n.lastPtsUs)
        assertEquals(10_000L, n.normalize(epochNs + 10_000_000L))
        assertEquals(20_000L, n.normalize(epochNs + 20_000_000L))
        // Duplicate, small backward jump, large backward jump: each advances by 1 us.
        assertEquals(20_001L, n.normalize(epochNs + 20_000_000L))
        assertEquals(20_002L, n.normalize(epochNs + 19_500_000L))
        assertEquals(20_003L, n.normalize(epochNs + 1_000_000L))
        // Real time moves past the clamped values: back to passing through.
        assertEquals(30_000L, n.normalize(epochNs + 30_000_000L))
        assertEquals(3L, n.clampedCount)
        assertEquals(30_000L, n.lastPtsUs)
    }

    @Test
    fun `samples stamped before the session epoch do not go negative`() {
        val n = PtsNormalizer(timebase)
        assertEquals(0L, n.normalize(epochNs - 40_000_000L))
        assertEquals(1L, n.normalize(epochNs - 7_000_000L))
        assertEquals(26_000L, n.normalize(epochNs + 26_000_000L))
    }

    @Test
    fun `jittery input stays strictly increasing`() {
        val n = PtsNormalizer(timebase)
        val random = java.util.Random(42)
        var last = -1L
        for (i in 0 until 5_000) {
            val jitterNs = (random.nextInt(80_000) - 40_000) * 1_000L // +-40 ms on a 33 ms cadence
            val out = n.normalize(epochNs + i * 33_333_333L + jitterNs)
            assertTrue("not increasing at $i: $last -> $out", out > last)
            last = out
        }
    }

    @Test
    fun `one normalizer shared by two threads never repeats a value`() {
        val n = PtsNormalizer(timebase)
        val perThread = 20_000
        val results = Array(2) { LongArray(perThread) }
        val threads = List(2) { t ->
            Thread {
                for (i in 0 until perThread) results[t][i] = n.normalizeSessionUs(i.toLong())
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        for (r in results) for (i in 1 until perThread) assertTrue(r[i] > r[i - 1])
        assertEquals(2 * perThread, (results[0].toList() + results[1].toList()).toSet().size)
    }
}
