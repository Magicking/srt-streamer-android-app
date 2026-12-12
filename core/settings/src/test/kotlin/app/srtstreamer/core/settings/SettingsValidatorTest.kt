package app.srtstreamer.core.settings

import app.srtstreamer.core.model.AppSettings
import app.srtstreamer.core.model.AudioSettings
import app.srtstreamer.core.model.SettingsProblem
import app.srtstreamer.core.model.SrtMode
import app.srtstreamer.core.model.SrtSettings
import app.srtstreamer.core.model.VideoSettings
import org.junit.Assert.assertEquals
import org.junit.Test

class SettingsValidatorTest {
    private val valid = AppSettings(srt = SrtSettings(host = "ingest.example.com"))

    private fun problems(settings: AppSettings) = SettingsValidator.validate(settings)
    private fun srt(change: SrtSettings.() -> SrtSettings) = problems(valid.copy(srt = valid.srt.change()))
    private fun video(change: VideoSettings.() -> VideoSettings) = problems(valid.copy(video = valid.video.change()))
    private fun audio(change: AudioSettings.() -> AudioSettings) = problems(valid.copy(audio = valid.audio.change()))
    private fun assertOk(actual: List<SettingsProblem>) = assertEquals(emptyList<SettingsProblem>(), actual)
    private fun assertOnly(problem: SettingsProblem, actual: List<SettingsProblem>) = assertEquals(listOf(problem), actual)

    @Test
    fun `defaults with a host are clean`() {
        assertOk(problems(valid))
    }

    @Test
    fun `a fully customised valid configuration is clean`() {
        assertOk(
            problems(
                AppSettings(
                    video = VideoSettings(fps = 60, bitrateBps = 40_000_000, keyframeIntervalSec = 10),
                    audio = AudioSettings(sampleRate = 44_100, channelCount = 1, bitrateBps = 64_000),
                    srt = SrtSettings(
                        host = "192.0.2.10",
                        port = 65_535,
                        mode = SrtMode.RENDEZVOUS,
                        streamId = "s".repeat(512),
                        passphrase = "p".repeat(79),
                        latencyMs = 8_000,
                        maxBandwidthBps = 50_000_000,
                    ),
                    audioOnly = true,
                ),
            ),
        )
    }

    @Test
    fun `host is required for caller and rendezvous but not listener`() {
        assertOnly(SettingsProblem.HOST_EMPTY, problems(AppSettings()))
        assertOnly(SettingsProblem.HOST_EMPTY, srt { copy(host = "", mode = SrtMode.CALLER) })
        assertOnly(SettingsProblem.HOST_EMPTY, srt { copy(host = "   ", mode = SrtMode.CALLER) })
        assertOnly(SettingsProblem.HOST_EMPTY, srt { copy(host = "", mode = SrtMode.RENDEZVOUS) })
        assertOk(srt { copy(host = "", mode = SrtMode.LISTENER) })
    }

    @Test
    fun `port must be 1 to 65535`() {
        assertOnly(SettingsProblem.PORT_OUT_OF_RANGE, srt { copy(port = 0) })
        assertOnly(SettingsProblem.PORT_OUT_OF_RANGE, srt { copy(port = -1) })
        assertOnly(SettingsProblem.PORT_OUT_OF_RANGE, srt { copy(port = 65_536) })
        assertOk(srt { copy(port = 1) })
        assertOk(srt { copy(port = 65_535) })
    }

    @Test
    fun `passphrase is empty or 10 to 79 characters`() {
        assertOk(srt { copy(passphrase = "") })
        assertOnly(SettingsProblem.PASSPHRASE_LENGTH, srt { copy(passphrase = "x") })
        assertOnly(SettingsProblem.PASSPHRASE_LENGTH, srt { copy(passphrase = "x".repeat(9)) })
        assertOk(srt { copy(passphrase = "x".repeat(10)) })
        assertOk(srt { copy(passphrase = "x".repeat(79)) })
        assertOnly(SettingsProblem.PASSPHRASE_LENGTH, srt { copy(passphrase = "x".repeat(80)) })
    }

    @Test
    fun `stream id is at most 512 characters`() {
        assertOk(srt { copy(streamId = "i".repeat(512)) })
        assertOnly(SettingsProblem.STREAM_ID_TOO_LONG, srt { copy(streamId = "i".repeat(513)) })
    }

