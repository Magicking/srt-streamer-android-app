package app.srtstreamer.recording

import app.srtstreamer.core.model.VideoCodec

/** SPS and PPS, each prefixed with a 4-byte start code (the form `csd-0` / `csd-1` take). */
internal class H264Config(val sps: ByteArray, val pps: ByteArray)

/** H.264 and H.265 Annex B byte-stream helpers. Pure JVM. */
internal object AnnexB {
    const val HEVC_NAL_VPS = 32
    const val HEVC_NAL_SPS = 33
    const val HEVC_NAL_PPS = 34

    const val NAL_SLICE = 1
    const val NAL_IDR = 5
    const val NAL_SEI = 6
    const val NAL_SPS = 7
    const val NAL_PPS = 8
    const val NAL_AUD = 9

    /** Location of one NAL unit (header byte included, start code excluded) inside a buffer. */
    class Nal(val offset: Int, val length: Int, val type: Int)

    private val START_CODE = byteArrayOf(0, 0, 0, 1)

    /** Finds every NAL unit in [data]. Accepts 3- and 4-byte start codes; ignores bytes before the first. */
    fun nalUnits(
        data: ByteArray,
        offset: Int = 0,
        length: Int = data.size - offset,
        codec: VideoCodec = VideoCodec.H264,
    ): List<Nal> {
        val end = offset + length
        val result = ArrayList<Nal>(4)
        var nalStart = -1
        var i = offset
        while (i + 2 < end) {
            // Skip quickly: a start code ends in 0x01, preceded by two zero bytes.
            val b2 = data[i + 2].toInt()
            if (b2 > 1 || b2 < 0) {
                i += 3
                continue
            }
            if (b2 == 1 && data[i].toInt() == 0 && data[i + 1].toInt() == 0) {
                if (nalStart >= 0) addNal(data, nalStart, i, result, codec)
                nalStart = i + 3
                i += 3
            } else {
                i++
            }
        }
        if (nalStart >= 0) addNal(data, nalStart, end, result, codec)
        return result
    }

    private fun addNal(data: ByteArray, start: Int, limit: Int, out: MutableList<Nal>, codec: VideoCodec) {
        // A NAL unit never ends in 0x00, so trailing zeros belong to the next (4-byte) start code
        // or are trailing_zero_8bits padding.
        var end = limit
        while (end > start && data[end - 1].toInt() == 0) end--
        if (end > start) {
            val header = data[start].toInt()
            val type = if (codec == VideoCodec.H265) (header shr 1) and 0x3F else header and 0x1F
            out.add(Nal(start, end - start, type))
        }
    }

    /**
     * Pulls the first SPS and first PPS out of an Annex B buffer (other NAL units such as AUD or
     * SEI are skipped). Returns null unless both are present.
     */
    fun splitConfig(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): H264Config? {
        var sps: ByteArray? = null
        var pps: ByteArray? = null
        for (nal in nalUnits(data, offset, length)) {
            when (nal.type) {
                NAL_SPS -> if (sps == null) sps = withStartCode(data, nal)
                NAL_PPS -> if (pps == null) pps = withStartCode(data, nal)
            }
        }
        return if (sps != null && pps != null) H264Config(sps, pps) else null
    }

    /**
     * The H.265 track's `csd-0`: the first VPS, SPS and PPS, in that order, each behind a 4-byte
     * start code. Null unless all three are present.
     */
    fun splitHevcConfig(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): ByteArray? {
        val found = HashMap<Int, ByteArray>()
        for (nal in nalUnits(data, offset, length, VideoCodec.H265)) {
            if (nal.type in HEVC_NAL_VPS..HEVC_NAL_PPS && nal.type !in found) found[nal.type] = withStartCode(data, nal)
        }
        if (found.size != 3) return null
        return found.getValue(HEVC_NAL_VPS) + found.getValue(HEVC_NAL_SPS) + found.getValue(HEVC_NAL_PPS)
    }

    /**
     * The track's codec-specific data, as MediaMuxer wants it: SPS and PPS as two buffers for
     * H.264, one buffer of VPS+SPS+PPS for H.265. Null unless every parameter set is present.
     */
    fun trackCsd(data: ByteArray, codec: VideoCodec): List<ByteArray>? = when (codec) {
        VideoCodec.H264 -> splitConfig(data)?.let { listOf(it.sps, it.pps) }
        VideoCodec.H265 -> splitHevcConfig(data)?.let { listOf(it) }
    }

    /**
     * Rewrites one access unit into what MediaMuxer's MPEG-4 writer handles reliably on every API
     * level: VCL NAL units only (types 1 to 5), each behind a 4-byte start code.
     *
     * The writer strips exactly one leading 4-byte start code and length-prefixes the rest; it
     * splits further NAL units assuming 4-byte start codes, and on older releases only looks for
     * them in the first 64 bytes. Parameter sets live in the sample description (csd), so inline
     * SPS/PPS, AUD and SEI are dropped rather than relying on that split.
     *
     * Returns [data] itself when it is already in that form, or null when there is no VCL NAL.
     * For H.265 the VCL units are types 0 to 31.
     */
    fun toMuxerSample(data: ByteArray, codec: VideoCodec = VideoCodec.H264): ByteArray? {
        val nals = nalUnits(data, codec = codec)
        var vclCount = 0
        var size = 0
        for (nal in nals) {
            if (isVcl(nal.type, codec)) {
                vclCount++
                size += 4 + nal.length
            }
        }
        if (vclCount == 0) return null
        if (vclCount == nals.size && size == data.size) return data // already canonical
        val out = ByteArray(size)
        var pos = 0
        for (nal in nals) {
            if (!isVcl(nal.type, codec)) continue
            System.arraycopy(START_CODE, 0, out, pos, 4)
            System.arraycopy(data, nal.offset, out, pos + 4, nal.length)
            pos += 4 + nal.length
        }
        return out
    }

    private fun isVcl(type: Int, codec: VideoCodec) =
        if (codec == VideoCodec.H265) type <= 31 else type in NAL_SLICE..NAL_IDR

    private fun withStartCode(data: ByteArray, nal: Nal): ByteArray {
        val out = ByteArray(4 + nal.length)
        System.arraycopy(START_CODE, 0, out, 0, 4)
        System.arraycopy(data, nal.offset, out, 4, nal.length)
        return out
    }
}
