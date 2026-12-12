package app.srtstreamer.core.sync

import app.srtstreamer.core.model.Clock

/**
 * The session epoch on the shared monotonic [Clock]. One instance lives for the whole streaming
 * session: it is not recreated on SRT reconnect or on a bitrate change, which is what keeps
 * timestamps continuous across both.
 *
 * Sources on another timebase (for example camera sensors that stamp with elapsedRealtime) pass an
 * offset such that `sourceNs + offsetNs` is a time on the session clock. Use [offsetBetween] to
 * compute it by sampling both clocks back to back.
 */
class SessionTimebase(
    private val clock: Clock,
    /** Session start, nanoseconds on [clock]. */
    val epochNs: Long = clock.nanoTime(),
) {
    /** Microseconds since session start, now. */
    fun nowUs(): Long = Math.floorDiv(clock.nanoTime() - epochNs, 1_000L)

    /** Converts a raw source timestamp to microseconds since session start. May be negative. */
    fun toSessionUs(rawNs: Long, offsetToSessionClockNs: Long = 0L): Long =
        Math.floorDiv(rawNs + offsetToSessionClockNs - epochNs, 1_000L)

    companion object {
        /** No offset: the source already stamps on the session clock (monotonic) timebase. */
        const val OFFSET_NONE = 0L

        /**
         * Offset to add to a source timestamp to land on the session clock, given one reading of
         * each clock taken at the same instant.
         */
        fun offsetBetween(sessionClockNowNs: Long, sourceClockNowNs: Long): Long =
            sessionClockNowNs - sourceClockNowNs
    }
}
