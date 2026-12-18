package app.srtstreamer.recording

import app.srtstreamer.core.model.TrackType
import app.srtstreamer.core.model.VideoCodec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordingHevcTest {
    private val sc = byteArrayOf(0, 0, 0, 1)

    // Bare HEVC NAL units (no start code): two-byte header with the type in bits 1 to 6.
    private fun nal(type: Int, vararg payload: Int) = byteArrayOf((type shl 1).toByte(), 1) + payload.map { it.toByte() }.toByteArray()

    private val vps = nal(32, 0x0C)
    private val sps = nal(33, 0x01, 0x60)
    private val pps = nal(34, 0xC1)
    private val aud = nal(35, 0x50)
    private val sei = nal(39, 0x05)
    private val idr = nal(19, 0xAF)
    private val trail = nal(1, 0x80)

    @Test
    fun `csd-0 is VPS, SPS and PPS in that order whatever the input order`() {
        val csd = AnnexB.splitHevcConfig(sc + aud + sc + sps + sc + vps + sc + sei + sc + pps)!!
        assertArrayEquals(sc + vps + sc + sps + sc + pps, csd)
        assertNull(AnnexB.splitHevcConfig(sc + sps + sc + pps))
        assertEquals(1, AnnexB.trackCsd(sc + vps + sc + sps + sc + pps, VideoCodec.H265)!!.size)
    }

    @Test
    fun `muxer sample keeps only HEVC slices`() {
        assertArrayEquals(sc + idr, AnnexB.toMuxerSample(sc + aud + sc + vps + sc + sps + sc + pps + sc + sei + sc + idr, VideoCodec.H265))
        val canonical = sc + trail
        assertSame(canonical, AnnexB.toMuxerSample(canonical, VideoCodec.H265))
        assertNull(AnnexB.toMuxerSample(sc + sei, VideoCodec.H265))
    }

    @Test
    fun `pipeline adds an HEVC track from the config frame`() {
        val target = FakeTarget()
        val p = RecordingPipeline(RecordingConfig(hasAudio = false, width = 1920, height = 1080, videoCodec = VideoCodec.H265), target, 1000)
        assertTrue(p.process(QueuedFrame(TrackType.VIDEO, sc + vps + sc + sps + sc + pps, 0, isKeyFrame = false, isConfig = true)))
        assertTrue(p.process(QueuedFrame(TrackType.VIDEO, sc + idr, 1000, true, false)))
        assertTrue(p.started)
        assertEquals(VideoCodec.H265, target.videoCodec)
        assertEquals(listOf((sc + vps + sc + sps + sc + pps).toList(), 1920, 1080), target.videoFormat)
        assertArrayEquals(sc + idr, target.samples.single().data)
    }
}
