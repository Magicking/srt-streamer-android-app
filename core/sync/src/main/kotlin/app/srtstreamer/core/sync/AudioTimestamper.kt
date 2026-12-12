package app.srtstreamer.core.sync

/**
 * Derives audio buffer timestamps from a running sample count, steered by an optional reference.
 *
 * Call [stamp] once per captured buffer, in order. The result is the PTS (session microseconds)
 * of the buffer's first frame. Between references the PTS advances by exactly the number of
 * frames captured, so it is jitter-free.
 *
 * The reference is the caller's best estimate of when the buffer's first frame was captured, in
 * session microseconds: from `AudioRecord.getTimestamp` when available (see [bufferStartUs]), or
 * from the read-return time minus the buffer duration otherwise. When a reference disagrees with
 * the sample count:
 *  - by up to [reanchorThresholdUs], or by any amount backwards: the PTS is slewed towards it at
 *    no more than [maxSlewPpm] of the buffer duration per buffer, so there is no audible jump and
 *    PTS never goes backwards;
 *  - forwards by more than [reanchorThresholdUs] (capture stopped and restarted, or buffers were
 *    lost): the PTS re-anchors to the reference, leaving a gap that matches the real one.
 *
 * The first call should carry a reference; without one the track anchors at 0.
 *
 * Thread-safe; no allocation.
 */
class AudioTimestamper(
    private val sampleRate: Int,
    private val maxSlewPpm: Int = DEFAULT_MAX_SLEW_PPM,
    private val reanchorThresholdUs: Long = DEFAULT_REANCHOR_THRESHOLD_US,
) {
    init {
        require(sampleRate > 0) { "sampleRate must be positive" }
        require(maxSlewPpm >= 0) { "maxSlewPpm must not be negative" }
        require(reanchorThresholdUs > 0) { "reanchorThresholdUs must be positive" }
    }

    private var anchored = false
    private var anchorUs = 0L
    private var framesSinceAnchor = 0L
    private var correctionUs = 0L
    private var lastUs = -1L
    private var reanchors = 0

    /** Last PTS returned, or -1 before the first call. */
    val lastPtsUs: Long @Synchronized get() = lastUs

    /** Number of forward re-anchors so far (the initial anchor is not counted). */
    val reanchorCount: Int @Synchronized get() = reanchors

    /**
     * Returns the PTS for a buffer of [frameCount] frames (frames, not samples: one frame holds
     * one sample per channel) and advances the sample count.
     */
    @Synchronized
    fun stamp(frameCount: Int, referenceUs: Long = NO_REFERENCE): Long {
        if (!anchored) {
            anchored = true
            anchorUs = if (referenceUs != NO_REFERENCE) referenceUs else 0L
            framesSinceAnchor = 0L
            correctionUs = 0L
        }
        var pts = predictedUs()
        if (referenceUs != NO_REFERENCE) {
            val error = referenceUs - pts
            if (error > reanchorThresholdUs) {
                anchorUs = referenceUs
                framesSinceAnchor = 0L
                correctionUs = 0L
                reanchors++
                pts = referenceUs
            } else {
                val maxStep = frameCount.toLong() * maxSlewPpm / sampleRate
                val step = error.coerceIn(-maxStep, maxStep)
                correctionUs += step
                pts += step
            }
        }
        if (pts <= lastUs) pts = lastUs + 1
        lastUs = pts
        framesSinceAnchor += frameCount
        return pts
    }

    /**
     * Forces the next buffer to start at [sessionUs], or at the end of the audio already stamped
     * if that is later. For interruptions the caller knows about when it has no usable reference.
     */
    @Synchronized
    fun reanchor(sessionUs: Long) {
        val end = if (anchored) predictedUs() else Long.MIN_VALUE
        anchored = true
        anchorUs = maxOf(sessionUs, end)
        framesSinceAnchor = 0L
        correctionUs = 0L
    }

    private fun predictedUs(): Long =
        anchorUs + framesSinceAnchor * 1_000_000L / sampleRate + correctionUs

    companion object {
        /** Pass as the reference when no capture-time estimate is available for a buffer. */
        const val NO_REFERENCE = Long.MIN_VALUE

        /** 0.5 %: about 5 ms of correction per second of audio. */
        const val DEFAULT_MAX_SLEW_PPM = 5_000

        const val DEFAULT_REANCHOR_THRESHOLD_US = 100_000L

        /**
         * Capture time of a buffer's first frame, from a hardware timestamp that says frame
         * [hwFramePosition] was captured at [hwTimeUs] (session microseconds).
         * [bufferStartFramePosition] is the count of frames read from the same recorder before
         * this buffer.
         */
        fun bufferStartUs(
            hwFramePosition: Long,
            hwTimeUs: Long,
            bufferStartFramePosition: Long,
            sampleRate: Int,
        ): Long = hwTimeUs + Math.floorDiv((bufferStartFramePosition - hwFramePosition) * 1_000_000L, sampleRate.toLong())
    }
}
