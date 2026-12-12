package app.srtstreamer.media.encoder

import app.srtstreamer.media.encoder.VideoBitstream.Framing
import java.nio.ByteBuffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoBitstreamTest {
    private val sps = bytes(0x67, 0x64, 0x00, 0x1F, 0xAC)
    private val pps = bytes(0x68, 0xEE, 0x3C, 0x80)
    private val idr = bytes(0x65, 0x88, 0x84, 0x00, 0x33, 0xFF)
    private val slice = bytes(0x41, 0x9A, 0x24)

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }
    private fun buffer(vararg parts: ByteArray): ByteBuffer = ByteBuffer.wrap(parts.fold(ByteArray(0)) { acc, part -> acc + part })
    private fun ByteBuffer.toArray(): ByteArray = ByteArray(remaining()).also { duplicate().get(it) }
    private val sc4 = bytes(0, 0, 0, 1)
    private val sc3 = bytes(0, 0, 1)
    private fun len4(nal: ByteArray) = bytes(nal.size ushr 24, (nal.size ushr 16) and 0xFF, (nal.size ushr 8) and 0xFF, nal.size and 0xFF)
    private fun len2(nal: ByteArray) = bytes((nal.size ushr 8) and 0xFF, nal.size and 0xFF)

    @Test
    fun startCodesAreRecognised() {
        assertEquals(4, VideoBitstream.startCodeLength(buffer(sc4, idr)))
        assertEquals(3, VideoBitstream.startCodeLength(buffer(sc3, idr)))
        assertEquals(0, VideoBitstream.startCodeLength(buffer(idr)))
        assertEquals(0, VideoBitstream.startCodeLength(buffer(bytes(0, 0))))
        assertEquals(0, VideoBitstream.startCodeLength(buffer(bytes(0, 0, 0))))
        assertEquals(0, VideoBitstream.startCodeLength(ByteBuffer.allocate(0)))
    }

    @Test
    fun startCodeIsReadAtThePositionNotAtZero() {
        val data = buffer(bytes(0xAA, 0xBB), sc4, idr)
        data.position(2)
        assertEquals(4, VideoBitstream.startCodeLength(data))
        assertEquals(Framing.ANNEX_B, VideoBitstream.detectFraming(data))
        assertEquals(2, data.position())
    }

    @Test
    fun annexBIsDetected() {
        assertEquals(Framing.ANNEX_B, VideoBitstream.detectFraming(buffer(sc4, sps, sc4, pps, sc4, idr)))
        assertEquals(Framing.ANNEX_B, VideoBitstream.detectFraming(buffer(sc3, slice)))
    }

    @Test
    fun lengthPrefixedUnitsAreDetected() {
        assertEquals(Framing.AVCC, VideoBitstream.detectFraming(buffer(len4(idr), idr)))
        assertEquals(Framing.AVCC, VideoBitstream.detectFraming(buffer(len4(sps), sps, len4(pps), pps, len4(idr), idr)))
    }

    @Test
    fun garbageIsNeither() {
        assertEquals(Framing.UNKNOWN, VideoBitstream.detectFraming(buffer(idr)))
        assertEquals(Framing.UNKNOWN, VideoBitstream.detectFraming(buffer(bytes(0, 0, 0, 9), idr)))
        assertEquals(Framing.UNKNOWN, VideoBitstream.detectFraming(ByteBuffer.allocate(0)))
        assertFalse(VideoBitstream.isAvcc(buffer(bytes(0, 0, 0, 0))))
        assertFalse(VideoBitstream.isAvcc(buffer(len4(idr), idr, bytes(0, 0))))
    }

    @Test
    fun lengthBetween256And511IsNotMistakenForAThreeByteStartCode() {
        // A 4-byte length of 0x0000012C starts with 00 00 01, like a 3-byte start code.
        val nal = ByteArray(300) { if (it == 0) 0x65 else 0x55 }
        val data = buffer(len4(nal), nal)
        assertEquals(3, VideoBitstream.startCodeLength(data))
        assertEquals(Framing.AVCC, VideoBitstream.detectFraming(data))
        assertArrayEquals(sc4 + nal, VideoBitstream.avccToAnnexB(data).toArray())
    }

    @Test
    fun avccIsRewrittenWithStartCodes() {
        val data = buffer(len4(sps), sps, len4(pps), pps, len4(idr), idr)
        val out = VideoBitstream.avccToAnnexB(data)
        assertArrayEquals(sc4 + sps + sc4 + pps + sc4 + idr, out.toArray())
        assertEquals(0, data.position())
        assertEquals(Framing.ANNEX_B, VideoBitstream.detectFraming(out))
    }

    @Test
    fun avccWithShorterLengthFieldsIsRewritten() {
        val data = buffer(len2(idr), idr, len2(slice), slice)
        assertTrue(VideoBitstream.isAvcc(data, nalLengthSize = 2))
        assertArrayEquals(sc4 + idr + sc4 + slice, VideoBitstream.avccToAnnexB(data, nalLengthSize = 2).toArray())
    }

    @Test
    fun avccConversionHonoursPositionAndLimit() {
        val backing = buffer(bytes(0xEE), len4(idr), idr, bytes(0xEE, 0xEE))
        backing.position(1).limit(1 + 4 + idr.size)
        assertArrayEquals(sc4 + idr, VideoBitstream.avccToAnnexB(backing).toArray())
    }

    @Test
    fun malformedAvccIsRejected() {
        assertThrows(IllegalArgumentException::class.java) { VideoBitstream.avccToAnnexB(buffer(bytes(0, 0, 0, 50), idr)) }
        assertThrows(IllegalArgumentException::class.java) { VideoBitstream.avccToAnnexB(buffer(sc4, idr)) }
    }

    @Test
    fun annexBCsdIsPassedThrough() {
        val config = VideoBitstream.configToAnnexB(buffer(sc4, sps), buffer(sc4, pps))!!
        assertArrayEquals(sc4 + sps + sc4 + pps, config.toArray())
        assertEquals(listOf(VideoBitstream.NAL_SPS, VideoBitstream.NAL_PPS), VideoBitstream.nalUnitTypes(config))
    }

    @Test
    fun combinedCsd0IsEnough() {
        val config = VideoBitstream.configToAnnexB(buffer(sc4, sps, sc4, pps), null)!!
        assertArrayEquals(sc4 + sps + sc4 + pps, config.toArray())
    }

    @Test
    fun bareParameterSetsGetStartCodes() {
        val config = VideoBitstream.configToAnnexB(buffer(sps), buffer(pps))!!
        assertArrayEquals(sc4 + sps + sc4 + pps, config.toArray())
    }

    @Test
    fun avcConfigurationRecordIsUnpacked() {
        val record = buffer(bytes(1, 0x64, 0x00, 0x1F, 0xFF, 0xE1), len2(sps), sps, bytes(1), len2(pps), pps)
        val config = VideoBitstream.configToAnnexB(record, null)!!
        assertArrayEquals(sc4 + sps + sc4 + pps, config.toArray())
    }

    @Test
    fun truncatedConfigurationRecordGivesNothing() {
        val record = buffer(bytes(1, 0x64, 0x00, 0x1F, 0xFF, 0xE1), len2(sps), sps.copyOf(2))
        assertNull(VideoBitstream.avcConfigurationRecordToAnnexB(record))
        assertNull(VideoBitstream.configToAnnexB(record, null))
        assertNull(VideoBitstream.configToAnnexB(null, null))
        assertNull(VideoBitstream.configToAnnexB(ByteBuffer.allocate(0), null))
    }

    @Test
    fun nalTypesAreListedAcrossBothStartCodeLengths() {
        val data = buffer(sc4, sps, sc3, pps, sc4, idr, sc3, slice)
        assertEquals(listOf(7, 8, 5, 1), VideoBitstream.nalUnitTypes(data))
        assertEquals(emptyList<Int>(), VideoBitstream.nalUnitTypes(buffer(idr)))
    }

    @Test
    fun inBandParameterSetsAreExtracted() {
        val keyFrame = buffer(sc4, bytes(0x09, 0xF0), sc4, sps, sc4, pps, sc3, idr)
        assertArrayEquals(sc4 + sps + sc4 + pps, VideoBitstream.extractParameterSets(keyFrame)!!.toArray())
        assertEquals(0, keyFrame.position())
        assertNull(VideoBitstream.extractParameterSets(buffer(sc4, idr)))
        assertNull(VideoBitstream.extractParameterSets(buffer(sc4, sps, sc4, idr)))
    }
}
