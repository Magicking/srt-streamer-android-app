package app.srtstreamer.media.tsmux

import app.srtstreamer.core.model.EncodedFrame
import app.srtstreamer.core.model.TrackType
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

/** Collects muxer output and checks the per-chunk contract on every call. */
class CollectingSink : TsChunkSink {
    private val out = ByteArrayOutputStream()
    val chunkSizes = ArrayList<Int>()

    @Synchronized
    override fun onChunk(buffer: ByteArray, offset: Int, length: Int) {
        assertTrue("chunk of $length bytes", length in 188..Ts.MAX_CHUNK_BYTES)
        assertEquals(0, length % 188)
        for (p in offset until offset + length step 188) assertEquals(0x47, buffer[p].toInt())
        chunkSizes += length
        out.write(buffer, offset, length)
    }

    @Synchronized
    fun bytes(): ByteArray = out.toByteArray()

    fun packets(): List<TsPacket> = parsePackets(bytes())
}

class TsPacket(val index: Int, val raw: ByteArray) {
    val pid = ((raw[1].toInt() and 0x1F) shl 8) or (raw[2].toInt() and 0xFF)
    val pusi = raw[1].toInt() and 0x40 != 0
    val transportError = raw[1].toInt() and 0x80 != 0
    val scrambling = (raw[3].toInt() shr 6) and 3
    val hasAdaptation = raw[3].toInt() and 0x20 != 0
    val hasPayload = raw[3].toInt() and 0x10 != 0
    val cc = raw[3].toInt() and 0x0F
    val adaptationLength = if (hasAdaptation) raw[4].toInt() and 0xFF else -1
    private val afFlags = if (adaptationLength > 0) raw[5].toInt() and 0xFF else 0
    val randomAccess = afFlags and 0x40 != 0
    val hasPcr = afFlags and 0x10 != 0

    /** PCR in 27 MHz ticks, or -1. */
    val pcr27m: Long = if (hasPcr) {
        val b = LongArray(6) { raw[6 + it].toLong() and 0xFF }
        val base = (b[0] shl 25) or (b[1] shl 17) or (b[2] shl 9) or (b[3] shl 1) or (b[4] shr 7)
        val ext = ((b[4] and 1) shl 8) or b[5]
        assertEquals("PCR reserved bits", 0x7E, (b[4] and 0x7E).toInt())
        assertTrue(ext < 300)
        base * 300 + ext
    } else -1

    val payload: ByteArray = if (!hasPayload) ByteArray(0) else {
        val start = 4 + (if (hasAdaptation) 1 + adaptationLength else 0)
        raw.copyOfRange(start, 188)
    }

    init {
        assertEquals(0x47, raw[0].toInt())
        assertTrue("packet must carry adaptation and/or payload", hasAdaptation || hasPayload)
        if (hasAdaptation) {
            assertTrue(adaptationLength <= if (hasPayload) 182 else 183)
            if (!hasPayload) assertEquals(183, adaptationLength)
            // Everything after flags and PCR must be stuffing.
            val stuffingStart = 5 + (if (adaptationLength > 0) 1 else 0) + (if (hasPcr) 6 else 0)
            for (i in stuffingStart until 5 + adaptationLength) assertEquals(0xFF, raw[i].toInt() and 0xFF)
        }
    }
}

fun parsePackets(bytes: ByteArray): List<TsPacket> {
    assertEquals(0, bytes.size % 188)
    return List(bytes.size / 188) { TsPacket(it, bytes.copyOfRange(it * 188, it * 188 + 188)) }
}

/** Payload packets increment the counter modulo 16; adaptation-only packets repeat the last value. */
fun assertContinuity(packets: List<TsPacket>) {
    val last = HashMap<Int, Int>()
    for (p in packets) {
        val prev = last[p.pid]
        if (p.hasPayload) {
            if (prev != null) assertEquals("cc on pid ${p.pid} at packet ${p.index}", (prev + 1) and 0x0F, p.cc)
            last[p.pid] = p.cc
        } else if (prev != null) {
            assertEquals("cc of payload-less packet ${p.index}", prev, p.cc)
        }
    }
}

class Pes(
    val pid: Int,
    val firstPacket: TsPacket,
    val streamId: Int,
    val lengthField: Int,
    val dataAlignment: Boolean,
    val pts: Long,
    val dts: Long?,
    val payload: ByteArray,
)

private fun pesTimestamp(b: ByteArray, o: Int, expectedPrefix: Int): Long {
    assertEquals("timestamp prefix", expectedPrefix, (b[o].toInt() shr 4) and 0x0F)
    assertEquals(1, b[o].toInt() and 1)
    assertEquals(1, b[o + 2].toInt() and 1)
    assertEquals(1, b[o + 4].toInt() and 1)
    return (((b[o].toLong() shr 1) and 7) shl 30) or
        ((b[o + 1].toLong() and 0xFF) shl 22) or
        (((b[o + 2].toLong() and 0xFF) shr 1) shl 15) or
        ((b[o + 3].toLong() and 0xFF) shl 7) or
        ((b[o + 4].toLong() and 0xFF) shr 1)
}

