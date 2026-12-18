package app.srtstreamer.media.tsmux

import app.srtstreamer.core.model.VideoCodec

import java.nio.ByteBuffer

/** Fixed layout of the transport stream this app produces (single program). */
object Ts {
    const val PACKET_SIZE = 188
    const val SYNC_BYTE = 0x47

    /** 7 TS packets: one SRT live-mode payload. */
    const val MAX_CHUNK_BYTES = 7 * PACKET_SIZE

    const val PAT_PID = 0x0000
    const val PMT_PID = 0x1000
    const val VIDEO_PID = 0x0100
    const val AUDIO_PID = 0x0101

    const val TRANSPORT_STREAM_ID = 1
    const val PROGRAM_NUMBER = 1

    const val STREAM_TYPE_H264 = 0x1B
    const val STREAM_TYPE_H265 = 0x24
    const val STREAM_TYPE_AAC_ADTS = 0x0F

    const val VIDEO_STREAM_ID = 0xE0
    const val AUDIO_STREAM_ID = 0xC0
}

/** CRC-32/MPEG-2: polynomial 0x04C11DB7, initial value 0xFFFFFFFF, no reflection, no final XOR. */
internal object Crc32Mpeg2 {
    private val table = IntArray(256).also { t ->
        for (i in 0 until 256) {
            var c = i shl 24
            repeat(8) { c = if (c < 0) (c shl 1) xor 0x04C11DB7 else c shl 1 }
            t[i] = c
        }
    }

    fun compute(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): Int {
        var crc = -1
        for (i in offset until offset + length) {
            crc = (crc shl 8) xor table[((crc ushr 24) xor (data[i].toInt() and 0xFF)) and 0xFF]
        }
        return crc
    }
}

/** Conversion of session-clock microseconds to the 90 kHz / 27 MHz stream clocks, with 33-bit wrap. */
internal object TsTime {
    const val WRAP_90K = 1L shl 33

    /** Microseconds to 33-bit 90 kHz ticks. */
    fun usTo90k(us: Long): Long = Math.floorMod(Math.floorDiv(us * 9, 100L), WRAP_90K)

    /** Writes a 5-byte PES timestamp. [prefix] is the 4-bit marker ('0010' PTS only, '0011' PTS of a pair, '0001' DTS). */
    fun writePesTimestamp(dst: ByteArray, offset: Int, prefix: Int, ticks90k: Long) {
        dst[offset] = ((prefix shl 4) or (((ticks90k ushr 30).toInt() and 0x07) shl 1) or 1).toByte()
        dst[offset + 1] = (ticks90k ushr 22).toByte()
        dst[offset + 2] = ((((ticks90k ushr 15).toInt() and 0x7F) shl 1) or 1).toByte()
        dst[offset + 3] = (ticks90k ushr 7).toByte()
        dst[offset + 4] = (((ticks90k.toInt() and 0x7F) shl 1) or 1).toByte()
    }

    /** Writes the 6-byte PCR field (33-bit base at 90 kHz, 6 reserved bits, 9-bit extension at 27 MHz). */
    fun writePcr(dst: ByteArray, offset: Int, us: Long) {
        val ticks27m = us * 27
        val base = Math.floorMod(Math.floorDiv(ticks27m, 300L), WRAP_90K)
        val ext = Math.floorMod(ticks27m, 300L).toInt()
        dst[offset] = (base ushr 25).toByte()
        dst[offset + 1] = (base ushr 17).toByte()
        dst[offset + 2] = (base ushr 9).toByte()
        dst[offset + 3] = (base ushr 1).toByte()
        dst[offset + 4] = (((base.toInt() and 1) shl 7) or 0x7E or (ext ushr 8)).toByte()
        dst[offset + 5] = ext.toByte()
    }
}

/** Builds the single-packet PAT and PMT. The continuity counter (low nibble of byte 3) is patched per send. */
internal object Psi {
    fun patPacket(): ByteArray {
        val section = ByteArray(16)
        section[0] = 0x00 // table_id
        putSectionHeader(section, Ts.TRANSPORT_STREAM_ID)
        section[8] = (Ts.PROGRAM_NUMBER shr 8).toByte()
        section[9] = Ts.PROGRAM_NUMBER.toByte()
        section[10] = (0xE0 or (Ts.PMT_PID shr 8)).toByte()
        section[11] = Ts.PMT_PID.toByte()
        putCrc(section)
        return wrap(Ts.PAT_PID, section)
    }

    fun pmtPacket(hasVideo: Boolean, hasAudio: Boolean, videoCodec: VideoCodec = VideoCodec.H264): ByteArray {
        val streams = (if (hasVideo) 1 else 0) + (if (hasAudio) 1 else 0)
        val section = ByteArray(16 + 5 * streams)
        section[0] = 0x02 // table_id
        putSectionHeader(section, Ts.PROGRAM_NUMBER)
        val pcrPid = if (hasVideo) Ts.VIDEO_PID else Ts.AUDIO_PID
        section[8] = (0xE0 or (pcrPid shr 8)).toByte()
        section[9] = pcrPid.toByte()
        section[10] = 0xF0.toByte() // program_info_length = 0
        section[11] = 0x00
        var p = 12
        val videoType = if (videoCodec == VideoCodec.H265) Ts.STREAM_TYPE_H265 else Ts.STREAM_TYPE_H264
        if (hasVideo) p = putStream(section, p, videoType, Ts.VIDEO_PID)
        if (hasAudio) p = putStream(section, p, Ts.STREAM_TYPE_AAC_ADTS, Ts.AUDIO_PID)
        putCrc(section)
        return wrap(Ts.PMT_PID, section)
    }

