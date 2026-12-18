package app.srtstreamer.media.tsmux

import app.srtstreamer.core.model.EncodedFrame
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TsMuxerTest {

    private val lead90k = 200_000L * 9 / 100

    private fun muxer(sink: TsChunkSink, video: Boolean = true, audio: Boolean = true) =
        TsMuxer(TsMuxerConfig(hasVideo = video, hasAudio = audio), sink)

    /** Interleaves [seconds] of video at [fps] (keyframe every [gop]) and 48 kHz audio by timestamp. */
    private fun feedAv(
        mux: TsMuxer, seconds: Double, fps: Int = 30, gop: Int = 30, baseUs: Long = 0,
        videoSize: (Int) -> Int = { if (it % gop == 0) 6000 else 900 },
    ): Pair<List<EncodedFrame>, List<EncodedFrame>> {
        mux.onFrame(videoConfig())
        mux.onFrame(audioConfig())
        val video = List((seconds * fps).toInt()) { n ->
            val key = n % gop == 0
            videoFrame(baseUs + n * 1_000_000L / fps, nal(if (key) 5 else 1, videoSize(n), fill = 0x20 + n % 200), key)
        }
        val audio = List((seconds * 1_000_000 / AUDIO_FRAME_US_48K).toInt()) { n ->
            audioFrame(baseUs + n * 1024L * 1_000_000L / 48_000L, ByteArray(170 + n % 40) { (n + it).toByte() })
        }
        (video + audio).sortedBy { it.dtsUs }.forEach(mux::onFrame)
        return video to audio
    }

    // ------------------------------------------------------------ primitives

    @Test
    fun crc32Mpeg2KnownVectors() {
        assertEquals(0x0376E6E7, Crc32Mpeg2.compute("123456789".toByteArray(Charsets.US_ASCII)))
        assertEquals(-1, Crc32Mpeg2.compute(ByteArray(0)))
        // A PAT section taken from an ffmpeg-produced stream (tsid 1, program 1 -> PMT 0x1000).
        val pat = byteArrayOf(0x00, 0xB0.toByte(), 0x0D, 0x00, 0x01, 0xC1.toByte(), 0x00, 0x00,
            0x00, 0x01, 0xF0.toByte(), 0x00, 0x2A, 0xB1.toByte(), 0x04, 0xB2.toByte())
        assertEquals(0, Crc32Mpeg2.compute(pat))
    }

    @Test
    fun ptsEncodingAndWrap() {
        assertEquals(0L, TsTime.usTo90k(0))
        assertEquals(90_000L, TsTime.usTo90k(1_000_000))
        assertEquals(3_000L, TsTime.usTo90k(33_334))
        // 2^33 ticks = 95443717688.8.. us; the tick after the last one wraps to 0.
        val wrapUs = 95_443_717_689L
        assertEquals(TsTime.WRAP_90K - 1, TsTime.usTo90k(wrapUs - 2))
        assertEquals(0L, TsTime.usTo90k(wrapUs))
        assertEquals(90_000L, TsTime.usTo90k(wrapUs + 1_000_000))
        assertEquals(TsTime.WRAP_90K - 9, TsTime.usTo90k(-100))

        val b = ByteArray(5)
        TsTime.writePesTimestamp(b, 0, 0x2, 0x1FFFFFFFFL)
        assertArrayEquals(byteArrayOf(0x2F, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte()), b)
        TsTime.writePesTimestamp(b, 0, 0x3, 0)
        assertArrayEquals(byteArrayOf(0x31, 0x00, 0x01, 0x00, 0x01), b)
        TsTime.writePesTimestamp(b, 0, 0x1, 0x123456789L)
        val v = 0x123456789L
        assertEquals(0x10 or ((v shr 30).toInt() shl 1) or 1, b[0].toInt() and 0xFF)
        assertEquals(((v shr 22) and 0xFF).toInt(), b[1].toInt() and 0xFF)
        assertEquals((((v shr 15) and 0x7F).toInt() shl 1) or 1, b[2].toInt() and 0xFF)
        assertEquals(((v shr 7) and 0xFF).toInt(), b[3].toInt() and 0xFF)
        assertEquals(((v and 0x7F).toInt() shl 1) or 1, b[4].toInt() and 0xFF)
    }

    @Test
    fun pcrEncodingAndWrap() {
        fun pcrOf(us: Long): Long {
            val raw = ByteArray(188)
            raw[0] = 0x47; raw[3] = 0x20; raw[4] = 183.toByte(); raw[5] = 0x10
            TsTime.writePcr(raw, 6, us)
            java.util.Arrays.fill(raw, 12, 188, 0xFF.toByte())
            return TsPacket(0, raw).pcr27m
        }
        assertEquals(0L, pcrOf(0))
        assertEquals(27L, pcrOf(1))
        assertEquals(27_000_000L, pcrOf(1_000_000))
        assertEquals(5L * 300 + 93, pcrOf(59)) // 1593 ticks: base 5, extension 93
        val wrap27m = TsTime.WRAP_90K * 300
        val wrapUs = 95_443_717_689L // first microsecond past the wrap
        assertEquals(wrapUs * 27 - wrap27m, pcrOf(wrapUs))
        assertEquals((wrapUs - 1) * 27, pcrOf(wrapUs - 1))
        assertTrue(pcrOf(wrapUs) < 27)
    }

    @Test
    fun adtsHeaderFields() {
        val h = AdtsHeader.fromAudioSpecificConfig(ByteBuffer.wrap(ASC_LC_48K_STEREO))
        assertEquals(1, h.profile) // AAC-LC
        assertEquals(3, h.sampleRateIndex)
        assertEquals(48_000, h.sampleRate)
        assertEquals(2, h.channelConfig)
        val b = ByteArray(7)
        h.write(b, 0, 371)
        // profile 01, rate index 0011, channels 010, frame length 378, fullness 0x7FF, one block.
        assertArrayEquals(byteArrayOf(0xFF.toByte(), 0xF1.toByte(), 0x4C, 0x80.toByte(), 0x2F, 0x5F, 0xFC.toByte()), b)
        assertEquals(378, ((b[3].toInt() and 3) shl 11) or ((b[4].toInt() and 0xFF) shl 3) or ((b[5].toInt() and 0xFF) shr 5))

        // 44.1 kHz mono LC = 00010 0100 0001 000
        val mono = AdtsHeader.fromAudioSpecificConfig(ByteBuffer.wrap(byteArrayOf(0x12, 0x08)))
        assertEquals(4, mono.sampleRateIndex); assertEquals(1, mono.channelConfig)
        // Explicit 24-bit rate (index 15) that maps onto the table: LC, 48000, stereo.
        // 00010 1111 000000001011101110000000 0010 000 -> 0x17 0x80 0x5D 0xC0 0x10
        val explicit = AdtsHeader.fromAudioSpecificConfig(
            ByteBuffer.wrap(byteArrayOf(0x17, 0x80.toByte(), 0x5D, 0xC0.toByte(), 0x10)))
        assertEquals(3, explicit.sampleRateIndex); assertEquals(2, explicit.channelConfig)
        // HE-AAC (object type 5) cannot be signalled in ADTS.
        assertThrows(IllegalArgumentException::class.java) {
            AdtsHeader.fromAudioSpecificConfig(ByteBuffer.wrap(byteArrayOf(0x2B, 0x92.toByte(), 0x08, 0x00)))
        }
        assertThrows(IllegalArgumentException::class.java) {
            AdtsHeader.fromAudioSpecificConfig(ByteBuffer.wrap(byteArrayOf(0x11)))
        }
    }

    // ------------------------------------------------------------ PSI

    private fun section(packet: TsPacket): ByteArray {
        assertTrue(packet.pusi); assertFalse(packet.hasAdaptation)
        assertEquals(0, packet.payload[0].toInt()) // pointer_field
        val len = ((packet.payload[2].toInt() and 0x0F) shl 8) or (packet.payload[3].toInt() and 0xFF)
        val s = packet.payload.copyOfRange(1, 4 + len)
        assertEquals("section CRC", 0, Crc32Mpeg2.compute(s))
        for (i in 4 + len until packet.payload.size) assertEquals(0xFF, packet.payload[i].toInt() and 0xFF)
        assertEquals(0xB0, s[1].toInt() and 0xF0) // section_syntax_indicator, '0', reserved
        assertEquals(0xC1, s[5].toInt() and 0xFF) // version 0, current
        assertEquals(0, s[6].toInt()); assertEquals(0, s[7].toInt())
        return s
    }

    private fun pmtStreams(s: ByteArray): List<Pair<Int, Int>> {
        assertEquals(0x02, s[0].toInt())
        assertEquals(Ts.PROGRAM_NUMBER, ((s[3].toInt() and 0xFF) shl 8) or (s[4].toInt() and 0xFF))
        assertEquals(0, ((s[10].toInt() and 0x0F) shl 8) or (s[11].toInt() and 0xFF))
        val out = ArrayList<Pair<Int, Int>>()
        var p = 12
        while (p < s.size - 4) {
            out += (s[p].toInt() and 0xFF) to (((s[p + 1].toInt() and 0x1F) shl 8) or (s[p + 2].toInt() and 0xFF))
            assertEquals(0, ((s[p + 3].toInt() and 0x0F) shl 8) or (s[p + 4].toInt() and 0xFF))
            p += 5
        }
        assertEquals(s.size - 4, p)
        return out
    }

    private fun pcrPid(s: ByteArray) = ((s[8].toInt() and 0x1F) shl 8) or (s[9].toInt() and 0xFF)

    @Test
    fun patAndPmtLayout() {
        val sink = CollectingSink()
        muxer(sink).forcePsi()
        val packets = sink.packets()
        assertEquals(2, packets.size)
        assertEquals(listOf(376), sink.chunkSizes)

        assertEquals(Ts.PAT_PID, packets[0].pid)
        val pat = section(packets[0])
        assertEquals(16, pat.size)
        assertEquals(0x00, pat[0].toInt())
        assertEquals(Ts.TRANSPORT_STREAM_ID, ((pat[3].toInt() and 0xFF) shl 8) or (pat[4].toInt() and 0xFF))
        assertEquals(Ts.PROGRAM_NUMBER, ((pat[8].toInt() and 0xFF) shl 8) or (pat[9].toInt() and 0xFF))
        assertEquals(Ts.PMT_PID, ((pat[10].toInt() and 0x1F) shl 8) or (pat[11].toInt() and 0xFF))

        assertEquals(Ts.PMT_PID, packets[1].pid)
        val pmt = section(packets[1])
        assertEquals(Ts.VIDEO_PID, pcrPid(pmt))
        assertEquals(listOf(Ts.STREAM_TYPE_H264 to Ts.VIDEO_PID, Ts.STREAM_TYPE_AAC_ADTS to Ts.AUDIO_PID), pmtStreams(pmt))
    }

    @Test
    fun pmtReflectsConfiguredTracks() {
        val audioOnly = CollectingSink().also { muxer(it, video = false).forcePsi() }.packets()
        val pmtA = section(audioOnly[1])
        assertEquals(Ts.AUDIO_PID, pcrPid(pmtA))
        assertEquals(listOf(Ts.STREAM_TYPE_AAC_ADTS to Ts.AUDIO_PID), pmtStreams(pmtA))

        val videoOnly = CollectingSink().also { muxer(it, audio = false).forcePsi() }.packets()
        val pmtV = section(videoOnly[1])
        assertEquals(Ts.VIDEO_PID, pcrPid(pmtV))
        assertEquals(listOf(Ts.STREAM_TYPE_H264 to Ts.VIDEO_PID), pmtStreams(pmtV))

        assertThrows(IllegalArgumentException::class.java) { TsMuxerConfig(hasVideo = false, hasAudio = false) }
    }

    @Test
    fun psiPrecedesEveryKeyframeAndRepeatsWithin100ms() {
        val sink = CollectingSink()
        val mux = muxer(sink)
        feedAv(mux, seconds = 3.0, gop = 15)
        val packets = sink.packets()
        assertEquals(Ts.PAT_PID, packets[0].pid)
        assertEquals(Ts.PMT_PID, packets[1].pid)

        val keyStarts = packets.filter { it.pid == Ts.VIDEO_PID && it.pusi && it.randomAccess }
        assertEquals(6, keyStarts.size)
        for (k in keyStarts) {
            assertEquals("PAT before keyframe at ${k.index}", Ts.PAT_PID, packets[k.index - 2].pid)
            assertEquals("PMT before keyframe at ${k.index}", Ts.PMT_PID, packets[k.index - 1].pid)
        }

        // Stream time at each PAT, taken from the PTS of the next PES start in the stream.
        val pesPts = HashMap<Int, Long>()
        for (pid in listOf(Ts.VIDEO_PID, Ts.AUDIO_PID)) parsePes(packets, pid).forEach { pesPts[it.firstPacket.index] = it.pts }
        val patTimes = packets.filter { it.pid == Ts.PAT_PID }.map { pat ->
            packets.drop(pat.index).first { it.index in pesPts }.let { pesPts.getValue(it.index) }
        }
        assertTrue(patTimes.size >= 30)
        patTimes.zipWithNext().forEach { (a, b) -> assertTrue("PSI gap ${(b - a) / 90} ms", b - a <= 105 * 90) }
        assertEquals(packets.count { it.pid == Ts.PAT_PID }, packets.count { it.pid == Ts.PMT_PID })
        assertContinuity(packets)
    }

    @Test
    fun forcePsiEmitsImmediatelyAndKeepsCounters() {
        val sink = CollectingSink()
        val mux = muxer(sink)
        feedAv(mux, seconds = 0.5)
        val before = sink.packets().size
        mux.forcePsi()
        mux.forcePsi()
        val packets = sink.packets()
        assertEquals(before + 4, packets.size)
        assertEquals(listOf(Ts.PAT_PID, Ts.PMT_PID, Ts.PAT_PID, Ts.PMT_PID), packets.takeLast(4).map { it.pid })
        assertContinuity(packets)
    }

    // ------------------------------------------------------------ packets, chunks, counters

    @Test
    fun chunksAreWholePacketsAndFlushedPerFrame() {
        val seen = ArrayList<Int>()
        val all = CollectingSink()
        val mux = muxer(TsChunkSink { b, o, l -> seen += l; all.onChunk(b, o, l) })
        mux.onFrame(videoConfig()); mux.onFrame(audioConfig())
        assertTrue("config frames emit nothing", seen.isEmpty())

        mux.onFrame(videoFrame(0, nal(5, 5000), key = true))
        // PAT + PMT + PES(14) + AUD(6) + SPS/PPS + 5005 bytes with a PCR in the first packet.
        val expectedPackets = 2 + (14 + 6 + SPS.size + PPS.size + 5005 + 8 + 183) / 184
        assertEquals(expectedPackets * 188, seen.sum())
        assertTrue(seen.dropLast(1).all { it == 1316 })
        assertEquals(expectedPackets % 7 * 188, seen.last())

        seen.clear()
        mux.onFrame(audioFrame(0, ByteArray(200)))
        assertEquals("audio is flushed with its own frame", listOf(2 * 188), seen)
        seen.clear()
        mux.onFrame(videoFrame(33_333, nal(1, 100)))
        assertEquals(listOf(188), seen)

        for (p in all.packets()) { assertFalse(p.transportError); assertEquals(0, p.scrambling) }
    }

    @Test
    fun continuityCountersRunPerPidAcrossWrap() {
        val sink = CollectingSink()
        feedAv(muxer(sink), seconds = 2.0)
        val packets = sink.packets()
        assertContinuity(packets)
        for (pid in listOf(Ts.PAT_PID, Ts.PMT_PID, Ts.VIDEO_PID, Ts.AUDIO_PID)) {
            val ccs = packets.filter { it.pid == pid && it.hasPayload }.map { it.cc }
            assertTrue("pid $pid wraps", ccs.size > 16)
            assertEquals(0, ccs.first())
            assertEquals(List(ccs.size) { it and 0x0F }, ccs)
        }
        assertEquals(setOf(Ts.PAT_PID, Ts.PMT_PID, Ts.VIDEO_PID, Ts.AUDIO_PID), packets.map { it.pid }.toSet())
    }

    @Test
    fun stuffingForEveryPayloadSize() {
        // Sizes around the 184-byte boundaries exercise the 0-, 1- and n-byte adaptation fields.
        for (size in (1..400) + listOf(1000, 1307, 1308, 1309)) {
            val sink = CollectingSink()
            val mux = muxer(sink, video = false)
            mux.onFrame(audioConfig())
            val data = ByteArray(size) { (it * 7 + size).toByte() }
            mux.onFrame(audioFrame(1_000, data))
            mux.onFrame(audioFrame(1_000 + AUDIO_FRAME_US_48K, data))
            val pes = parsePes(sink.packets(), Ts.AUDIO_PID)
            assertEquals(2, pes.size)
            for (p in pes) {
                assertEquals(size + 7, p.payload.size)
                assertArrayEquals("size $size", data, p.payload.copyOfRange(7, p.payload.size))
            }
        }
    }

    // ------------------------------------------------------------ PES, timestamps, PCR

    @Test
    fun pesHeadersCarryPtsAndDtsOnlyWhenDifferent() {
        val sink = CollectingSink()
        val mux = muxer(sink)
        mux.onFrame(videoConfig()); mux.onFrame(audioConfig())
        mux.onFrame(videoFrame(1_000_000, nal(5, 300), key = true))
        mux.onFrame(videoFrame(1_100_000, nal(1, 300), dtsUs = 1_033_333))
        mux.onFrame(audioFrame(1_000_000, ByteArray(100)))
        val packets = sink.packets()
        val v = parsePes(packets, Ts.VIDEO_PID)
        assertEquals(2, v.size)
        assertEquals(Ts.VIDEO_STREAM_ID, v[0].streamId)
        assertEquals(0, v[0].lengthField)
        assertTrue(v[0].dataAlignment)
        assertEquals(90_000 + lead90k, v[0].pts)
        assertNull(v[0].dts)
        assertEquals(99_000 + lead90k, v[1].pts)
        assertEquals(92_999L + lead90k, v[1].dts)
        assertTrue(v[0].firstPacket.randomAccess)
        assertFalse(v[1].firstPacket.randomAccess)

        val a = parsePes(packets, Ts.AUDIO_PID).single()
        assertEquals(Ts.AUDIO_STREAM_ID, a.streamId)
        assertEquals(3 + 5 + 7 + 100, a.lengthField)
        assertEquals(90_000 + lead90k, a.pts)
        assertNull(a.dts)
    }

    private fun assertPcrDiscipline(packets: List<TsPacket>, pcrPid: Int, maxGapUs: Long) {
        assertTrue(packets.none { it.hasPcr && it.pid != pcrPid })
        val pcrs = packets.filter { it.hasPcr }.map { it.pcr27m }
        val wrap = TsTime.WRAP_90K * 300
        pcrs.zipWithNext().forEach { (a, b) ->
            val d = Math.floorMod(b - a, wrap)
            assertTrue("PCR gap ${d / 27_000.0} ms", d <= maxGapUs * 27)
        }
        // Every PES timestamp is ahead of the PCR most recently sent before it.
        val starts = (parsePes(packets, Ts.VIDEO_PID) + parsePes(packets, Ts.AUDIO_PID)).associateBy { it.firstPacket.index }
        var pcr = -1L
        var checked = 0
        for (p in packets) {
            if (p.hasPcr) pcr = p.pcr27m
            val pes = starts[p.index] ?: continue
            assertTrue("PCR before first PES", pcr >= 0)
            val ahead = Math.floorMod((pes.dts ?: pes.pts) - pcr / 300, TsTime.WRAP_90K)
            assertTrue("timestamp ${ahead / 90.0} ms ahead of PCR", ahead in 90 * 100..90 * 400)
            checked++
        }
        assertEquals(starts.size, checked)
    }

    @Test
    fun pcrOnVideoPidWithinFortyMsEvenAtLowFrameRate() {
        for (fps in listOf(30, 10)) {
            val sink = CollectingSink()
            feedAv(muxer(sink), seconds = 2.0, fps = fps, gop = fps)
            val packets = sink.packets()
            assertPcrDiscipline(packets, Ts.VIDEO_PID, maxGapUs = 40_000)
            // Every video PES start carries one; the gaps are filled by payload-less packets.
            assertTrue(packets.filter { it.pid == Ts.VIDEO_PID && it.pusi }.all { it.hasPcr })
            val fill = packets.filter { it.pid == Ts.VIDEO_PID && !it.hasPayload }
            assertTrue(fill.isNotEmpty() && fill.all { it.hasPcr })
            assertContinuity(packets)
        }
    }

    @Test
    fun audioOnlyCarriesPcrOnAudioPid() {
        val sink = CollectingSink()
        val mux = muxer(sink, video = false)
        mux.onFrame(audioConfig())
        mux.onFrame(videoConfig())
        mux.onFrame(videoFrame(0, nal(5, 100), key = true)) // not configured: ignored
        repeat(100) { mux.onFrame(audioFrame(it * AUDIO_FRAME_US_48K, ByteArray(180))) }
        val packets = sink.packets()
        assertEquals(setOf(Ts.PAT_PID, Ts.PMT_PID, Ts.AUDIO_PID), packets.map { it.pid }.toSet())
        assertPcrDiscipline(packets, Ts.AUDIO_PID, maxGapUs = 40_000)
        assertEquals(100, parsePes(packets, Ts.AUDIO_PID).size)
        assertEquals(1, mux.droppedFrames)
        assertContinuity(packets)
    }

    @Test
    fun timestampsWrapAt33Bits() {
        val sink = CollectingSink()
        val wrapUs = 95_443_717_689L
        feedAv(muxer(sink), seconds = 2.0, baseUs = wrapUs - 1_000_000 - 200_000)
        val packets = sink.packets()
        assertPcrDiscipline(packets, Ts.VIDEO_PID, maxGapUs = 40_000)
        for (pid in listOf(Ts.VIDEO_PID, Ts.AUDIO_PID)) {
            val pts = parsePes(packets, pid).map { it.pts }
            assertTrue(pts.first() > TsTime.WRAP_90K - 100_000)
            assertTrue(pts.last() < 100_000)
            assertEquals("exactly one wrap", 1, pts.zipWithNext().count { (a, b) -> b < a })
            pts.zipWithNext().forEach { (a, b) -> assertTrue(Math.floorMod(b - a, TsTime.WRAP_90K) in 1..3001) }
        }
        val pcrs = packets.filter { it.hasPcr }.map { it.pcr27m }
        assertEquals(1, pcrs.zipWithNext().count { (a, b) -> b < a })
    }

    // ------------------------------------------------------------ H.264 handling

    private fun muxVideo(vararg frames: EncodedFrame, config: ByteArray? = SPS + PPS): List<ByteArray> {
        val sink = CollectingSink()
        val mux = muxer(sink, audio = false)
        if (config != null) mux.onFrame(videoConfig(config))
        frames.forEach(mux::onFrame)
        assertContinuity(sink.packets())
        return parsePes(sink.packets(), Ts.VIDEO_PID).map { it.payload }
    }

    @Test
    fun audAndParameterSetsAreInsertedOnBareKeyframe() {
        val idr = nal(5, 700)
        val p = nal(1, 300, longStartCode = false)
        val out = muxVideo(videoFrame(0, idr, key = true), videoFrame(33_333, p))
        assertArrayEquals(AUD_NAL + SPS + PPS + idr, out[0])
        assertArrayEquals(AUD_NAL + p, out[1])
        assertEquals(listOf(9, 7, 8, 5), nalTypes(out[0]))
        assertEquals(listOf(9, 1), nalTypes(out[1]))
    }

    @Test
    fun keyframeAlreadyCarryingParameterSetsIsNotDuplicated() {
        val sps3 = nal(7, 9, longStartCode = false, fill = 0x33)
        val pps3 = nal(8, 3, longStartCode = false, fill = 0x44)
        val sei = nal(6, 20, longStartCode = false)
        val idr = nal(5, 500, longStartCode = false)
        // 4-byte and 3-byte start codes, with and without the keyframe flag.
        val a = muxVideo(videoFrame(0, SPS + PPS + sei + idr, key = true))
        assertArrayEquals(AUD_NAL + SPS + PPS + sei + idr, a[0])
        val b = muxVideo(videoFrame(0, sps3 + pps3 + idr))
        assertArrayEquals(AUD_NAL + sps3 + pps3 + idr, b[0])
    }

    @Test
    fun existingAudIsKeptAndStaysFirst() {
        val aud3 = byteArrayOf(0, 0, 1, 0x09, 0x10)
        val idr = nal(5, 400)
        val idr3 = nal(5, 400, longStartCode = false)
        val p = nal(1, 200)
        // Complete access units pass through untouched.
        val a = muxVideo(videoFrame(0, AUD_NAL + SPS + PPS + idr, key = true), videoFrame(33_333, aud3 + p))
        assertArrayEquals(AUD_NAL + SPS + PPS + idr, a[0])
        assertArrayEquals(aud3 + p, a[1])
        // AUD present but parameter sets missing: they go between the delimiter and the slice.
        for (frame in listOf(AUD_NAL + idr, aud3 + idr, AUD_NAL + idr3, aud3 + idr3)) {
            val out = muxVideo(videoFrame(0, frame, key = true)).single()
            assertEquals(listOf(9, 7, 8, 5), nalTypes(out))
            val nals = splitNals(out)
            assertArrayEquals(SPS, nals[1]); assertArrayEquals(PPS, nals[2])
            assertArrayEquals(idr.copyOfRange(4, idr.size), nals[3].let { it.copyOfRange(startCodeLength(it), it.size) })
        }
        // Only SPS in-band: the cached pair is inserted so the PPS is not missing.
        val c = muxVideo(videoFrame(0, SPS + idr, key = true)).single()
        assertEquals(listOf(9, 7, 8, 7, 5), nalTypes(c))
    }

    @Test
    fun idrIsDetectedWithoutKeyframeFlagAndConfigIsOptional() {
        val idr = nal(5, 100)
        val flagged = CollectingSink()
        muxer(flagged, audio = false).apply { onFrame(videoConfig()); onFrame(videoFrame(0, idr)) }
        val first = flagged.packets().first { it.pid == Ts.VIDEO_PID }
        assertTrue(first.randomAccess)
        assertEquals(listOf(9, 7, 8, 5), nalTypes(parsePes(flagged.packets(), Ts.VIDEO_PID).single().payload))
        // Without a config frame there is nothing to insert; the frame still goes out.
        assertArrayEquals(AUD_NAL + idr, muxVideo(videoFrame(0, idr, key = true), config = null).single())
    }

    @Test
    fun videoBeforeFirstKeyframeAndAudioBeforeConfigAreDropped() {
        val sink = CollectingSink()
        val mux = muxer(sink)
        mux.onFrame(videoConfig())
        mux.onFrame(videoFrame(0, nal(1, 100)))
        mux.onFrame(audioFrame(0, ByteArray(100)))
        mux.onFrame(videoFrame(0, ByteArray(0)))
        assertEquals(3, mux.droppedFrames)
        assertEquals(0, sink.bytes().size)
        mux.onFrame(audioConfig())
        mux.onFrame(audioFrame(21_333, ByteArray(100)))
        mux.onFrame(videoFrame(33_333, nal(5, 100), key = true))
        mux.onFrame(videoFrame(66_666, nal(1, 100)))
        assertEquals(3, mux.droppedFrames)
        assertEquals(2, parsePes(sink.packets(), Ts.VIDEO_PID).size)
        assertEquals(1, parsePes(sink.packets(), Ts.AUDIO_PID).size)
    }

    @Test
    fun frameBufferPositionIsPreservedAndDirectBuffersWork() {
        val sink = CollectingSink()
        val mux = muxer(sink)
        mux.onFrame(videoConfig()); mux.onFrame(audioConfig())
        val idr = nal(5, 3000)
        val direct = ByteBuffer.allocateDirect(idr.size + 10)
        direct.position(10); direct.put(idr); direct.position(10)
        mux.onFrame(EncodedFrame(app.srtstreamer.core.model.TrackType.VIDEO, direct, 0, isKeyFrame = true))
        assertEquals(10, direct.position()); assertEquals(idr.size, direct.remaining())
        val aac = ByteBuffer.wrap(ByteArray(50) { it.toByte() }, 5, 40)
        mux.onFrame(EncodedFrame(app.srtstreamer.core.model.TrackType.AUDIO, aac, 0))
        assertEquals(5, aac.position()); assertEquals(40, aac.remaining())
        assertArrayEquals(AUD_NAL + SPS + PPS + idr, parsePes(sink.packets(), Ts.VIDEO_PID).single().payload)
        val a = parsePes(sink.packets(), Ts.AUDIO_PID).single().payload
        assertArrayEquals(ByteArray(40) { (it + 5).toByte() }, a.copyOfRange(7, a.size))
    }

    @Test
    fun adtsFramesInStreamMatchConfig() {
        val sink = CollectingSink()
        val (_, audio) = feedAv(muxer(sink), seconds = 1.0)
        val pes = parsePes(sink.packets(), Ts.AUDIO_PID)
        assertEquals(audio.size, pes.size)
        pes.zip(audio).forEach { (p, f) ->
            val raw = ByteArray(f.data.remaining()).also { f.data.duplicate().get(it) }
            val h = p.payload
            assertEquals(0xFF, h[0].toInt() and 0xFF); assertEquals(0xF1, h[1].toInt() and 0xFF)
            assertEquals(1, (h[2].toInt() and 0xFF) shr 6)
            assertEquals(3, (h[2].toInt() shr 2) and 0x0F)
            assertEquals(2, ((h[2].toInt() and 1) shl 2) or ((h[3].toInt() and 0xFF) shr 6))
            assertEquals(raw.size + 7, ((h[3].toInt() and 3) shl 11) or ((h[4].toInt() and 0xFF) shl 3) or ((h[5].toInt() and 0xFF) shr 5))
            assertArrayEquals(raw, h.copyOfRange(7, h.size))
            assertEquals(TsTime.usTo90k(f.ptsUs + 200_000), p.pts)
            assertTrue(p.firstPacket.randomAccess)
        }
    }

    // ------------------------------------------------------------ outage, threads

    @Test
    fun survivesDroppedFramesWithContinuousTimestamps() {
        val sink = CollectingSink()
        val mux = muxer(sink)
        mux.onFrame(videoConfig()); mux.onFrame(audioConfig())
        fun run(fromUs: Long, toUs: Long) {
            val v = generateSequence(fromUs) { it + 33_333 }.takeWhile { it < toUs }
                .mapIndexed { n, t -> videoFrame(t, nal(if (n == 0) 5 else 1, 800), key = n == 0) }
            val a = generateSequence(fromUs) { it + AUDIO_FRAME_US_48K }.takeWhile { it < toUs }
                .map { audioFrame(it, ByteArray(180)) }
            (v + a).sortedBy { it.dtsUs }.forEach(mux::onFrame)
        }
        run(0, 1_000_000)
        val beforeGap = sink.packets().size
        run(6_000_000, 7_000_000) // the caller dropped five seconds of frames
        val packets = sink.packets()
        assertContinuity(packets)
        // The stream resumes with PAT, PMT and a keyframe carrying a PCR.
        assertEquals(Ts.PAT_PID, packets[beforeGap].pid)
        assertEquals(Ts.PMT_PID, packets[beforeGap + 1].pid)
        val resume = packets[beforeGap + 2]
        assertTrue(resume.pid == Ts.VIDEO_PID && resume.pusi && resume.randomAccess && resume.hasPcr)
        assertEquals((6_000_000L) * 27, resume.pcr27m)
        assertEquals(0, mux.droppedFrames)
    }

    @Test
    fun concurrentVideoAndAudioThreadsProduceIntactStream() {
        val sink = CollectingSink()
        val mux = muxer(sink)
        mux.onFrame(videoConfig()); mux.onFrame(audioConfig())
        val videoData = List(400) { n -> nal(if (n % 30 == 0) 5 else 1, 200 + (n * 37) % 5000, fill = 1 + n % 250) }
        val audioData = List(700) { n -> ByteArray(100 + n % 150) { (n + it).toByte() } }
        val go = CountDownLatch(1)
        val errors = java.util.Collections.synchronizedList(ArrayList<Throwable>())
        val threads = listOf(
            thread { runCatching { go.await(); videoData.forEachIndexed { n, d -> mux.onFrame(videoFrame(n * 33_333L, d, n % 30 == 0)) } }.onFailure { errors += it } },
            thread { runCatching { go.await(); audioData.forEachIndexed { n, d -> mux.onFrame(audioFrame(n * AUDIO_FRAME_US_48K, d)) } }.onFailure { errors += it } },
            thread { runCatching { go.await(); repeat(50) { mux.forcePsi(); Thread.yield() } }.onFailure { errors += it } },
        )
        go.countDown()
        threads.forEach { it.join() }
        assertTrue(errors.toString(), errors.isEmpty())

        val packets = sink.packets()
        assertContinuity(packets)
        val v = parsePes(packets, Ts.VIDEO_PID)
        val a = parsePes(packets, Ts.AUDIO_PID)
        assertEquals(videoData.size, v.size)
        assertEquals(audioData.size, a.size)
        v.zip(videoData).forEachIndexed { n, (pes, d) ->
            val expected = if (n % 30 == 0) AUD_NAL + SPS + PPS + d else AUD_NAL + d
            assertArrayEquals("video frame $n", expected, pes.payload)
        }
        a.zip(audioData).forEachIndexed { n, (pes, d) ->
            assertArrayEquals("audio frame $n", d, pes.payload.copyOfRange(7, pes.payload.size))
        }
    }

    // ------------------------------------------------------------ H.265

    private fun hevcNal(type: Int, vararg payload: Int) =
        byteArrayOf(0, 0, 0, 1, (type shl 1).toByte(), 1) + payload.map { it.toByte() }.toByteArray()

    private fun hevcTypes(b: ByteArray) = splitNals(b).map { (it[startCodeLength(it)].toInt() shr 1) and 0x3F }

    @Test
    fun `H265 PMT uses stream type 0x24`() {
        val sink = CollectingSink()
        val mux = TsMuxer(TsMuxerConfig(videoCodec = app.srtstreamer.core.model.VideoCodec.H265), sink)
        mux.forcePsi()
        val packets = sink.packets()
        assertEquals(listOf(Ts.STREAM_TYPE_H265 to Ts.VIDEO_PID, Ts.STREAM_TYPE_AAC_ADTS to Ts.AUDIO_PID), pmtStreams(section(packets[1])))
    }

    @Test
    fun `H265 keyframe gets the HEVC delimiter and the cached VPS, SPS and PPS`() {
        val sink = CollectingSink()
        val mux = TsMuxer(TsMuxerConfig(hasAudio = false, videoCodec = app.srtstreamer.core.model.VideoCodec.H265), sink)
        mux.onFrame(videoConfig(hevcNal(32, 0x0C) + hevcNal(33, 0x01) + hevcNal(34, 0xC1)))
        mux.onFrame(videoFrame(0, hevcNal(19, 0xAF, 0x80), key = false)) // IRAP found by its NAL type
        mux.onFrame(videoFrame(33_333, hevcNal(1, 0x80, 0x11)))
        assertEquals(0, mux.droppedFrames)
        val pes = parsePes(sink.packets(), Ts.VIDEO_PID)
        assertEquals(2, pes.size)
        assertEquals(listOf(35, 32, 33, 34, 19), hevcTypes(pes[0].payload))
        assertEquals(listOf(35, 1), hevcTypes(pes[1].payload))
        assertEquals(0x46, pes[0].payload[4].toInt() and 0xFF)
    }

    @Test
    fun `H265 frames before the first IRAP are dropped`() {
        val sink = CollectingSink()
        val mux = TsMuxer(TsMuxerConfig(hasAudio = false, videoCodec = app.srtstreamer.core.model.VideoCodec.H265), sink)
        mux.onFrame(videoConfig(hevcNal(32, 0x0C) + hevcNal(33, 0x01) + hevcNal(34, 0xC1)))
        mux.onFrame(videoFrame(0, hevcNal(1, 0x80)))
        assertEquals(1, mux.droppedFrames)
    }

    @Test
    fun `H265 keyframe that already carries its parameter sets is not given a second copy`() {
        val sink = CollectingSink()
        val mux = TsMuxer(TsMuxerConfig(hasAudio = false, videoCodec = app.srtstreamer.core.model.VideoCodec.H265), sink)
        val params = hevcNal(32, 0x0C) + hevcNal(33, 0x01) + hevcNal(34, 0xC1)
        mux.onFrame(videoConfig(params))
        mux.onFrame(videoFrame(0, params + hevcNal(20, 0x80), key = true))
        val pes = parsePes(sink.packets(), Ts.VIDEO_PID)
        assertEquals(listOf(35, 32, 33, 34, 20), hevcTypes(pes.single().payload))
    }
}