fun parsePes(packets: List<TsPacket>, pid: Int): List<Pes> {
    val result = ArrayList<Pes>()
    var first: TsPacket? = null
    val acc = ByteArrayOutputStream()
    fun finish() {
        val f = first ?: return
        val b = acc.toByteArray()
        assertEquals(0, b[0].toInt()); assertEquals(0, b[1].toInt()); assertEquals(1, b[2].toInt())
        val lengthField = ((b[4].toInt() and 0xFF) shl 8) or (b[5].toInt() and 0xFF)
        assertEquals(0x80, b[6].toInt() and 0xC0)
        val flags = (b[7].toInt() and 0xC0) shr 6
        val headerLength = b[8].toInt() and 0xFF
        val pts: Long
        var dts: Long? = null
        when (flags) {
            2 -> { assertEquals(5, headerLength); pts = pesTimestamp(b, 9, 2) }
            3 -> { assertEquals(10, headerLength); pts = pesTimestamp(b, 9, 3); dts = pesTimestamp(b, 14, 1) }
            else -> throw AssertionError("PES without PTS")
        }
        if (lengthField != 0) assertEquals("PES_packet_length", b.size - 6, lengthField)
        result += Pes(pid, f, b[3].toInt() and 0xFF, lengthField, b[6].toInt() and 0x04 != 0, pts, dts,
            b.copyOfRange(9 + headerLength, b.size))
    }
    for (p in packets) {
        if (p.pid != pid || !p.hasPayload) continue
        if (p.pusi) { finish(); acc.reset(); first = p }
        assertTrue("payload before first PES start", first != null)
        acc.write(p.payload)
    }
    finish()
    return result
}

/** Splits an Annex B buffer into NAL unit types, in order. */
fun nalTypes(annexB: ByteArray): List<Int> = splitNals(annexB).map { it[startCodeLength(it)].toInt() and 0x1F }

fun startCodeLength(nal: ByteArray): Int = if (nal[2].toInt() == 1) 3 else 4

/** Splits Annex B into NAL units, each keeping its own start code (3 or 4 bytes). */
fun splitNals(b: ByteArray): List<ByteArray> {
    val starts = ArrayList<Int>()
    var i = 0
    while (i + 3 <= b.size) {
        if (b[i].toInt() == 0 && b[i + 1].toInt() == 0 && b[i + 2].toInt() == 1) {
            starts += if (i > 0 && b[i - 1].toInt() == 0 && (starts.isEmpty() || starts.last() < i - 1)) i - 1 else i
            i += 3
        } else i++
    }
    return starts.mapIndexed { n, s -> b.copyOfRange(s, if (n + 1 < starts.size) starts[n + 1] else b.size) }
}

fun nal(type: Int, payloadSize: Int, longStartCode: Boolean = true, fill: Int = 0xAB): ByteArray {
    val sc = if (longStartCode) byteArrayOf(0, 0, 0, 1) else byteArrayOf(0, 0, 1)
    return sc + byteArrayOf((0x60 or type).toByte()) + ByteArray(payloadSize) { fill.toByte() }
}

val SPS = nal(7, 12, fill = 0x71)
val PPS = nal(8, 4, fill = 0x81)
val AUD_NAL = byteArrayOf(0, 0, 0, 1, 0x09, 0xF0.toByte())

/** AudioSpecificConfig: AAC-LC, 48 kHz, stereo. */
val ASC_LC_48K_STEREO = byteArrayOf(0x11, 0x90.toByte())

fun videoFrame(ptsUs: Long, data: ByteArray, key: Boolean = false, dtsUs: Long = ptsUs) =
    EncodedFrame(TrackType.VIDEO, ByteBuffer.wrap(data), ptsUs, dtsUs, isKeyFrame = key)

fun videoConfig(data: ByteArray = SPS + PPS) =
    EncodedFrame(TrackType.VIDEO, ByteBuffer.wrap(data), 0, isConfig = true)

fun audioFrame(ptsUs: Long, data: ByteArray) = EncodedFrame(TrackType.AUDIO, ByteBuffer.wrap(data), ptsUs)

fun audioConfig(asc: ByteArray = ASC_LC_48K_STEREO) =
    EncodedFrame(TrackType.AUDIO, ByteBuffer.wrap(asc), 0, isConfig = true)

const val AUDIO_FRAME_US_48K = 1024L * 1_000_000L / 48_000L
