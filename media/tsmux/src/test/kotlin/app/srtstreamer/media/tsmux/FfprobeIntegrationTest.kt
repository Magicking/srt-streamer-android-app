package app.srtstreamer.media.tsmux

import app.srtstreamer.core.model.VideoCodec
import app.srtstreamer.core.model.EncodedFrame
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * Muxes real libx264 / AAC elementary streams and lets ffprobe and ffmpeg judge the result.
 * Skipped when the tools (or the encoders) are not available.
 */
class FfprobeIntegrationTest {

    private lateinit var dir: File

    @Before
    fun setUp() {
        assumeTrue("ffmpeg/ffprobe not available", toolWorks("ffmpeg") && toolWorks("ffprobe"))
        dir = java.nio.file.Files.createTempDirectory("tsmux-it").toFile()
    }

    @After
    fun tearDown() {
        if (::dir.isInitialized) dir.deleteRecursively()
    }

    // ------------------------------------------------------------ cases

    @Test
    fun audioAndVideoStreamIsAcceptedByFfprobe() {
        val video = encodeVideo()
        val audio = encodeAudio()
        val ts = mux(video, audio, baseUs = 5_000_000, name = "av.ts")

        val probe = ffprobe(ts)
        val streams = probe.streams()
        assertEquals(2, streams.size)
        val v = streams.single { it["codec_type"] == "video" }
        val a = streams.single { it["codec_type"] == "audio" }
        assertEquals("h264", v["codec_name"])
        assertEquals(WIDTH, v.int("width")); assertEquals(HEIGHT, v.int("height"))
        assertEquals("$FPS/1", v["r_frame_rate"])
        assertEquals(video.frames.size, v.int("nb_read_packets"))
        assertEquals(video.frames.size, v.int("nb_read_frames"))
        assertEquals("0x100", v["id"])
        checkAudio(a, audio)
        assertEquals("0x101", a["id"])

        // Both tracks start at the same session time; the stream carries it shifted by the PCR lead.
        val vStart = v.double("start_time"); val aStart = a.double("start_time")
        assertTrue("start times $vStart / $aStart", abs(vStart - aStart) < 0.03)
        assertEquals(5.2, vStart, 0.001)
        assertEquals(SECONDS.toDouble(), v.double("duration"), 0.1)
        assertEquals(SECONDS.toDouble(), a.double("duration"), 0.1)
        assertEquals(1, probe.programs().size)
        assertEquals("mpegts", probe.format()["format_name"])
        assertDecodesCleanly(ts)
    }

    @Test
    fun hevcAndAudioStreamIsAcceptedByFfprobe() {
        val video = encodeHevc()
        val audio = encodeAudio()
        val ts = mux(video, audio, baseUs = 5_000_000, name = "hevc.ts", codec = VideoCodec.H265)

        val probe = ffprobe(ts)
        val v = probe.streams().single { it["codec_type"] == "video" }
        val a = probe.streams().single { it["codec_type"] == "audio" }
        assertEquals("hevc", v["codec_name"])
        assertEquals(WIDTH, v.int("width")); assertEquals(HEIGHT, v.int("height"))
        assertEquals(video.frames.size, v.int("nb_read_packets"))
        assertEquals(video.frames.size, v.int("nb_read_frames"))
        checkAudio(a, audio)
        assertTrue(abs(v.double("start_time") - a.double("start_time")) < 0.03)
        assertDecodesCleanly(ts)
    }

    @Test
    fun audioOnlyStreamIsAcceptedByFfprobe() {
        val audio = encodeAudio()
        val ts = mux(null, audio, baseUs = 1_000_000, name = "audio.ts")
        assertTrue(parsePackets(ts.readBytes()).none { it.pid == Ts.VIDEO_PID })

        val probe = ffprobe(ts)
        val a = probe.streams().single()
        assertEquals("audio", a["codec_type"])
        checkAudio(a, audio)
        assertEquals(1.2, a.double("start_time"), 0.001)
        assertEquals(SECONDS.toDouble(), a.double("duration"), 0.1)
        assertDecodesCleanly(ts)
    }

