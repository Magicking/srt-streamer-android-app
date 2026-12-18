package app.srtstreamer.core.settings

import app.srtstreamer.core.model.AppSettings
import app.srtstreamer.core.model.AudioInput
import app.srtstreamer.core.model.AudioSettings
import app.srtstreamer.core.model.OrientationLock
import app.srtstreamer.core.model.Resolution
import app.srtstreamer.core.model.SrtKeyLength
import app.srtstreamer.core.model.SrtMode
import app.srtstreamer.core.model.SrtSettings
import app.srtstreamer.core.model.VideoCodec
import app.srtstreamer.core.model.VideoSettings
import org.junit.Assert.assertEquals
import org.junit.Test

class ProfileJsonTest {
    /** Every field away from its default, so a dropped field shows up. */
    private val everything = AppSettings(
        video = VideoSettings(Resolution.UHD_4K, 60, 12_000_000, 4, VideoCodec.H265),
        audio = AudioSettings(44_100, 1, 256_000, AudioInput.BLUETOOTH, true, true, true),
        srt = SrtSettings("h.example", 1234, SrtMode.RENDEZVOUS, "publish:live", "correcthorse42", SrtKeyLength.AES_256, 500, 5_000_000_000L),
        audioOnly = true,
        adaptiveBitrate = false,
        recordLocally = true,
        orientationLock = OrientationLock.LANDSCAPE,
    )

    @Test
    fun `store round-trips every field`() {
        val p = listOf(ServerProfile("a", "All", everything), ServerProfile("b", "Def", AppSettings()))
        assertEquals(p, ProfileJson.decodeStore(ProfileJson.encodeStore(p)))
    }

    @Test
    fun `export round-trips every field`() {
        val decoded = ProfileJson.decodeExport(ProfileJson.encodeExport(listOf(ServerProfile("a", "All", everything))))
        assertEquals(listOf(ProfileJson.ImportedEntry("All", everything)), decoded.entries)
    }

    @Test
    fun `missing, unknown and out-of-range values fall back per field`() {
        val text = """[{"name":"x","settings":{"srt_host":"h","srt_port":99999,"srt_mode":"BOGUS","video_fps":"30","extra":1}}, 5]"""
        val decoded = ProfileJson.decodeExport(text)
        assertEquals(1, decoded.skipped)
        val s = decoded.entries.single().settings
        assertEquals("h", s.srt.host)
        assertEquals(AppSettings().srt.port, s.srt.port)
        assertEquals(AppSettings().srt.mode, s.srt.mode)
        assertEquals(AppSettings().video.fps, s.video.fps) // a string is the wrong type for a number
    }

    @Test
    fun `numbers decode into Int and Long fields`() {
        val s = ProfileJson.settingsFromJson(
            ProfileJson.settingsToJson(AppSettings().copy(srt = SrtSettings(maxBandwidthBps = 3_000_000_000L, latencyMs = 300))),
        )
        assertEquals(3_000_000_000L, s.srt.maxBandwidthBps)
        assertEquals(300, s.srt.latencyMs)
    }

    @Test(expected = ProfileImportException::class)
    fun `another format is refused`() {
        ProfileJson.decodeExport("""{"format":"something-else","profiles":[]}""")
    }

    @Test(expected = ProfileImportException::class)
    fun `a newer version is refused`() {
        ProfileJson.decodeExport("""{"format":"srt-streamer-profiles","version":2,"profiles":[]}""")
    }

    @Test
    fun `a missing or unknown codec loads as H264`() {
        assertEquals(VideoCodec.H264, ProfileJson.settingsFromJson(null).video.codec)
        val old = ProfileJson.decodeExport("""[{"name":"old","settings":{"video_resolution":"HD_720"}}]""").entries.single().settings
        assertEquals(VideoCodec.H264, old.video.codec)
        val bogus = ProfileJson.decodeExport("""[{"name":"x","settings":{"video_codec":"AV1"}}]""").entries.single().settings
        assertEquals(VideoCodec.H264, bogus.video.codec)
    }
}
