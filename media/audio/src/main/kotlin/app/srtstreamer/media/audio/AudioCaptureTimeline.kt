package app.srtstreamer.media.audio

import app.srtstreamer.core.sync.AudioTimestamper

/**
 * Timestamps for the capture loop: real buffers and, while the recorder is down, silent buffers
 * paced from the clock. Both go through one [AudioTimestamper], so the track stays on a single
 * strictly increasing timeline whatever the recorder does.
 *
 * All times are session microseconds. Not thread-safe: capture thread only.
 */
class AudioCaptureTimeline(
    private val sampleRate: Int,
    private val framesPerBuffer: Int,
    private val timestamper: AudioTimestamper = AudioTimestamper(sampleRate),
) {
    init {
        require(sampleRate > 0 && framesPerBuffer > 0)
    }

    /** Duration of one buffer, rounded down. */
    val bufferDurationUs: Long = framesPerBuffer * 1_000_000L / sampleRate

    private var endOfAudioUs = NONE
    private var gapStartUs = NONE
    private var gapBuffers = 0L

    /** How many times silence pacing fell too far behind the clock and skipped ahead. */
    var pacingResyncs = 0
        private set

    /**
     * PTS for a buffer just read from the recorder at [nowUs].
     *
     * [hardwareStartUs] is the capture time of its first frame from `AudioRecord.getTimestamp`
     * (see [AudioTimestamper.bufferStartUs]), or [AudioTimestamper.NO_REFERENCE]. It is used when
     * it is plausible: not in the future and not more than [MAX_HARDWARE_AGE_US] old. Otherwise
     * the reference is the arrival time minus one buffer.
     */
    fun stampCaptured(nowUs: Long, hardwareStartUs: Long = AudioTimestamper.NO_REFERENCE): Long {
        gapStartUs = NONE
        val arrivalStartUs = nowUs - bufferDurationUs
        val usable = hardwareStartUs != AudioTimestamper.NO_REFERENCE &&
            hardwareStartUs <= nowUs &&
            nowUs - hardwareStartUs <= MAX_HARDWARE_AGE_US
        val pts = timestamper.stamp(framesPerBuffer, if (usable) hardwareStartUs else arrivalStartUs)
        endOfAudioUs = pts + bufferDurationUs
        return pts
    }

    /**
     * True when a silent buffer is due at [nowUs], that is when a recorder running since the last
     * stamped audio would have finished capturing one more buffer. Call in a loop with
     * [stampSilence] until it returns false, then sleep for [untilNextSilenceUs].
     */
    fun silenceDue(nowUs: Long): Boolean {
        if (gapStartUs == NONE) {
            gapStartUs = if (endOfAudioUs != NONE) endOfAudioUs else nowUs - bufferDurationUs
            gapBuffers = 0L
        }
        if (nowUs - nextSilenceEndUs() > MAX_CATCH_UP_US) {
            // The thread was held up for too long to fill in buffer by buffer. Skip ahead; the
            // timestamper sees the jump and re-anchors, leaving a gap that matches the real one.
            gapStartUs = nowUs - bufferDurationUs
            gapBuffers = 0L
            pacingResyncs++
        }
        return nextSilenceEndUs() <= nowUs
    }

    /** PTS for the silent buffer that [silenceDue] just reported. */
    fun stampSilence(): Long {
        check(gapStartUs != NONE) { "silenceDue() must be called first" }
        val pts = timestamper.stamp(framesPerBuffer, silenceStartUs(gapBuffers))
        gapBuffers++
        endOfAudioUs = pts + bufferDurationUs
        return pts
    }

    /** Microseconds from [nowUs] until the next silent buffer is due; 0 when one is due now. */
    fun untilNextSilenceUs(nowUs: Long): Long {
        if (gapStartUs == NONE) return 0L
        return (nextSilenceEndUs() - nowUs).coerceAtLeast(0L)
    }

    private fun silenceStartUs(index: Long): Long =
        gapStartUs + index * framesPerBuffer * 1_000_000L / sampleRate

    private fun nextSilenceEndUs(): Long = silenceStartUs(gapBuffers + 1)

    companion object {
        /** A hardware timestamp older than this is taken as bogus rather than as backlog. */
        const val MAX_HARDWARE_AGE_US = 1_000_000L

        /** Silence pacing gives up filling in and skips ahead when this far behind. */
        const val MAX_CATCH_UP_US = 1_500_000L

        private const val NONE = Long.MIN_VALUE
    }
}
