package app.srtstreamer.recording

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class AnnexBTest {
    @Test fun `splits config with 4-byte start codes`() {
        val c = AnnexB.splitConfig(SC4 + SPS + SC4 + PPS)!!
        assertArrayEquals(SC4 + SPS, c.sps)
        assertArrayEquals(SC4 + PPS, c.pps)
    }

    @Test fun `splits config with 3-byte start codes and emits 4-byte ones`() {
        val c = AnnexB.splitConfig(SC3 + SPS + SC3 + PPS)!!
        assertArrayEquals(SC4 + SPS, c.sps)
        assertArrayEquals(SC4 + PPS, c.pps)
    }

    @Test fun `splits config with mixed start codes`() {
        val c = AnnexB.splitConfig(SC3 + SPS + SC4 + PPS)!!
        assertArrayEquals(SC4 + SPS, c.sps)
        assertArrayEquals(SC4 + PPS, c.pps)
    }

    @Test fun `skips AUD and SEI around the parameter sets`() {
        val c = AnnexB.splitConfig(SC4 + AUD + SC4 + SEI + SC3 + SPS + SC4 + SEI + SC4 + PPS + SC3 + SEI)!!
        assertArrayEquals(SC4 + SPS, c.sps)
        assertArrayEquals(SC4 + PPS, c.pps)
    }

    @Test fun `finds parameter sets in front of a keyframe`() {
        val c = AnnexB.splitConfig(SC4 + SPS + SC4 + PPS + SC4 + IDR)!!
        assertArrayEquals(SC4 + SPS, c.sps)
        assertArrayEquals(SC4 + PPS, c.pps)
    }

    @Test fun `uses the first SPS and PPS when repeated`() {
        val other = bytes(0x67, 0x64, 0x00, 0x28)
        val c = AnnexB.splitConfig(SC4 + SPS + SC4 + other + SC4 + PPS)!!
        assertArrayEquals(SC4 + SPS, c.sps)
    }

    @Test fun `config without both parameter sets is rejected`() {
        assertNull(AnnexB.splitConfig(SC4 + SPS))
        assertNull(AnnexB.splitConfig(SC4 + PPS))
        assertNull(AnnexB.splitConfig(SPS + PPS)) // no start code at all
        assertNull(AnnexB.splitConfig(ByteArray(0)))
        assertNull(AnnexB.splitConfig(bytes(0, 0, 1)))
    }

    @Test fun `trailing zero padding is not part of a NAL`() {
        val c = AnnexB.splitConfig(SC4 + SPS + bytes(0, 0) + SC4 + PPS + bytes(0, 0, 0))!!
        assertArrayEquals(SC4 + SPS, c.sps)
        assertArrayEquals(SC4 + PPS, c.pps)
    }

    @Test fun `honours offset and length`() {
        val buf = bytes(9, 9) + SC4 + SPS + SC4 + PPS + SC4 + IDR
        assertNotNull(AnnexB.splitConfig(buf, 2, 4 + SPS.size + 4 + PPS.size))
        assertNull(AnnexB.splitConfig(buf, 2, 4 + SPS.size))
    }

    @Test fun `emulation prevention bytes are not start codes`() {
        val nal = bytes(0x65, 0x00, 0x00, 0x03, 0x01, 0x00, 0x00, 0x03, 0x00, 0x42)
        val nals = AnnexB.nalUnits(SC4 + nal)
        assertEquals(1, nals.size)
        assertEquals(nal.size, nals[0].length)
        assertEquals(AnnexB.NAL_IDR, nals[0].type)
    }

    @Test fun `lists NAL types in order`() {
        val nals = AnnexB.nalUnits(SC4 + AUD + SC3 + SPS + SC4 + PPS + SC3 + SEI + SC4 + IDR)
        assertEquals(listOf(9, 7, 8, 6, 5), nals.map { it.type })
    }

    @Test fun `canonical sample is passed through without copying`() {
        val sample = SC4 + SLICE
        assertSame(sample, AnnexB.toMuxerSample(sample))
    }

    @Test fun `3-byte start code is widened`() {
        assertArrayEquals(SC4 + SLICE, AnnexB.toMuxerSample(SC3 + SLICE))
    }

    @Test fun `non-VCL units are stripped from a keyframe`() {
        val frame = SC4 + AUD + SC4 + SPS + SC4 + PPS + SC3 + SEI + SC3 + IDR
        assertArrayEquals(SC4 + IDR, AnnexB.toMuxerSample(frame))
    }

    @Test fun `all slices of a multi-slice frame are kept`() {
        assertArrayEquals(SC4 + IDR + SC4 + IDR, AnnexB.toMuxerSample(SC3 + IDR + SC3 + IDR))
        val canonical = SC4 + SLICE + SC4 + SLICE
        assertSame(canonical, AnnexB.toMuxerSample(canonical))
    }

    @Test fun `sample without picture data yields nothing`() {
        assertNull(AnnexB.toMuxerSample(SC4 + SEI))
        assertNull(AnnexB.toMuxerSample(ByteArray(0)))
    }
}
