package app.srtstreamer.core.sync

import org.junit.Assert.assertEquals
import org.junit.Test

class MpegTsTimeTest {
    /** First microsecond whose 90 kHz value has wrapped: ceil(2^33 * 100 / 9). */
    private val wrapUs = 95_443_717_689L

    @Test
    fun `converts microseconds to 90 kHz ticks`() {
        assertEquals(0L, MpegTsTime.usTo90k(0L))
        assertEquals(90_000L, MpegTsTime.usTo90k(1_000_000L))
        assertEquals(3_000L, MpegTsTime.usTo90k(33_334L))
        assertEquals(2_999L, MpegTsTime.usTo90k(33_333L))
        assertEquals(90_000L * 3_600L, MpegTsTime.usTo90k(3_600_000_000L))
    }

    @Test
    fun `wraps at 33 bits`() {
        assertEquals(1L shl 33, MpegTsTime.WRAP_90K)
        assertEquals(MpegTsTime.MASK_90K, MpegTsTime.usTo90k(wrapUs - 1))
        assertEquals(0L, MpegTsTime.usTo90k(wrapUs))
        assertEquals(90_000L, MpegTsTime.usTo90k(wrapUs + 1_000_000L))
        // Second wrap, about 53 hours in.
        assertEquals(MpegTsTime.usTo90k(1_000_000L), MpegTsTime.usTo90k(2 * wrapUs + 1_000_000L) and MpegTsTime.MASK_90K)
    }

    @Test
    fun `frame spacing is unchanged across the wrap`() {
        val stepUs = 100_000L // exactly 9000 ticks
        var us = wrapUs - 10 * stepUs - 50L
        var previous = MpegTsTime.usTo90k(us)
        var wrapped = false
        repeat(20) {
            us += stepUs
            val ticks = MpegTsTime.usTo90k(us)
            if (ticks < previous) wrapped = true
            assertEquals(9_000L, MpegTsTime.diff90k(ticks, previous))
            assertEquals(-9_000L, MpegTsTime.diff90k(previous, ticks))
            previous = ticks
        }
        assertEquals(true, wrapped)
    }

    @Test
    fun `pcr base and extension recombine to 27 MHz`() {
        for (us in longArrayOf(0L, 1L, 11L, 12L, 33_333L, 1_000_000L, 123_456_789L)) {
            val pcr27M = MpegTsTime.pcrBase(us) * 300L + MpegTsTime.pcrExtension(us)
            assertEquals(us * 27L, pcr27M)
        }
        assertEquals(0L, MpegTsTime.pcrBase(wrapUs))
    }
}
