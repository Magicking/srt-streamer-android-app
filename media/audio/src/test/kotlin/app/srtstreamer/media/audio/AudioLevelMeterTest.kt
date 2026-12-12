package app.srtstreamer.media.audio

import app.srtstreamer.core.model.AudioLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

class AudioLevelMeterTest {
    private fun sine(amplitude: Double, frames: Int, channels: Int = 1, periodFrames: Int = 48): ShortArray {
        val out = ShortArray(frames * channels)
        for (f in 0 until frames) {
            val v = (amplitude * sin(2 * PI * f / periodFrames)).roundToInt().coerceIn(-32768, 32767).toShort()
            for (c in 0 until channels) out[f * channels + c] = v
        }
        return out
    }

    @Test
    fun silenceIsFloor() {
        val level = AudioLevelMeter.compute(ShortArray(1024), 1024)
        assertEquals(AudioLevel.SILENCE_DB, level.rmsDb, 0f)
        assertEquals(AudioLevel.SILENCE_DB, level.peakDb, 0f)
    }

    @Test
    fun emptyBufferIsFloor() {
        assertEquals(AudioLevel(), AudioLevelMeter.compute(ShortArray(0), 0))
    }

    @Test
    fun fullScaleSine() {
        val pcm = sine(32767.0, 4800)
        val level = AudioLevelMeter.compute(pcm, pcm.size)
        assertEquals(-3.01f, level.rmsDb, 0.02f)
        assertEquals(0f, level.peakDb, 0.01f)
    }

    @Test
    fun knownRmsOfConstantHalfScale() {
        val pcm = ShortArray(1000) { if (it % 2 == 0) 16384 else -16384 }
        val level = AudioLevelMeter.compute(pcm, pcm.size)
        assertEquals(-6.02f, level.rmsDb, 0.01f)
        assertEquals(-6.02f, level.peakDb, 0.01f)
    }

    @Test
    fun mostNegativeSampleIsZeroDbAndDoesNotOverflow() {
        val pcm = ShortArray(64) { Short.MIN_VALUE }
        val level = AudioLevelMeter.compute(pcm, pcm.size)
        assertEquals(0f, level.rmsDb, 0f)
        assertEquals(0f, level.peakDb, 0f)
    }

    @Test
    fun veryQuietSignalIsFlooredNotNegativeInfinity() {
        val pcm = ShortArray(100_000)
        pcm[0] = 1
        val level = AudioLevelMeter.compute(pcm, pcm.size)
        assertEquals(AudioLevel.SILENCE_DB, level.rmsDb, 0f)
        assertEquals(-90f, level.peakDb, 0.4f) // one LSB is -90.3 dBFS, floored
    }

    @Test
    fun stereoWithOneSilentChannel() {
        // Left: full-scale square. Right: silence. RMS over both channels is 3 dB down.
        val pcm = ShortArray(2000) { i -> if (i % 2 == 0) (if (i % 4 == 0) 32767 else -32767).toShort() else 0 }
        val level = AudioLevelMeter.compute(pcm, pcm.size)
        assertEquals(-3.01f, level.rmsDb, 0.01f)
        assertEquals(0f, level.peakDb, 0.01f)
    }

    @Test
    fun stereoSameSignalOnBothChannelsMatchesMono() {
        val mono = sine(10000.0, 4800)
        val stereo = sine(10000.0, 4800, channels = 2)
        assertEquals(
            AudioLevelMeter.compute(mono, mono.size).rmsDb,
            AudioLevelMeter.compute(stereo, stereo.size).rmsDb,
            0.001f,
        )
    }

    @Test
    fun onlySampleCountSamplesAreRead() {
        val pcm = ShortArray(200) { if (it < 100) 0 else 32767 }
        assertEquals(AudioLevel.SILENCE_DB, AudioLevelMeter.compute(pcm, 100).peakDb, 0f)
    }

    @Test
    fun windowPublishesEveryThirdBufferAt48k() {
        val meter = AudioLevelMeter(48_000, channelCount = 2)
        val buffer = sine(32767.0, 1024, channels = 2)
        assertNull(meter.add(buffer, buffer.size))
        assertNull(meter.add(buffer, buffer.size))
        val level = meter.add(buffer, buffer.size)
        assertNotNull(level)
        assertEquals(-3.01f, level!!.rmsDb, 0.05f)
        // The window restarts.
        assertNull(meter.add(buffer, buffer.size))
    }

    @Test
    fun updateRateIsBetween14And20PerSecond() {
        for (rate in listOf(44_100, 48_000)) {
            val meter = AudioLevelMeter(rate, channelCount = 1)
            val buffer = ShortArray(1024)
            var updates = 0
            val buffersIn10s = rate * 10 / 1024
            repeat(buffersIn10s) { if (meter.add(buffer, buffer.size) != null) updates++ }
            assert(updates in 140..200) { "$updates updates in 10 s at $rate Hz" }
        }
    }

    @Test
    fun windowCoversAllBuffersInIt() {
        val meter = AudioLevelMeter(48_000, channelCount = 1)
        val loud = ShortArray(1024) { 32767 }
        val quiet = ShortArray(1024)
        assertNull(meter.add(loud, 1024))
        assertNull(meter.add(quiet, 1024))
        val level = meter.add(quiet, 1024)!!
        assertEquals(0f, level.peakDb, 0.01f) // the peak from the first buffer is held
        assertEquals(-4.77f, level.rmsDb, 0.02f) // one third of the energy
    }

    @Test
    fun silenceWindowReadsFloor() {
        val meter = AudioLevelMeter(48_000, channelCount = 1)
        assertNull(meter.addSilence(1024))
        assertNull(meter.addSilence(1024))
        assertEquals(AudioLevel(), meter.addSilence(1024))
    }
}
