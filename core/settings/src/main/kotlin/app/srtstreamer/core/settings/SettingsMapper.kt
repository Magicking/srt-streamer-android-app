package app.srtstreamer.core.settings

import app.srtstreamer.core.model.AppSettings
import app.srtstreamer.core.model.AudioInput
import app.srtstreamer.core.model.AudioSettings
import app.srtstreamer.core.model.OrientationLock
import app.srtstreamer.core.model.Resolution
import app.srtstreamer.core.model.SrtKeyLength
import app.srtstreamer.core.model.SrtMode
import app.srtstreamer.core.model.SrtSettings
import app.srtstreamer.core.model.VideoSettings

/**
 * Mapping between [AppSettings] and a flat key/value map, which is what gets persisted.
 *
 * Value types written: `Int`, `Long` (max bandwidth only), `Boolean`, and `String` (free text and
 * enum names). Reading is lenient: a key that is missing, has the wrong type, names an unknown
 * enum constant, or holds a number outside its valid range yields that field's default. Strings
 * are read back as stored, whatever their length; [SettingsValidator] reports those.
 */
object SettingsMapper {
    object Keys {
        const val VIDEO_CODEC = "video_codec"
        const val VIDEO_RESOLUTION = "video_resolution"
        const val VIDEO_FPS = "video_fps"
        const val VIDEO_BITRATE = "video_bitrate_bps"
        const val VIDEO_KEYFRAME_INTERVAL = "video_keyframe_interval_sec"
        const val AUDIO_SAMPLE_RATE = "audio_sample_rate"
        const val AUDIO_CHANNELS = "audio_channel_count"
        const val AUDIO_BITRATE = "audio_bitrate_bps"
        const val AUDIO_INPUT = "audio_input"
        const val AUDIO_NOISE_SUPPRESSION = "audio_noise_suppression"
        const val AUDIO_ECHO_CANCELLATION = "audio_echo_cancellation"
        const val AUDIO_AUTO_GAIN = "audio_auto_gain_control"
        const val SRT_HOST = "srt_host"
        const val SRT_PORT = "srt_port"
        const val SRT_MODE = "srt_mode"
        const val SRT_STREAM_ID = "srt_stream_id"
        const val SRT_PASSPHRASE = "srt_passphrase"
        const val SRT_KEY_LENGTH = "srt_key_length"
        const val SRT_LATENCY = "srt_latency_ms"
        const val SRT_MAX_BANDWIDTH = "srt_max_bandwidth_bps"
        const val AUDIO_ONLY = "audio_only"
        const val ADAPTIVE_BITRATE = "adaptive_bitrate"
        const val RECORD_LOCALLY = "record_locally"
        const val ORIENTATION_LOCK = "orientation_lock"
    }

    fun toMap(settings: AppSettings): Map<String, Any> = linkedMapOf(
        Keys.VIDEO_CODEC to settings.video.codec.name,
        Keys.VIDEO_RESOLUTION to settings.video.resolution.name,
        Keys.VIDEO_FPS to settings.video.fps,
        Keys.VIDEO_BITRATE to settings.video.bitrateBps,
        Keys.VIDEO_KEYFRAME_INTERVAL to settings.video.keyframeIntervalSec,
        Keys.AUDIO_SAMPLE_RATE to settings.audio.sampleRate,
        Keys.AUDIO_CHANNELS to settings.audio.channelCount,
        Keys.AUDIO_BITRATE to settings.audio.bitrateBps,
        Keys.AUDIO_INPUT to settings.audio.input.name,
        Keys.AUDIO_NOISE_SUPPRESSION to settings.audio.noiseSuppression,
        Keys.AUDIO_ECHO_CANCELLATION to settings.audio.echoCancellation,
        Keys.AUDIO_AUTO_GAIN to settings.audio.autoGainControl,
        Keys.SRT_HOST to settings.srt.host,
        Keys.SRT_PORT to settings.srt.port,
        Keys.SRT_MODE to settings.srt.mode.name,
        Keys.SRT_STREAM_ID to settings.srt.streamId,
        Keys.SRT_PASSPHRASE to settings.srt.passphrase,
        Keys.SRT_KEY_LENGTH to settings.srt.keyLength.name,
        Keys.SRT_LATENCY to settings.srt.latencyMs,
        Keys.SRT_MAX_BANDWIDTH to settings.srt.maxBandwidthBps,
        Keys.AUDIO_ONLY to settings.audioOnly,
        Keys.ADAPTIVE_BITRATE to settings.adaptiveBitrate,
        Keys.RECORD_LOCALLY to settings.recordLocally,
        Keys.ORIENTATION_LOCK to settings.orientationLock.name,
    )

