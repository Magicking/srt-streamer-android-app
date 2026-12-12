import app.srtstreamer.core.model.AppSettings
import app.srtstreamer.core.model.SettingsProblem
import app.srtstreamer.core.model.SrtSettings
import app.srtstreamer.core.settings.SettingsValidator
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Utf8LimitsTest {
    private fun problems(srt: SrtSettings) = SettingsValidator.validate(AppSettings(srt = srt))

    @Test
    fun `passphrase limit counts bytes not characters`() {
        // 40 two-byte characters: 40 chars but 80 bytes, one over libsrt's limit.
        val tooLong = problems(SrtSettings(host = "h", passphrase = "é".repeat(40)))
        assertTrue(SettingsProblem.PASSPHRASE_LENGTH in tooLong)
        // 5 two-byte characters: only 5 chars but 10 bytes, which libsrt accepts.
        val ok = problems(SrtSettings(host = "h", passphrase = "é".repeat(5)))
        assertFalse(SettingsProblem.PASSPHRASE_LENGTH in ok)
    }

    @Test
    fun `stream id limit counts bytes`() {
        val tooLong = problems(SrtSettings(host = "h", streamId = "é".repeat(300)))
        assertTrue(SettingsProblem.STREAM_ID_TOO_LONG in tooLong)
    }
}

class AudioOnlyValidationTest {
    @Test
    fun `audio-only ignores video settings`() {
        val bad = app.srtstreamer.core.model.VideoSettings(bitrateBps = 1, fps = 7, keyframeIntervalSec = 99)
        val srt = SrtSettings(host = "h")
        assertTrue(SettingsValidator.validate(AppSettings(video = bad, srt = srt, audioOnly = true)).isEmpty())
        assertTrue(SettingsValidator.validate(AppSettings(video = bad, srt = srt)).size == 3)
    }
}