    private fun putSectionHeader(section: ByteArray, tableIdExtension: Int) {
        val sectionLength = section.size - 3
        section[1] = (0xB0 or (sectionLength shr 8)).toByte() // syntax indicator, '0', reserved
        section[2] = sectionLength.toByte()
        section[3] = (tableIdExtension shr 8).toByte()
        section[4] = tableIdExtension.toByte()
        section[5] = 0xC1.toByte() // reserved, version 0, current_next = 1
        section[6] = 0x00 // section_number
        section[7] = 0x00 // last_section_number
    }

    private fun putStream(section: ByteArray, offset: Int, streamType: Int, pid: Int): Int {
        section[offset] = streamType.toByte()
        section[offset + 1] = (0xE0 or (pid shr 8)).toByte()
        section[offset + 2] = pid.toByte()
        section[offset + 3] = 0xF0.toByte() // ES_info_length = 0
        section[offset + 4] = 0x00
        return offset + 5
    }

    private fun putCrc(section: ByteArray) {
        val n = section.size - 4
        val crc = Crc32Mpeg2.compute(section, 0, n)
        section[n] = (crc ushr 24).toByte()
        section[n + 1] = (crc ushr 16).toByte()
        section[n + 2] = (crc ushr 8).toByte()
        section[n + 3] = crc.toByte()
    }

    private fun wrap(pid: Int, section: ByteArray): ByteArray {
        val packet = ByteArray(Ts.PACKET_SIZE) { 0xFF.toByte() }
        packet[0] = Ts.SYNC_BYTE.toByte()
        packet[1] = (0x40 or (pid shr 8)).toByte() // payload_unit_start
        packet[2] = pid.toByte()
        packet[3] = 0x10 // payload only, cc patched on send
        packet[4] = 0x00 // pointer_field
        section.copyInto(packet, 5)
        return packet
    }
}

/**
 * ADTS header fields taken from an AudioSpecificConfig. Only object types that fit the 2-bit ADTS
 * profile (AAC Main/LC/SSR/LTP; the app uses LC) with a table sample rate are accepted.
 */
internal class AdtsHeader(val profile: Int, val sampleRateIndex: Int, val channelConfig: Int) {
    val sampleRate: Int get() = SAMPLE_RATES[sampleRateIndex]

    /** Duration of one 1024-sample access unit. */
    val frameDurationUs: Long get() = 1024L * 1_000_000L / sampleRate

    /** Writes the 7-byte header (no CRC) for an access unit of [payloadLength] bytes. */
    fun write(dst: ByteArray, offset: Int, payloadLength: Int) {
        val frameLength = payloadLength + SIZE
        dst[offset] = 0xFF.toByte()
        dst[offset + 1] = 0xF1.toByte() // sync, MPEG-4, layer 0, no CRC
        dst[offset + 2] = ((profile shl 6) or (sampleRateIndex shl 2) or (channelConfig shr 2)).toByte()
        dst[offset + 3] = (((channelConfig and 3) shl 6) or (frameLength shr 11)).toByte()
        dst[offset + 4] = (frameLength shr 3).toByte()
        dst[offset + 5] = (((frameLength and 7) shl 5) or 0x1F).toByte() // buffer fullness 0x7FF (VBR)
        dst[offset + 6] = 0xFC.toByte() // one raw data block
    }

    companion object {
        const val SIZE = 7
        const val MAX_PAYLOAD = 0x1FFF - SIZE

        val SAMPLE_RATES = intArrayOf(
            96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350,
        )

        /** @throws IllegalArgumentException if the config cannot be expressed as ADTS. */
        fun fromAudioSpecificConfig(config: ByteBuffer): AdtsHeader {
            val n = config.remaining()
            require(n >= 2) { "AudioSpecificConfig too short: $n bytes" }
            var bits = 0L
            val take = minOf(n, 5)
            for (i in 0 until take) bits = (bits shl 8) or (config.get(config.position() + i).toLong() and 0xFF)
            var left = take * 8
            fun read(count: Int): Int {
                require(left >= count) { "AudioSpecificConfig truncated" }
                left -= count
                return ((bits ushr left) and ((1L shl count) - 1)).toInt()
            }
            val objectType = read(5)
            require(objectType in 1..4) { "Unsupported AAC object type $objectType for ADTS" }
            var rateIndex = read(4)
            if (rateIndex == 15) {
                val rate = read(24)
                rateIndex = SAMPLE_RATES.indexOf(rate)
                require(rateIndex >= 0) { "Unsupported AAC sample rate $rate" }
            }
            require(rateIndex < SAMPLE_RATES.size) { "Reserved AAC sample rate index $rateIndex" }
            val channels = read(4)
            require(channels in 1..7) { "Unsupported AAC channel configuration $channels" }
            return AdtsHeader(objectType - 1, rateIndex, channels)
        }
    }
}
