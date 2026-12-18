package app.srtstreamer.media.encoder

import app.srtstreamer.core.model.VideoCodec
import java.nio.ByteBuffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VideoHevcTest {
    private val sc = byteArrayOf(0, 0, 0, 1)

    // Two-byte HEVC NAL headers: type << 1, then nuh_temporal_id_plus1 = 1.
    private fun nal(type: Int, vararg payload: Int) = sc + byteArrayOf((type shl 1).toByte(), 1) + payload.map { it.toByte() }.toByteArray()

    private val vps = nal(32, 0x0C)
    private val sps = nal(33, 0x01, 0x60)
    private val pps = nal(34, 0xC1)
    private val idr = nal(19, 0xAF, 0x88)

    private fun buf(vararg parts: ByteArray) = ByteBuffer.wrap(parts.fold(ByteArray(0)) { a, b -> a + b })

    private fun bytes(b: ByteBuffer) = ByteArray(b.remaining()).also { b.duplicate().get(it) }

    @Test
    fun `nal types read the six-bit HEVC field`() {
        assertEquals(listOf(32, 33, 34, 19), VideoBitstream.nalUnitTypes(buf(vps, sps, pps, idr), VideoCodec.H265))
        assertEquals(19, VideoBitstream.nalType(0x26, VideoCodec.H265))
        assertEquals(5, VideoBitstream.nalType(0x65, VideoCodec.H264))
    }

    @Test
    fun `in-band parameter sets need VPS, SPS and PPS`() {
        val out = VideoBitstream.extractParameterSets(buf(vps, sps, pps, idr), VideoCodec.H265)!!
        assertArrayEquals(vps + sps + pps, bytes(out))
        assertNull(VideoBitstream.extractParameterSets(buf(sps, pps, idr), VideoCodec.H265))
    }

    @Test
    fun `hvcC record becomes Annex B`() {
        val header = ByteArray(22).also { it[0] = 1 }
        fun array(type: Int, unit: ByteArray) = byteArrayOf(type.toByte(), 0, 1, 0, unit.size.toByte()) + unit
        val bare = { u: ByteArray -> u.copyOfRange(4, u.size) }
        val record = header + byteArrayOf(3) + array(32, bare(vps)) + array(33, bare(sps)) + array(34, bare(pps))
        val out = VideoBitstream.configToAnnexB(ByteBuffer.wrap(record), null, VideoCodec.H265)!!
        assertArrayEquals(vps + sps + pps, bytes(out))
    }

    @Test
    fun `Annex B csd passes through unchanged for HEVC`() {
        val out = VideoBitstream.configToAnnexB(buf(vps, sps, pps), null, VideoCodec.H265)!!
        assertArrayEquals(vps + sps + pps, bytes(out))
    }

    @Test
    fun `HEVC levels follow size, rate and bitrate`() {
        assertEquals(VideoHevcProfiles.LEVEL_3_1, VideoHevcProfiles.requiredLevel(1280, 720, 30, 4_000_000))
        assertEquals(VideoHevcProfiles.LEVEL_4, VideoHevcProfiles.requiredLevel(1920, 1080, 30, 4_000_000))
        assertEquals(VideoHevcProfiles.LEVEL_4_1, VideoHevcProfiles.requiredLevel(1920, 1080, 60, 8_000_000))
        assertEquals(VideoHevcProfiles.LEVEL_5, VideoHevcProfiles.requiredLevel(3840, 2160, 30, 20_000_000))
        assertEquals(VideoHevcProfiles.LEVEL_5_1, VideoHevcProfiles.requiredLevel(3840, 2160, 60, 40_000_000))
        assertEquals(listOf(VideoHevcProfiles.PROFILE_MAIN), VideoHevcProfiles.preferenceOrder(listOf(1, 2, 4)))
    }

    @Test
    fun `config carries the codec from settings`() {
        val s = app.srtstreamer.core.model.VideoSettings(codec = VideoCodec.H265)
        assertEquals(VideoCodec.H265, VideoEncoderConfig.from(s).codec)
    }

    @Test
    fun `only Main tier level constants count`() {
        assertEquals(true, VideoHevcProfiles.isMainTier(VideoHevcProfiles.LEVEL_4_1))
        assertEquals(true, VideoHevcProfiles.isMainTier(VideoHevcProfiles.LEVEL_5_2))
        assertEquals(false, VideoHevcProfiles.isMainTier(0x800)) // HEVCHighTierLevel4
        assertEquals(false, VideoHevcProfiles.isMainTier(0))
    }
}
