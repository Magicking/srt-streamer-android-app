package app.srtstreamer.media.encoder

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class AudioAacConfigTest {
    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    @Test
    fun buildsTheWellKnownConfigs() {
        assertArrayEquals(bytes(0x11, 0x90), AudioAacConfig.build(48_000, 2))
        assertArrayEquals(bytes(0x11, 0x88), AudioAacConfig.build(48_000, 1))
        assertArrayEquals(bytes(0x12, 0x10), AudioAacConfig.build(44_100, 2))
        assertArrayEquals(bytes(0x12, 0x08), AudioAacConfig.build(44_100, 1))
    }

    @Test
    fun parseRoundTrips() {
        for (rate in listOf(8_000, 16_000, 44_100, 48_000, 96_000)) {
            for (channels in 1..2) {
                assertEquals(
                    AudioAacConfig.Info(AudioAacConfig.OBJECT_TYPE_AAC_LC, rate, channels),
                    AudioAacConfig.parse(AudioAacConfig.build(rate, channels)),
                )
            }
        }
    }

    @Test
    fun parseReadsLongerConfigs() {
        // HE-AAC style config with extension bytes: the leading fields still parse.
        assertEquals(AudioAacConfig.Info(2, 48_000, 2), AudioAacConfig.parse(bytes(0x11, 0x90, 0x56, 0xE5, 0x00)))
    }

    @Test
    fun parseRejectsWhatItCannotRead() {
        assertNull(AudioAacConfig.parse(ByteArray(0)))
        assertNull(AudioAacConfig.parse(bytes(0x11)))
        assertNull(AudioAacConfig.parse(bytes(0xF8, 0x00))) // escaped object type
        assertNull(AudioAacConfig.parse(bytes(0x17, 0x90))) // explicit sample rate (index 15)
    }

    @Test
    fun buildRejectsNonStandardInput() {
        assertThrows(IllegalArgumentException::class.java) { AudioAacConfig.build(47_999, 2) }
        assertThrows(IllegalArgumentException::class.java) { AudioAacConfig.build(48_000, 0) }
        assertThrows(IllegalArgumentException::class.java) { AudioAacConfig.build(48_000, 7) }
    }

    @Test
    fun sampleRateIndex() {
        assertEquals(3, AudioAacConfig.sampleRateIndex(48_000))
        assertEquals(4, AudioAacConfig.sampleRateIndex(44_100))
        assertEquals(-1, AudioAacConfig.sampleRateIndex(12_345))
    }
}
