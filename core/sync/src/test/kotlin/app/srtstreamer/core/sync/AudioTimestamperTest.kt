package app.srtstreamer.core.sync

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioTimestamperTest {
    private val frames = 1024
    private fun nominalUs(buffers: Int, rate: Int = 48_000) = buffers.toLong() * frames * 1_000_000L / rate

    @Test
    fun `pts follows the sample count exactly`() {
        for (rate in intArrayOf(44_100, 48_000)) {
            val t = AudioTimestamper(rate)
            val start = 1_000_000L
            assertEquals(start, t.stamp(frames, start))
            for (i in 1..2_000) {
                assertEquals(start + nominalUs(i, rate), t.stamp(frames))
            }
            assertEquals(0, t.reanchorCount)
        }
    }

    @Test
    fun `uneven buffer sizes accumulate without rounding drift`() {
        val t = AudioTimestamper(48_000)
        var total = 0L
        val sizes = intArrayOf(960, 441, 1024, 7, 480)
        t.stamp(sizes[0], 0L)
        total += sizes[0]
        for (i in 1..5_000) {
            val size = sizes[i % sizes.size]
            assertEquals(total * 1_000_000L / 48_000, t.stamp(size))
            total += size
        }
    }

    @Test
    fun `without any reference the track starts at zero`() {
        val t = AudioTimestamper(48_000)
        assertEquals(0L, t.stamp(frames))
        assertEquals(nominalUs(1), t.stamp(frames))
    }

    @Test
    fun `matching references change nothing`() {
        val t = AudioTimestamper(48_000)
        for (i in 0..500) assertEquals(nominalUs(i), t.stamp(frames, nominalUs(i)))
    }

    @Test
    fun `small disagreement is slewed, not jumped`() {
        val t = AudioTimestamper(48_000)
        val maxStep = frames.toLong() * AudioTimestamper.DEFAULT_MAX_SLEW_PPM / 48_000 // 106 us
        val offsetUs = 10_000L
        var previous = t.stamp(frames, 0L)
        var worstStep = 0L
        for (i in 1..300) {
            val pts = t.stamp(frames, nominalUs(i) + offsetUs)
            val deviation = (pts - previous) - (nominalUs(i) - nominalUs(i - 1))
            assertTrue("jump of $deviation us at buffer $i", deviation in 0..maxStep)
            worstStep = maxOf(worstStep, deviation)
            previous = pts
        }
        assertEquals(maxStep, worstStep)
        assertEquals(nominalUs(300) + offsetUs, previous)
        assertEquals(0, t.reanchorCount)
        // Once converged, a buffer with no reference keeps the corrected timeline.
        assertEquals(nominalUs(301) + offsetUs, t.stamp(frames))
    }

    @Test
    fun `clock running behind the sample count is slewed back and stays monotonic`() {
        val t = AudioTimestamper(48_000)
        val maxStep = frames.toLong() * AudioTimestamper.DEFAULT_MAX_SLEW_PPM / 48_000
        var previous = t.stamp(frames, 1_000_000L)
        for (i in 1..300) {
            val pts = t.stamp(frames, 1_000_000L + nominalUs(i) - 10_000L)
            val deviation = (pts - previous) - (nominalUs(i) - nominalUs(i - 1))
            assertTrue(pts > previous)
            assertTrue("jump of $deviation us at buffer $i", deviation in -maxStep..0)
            previous = pts
        }
        assertEquals(1_000_000L + nominalUs(300) - 10_000L, previous)
    }

    @Test
    fun `a large forward gap re-anchors to the reference`() {
        val t = AudioTimestamper(48_000)
        var pts = 0L
        for (i in 0..49) pts = t.stamp(frames, nominalUs(i))
        assertEquals(nominalUs(49), pts)

        // Capture stopped for 5 s (phone call) and restarted.
        val resumeUs = nominalUs(50) + 5_000_000L
        assertEquals(resumeUs, t.stamp(frames, resumeUs))
        assertEquals(1, t.reanchorCount)
        for (i in 1..100) assertEquals(resumeUs + nominalUs(i), t.stamp(frames, resumeUs + nominalUs(i)))
        assertEquals(1, t.reanchorCount)
    }

    @Test
    fun `disagreement just under the threshold slews and just over re-anchors`() {
        val under = AudioTimestamper(48_000)
        under.stamp(frames, 0L)
        val slewed = under.stamp(frames, nominalUs(1) + AudioTimestamper.DEFAULT_REANCHOR_THRESHOLD_US)
        assertTrue(slewed - nominalUs(1) in 1..200)
        assertEquals(0, under.reanchorCount)

        val over = AudioTimestamper(48_000)
        over.stamp(frames, 0L)
        val target = nominalUs(1) + AudioTimestamper.DEFAULT_REANCHOR_THRESHOLD_US + 1
        assertEquals(target, over.stamp(frames, target))
        assertEquals(1, over.reanchorCount)
    }

    @Test
    fun `a large backward reference never moves pts backwards`() {
        val t = AudioTimestamper(48_000)
        var previous = -1L
        for (i in 0..49) previous = t.stamp(frames, 10_000_000L + nominalUs(i))
        for (i in 50..150) {
            val pts = t.stamp(frames, nominalUs(i)) // reference is 10 s earlier than the timeline
            assertTrue(pts > previous)
            assertTrue(abs((pts - previous) - 21_333L) <= 108)
            previous = pts
        }
        assertEquals(0, t.reanchorCount)
    }

    @Test
    fun `explicit reanchor restarts the count but never before audio already stamped`() {
        val t = AudioTimestamper(48_000)
        for (i in 0..9) t.stamp(frames, nominalUs(i))
        t.reanchor(3_000_000L)
        assertEquals(3_000_000L, t.stamp(frames))
        assertEquals(3_000_000L + nominalUs(1), t.stamp(frames))

        t.reanchor(1_000_000L) // earlier than what was already emitted
        assertEquals(3_000_000L + nominalUs(2), t.stamp(frames))
    }

    @Test
    fun `buffer start is derived from a hardware frame position`() {
        // Frame 48000 was captured at t = 2 s.
        assertEquals(2_000_000L, AudioTimestamper.bufferStartUs(48_000, 2_000_000L, 48_000, 48_000))
        assertEquals(2_010_000L, AudioTimestamper.bufferStartUs(48_000, 2_000_000L, 48_480, 48_000))
        assertEquals(1_990_000L, AudioTimestamper.bufferStartUs(48_000, 2_000_000L, 47_520, 48_000))
        assertEquals(1_000_000L, AudioTimestamper.bufferStartUs(44_100, 2_000_000L, 0, 44_100))
    }
}