    fun fromMap(map: Map<String, Any?>): AppSettings {
        val d = AppSettings()
        return AppSettings(
            video = VideoSettings(
                codec = map.enum(Keys.VIDEO_CODEC, d.video.codec),
                resolution = map.enum(Keys.VIDEO_RESOLUTION, d.video.resolution),
                fps = map.int(Keys.VIDEO_FPS, d.video.fps) { it in VideoSettings.FPS_OPTIONS },
                bitrateBps = map.int(Keys.VIDEO_BITRATE, d.video.bitrateBps) { it in SettingsLimits.VIDEO_BITRATE_RANGE },
                keyframeIntervalSec = map.int(Keys.VIDEO_KEYFRAME_INTERVAL, d.video.keyframeIntervalSec) {
                    it in SettingsLimits.KEYFRAME_INTERVAL_SEC_RANGE
                },
            ),
            audio = AudioSettings(
                sampleRate = map.int(Keys.AUDIO_SAMPLE_RATE, d.audio.sampleRate) { it in AudioSettings.SAMPLE_RATES },
                channelCount = map.int(Keys.AUDIO_CHANNELS, d.audio.channelCount) { it in SettingsLimits.CHANNEL_COUNTS },
                bitrateBps = map.int(Keys.AUDIO_BITRATE, d.audio.bitrateBps) { it in SettingsLimits.AUDIO_BITRATE_RANGE },
                input = map.enum(Keys.AUDIO_INPUT, d.audio.input),
                noiseSuppression = map.boolean(Keys.AUDIO_NOISE_SUPPRESSION, d.audio.noiseSuppression),
                echoCancellation = map.boolean(Keys.AUDIO_ECHO_CANCELLATION, d.audio.echoCancellation),
                autoGainControl = map.boolean(Keys.AUDIO_AUTO_GAIN, d.audio.autoGainControl),
            ),
            srt = SrtSettings(
                host = map.string(Keys.SRT_HOST, d.srt.host),
                port = map.int(Keys.SRT_PORT, d.srt.port) { it in SettingsLimits.PORT_RANGE },
                mode = map.enum(Keys.SRT_MODE, d.srt.mode),
                streamId = map.string(Keys.SRT_STREAM_ID, d.srt.streamId),
                passphrase = map.string(Keys.SRT_PASSPHRASE, d.srt.passphrase),
                keyLength = map.enum(Keys.SRT_KEY_LENGTH, d.srt.keyLength),
                latencyMs = map.int(Keys.SRT_LATENCY, d.srt.latencyMs) { it in SettingsLimits.LATENCY_MS_RANGE },
                maxBandwidthBps = map.long(Keys.SRT_MAX_BANDWIDTH, d.srt.maxBandwidthBps) { it >= 0 },
            ),
            audioOnly = map.boolean(Keys.AUDIO_ONLY, d.audioOnly),
            adaptiveBitrate = map.boolean(Keys.ADAPTIVE_BITRATE, d.adaptiveBitrate),
            recordLocally = map.boolean(Keys.RECORD_LOCALLY, d.recordLocally),
            orientationLock = map.enum(Keys.ORIENTATION_LOCK, d.orientationLock),
        )
    }

    private fun Map<String, Any?>.wholeNumber(key: String): Long? = when (val v = this[key]) {
        is Int -> v.toLong()
        is Long -> v
        else -> null
    }

    private inline fun Map<String, Any?>.int(key: String, default: Int, valid: (Int) -> Boolean): Int {
        val v = wholeNumber(key) ?: return default
        if (v < Int.MIN_VALUE || v > Int.MAX_VALUE) return default
        return v.toInt().takeIf(valid) ?: default
    }

    private inline fun Map<String, Any?>.long(key: String, default: Long, valid: (Long) -> Boolean): Long =
        wholeNumber(key)?.takeIf(valid) ?: default

    private fun Map<String, Any?>.boolean(key: String, default: Boolean): Boolean = this[key] as? Boolean ?: default

    private fun Map<String, Any?>.string(key: String, default: String): String = this[key] as? String ?: default

    private inline fun <reified E : Enum<E>> Map<String, Any?>.enum(key: String, default: E): E {
        val name = this[key] as? String ?: return default
        return enumValues<E>().firstOrNull { it.name == name } ?: default
    }
}
