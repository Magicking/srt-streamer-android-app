package app.srtstreamer.media.audio

import app.srtstreamer.core.model.AudioLevel
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * RMS and peak of 16-bit interleaved PCM in dBFS, accumulated over a window so that a UI gets
 * about 15 updates per second instead of one per capture buffer.
 *
 * RMS is taken over all channels together; peak is the largest absolute sample of any channel.
 * 0 dBFS is a full-scale square wave (a full-scale sine reads -3.01 dB RMS, 0 dB peak). Values are
 * floored at [AudioLevel.SILENCE_DB].
 *
 * Not thread-safe: call from the capture thread only.
 */
class AudioLevelMeter(
    sampleRate: Int,
    private val channelCount: Int,
    windowMs: Int = DEFAULT_WINDOW_MS,
) {
    init {
        require(sampleRate > 0 && channelCount > 0 && windowMs > 0)
    }

    private val windowSamples = sampleRate.toLong() * windowMs / 1000L * channelCount
    private var sumSquares = 0.0
    private var peak = 0
    private var samples = 0L

    /**
     * Adds [sampleCount] samples (samples, not frames) from [pcm]. Returns a level when the window
     * has filled, null otherwise.
     */
    fun add(pcm: ShortArray, sampleCount: Int): AudioLevel? {
        var sum = 0L
        var max = peak
        for (i in 0 until sampleCount) {
            val s = pcm[i].toInt()
            sum += (s * s).toLong()
            val a = if (s < 0) -s else s
            if (a > max) max = a
        }
        sumSquares += sum.toDouble()
        peak = max
        samples += sampleCount
        return flushIfDue()
    }

    /** Accounts for [sampleCount] samples of digital silence without touching any buffer. */
    fun addSilence(sampleCount: Int): AudioLevel? {
        samples += sampleCount
        return flushIfDue()
    }

    fun reset() {
        sumSquares = 0.0
        peak = 0
        samples = 0L
    }

    private fun flushIfDue(): AudioLevel? {
        if (samples < windowSamples || samples == 0L) return null
        val level = AudioLevel(
            rmsDb = toDb(sqrt(sumSquares / samples) / FULL_SCALE),
            peakDb = toDb(peak / FULL_SCALE),
        )
        reset()
        return level
    }

    companion object {
        /** 50 ms: three 1024-frame buffers at 48 kHz, so one update every 64 ms. */
        const val DEFAULT_WINDOW_MS = 50
        private const val FULL_SCALE = 32768.0

        /** Level of one buffer, without windowing. */
        fun compute(pcm: ShortArray, sampleCount: Int): AudioLevel {
            if (sampleCount <= 0) return AudioLevel()
            var sum = 0L
            var max = 0
            for (i in 0 until sampleCount) {
                val s = pcm[i].toInt()
                sum += (s * s).toLong()
                val a = if (s < 0) -s else s
                if (a > max) max = a
            }
            return AudioLevel(
                rmsDb = toDb(sqrt(sum.toDouble() / sampleCount) / FULL_SCALE),
                peakDb = toDb(max / FULL_SCALE),
            )
        }

        /** Linear amplitude (1.0 is full scale) to dBFS, floored at [AudioLevel.SILENCE_DB]. */
        fun toDb(linear: Double): Float {
            if (linear <= 0.0) return AudioLevel.SILENCE_DB
            val db = (20.0 * log10(linear)).toFloat()
            return if (db < AudioLevel.SILENCE_DB) AudioLevel.SILENCE_DB else db
        }
    }
}