    @Test
    fun streamCrossingThe33BitWrapIsAcceptedByFfprobe() {
        val video = encodeVideo()
        val audio = encodeAudio()
        // PTS (session time + 200 ms lead) reaches 2^33 one second into the stream.
        val ts = mux(video, audio, baseUs = 95_443_717_689L - 1_200_000, name = "wrap.ts")

        val probe = ffprobe(ts)
        val v = probe.streams().single { it["codec_type"] == "video" }
        val a = probe.streams().single { it["codec_type"] == "audio" }
        assertEquals(video.frames.size, v.int("nb_read_packets"))
        assertEquals(video.frames.size, v.int("nb_read_frames"))
        assertEquals(audio.frames.size, a.int("nb_read_packets"))
        assertTrue(abs(v.double("start_time") - a.double("start_time")) < 0.03)
        assertEquals(SECONDS.toDouble(), v.double("duration"), 0.1)
        assertEquals(SECONDS.toDouble(), a.double("duration"), 0.1)
        assertDecodesCleanly(ts)
    }

    private fun checkAudio(a: Map<String, Any?>, audio: AudioEs) {
        assertEquals("aac", a["codec_name"])
        assertEquals("LC", a["profile"])
        assertEquals(SAMPLE_RATE, a.int("sample_rate"))
        assertEquals(CHANNELS, a.int("channels"))
        assertEquals(audio.frames.size, a.int("nb_read_packets"))
        assertEquals(audio.frames.size, a.int("nb_read_frames"))
    }

    // ------------------------------------------------------------ source material

    private class VideoEs(val config: ByteArray, val frames: List<ByteArray>, val keyFlags: List<Boolean>)
    private class AudioEs(val asc: ByteArray, val frames: List<ByteArray>)

    /** libx264 Annex B, split into access units and reshaped to look like MediaCodec output. */
    private fun encodeVideo(): VideoEs {
        val out = File(dir, "video.h264")
        val r = run("ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", "testsrc=size=${WIDTH}x$HEIGHT:rate=$FPS",
            "-t", "$SECONDS", "-c:v", "libx264", "-preset", "veryfast", "-tune", "zerolatency", "-bf", "0",
            "-g", "$FPS", "-pix_fmt", "yuv420p", "-bsf:v", "h264_mp4toannexb", "-f", "h264", out.path)
        assumeTrue("libx264 encode failed: ${r.stderr}", r.exit == 0 && out.length() > 0)

        val units = ArrayList<MutableList<ByteArray>>()
        var previousWasSlice = false
        for (n in splitNals(out.readBytes())) {
            val header = startCodeLength(n)
            val type = n[header].toInt() and 0x1F
            val slice = type in 1..5
            val firstMbZero = slice && n[header + 1].toInt() and 0x80 != 0
            if (units.isEmpty() || (previousWasSlice && (!slice || firstMbZero))) units += ArrayList<ByteArray>()
            units.last() += n
            previousWasSlice = slice
        }
        fun type(n: ByteArray) = n[startCodeLength(n)].toInt() and 0x1F
        val sps = units[0].first { type(it) == 7 }
        val pps = units[0].first { type(it) == 8 }
        // MediaCodec hands out SPS/PPS once as a config buffer; keyframes then arrive without
        // them and without an access unit delimiter.
        val frames = units.map { au -> au.filter { type(it) !in listOf(7, 8, 9) }.reduce { x, y -> x + y } }
        val keys = units.map { au -> au.any { type(it) == 5 } }
        assertEquals(SECONDS * FPS, frames.size)
        assertEquals(SECONDS, keys.count { it })
        return VideoEs(sps + pps, frames, keys)
    }

    /** libx265 Annex B, reshaped like MediaCodec HEVC output: VPS+SPS+PPS once, frames without them. */
    private fun encodeHevc(): VideoEs {
        val out = File(dir, "video.hevc")
        val r = run("ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", "testsrc=size=${WIDTH}x$HEIGHT:rate=$FPS",
            "-t", "$SECONDS", "-c:v", "libx265", "-preset", "ultrafast", "-tune", "zerolatency",
            "-x265-params", "bframes=0:keyint=$FPS:min-keyint=$FPS:scenecut=0:log-level=error",
            "-pix_fmt", "yuv420p", "-f", "hevc", out.path)
        assumeTrue("libx265 encode failed: ${r.stderr}", r.exit == 0 && out.length() > 0)

        fun type(n: ByteArray) = (n[startCodeLength(n)].toInt() shr 1) and 0x3F
        val units = ArrayList<MutableList<ByteArray>>()
        var previousWasSlice = false
        for (n in splitNals(out.readBytes())) {
            val header = startCodeLength(n)
            val t = type(n)
            val slice = t <= 31
            // first_slice_segment_in_pic_flag is the top bit after the two-byte NAL header.
            val firstSlice = slice && n[header + 2].toInt() and 0x80 != 0
            if (units.isEmpty() || (previousWasSlice && (!slice || firstSlice))) units += ArrayList<ByteArray>()
            units.last() += n
            previousWasSlice = slice
        }
        val config = listOf(32, 33, 34).map { p -> units[0].first { type(it) == p } }.reduce { x, y -> x + y }
        val frames = units.map { au -> au.filter { type(it) !in listOf(32, 33, 34, 35) }.reduce { x, y -> x + y } }
        val keys = units.map { au -> au.any { type(it) in 16..23 } }
        assertEquals(SECONDS * FPS, frames.size)
        assertEquals(SECONDS, keys.count { it })
        return VideoEs(config, frames, keys)
    }

