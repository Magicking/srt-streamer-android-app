package app.srtstreamer.core.settings

import app.srtstreamer.core.model.AppSettings
import app.srtstreamer.core.model.AudioSettings
import app.srtstreamer.core.model.SettingsProblem
import app.srtstreamer.core.model.SrtMode
import app.srtstreamer.core.model.SrtSettings
import app.srtstreamer.core.model.VideoSettings

/** Numeric limits that the model companions do not already define. */
object SettingsLimits {
    val PORT_RANGE = 1..65_535
    val LATENCY_MS_RANGE = 20..8_000
    val KEYFRAME_INTERVAL_SEC_RANGE = 1..10
    val CHANNEL_COUNTS = listOf(1, 2)
    val VIDEO_BITRATE_RANGE = VideoSettings.MIN_BITRATE_BPS..VideoSettings.MAX_BITRATE_BPS
    val AUDIO_BITRATE_RANGE = AudioSettings.MIN_BITRATE_BPS..AudioSettings.MAX_BITRATE_BPS
}

object SettingsValidator {
    /**
     * Every problem that would stop a stream from starting, in [SettingsProblem] declaration
     * order; empty when the settings are usable. Video settings are skipped when
     * [AppSettings.audioOnly] is set, since nothing is encoded from them.
     */
    fun validate(settings: AppSettings): List<SettingsProblem> {
        val srt = settings.srt
        val video = settings.video
        val audio = settings.audio
        val problems = ArrayList<SettingsProblem>()

        if (srt.mode != SrtMode.LISTENER && srt.host.isBlank()) problems += SettingsProblem.HOST_EMPTY
        if (srt.port !in SettingsLimits.PORT_RANGE) problems += SettingsProblem.PORT_OUT_OF_RANGE
        if (srt.passphrase.isNotEmpty() &&
            utf8Size(srt.passphrase) !in SrtSettings.PASSPHRASE_MIN..SrtSettings.PASSPHRASE_MAX
        ) {
            problems += SettingsProblem.PASSPHRASE_LENGTH
        }
        if (utf8Size(srt.streamId) > SrtSettings.STREAM_ID_MAX) problems += SettingsProblem.STREAM_ID_TOO_LONG
        if (srt.latencyMs !in SettingsLimits.LATENCY_MS_RANGE) problems += SettingsProblem.LATENCY_OUT_OF_RANGE
        if (srt.maxBandwidthBps < 0) problems += SettingsProblem.MAX_BANDWIDTH_NEGATIVE

        if (!settings.audioOnly) {
            if (video.bitrateBps !in SettingsLimits.VIDEO_BITRATE_RANGE) problems += SettingsProblem.VIDEO_BITRATE_OUT_OF_RANGE
            if (video.fps !in VideoSettings.FPS_OPTIONS) problems += SettingsProblem.FPS_UNSUPPORTED
            if (video.keyframeIntervalSec !in SettingsLimits.KEYFRAME_INTERVAL_SEC_RANGE) {
                problems += SettingsProblem.KEYFRAME_INTERVAL_OUT_OF_RANGE
            }
        }

        if (audio.bitrateBps !in SettingsLimits.AUDIO_BITRATE_RANGE) problems += SettingsProblem.AUDIO_BITRATE_OUT_OF_RANGE
        if (audio.sampleRate !in AudioSettings.SAMPLE_RATES) problems += SettingsProblem.SAMPLE_RATE_UNSUPPORTED
        if (audio.channelCount !in SettingsLimits.CHANNEL_COUNTS) problems += SettingsProblem.CHANNEL_COUNT_UNSUPPORTED

        return problems
    }

    /** libsrt measures the passphrase and stream ID limits in bytes, not characters. */
    private fun utf8Size(text: String): Int = text.toByteArray(Charsets.UTF_8).size
}
