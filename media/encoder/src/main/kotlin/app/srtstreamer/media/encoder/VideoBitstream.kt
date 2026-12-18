package app.srtstreamer.media.encoder

import app.srtstreamer.core.model.VideoCodec
import java.nio.ByteBuffer

/**
 * H.264 and H.265 byte-stream helpers. Nothing here changes the position or limit of a buffer passed in;
 * buffers are read from their position to their limit.
 */
object VideoBitstream {
    enum class Framing { ANNEX_B, AVCC, UNKNOWN }

    const val NAL_IDR = 5
    const val NAL_SPS = 7
    const val NAL_PPS = 8

    const val HEVC_NAL_VPS = 32
    const val HEVC_NAL_SPS = 33
    const val HEVC_NAL_PPS = 34

    /** `nal_unit_type` from the first header byte: 5 bits in H.264, 6 bits after the forbidden bit in H.265. */
    fun nalType(firstHeaderByte: Int, codec: VideoCodec): Int = when (codec) {
        VideoCodec.H264 -> firstHeaderByte and 0x1F
        VideoCodec.H265 -> (firstHeaderByte shr 1) and 0x3F
    }

    /** Parameter set types that make up the codec config, in the order a decoder wants them. */
    fun parameterSetTypes(codec: VideoCodec): List<Int> = when (codec) {
        VideoCodec.H264 -> listOf(NAL_SPS, NAL_PPS)
        VideoCodec.H265 -> listOf(HEVC_NAL_VPS, HEVC_NAL_SPS, HEVC_NAL_PPS)
    }

    private val START_CODE = byteArrayOf(0, 0, 0, 1)

    /** Length of the start code at the buffer's position: 3, 4, or 0 when there is none. */
    fun startCodeLength(buffer: ByteBuffer): Int = startCodeLengthAt(buffer, buffer.position())

    private fun startCodeLengthAt(buffer: ByteBuffer, index: Int): Int {
        val left = buffer.limit() - index
        if (left < 3 || buffer.get(index).toInt() != 0 || buffer.get(index + 1).toInt() != 0) return 0
        if (buffer.get(index + 2).toInt() == 1) return 3
        return if (left >= 4 && buffer.get(index + 2).toInt() == 0 && buffer.get(index + 3).toInt() == 1) 4 else 0
    }

    /**
     * True when the buffer is exactly a sequence of NAL units each preceded by a big-endian length
     * of [nalLengthSize] bytes.
     */
    fun isAvcc(buffer: ByteBuffer, nalLengthSize: Int = 4): Boolean {
        require(nalLengthSize in 1..4) { "NAL length size must be 1 to 4" }
        var index = buffer.position()
        val limit = buffer.limit()
        if (index == limit) return false
        while (index < limit) {
            if (limit - index < nalLengthSize) return false
            val length = readLength(buffer, index, nalLengthSize)
            index += nalLengthSize
            if (length <= 0 || length > limit - index) return false
            index += length.toInt()
        }
        return true
    }

    /**
     * How the buffer frames its NAL units. A four-byte start code settles it. A three-byte start
     * code is also what a length-prefixed NAL of 256 to 511 bytes starts with, so there the
     * buffer counts as length-prefixed if the lengths chain exactly to its end, which Annex B
     * data does not do by accident.
     */
    fun detectFraming(buffer: ByteBuffer, nalLengthSize: Int = 4): Framing {
        val startCode = startCodeLength(buffer)
        return when {
            startCode == 4 -> Framing.ANNEX_B
            isAvcc(buffer, nalLengthSize) -> Framing.AVCC
            startCode == 3 -> Framing.ANNEX_B
            else -> Framing.UNKNOWN
        }
    }

    /**
     * Rewrites length-prefixed NAL units as Annex B with four-byte start codes, in a new buffer.
     *
     * @throws IllegalArgumentException when the lengths do not chain to the end of the buffer.
     */
    fun avccToAnnexB(buffer: ByteBuffer, nalLengthSize: Int = 4): ByteBuffer {
        require(isAvcc(buffer, nalLengthSize)) { "not length-prefixed NAL units" }
        var units = 0
        var index = buffer.position()
        val limit = buffer.limit()
        while (index < limit) {
            index += nalLengthSize + readLength(buffer, index, nalLengthSize).toInt()
            units++
        }
        val out = ByteBuffer.allocate(buffer.remaining() + units * (START_CODE.size - nalLengthSize))
        val source = buffer.duplicate()
        index = buffer.position()
        while (index < limit) {
            val length = readLength(buffer, index, nalLengthSize).toInt()
            index += nalLengthSize
            out.put(START_CODE)
            source.limit(index + length).position(index)
            out.put(source)
            index += length
        }
        out.flip()
        return out
    }

    /**
     * Builds the Annex B codec config (SPS then PPS) from MediaFormat's `csd-0` and `csd-1`.
     * Each may be Annex B already (the usual case), a bare NAL unit, or, for `csd-0`, a whole
     * `avcC` configuration record. Returns null when there is nothing to build from.
     */
    fun configToAnnexB(csd0: ByteBuffer?, csd1: ByteBuffer?, codec: VideoCodec = VideoCodec.H264): ByteBuffer? {
        val parts = ArrayList<ByteBuffer>(2)
        if (csd0 != null && csd0.hasRemaining()) parts += parameterSetsToAnnexB(csd0, allowRecord = true, codec) ?: return null
        if (csd1 != null && csd1.hasRemaining()) parts += parameterSetsToAnnexB(csd1, allowRecord = false, codec) ?: return null
        if (parts.isEmpty()) return null
        val out = ByteBuffer.allocate(parts.sumOf { it.remaining() })
        parts.forEach { out.put(it) }
        out.flip()
        return out
    }

