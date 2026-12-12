package app.srtstreamer.transport.srt

import app.srtstreamer.core.model.SrtKeyLength
import app.srtstreamer.core.model.SrtSettings
import app.srtstreamer.core.model.SrtStats
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SrtOptionsTest {
    private fun options(settings: SrtSettings) = settings.toSocketOptions()

    private fun List<SrtOption>.valueOf(key: SrtOptionKey): Any? = firstOrNull { it.key == key }?.value

    @Test
    fun `defaults set live sender options and nothing optional`() {
        val options = options(SrtSettings(host = "example.test"))

        assertEquals(SrtOptionKey.TRANSTYPE, options.first().key)
        assertEquals(TRANSTYPE_LIVE, options.first().value)
        assertEquals(1316, options.valueOf(SrtOptionKey.PAYLOADSIZE))
        assertEquals(true, options.valueOf(SrtOptionKey.SENDER))
        assertEquals(true, options.valueOf(SrtOptionKey.TLPKTDROP))
        assertEquals(5_000, options.valueOf(SrtOptionKey.CONNTIMEO))
        assertEquals(3_000, options.valueOf(SrtOptionKey.SNDTIMEO))
        assertEquals(120, options.valueOf(SrtOptionKey.RCVLATENCY))
        assertEquals(120, options.valueOf(SrtOptionKey.PEERLATENCY))
        for (key in listOf(SrtOptionKey.STREAMID, SrtOptionKey.MAXBW, SrtOptionKey.PASSPHRASE, SrtOptionKey.PBKEYLEN, SrtOptionKey.IPV6ONLY)) {
            assertNull(key.name, options.valueOf(key))
        }
        assertEquals("no option is set twice", options.size, options.map { it.key }.toSet().size)
    }

    @Test
    fun `latency is applied to both directions`() {
        val options = options(SrtSettings(latencyMs = 800))
        assertEquals(800, options.valueOf(SrtOptionKey.RCVLATENCY))
        assertEquals(800, options.valueOf(SrtOptionKey.PEERLATENCY))
    }

    @Test
    fun `stream id is set only when non-empty`() {
        assertNull(options(SrtSettings(streamId = "")).valueOf(SrtOptionKey.STREAMID))
        assertEquals(
            "#!::r=live/cam1,m=publish",
            options(SrtSettings(streamId = "#!::r=live/cam1,m=publish")).valueOf(SrtOptionKey.STREAMID),
        )
    }

    @Test
    fun `max bandwidth is converted from bits to bytes per second as a 64-bit value`() {
        val value = options(SrtSettings(maxBandwidthBps = 8_000_000)).valueOf(SrtOptionKey.MAXBW)
        assertTrue("MAXBW must be a Long for libsrt", value is Long)
        assertEquals(1_000_000L, value)
        assertEquals(750_000L, options(SrtSettings(maxBandwidthBps = 6_000_000)).valueOf(SrtOptionKey.MAXBW))
    }

    @Test
    fun `max bandwidth rounds up and zero leaves the default`() {
        assertNull(options(SrtSettings(maxBandwidthBps = 0)).valueOf(SrtOptionKey.MAXBW))
        assertEquals(1L, maxBandwidthBytesPerSecond(1))
        assertEquals(1L, maxBandwidthBytesPerSecond(8))
        assertEquals(2L, maxBandwidthBytesPerSecond(9))
        assertEquals(5_000_000_000L, maxBandwidthBytesPerSecond(40_000_000_000))
    }

    @Test
    fun `passphrase and key length are set only with a passphrase`() {
        val plain = options(SrtSettings(passphrase = "", keyLength = SrtKeyLength.AES_256))
        assertNull(plain.valueOf(SrtOptionKey.PASSPHRASE))
        assertNull(plain.valueOf(SrtOptionKey.PBKEYLEN))

        val secured = options(SrtSettings(passphrase = "correct horse", keyLength = SrtKeyLength.AES_256))
        assertEquals("correct horse", secured.valueOf(SrtOptionKey.PASSPHRASE))
        assertEquals(32, secured.valueOf(SrtOptionKey.PBKEYLEN))
    }

    @Test
    fun `key length is expressed in bytes`() {
        val expected = mapOf(SrtKeyLength.AES_128 to 16, SrtKeyLength.AES_192 to 24, SrtKeyLength.AES_256 to 32)
        for ((length, bytes) in expected) {
            val options = options(SrtSettings(passphrase = "0123456789", keyLength = length))
            assertEquals(length.name, bytes, options.valueOf(SrtOptionKey.PBKEYLEN))
        }
    }

    @Test
    fun `integer options are 32-bit and flags are booleans`() {
        val options = options(SrtSettings(passphrase = "0123456789", maxBandwidthBps = 1_000_000, streamId = "s"))
        val ints = listOf(SrtOptionKey.PAYLOADSIZE, SrtOptionKey.CONNTIMEO, SrtOptionKey.SNDTIMEO, SrtOptionKey.RCVLATENCY, SrtOptionKey.PEERLATENCY, SrtOptionKey.PBKEYLEN)
        for (key in ints) assertTrue(key.name, options.valueOf(key) is Int)
        for (key in listOf(SrtOptionKey.SENDER, SrtOptionKey.TLPKTDROP)) assertTrue(key.name, options.valueOf(key) is Boolean)
        assertFalse(options.valueOf(SrtOptionKey.MAXBW) is Int)
    }

    @Test
    fun `stats convert megabits to bits and keep packet and byte totals apart`() {
        val stats = RawSrtStats(
            msRtt = 23.5,
            pktSentTotal = 10_000,
            pktSndLossTotal = 12,
            pktRetransTotal = 9,
            pktSndDropTotal = 3,
            byteSentTotal = 13_160_000,
            mbpsSendRate = 4.25,
            mbpsBandwidth = 37.5,
            msSndBuf = 140,
        ).toSrtStats()

        assertEquals(
            SrtStats(
                rttMs = 23.5,
                packetsSent = 10_000,
                packetsLost = 12,
                packetsRetransmitted = 9,
                packetsDropped = 3,
                bytesSent = 13_160_000,
                sendRateBps = 4_250_000,
                estimatedBandwidthBps = 37_500_000,
                sendBufferMs = 140,
            ),
            stats,
        )
    }

    @Test
    fun `stats tolerate empty and nonsensical rates`() {
        assertEquals(SrtStats(), RawSrtStats().toSrtStats())
        val odd = RawSrtStats(mbpsSendRate = Double.NaN, mbpsBandwidth = -1.0, msSndBuf = -5).toSrtStats()
        assertEquals(0L, odd.sendRateBps)
        assertEquals(0L, odd.estimatedBandwidthBps)
        assertEquals(0, odd.sendBufferMs)
    }
}
