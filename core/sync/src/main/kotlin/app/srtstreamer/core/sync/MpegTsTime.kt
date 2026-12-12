package app.srtstreamer.core.sync

/** Conversions from session microseconds to MPEG-TS clock units. */
object MpegTsTime {
    /** PTS, DTS and the PCR base are 33-bit counters of a 90 kHz clock. */
    const val WRAP_90K = 1L shl 33
    const val MASK_90K = WRAP_90K - 1

    /** Microseconds to 90 kHz ticks, wrapped to 33 bits (wraps about every 26.5 hours). */
    fun usTo90k(us: Long): Long = Math.floorDiv(us * 9L, 100L) and MASK_90K

    /** PCR base (90 kHz, 33 bits) for a time in microseconds. */
    fun pcrBase(us: Long): Long = usTo90k(us)

    /** PCR extension (27 MHz remainder, 0..299) for a time in microseconds. */
    fun pcrExtension(us: Long): Int = Math.floorMod(us * 27L, 300L).toInt()

    /**
     * Signed distance `a - b` between two wrapped 90 kHz values, taking the short way around the
     * 33-bit circle. Result is in [-2^32, 2^32).
     */
    fun diff90k(a: Long, b: Long): Long {
        val d = (a - b) and MASK_90K
        return if (d >= WRAP_90K / 2) d - WRAP_90K else d
    }
}