    @Test
    fun `latency must be 20 to 8000 ms`() {
        assertOnly(SettingsProblem.LATENCY_OUT_OF_RANGE, srt { copy(latencyMs = 19) })
        assertOk(srt { copy(latencyMs = 20) })
        assertOk(srt { copy(latencyMs = 8_000) })
        assertOnly(SettingsProblem.LATENCY_OUT_OF_RANGE, srt { copy(latencyMs = 8_001) })
    }

    @Test
    fun `max bandwidth must not be negative`() {
        assertOk(srt { copy(maxBandwidthBps = 0) })
        assertOk(srt { copy(maxBandwidthBps = 10_000_000_000L) })
        assertOnly(SettingsProblem.MAX_BANDWIDTH_NEGATIVE, srt { copy(maxBandwidthBps = -1) })
    }

    @Test
    fun `video bitrate must be within the model range`() {
        assertOnly(SettingsProblem.VIDEO_BITRATE_OUT_OF_RANGE, video { copy(bitrateBps = VideoSettings.MIN_BITRATE_BPS - 1) })
        assertOk(video { copy(bitrateBps = VideoSettings.MIN_BITRATE_BPS) })
        assertOk(video { copy(bitrateBps = VideoSettings.MAX_BITRATE_BPS) })
        assertOnly(SettingsProblem.VIDEO_BITRATE_OUT_OF_RANGE, video { copy(bitrateBps = VideoSettings.MAX_BITRATE_BPS + 1) })
    }

    @Test
    fun `fps must be one of the offered values`() {
        for (fps in VideoSettings.FPS_OPTIONS) assertOk(video { copy(fps = fps) })
        assertOnly(SettingsProblem.FPS_UNSUPPORTED, video { copy(fps = 25) })
        assertOnly(SettingsProblem.FPS_UNSUPPORTED, video { copy(fps = 0) })
    }

    @Test
    fun `keyframe interval must be 1 to 10 seconds`() {
        assertOnly(SettingsProblem.KEYFRAME_INTERVAL_OUT_OF_RANGE, video { copy(keyframeIntervalSec = 0) })
        assertOk(video { copy(keyframeIntervalSec = 1) })
        assertOk(video { copy(keyframeIntervalSec = 10) })
        assertOnly(SettingsProblem.KEYFRAME_INTERVAL_OUT_OF_RANGE, video { copy(keyframeIntervalSec = 11) })
    }

    @Test
    fun `audio bitrate must be within the model range`() {
        assertOnly(SettingsProblem.AUDIO_BITRATE_OUT_OF_RANGE, audio { copy(bitrateBps = AudioSettings.MIN_BITRATE_BPS - 1) })
        assertOk(audio { copy(bitrateBps = AudioSettings.MIN_BITRATE_BPS) })
        assertOk(audio { copy(bitrateBps = AudioSettings.MAX_BITRATE_BPS) })
        assertOnly(SettingsProblem.AUDIO_BITRATE_OUT_OF_RANGE, audio { copy(bitrateBps = AudioSettings.MAX_BITRATE_BPS + 1) })
    }

    @Test
    fun `sample rate must be one of the offered values`() {
        for (rate in AudioSettings.SAMPLE_RATES) assertOk(audio { copy(sampleRate = rate) })
        assertOnly(SettingsProblem.SAMPLE_RATE_UNSUPPORTED, audio { copy(sampleRate = 32_000) })
    }

    @Test
    fun `channel count must be 1 or 2`() {
        assertOk(audio { copy(channelCount = 1) })
        assertOk(audio { copy(channelCount = 2) })
        assertOnly(SettingsProblem.CHANNEL_COUNT_UNSUPPORTED, audio { copy(channelCount = 0) })
        assertOnly(SettingsProblem.CHANNEL_COUNT_UNSUPPORTED, audio { copy(channelCount = 6) })
    }

    @Test
    fun `every problem is reported at once, in declaration order`() {
        val broken = AppSettings(
            video = VideoSettings(fps = 15, bitrateBps = 1, keyframeIntervalSec = 0),
            audio = AudioSettings(sampleRate = 8_000, channelCount = 3, bitrateBps = 1),
            srt = SrtSettings(
                host = "",
                port = 0,
                streamId = "i".repeat(600),
                passphrase = "short",
                latencyMs = 0,
                maxBandwidthBps = -5,
            ),
        )
        assertEquals(SettingsProblem.entries.toList(), problems(broken))
    }
}