    /** ffmpeg AAC-LC as ADTS, stripped back to raw access units plus an AudioSpecificConfig. */
    private fun encodeAudio(): AudioEs {
        val out = File(dir, "audio.aac")
        val r = run("ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=$SAMPLE_RATE",
            "-t", "$SECONDS", "-ac", "$CHANNELS", "-c:a", "aac", "-b:a", "128k", "-f", "adts", out.path)
        assumeTrue("aac encode failed: ${r.stderr}", r.exit == 0 && out.length() > 0)
        val b = out.readBytes()
        val frames = ArrayList<ByteArray>()
        var p = 0
        var asc: ByteArray? = null
        while (p + 7 <= b.size) {
            assertEquals(0xFF, b[p].toInt() and 0xFF); assertEquals(0xF0, b[p + 1].toInt() and 0xF6)
            val headerSize = if (b[p + 1].toInt() and 1 == 1) 7 else 9
            val length = ((b[p + 3].toInt() and 3) shl 11) or ((b[p + 4].toInt() and 0xFF) shl 3) or ((b[p + 5].toInt() and 0xFF) shr 5)
            if (asc == null) {
                val objectType = ((b[p + 2].toInt() and 0xFF) shr 6) + 1
                val rateIndex = (b[p + 2].toInt() shr 2) and 0x0F
                val channels = ((b[p + 2].toInt() and 1) shl 2) or ((b[p + 3].toInt() and 0xFF) shr 6)
                asc = byteArrayOf(((objectType shl 3) or (rateIndex shr 1)).toByte(), (((rateIndex and 1) shl 7) or (channels shl 3)).toByte())
            }
            frames += b.copyOfRange(p + headerSize, p + length)
            p += length
        }
        assertEquals(b.size, p)
        assertTrue(abs(frames.size - SECONDS * SAMPLE_RATE / 1024) <= 2)
        return AudioEs(asc!!, frames)
    }

    private fun mux(
        video: VideoEs?,
        audio: AudioEs,
        baseUs: Long,
        name: String,
        codec: VideoCodec = VideoCodec.H264,
    ): File {
        val file = File(dir, name)
        file.outputStream().buffered().use { out ->
            var maxChunk = 0
            val mux = TsMuxer(TsMuxerConfig(hasVideo = video != null, hasAudio = true, videoCodec = codec)) { b, o, l ->
                assertTrue(l % 188 == 0 && l <= 1316)
                maxChunk = maxOf(maxChunk, l)
                out.write(b, o, l)
            }
            val frames = ArrayList<EncodedFrame>()
            if (video != null) {
                mux.onFrame(videoConfig(video.config))
                video.frames.forEachIndexed { n, f -> frames += videoFrame(baseUs + n * 1_000_000L / FPS, f, video.keyFlags[n]) }
            }
            mux.onFrame(audioConfig(audio.asc))
            audio.frames.forEachIndexed { n, f -> frames += audioFrame(baseUs + n * 1024L * 1_000_000L / SAMPLE_RATE, f) }
            frames.sortedBy { it.dtsUs }.forEach(mux::onFrame)
            assertEquals(0, mux.droppedFrames)
            if (video != null) assertEquals(1316, maxChunk)
        }
        assertContinuity(parsePackets(file.readBytes()))
        return file
    }

    // ------------------------------------------------------------ tools

    private class Result(val exit: Int, val stdout: String, val stderr: String)

