package app.srtstreamer.core.sync

/**
 * Per-track timestamp normalizer: raw source nanoseconds in, strictly increasing microseconds
 * since session start out. Use one instance per track and keep it for the whole session.
 *
 * A timestamp that does not advance past the previous output (duplicate, backward jump, or a
 * sample stamped before the session epoch) is clamped to `previous + 1` instead of being emitted
 * as is. Output never goes below zero.
 *
 * Thread-safe; no allocation.
 */
class PtsNormalizer(private val timebase: SessionTimebase) {
    private var lastUs = -1L
    private var clamped = 0L

    /** Last value returned, or -1 before the first call. */
    val lastPtsUs: Long @Synchronized get() = lastUs

    /** How many inputs had to be clamped. Diagnostic only. */
    val clampedCount: Long @Synchronized get() = clamped

    /** Normalizes a raw source timestamp. See [SessionTimebase.toSessionUs] for the offset. */
    fun normalize(rawNs: Long, offsetToSessionClockNs: Long = 0L): Long =
        normalizeSessionUs(timebase.toSessionUs(rawNs, offsetToSessionClockNs))

    /** Applies only the monotonic guarantee to a value already in session microseconds. */
    @Synchronized
    fun normalizeSessionUs(sessionUs: Long): Long {
        val out = if (sessionUs > lastUs) {
            sessionUs
        } else {
            clamped++
            lastUs + 1
        }
        lastUs = out
        return out
    }
}
