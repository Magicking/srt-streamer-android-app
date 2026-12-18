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
import app.srtstreamer.core.settings.SettingsMapper.Keys
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Every field differs from its default, so a field dropped by the mapping shows up. */
internal val CUSTOM_SETTINGS = AppSettings(
    video = VideoSettings(Resolution.UHD_4K, fps = 60, bitrateBps = 12_000_000, keyframeIntervalSec = 4, codec = VideoCodec.H265),
    audio = AudioSettings(
        sampleRate = 44_100,
        channelCount = 1,
        bitrateBps = 96_000,
        input = AudioInput.BLUETOOTH,
        noiseSuppression = true,
        echoCancellation = true,
        autoGainControl = true,
    ),
    srt = SrtSettings(
        host = "ingest.example.com",
        port = 4201,
        mode = SrtMode.RENDEZVOUS,
        streamId = "#!::r=live/cam1,m=publish",
        passphrase = "correct horse battery",
        keyLength = SrtKeyLength.AES_256,
        latencyMs = 2_000,
        maxBandwidthBps = 6_000_000_000L,
    ),
    audioOnly = true,
    adaptiveBitrate = false,
    recordLocally = true,
    orientationLock = OrientationLock.LANDSCAPE,
)

class SettingsMapperTest {
    private val defaults = AppSettings()

    @Test
    fun `round trip preserves every field`() {
        assertEquals(defaults, SettingsMapper.fromMap(SettingsMapper.toMap(defaults)))
        assertEquals(CUSTOM_SETTINGS, SettingsMapper.fromMap(SettingsMapper.toMap(CUSTOM_SETTINGS)))
    }

    @Test
    fun `custom fixture really differs from the defaults in every stored key`() {
        val a = SettingsMapper.toMap(defaults)
        val b = SettingsMapper.toMap(CUSTOM_SETTINGS)
        assertEquals(a.keys, b.keys)
        assertEquals(24, a.size)
        for (key in a.keys) assertTrue("fixture leaves $key at its default", a[key] != b[key])
    }

    @Test
    fun `only preference-friendly value types are produced`() {
        for ((key, value) in SettingsMapper.toMap(CUSTOM_SETTINGS)) {
            assertTrue("$key is ${value::class}", value is Int || value is Long || value is Boolean || value is String)
        }
    }

    @Test
    fun `an empty map gives the defaults`() {
        assertEquals(defaults, SettingsMapper.fromMap(emptyMap()))
    }

    @Test
    fun `missing keys fall back individually`() {
        val partial = SettingsMapper.toMap(CUSTOM_SETTINGS) - Keys.SRT_PORT - Keys.VIDEO_RESOLUTION - Keys.AUDIO_ONLY
        val expected = CUSTOM_SETTINGS.copy(
            video = CUSTOM_SETTINGS.video.copy(resolution = defaults.video.resolution),
            srt = CUSTOM_SETTINGS.srt.copy(port = defaults.srt.port),
            audioOnly = defaults.audioOnly,
        )
        assertEquals(expected, SettingsMapper.fromMap(partial))
    }

    @Test
    fun `unknown enum names fall back to the default`() {
        val map = SettingsMapper.toMap(CUSTOM_SETTINGS) + mapOf(
            Keys.VIDEO_RESOLUTION to "HD_8K",
            Keys.AUDIO_INPUT to "",
            Keys.SRT_MODE to "caller", // names are case-sensitive
            Keys.SRT_KEY_LENGTH to "AES_512",
            Keys.ORIENTATION_LOCK to "UPSIDE_DOWN",
        )
        val result = SettingsMapper.fromMap(map)
        assertEquals(defaults.video.resolution, result.video.resolution)
        assertEquals(defaults.audio.input, result.audio.input)
        assertEquals(defaults.srt.mode, result.srt.mode)
        assertEquals(defaults.srt.keyLength, result.srt.keyLength)
        assertEquals(defaults.orientationLock, result.orientationLock)
        // Everything else is untouched.
        assertEquals(CUSTOM_SETTINGS.srt.host, result.srt.host)
        assertEquals(CUSTOM_SETTINGS.video.fps, result.video.fps)
    }

    @Test
    fun `out of range numbers fall back to the default`() {
        val map = SettingsMapper.toMap(CUSTOM_SETTINGS) + mapOf(
            Keys.VIDEO_FPS to 25,
            Keys.VIDEO_BITRATE to 100,
            Keys.VIDEO_KEYFRAME_INTERVAL to 0,
            Keys.AUDIO_SAMPLE_RATE to 22_050,
            Keys.AUDIO_CHANNELS to 8,
            Keys.AUDIO_BITRATE to 999_999,
            Keys.SRT_PORT to 70_000,
            Keys.SRT_LATENCY to -1,
            Keys.SRT_MAX_BANDWIDTH to -1L,
        )
        val result = SettingsMapper.fromMap(map)
        assertEquals(defaults.video.copy(resolution = CUSTOM_SETTINGS.video.resolution, codec = CUSTOM_SETTINGS.video.codec), result.video)
        assertEquals(defaults.audio.sampleRate, result.audio.sampleRate)
        assertEquals(defaults.audio.channelCount, result.audio.channelCount)
        assertEquals(defaults.audio.bitrateBps, result.audio.bitrateBps)
        assertEquals(defaults.srt.port, result.srt.port)
        assertEquals(defaults.srt.latencyMs, result.srt.latencyMs)
        assertEquals(defaults.srt.maxBandwidthBps, result.srt.maxBandwidthBps)
        assertEquals(emptyList<Any>(), SettingsValidator.validate(result))
    }

    @Test
    fun `values of the wrong type fall back to the default`() {
        val map = mapOf<String, Any?>(
            Keys.VIDEO_FPS to "60",
            Keys.VIDEO_BITRATE to 5_000_000.0,
            Keys.VIDEO_KEYFRAME_INTERVAL to Long.MAX_VALUE,
            Keys.AUDIO_NOISE_SUPPRESSION to "true",
            Keys.SRT_HOST to 12345,
            Keys.SRT_PORT to null,
            Keys.SRT_MODE to 2,
            Keys.SRT_MAX_BANDWIDTH to "lots",
            Keys.ADAPTIVE_BITRATE to 0,
            "some_key_from_a_newer_version" to "ignored",
        )
        assertEquals(defaults, SettingsMapper.fromMap(map))
    }

    @Test
    fun `whole numbers are accepted as either Int or Long`() {
        val result = SettingsMapper.fromMap(mapOf(Keys.SRT_PORT to 5000L, Keys.SRT_MAX_BANDWIDTH to 2_000_000))
        assertEquals(5000, result.srt.port)
        assertEquals(2_000_000L, result.srt.maxBandwidthBps)
    }

    @Test
    fun `strings are kept as stored even when the validator would reject them`() {
        val map = SettingsMapper.toMap(defaults) + mapOf(Keys.SRT_PASSPHRASE to "short", Keys.SRT_STREAM_ID to "i".repeat(600))
        val result = SettingsMapper.fromMap(map)
        assertEquals("short", result.srt.passphrase)
        assertEquals(600, result.srt.streamId.length)
    }
}
