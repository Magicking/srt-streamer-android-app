package app.srtstreamer.media.encoder

import app.srtstreamer.core.sync.PtsNormalizer
import kotlin.math.roundToLong

/**
 * Turns encoder output timestamps into session PTS.
 *
 * With surface input the encoder echoes the camera's sensor timestamp, in microseconds on the
 * camera's own clock. [offsetToSessionClockNs] moves that onto the session clock (0 when the
 * sensor already stamps on it); the video track's [PtsNormalizer] then subtracts the session
 * epoch and guarantees strictly increasing output.
 *
 * Thread-safe.
 */
class VideoTimestampConverter(
    private val normalizer: PtsNormalizer,
    @Volatile var offsetToSessionClockNs: Long = 0L,
) {
    fun toSessionPtsUs(presentationTimeUs: Long): Long =
        normalizer.normalize(presentationTimeUs * 1_000L, offsetToSessionClockNs)

    /** Last PTS produced on this track, or 0 before the first. */
    val lastPtsUs: Long get() = normalizer.lastPtsUs.coerceAtLeast(0L)
}

/**
 * Estimates frames missing from a stream of timestamps at a nominal rate. Not thread-safe; the
 * count is read through [total] from any thread.
 */
class VideoFrameGapCounter(fps: Int) {
    private val intervalUs = 1_000_000.0 / fps
    private var lastUs = UNSET

    @Volatile
    var total: Long = 0L
        private set

    /** Records a frame and returns how many frames were missing before it. */
    fun onFrame(timestampUs: Long): Int {
        val previous = lastUs
        lastUs = timestampUs
        if (previous == UNSET || timestampUs <= previous) return 0
        val missing = ((timestampUs - previous) / intervalUs).roundToLong() - 1
        if (missing <= 0) return 0
        total += missing
        return missing.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    /** Forgets the last timestamp so that an expected gap (camera switch) is not counted. */
    fun discontinuity() {
        lastUs = UNSET
    }

    private companion object {
        const val UNSET = Long.MIN_VALUE
    }
}
