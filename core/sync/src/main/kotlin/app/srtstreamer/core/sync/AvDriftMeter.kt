package app.srtstreamer.core.sync

import app.srtstreamer.core.model.TrackType

/**
 * Smoothed audio/video offset as seen at the muxer, for the stats overlay.
 *
 * Feed it the PTS of every media frame (not codec config) as it reaches the muxer. Each arrival
 * contributes one sample of `audio PTS - video PTS`, with the other track's latest PTS advanced by
 * half its frame interval so that the normal interleaving of two different frame rates averages to
 * zero. Samples go through an exponential moving average.
 *
 * Thread-safe; no allocation.
 */
class AvDriftMeter(
    /** EMA weight of each new sample, in (0, 1]. */
    private val alpha: Double = DEFAULT_ALPHA,
) {
    init {
        require(alpha > 0.0 && alpha <= 1.0) { "alpha must be in (0, 1]" }
    }

    private var lastAudioUs = UNSET
    private var lastVideoUs = UNSET
    private var audioIntervalUs = 0L
    private var videoIntervalUs = 0L
    private var emaUs = 0.0
    private var hasSample = false

    @Volatile
    private var currentMs = 0f

    /** Smoothed offset in milliseconds. Positive means audio leads. 0 until both tracks are seen. */
    val driftMs: Float get() = currentMs

    fun onFrame(track: TrackType, ptsUs: Long) {
        if (track == TrackType.AUDIO) onAudioPts(ptsUs) else onVideoPts(ptsUs)
    }

    @Synchronized
    fun onAudioPts(ptsUs: Long) {
        if (lastAudioUs != UNSET) audioIntervalUs = interval(ptsUs - lastAudioUs, audioIntervalUs)
        lastAudioUs = ptsUs
        if (lastVideoUs != UNSET) addSample(ptsUs - (lastVideoUs + videoIntervalUs / 2))
    }

    @Synchronized
    fun onVideoPts(ptsUs: Long) {
        if (lastVideoUs != UNSET) videoIntervalUs = interval(ptsUs - lastVideoUs, videoIntervalUs)
        lastVideoUs = ptsUs
        if (lastAudioUs != UNSET) addSample(lastAudioUs + audioIntervalUs / 2 - ptsUs)
    }

    @Synchronized
    fun reset() {
        lastAudioUs = UNSET
        lastVideoUs = UNSET
        audioIntervalUs = 0L
        videoIntervalUs = 0L
        emaUs = 0.0
        hasSample = false
        currentMs = 0f
    }

    /** Frame interval estimate; gaps (interruptions) keep the previous estimate. */
    private fun interval(deltaUs: Long, previous: Long): Long =
        if (deltaUs in 1..MAX_INTERVAL_US) deltaUs else previous

    private fun addSample(sampleUs: Long) {
        emaUs = if (hasSample) emaUs + alpha * (sampleUs - emaUs) else sampleUs.toDouble()
        hasSample = true
        currentMs = (emaUs / 1_000.0).toFloat()
    }

    companion object {
        const val DEFAULT_ALPHA = 0.02
        private const val UNSET = Long.MIN_VALUE
        private const val MAX_INTERVAL_US = 250_000L
    }
}