    private fun run(vararg command: String): Result {
        val out = File.createTempFile("out", ".txt", if (::dir.isInitialized) dir else null)
        val err = File.createTempFile("err", ".txt", if (::dir.isInitialized) dir else null)
        try {
            val p = ProcessBuilder(*command).redirectOutput(out).redirectError(err)
                .redirectInput(ProcessBuilder.Redirect.from(File("/dev/null").takeIf { it.exists() } ?: out)).start()
            if (!p.waitFor(120, TimeUnit.SECONDS)) {
                p.destroyForcibly()
                throw AssertionError("timeout: ${command.joinToString(" ")}")
            }
            return Result(p.exitValue(), out.readText(), err.readText())
        } finally {
            out.delete(); err.delete()
        }
    }

    private fun toolWorks(name: String): Boolean = try { run(name, "-version").exit == 0 } catch (e: java.io.IOException) { false }

    @Suppress("UNCHECKED_CAST")
    private class Probe(val root: Map<String, Any?>) {
        fun streams() = root["streams"] as List<Map<String, Any?>>
        fun programs() = root["programs"] as List<Map<String, Any?>>
        fun format() = root["format"] as Map<String, Any?>
    }

    private fun ffprobe(ts: File): Probe {
        val r = run("ffprobe", "-v", "error", "-count_packets", "-count_frames", "-show_format", "-show_programs",
            "-show_streams", "-of", "json", ts.path)
        assertEquals("ffprobe exit code", 0, r.exit)
        assertEquals("ffprobe reported errors", "", r.stderr.trim())
        @Suppress("UNCHECKED_CAST")
        return Probe(MiniJson(r.stdout).parse() as Map<String, Any?>)
    }

    /** Full demux + decode of every frame; any bitstream or timestamp complaint lands on stderr. */
    private fun assertDecodesCleanly(ts: File) {
        val r = run("ffmpeg", "-v", "warning", "-xerror", "-i", ts.path, "-f", "null", "-")
        assertEquals("ffmpeg decode exit code: ${r.stderr}", 0, r.exit)
        assertEquals("ffmpeg decode reported problems", "", r.stderr.trim())
    }

    private fun Map<String, Any?>.int(key: String): Int = (this[key] as? Number)?.toInt() ?: this[key].toString().toInt()
    private fun Map<String, Any?>.double(key: String): Double = this[key].toString().toDouble()

    private companion object {
        const val WIDTH = 320
        const val HEIGHT = 240
        const val FPS = 30
        const val SECONDS = 3
        const val SAMPLE_RATE = 48_000
        const val CHANNELS = 2
    }
}

/** Just enough JSON for ffprobe output: objects, arrays, strings, numbers, literals. */
private class MiniJson(private val s: String) {
    private var i = 0

    fun parse(): Any? = value().also { ws(); check(i == s.length) { "trailing data at $i" } }

    private fun ws() { while (i < s.length && s[i].isWhitespace()) i++ }

    private fun value(): Any? {
        ws()
        return when (val c = s[i]) {
            '{' -> {
                i++
                val m = LinkedHashMap<String, Any?>()
                ws()
                if (s[i] == '}') { i++; return m }
                while (true) {
                    ws(); val k = string(); ws(); check(s[i++] == ':')
                    m[k] = value(); ws()
                    if (s[i++] == '}') return m
                }
                @Suppress("UNREACHABLE_CODE") m
            }
            '[' -> {
                i++
                val l = ArrayList<Any?>()
                ws()
                if (s[i] == ']') { i++; return l }
                while (true) {
                    l += value(); ws()
                    if (s[i++] == ']') return l
                }
                @Suppress("UNREACHABLE_CODE") l
            }
            '"' -> string()
            else -> {
                val start = i
                while (i < s.length && s[i] !in ",}] \n\r\t") i++
                val t = s.substring(start, i)
                when (t) { "true" -> true; "false" -> false; "null" -> null; else -> t.toDoubleOrNull() ?: error("bad token '$t' at $start ($c)") }
            }
        }
    }

    private fun string(): String {
        check(s[i++] == '"')
        val sb = StringBuilder()
        while (true) {
            val c = s[i++]
            when (c) {
                '"' -> return sb.toString()
                '\\' -> when (val e = s[i++]) {
                    'n' -> sb.append('\n'); 't' -> sb.append('\t'); 'r' -> sb.append('\r')
                    'b' -> sb.append('\b'); 'f' -> sb.append('\u000C')
                    'u' -> { sb.append(s.substring(i, i + 4).toInt(16).toChar()); i += 4 }
                    else -> sb.append(e)
                }
                else -> sb.append(c)
            }
        }
    }
}