    private fun parameterSetsToAnnexB(csd: ByteBuffer, allowRecord: Boolean, codec: VideoCodec): ByteBuffer? {
        if (startCodeLength(csd) != 0) return csd.duplicate()
        if (allowRecord && csd.get(csd.position()).toInt() == 1) {
            when (codec) {
                VideoCodec.H264 -> if (csd.remaining() >= 7) return avcConfigurationRecordToAnnexB(csd)
                VideoCodec.H265 -> if (csd.remaining() >= 23) return hevcConfigurationRecordToAnnexB(csd)
            }
        }
        val out = ByteBuffer.allocate(START_CODE.size + csd.remaining())
        out.put(START_CODE).put(csd.duplicate())
        out.flip()
        return out
    }

    /** Parses an ISO 14496-15 AVCDecoderConfigurationRecord. Null when it is truncated. */
    fun avcConfigurationRecordToAnnexB(record: ByteBuffer): ByteBuffer? {
        val source = record.duplicate()
        val limit = record.limit()
        var index = record.position()
        if (limit - index < 7) return null
        val out = ByteBuffer.allocate(record.remaining() * 2)
        index += 5
        var count = record.get(index++).toInt() and 0x1F
        for (pass in 0..1) {
            repeat(count) {
                if (limit - index < 2) return null
                val length = readLength(record, index, 2).toInt()
                index += 2
                if (length == 0 || length > limit - index) return null
                out.put(START_CODE)
                source.limit(index + length).position(index)
                out.put(source)
                index += length
            }
            if (pass == 0) {
                if (index >= limit) return null
                count = record.get(index++).toInt() and 0xFF
            }
        }
        out.flip()
        return out
    }

    /**
     * Parses an ISO 14496-15 HEVCDecoderConfigurationRecord (`hvcC`): 22 header bytes, then
     * arrays of VPS, SPS, PPS and SEI units. Null when it is truncated.
     */
    fun hevcConfigurationRecordToAnnexB(record: ByteBuffer): ByteBuffer? {
        val source = record.duplicate()
        val limit = record.limit()
        var index = record.position() + 22
        if (index >= limit) return null
        val out = ByteBuffer.allocate(record.remaining() * 2)
        val arrays = record.get(index++).toInt() and 0xFF
        repeat(arrays) {
            if (limit - index < 3) return null
            index++ // array_completeness, reserved, NAL_unit_type
            val count = readLength(record, index, 2).toInt()
            index += 2
            repeat(count) {
                if (limit - index < 2) return null
                val length = readLength(record, index, 2).toInt()
                index += 2
                if (length == 0 || length > limit - index) return null
                out.put(START_CODE)
                source.limit(index + length).position(index)
                out.put(source)
                index += length
            }
        }
        out.flip()
        return out
    }

    /** `nal_unit_type` of every NAL unit in an Annex B buffer, in order. */
    fun nalUnitTypes(annexB: ByteBuffer, codec: VideoCodec = VideoCodec.H264): List<Int> {
        val types = ArrayList<Int>()
        forEachNalUnit(annexB) { start, _ -> types += nalType(annexB.get(start).toInt(), codec) }
        return types
    }

    /**
     * Copies the parameter sets (SPS and PPS, plus VPS for H.265) out of an Annex B access unit,
     * for encoders that only send them in band. Null unless all of them are present.
     */
    fun extractParameterSets(annexB: ByteBuffer, codec: VideoCodec = VideoCodec.H264): ByteBuffer? {
        val wanted = parameterSetTypes(codec)
        var size = 0
        val seen = HashSet<Int>()
        forEachNalUnit(annexB) { start, end ->
            val type = nalType(annexB.get(start).toInt(), codec)
            if (type in wanted) {
                size += START_CODE.size + (end - start)
                seen += type
            }
        }
        if (seen.size != wanted.size) return null
        val out = ByteBuffer.allocate(size)
        val source = annexB.duplicate()
        forEachNalUnit(annexB) { start, end ->
            val type = nalType(annexB.get(start).toInt(), codec)
            if (type in wanted) {
                out.put(START_CODE)
                source.limit(end).position(start)
                out.put(source)
            }
        }
        out.flip()
        return out
    }

    /**
     * Calls [action] with the absolute start (first byte after the start code) and end of every
     * non-empty NAL unit. Trailing zero bytes before the next start code are left in the unit,
     * which is harmless for reading the header.
     */
    private inline fun forEachNalUnit(annexB: ByteBuffer, action: (start: Int, end: Int) -> Unit) {
        val limit = annexB.limit()
        var index = annexB.position()
        var unitStart = -1
        while (index + 3 <= limit) {
            if (annexB.get(index).toInt() == 0 && annexB.get(index + 1).toInt() == 0 && annexB.get(index + 2).toInt() == 1) {
                if (unitStart >= 0) {
                    // A four-byte start code leaves its leading zero at the end of the previous unit.
                    val end = if (index > unitStart && annexB.get(index - 1).toInt() == 0) index - 1 else index
                    if (end > unitStart) action(unitStart, end)
                }
                unitStart = index + 3
                index += 3
            } else {
                index++
            }
        }
        if (unitStart in 0 until limit) action(unitStart, limit)
    }

    private fun readLength(buffer: ByteBuffer, index: Int, size: Int): Long {
        var value = 0L
        for (i in 0 until size) value = (value shl 8) or (buffer.get(index + i).toLong() and 0xFF)
        return value
    }
}
