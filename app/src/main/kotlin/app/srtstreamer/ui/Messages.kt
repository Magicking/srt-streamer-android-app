package app.srtstreamer.ui

import androidx.annotation.StringRes
import app.srtstreamer.R
import app.srtstreamer.core.model.AudioInput
import app.srtstreamer.core.model.AudioSettings
import app.srtstreamer.core.model.InterruptionReason
import app.srtstreamer.core.model.OrientationLock
import app.srtstreamer.core.model.Resolution
import app.srtstreamer.core.model.SettingsProblem
import app.srtstreamer.core.model.SrtKeyLength
import app.srtstreamer.core.model.SrtMode
import app.srtstreamer.core.model.SrtSettings
import app.srtstreamer.core.model.StreamError
import app.srtstreamer.core.model.StreamEvent
import app.srtstreamer.core.model.VideoCodec
import app.srtstreamer.core.model.VideoSettings
import app.srtstreamer.core.settings.SettingsLimits
import app.srtstreamer.media.camera.LensFacing

/** Where the user can fix an error, beyond simply trying again. */
enum class ErrorFix { NONE, SETTINGS, APP_PERMISSIONS }

/** What happened and what to do next. Exhaustive: a new [StreamError] must be given a message. */
fun errorMessage(error: StreamError): UiText = when (error) {
    is StreamError.HostUnreachable -> uiText(R.string.error_host_unreachable, error.host, error.port)
    StreamError.ConnectionTimeout -> uiText(R.string.error_connection_timeout)
    StreamError.ConnectionLost -> uiText(R.string.error_connection_lost)
    StreamError.ConnectionRejected -> uiText(R.string.error_connection_rejected)
    is StreamError.PortUnavailable -> uiText(R.string.error_port_unavailable, error.port)
    StreamError.WrongPassphrase -> uiText(R.string.error_wrong_passphrase)
    is StreamError.InvalidSettings -> {
        val first = error.problems.firstOrNull()
        if (first == null) uiText(R.string.error_invalid_settings_generic)
        else uiText(R.string.error_invalid_settings, problemMessage(first))
    }
    is StreamError.UnsupportedResolution ->
        uiText(R.string.error_unsupported_resolution, uiText(resolutionLabel(error.resolution)), error.fps)
    is StreamError.VideoCodecUnsupported -> uiText(R.string.error_video_codec_unsupported, uiText(videoCodecLabel(error.codec)))
    StreamError.CameraUnavailable -> uiText(R.string.error_camera_unavailable)
    StreamError.CameraInUse -> uiText(R.string.error_camera_in_use)
    StreamError.MicUnavailable -> uiText(R.string.error_mic_unavailable)
    StreamError.PermissionDenied -> uiText(R.string.error_permission_denied)
    is StreamError.EncoderFailure -> uiText(R.string.error_encoder_failure, error.detail)
    is StreamError.Unknown -> uiText(R.string.error_unknown, error.detail)
}

fun errorFix(error: StreamError): ErrorFix = when (error) {
    is StreamError.HostUnreachable,
    StreamError.ConnectionTimeout,
    StreamError.ConnectionRejected,
    is StreamError.PortUnavailable,
    StreamError.WrongPassphrase,
    is StreamError.InvalidSettings,
    is StreamError.UnsupportedResolution,
    is StreamError.VideoCodecUnsupported,
    is StreamError.EncoderFailure,
    -> ErrorFix.SETTINGS
    StreamError.PermissionDenied -> ErrorFix.APP_PERMISSIONS
    StreamError.ConnectionLost,
    StreamError.CameraUnavailable,
    StreamError.CameraInUse,
    StreamError.MicUnavailable,
    is StreamError.Unknown,
    -> ErrorFix.NONE
}

/**
 * An input of the settings screen. Every field but [NAME] is where a [SettingsProblem] belongs;
 * the profile name is checked against the other profiles instead.
 */
enum class SettingsField {
    NAME,
    HOST, PORT, STREAM_ID, PASSPHRASE, LATENCY, MAX_BANDWIDTH,
    VIDEO_BITRATE, FPS, KEYFRAME_INTERVAL,
    AUDIO_BITRATE, SAMPLE_RATE, CHANNELS,
}

fun problemField(problem: SettingsProblem): SettingsField = when (problem) {
    SettingsProblem.HOST_EMPTY -> SettingsField.HOST
    SettingsProblem.PORT_OUT_OF_RANGE -> SettingsField.PORT
    SettingsProblem.PASSPHRASE_LENGTH -> SettingsField.PASSPHRASE
    SettingsProblem.STREAM_ID_TOO_LONG -> SettingsField.STREAM_ID
    SettingsProblem.LATENCY_OUT_OF_RANGE -> SettingsField.LATENCY
    SettingsProblem.MAX_BANDWIDTH_NEGATIVE -> SettingsField.MAX_BANDWIDTH
    SettingsProblem.VIDEO_BITRATE_OUT_OF_RANGE -> SettingsField.VIDEO_BITRATE
    SettingsProblem.FPS_UNSUPPORTED -> SettingsField.FPS
    SettingsProblem.KEYFRAME_INTERVAL_OUT_OF_RANGE -> SettingsField.KEYFRAME_INTERVAL
    SettingsProblem.AUDIO_BITRATE_OUT_OF_RANGE -> SettingsField.AUDIO_BITRATE
    SettingsProblem.SAMPLE_RATE_UNSUPPORTED -> SettingsField.SAMPLE_RATE
    SettingsProblem.CHANNEL_COUNT_UNSUPPORTED -> SettingsField.CHANNELS
}

fun problemMessage(problem: SettingsProblem): UiText = when (problem) {
    SettingsProblem.HOST_EMPTY -> uiText(R.string.problem_host_empty)
    SettingsProblem.PORT_OUT_OF_RANGE ->
        uiText(R.string.problem_port_range, SettingsLimits.PORT_RANGE.first, SettingsLimits.PORT_RANGE.last)
    SettingsProblem.PASSPHRASE_LENGTH ->
        uiText(R.string.problem_passphrase_length, SrtSettings.PASSPHRASE_MIN, SrtSettings.PASSPHRASE_MAX)
    SettingsProblem.STREAM_ID_TOO_LONG -> uiText(R.string.problem_stream_id_too_long, SrtSettings.STREAM_ID_MAX)
    SettingsProblem.LATENCY_OUT_OF_RANGE ->
        uiText(R.string.problem_latency_range, SettingsLimits.LATENCY_MS_RANGE.first, SettingsLimits.LATENCY_MS_RANGE.last)
    SettingsProblem.MAX_BANDWIDTH_NEGATIVE -> uiText(R.string.problem_max_bandwidth_negative)
    SettingsProblem.VIDEO_BITRATE_OUT_OF_RANGE -> uiText(
        R.string.problem_video_bitrate_range,
        VideoSettings.MIN_BITRATE_BPS / 1000,
        VideoSettings.MAX_BITRATE_BPS / 1000,
    )
    SettingsProblem.FPS_UNSUPPORTED -> uiText(R.string.problem_fps_unsupported)
    SettingsProblem.KEYFRAME_INTERVAL_OUT_OF_RANGE -> uiText(
        R.string.problem_keyframe_range,
        SettingsLimits.KEYFRAME_INTERVAL_SEC_RANGE.first,
        SettingsLimits.KEYFRAME_INTERVAL_SEC_RANGE.last,
    )
    SettingsProblem.AUDIO_BITRATE_OUT_OF_RANGE -> uiText(
        R.string.problem_audio_bitrate_range,
        AudioSettings.MIN_BITRATE_BPS / 1000,
        AudioSettings.MAX_BITRATE_BPS / 1000,
    )
    SettingsProblem.SAMPLE_RATE_UNSUPPORTED -> uiText(R.string.problem_sample_rate_unsupported)
    SettingsProblem.CHANNEL_COUNT_UNSUPPORTED -> uiText(R.string.problem_channel_count_unsupported)
}

@StringRes
fun fieldLabel(field: SettingsField): Int = when (field) {
    SettingsField.NAME -> R.string.settings_profile_name
    SettingsField.HOST -> R.string.settings_host
    SettingsField.PORT -> R.string.settings_port
    SettingsField.STREAM_ID -> R.string.settings_stream_id
    SettingsField.PASSPHRASE -> R.string.settings_passphrase
    SettingsField.LATENCY -> R.string.settings_latency
    SettingsField.MAX_BANDWIDTH -> R.string.settings_max_bandwidth
    SettingsField.VIDEO_BITRATE -> R.string.settings_video_bitrate
    SettingsField.FPS -> R.string.settings_fps
    SettingsField.KEYFRAME_INTERVAL -> R.string.settings_keyframe_interval
    SettingsField.AUDIO_BITRATE -> R.string.settings_audio_bitrate
    SettingsField.SAMPLE_RATE -> R.string.settings_sample_rate
    SettingsField.CHANNELS -> R.string.settings_channels
}

/** Snackbar text for a one-shot notice. Exhaustive: a new [StreamEvent] must be given a message. */
fun eventMessage(event: StreamEvent): UiText = when (event) {
    is StreamEvent.AudioInterrupted -> uiText(interruptionMessage(event.reason))
    StreamEvent.AudioResumed -> uiText(R.string.event_audio_resumed)
    is StreamEvent.AudioInputChanged ->
        if (event.fellBack) uiText(R.string.event_audio_input_fell_back, uiText(audioInputLabel(event.input)))
        else uiText(R.string.event_audio_input_changed, uiText(audioInputLabel(event.input)))
    is StreamEvent.BitrateAdapted ->
        if (event.lowered) uiText(R.string.event_bitrate_lowered, bpsToKbps(event.newBitrateBps))
        else uiText(R.string.event_bitrate_restored, bpsToKbps(event.newBitrateBps))
    is StreamEvent.RecordingStarted -> uiText(R.string.event_recording_started, event.displayName)
    is StreamEvent.RecordingFailed -> uiText(R.string.event_recording_failed, event.detail)
    is StreamEvent.RecordingSaved -> uiText(R.string.event_recording_saved, event.displayName)
}

@StringRes
fun interruptionMessage(reason: InterruptionReason): Int = when (reason) {
    InterruptionReason.PHONE_CALL -> R.string.event_audio_interrupted_call
    InterruptionReason.FOCUS_LOST -> R.string.event_audio_interrupted_focus
    InterruptionReason.MIC_TAKEN_BY_OTHER_APP -> R.string.event_audio_interrupted_mic_taken
}

@StringRes
fun audioInputLabel(input: AudioInput): Int = when (input) {
    AudioInput.BUILT_IN -> R.string.audio_input_built_in
    AudioInput.WIRED_OR_USB -> R.string.audio_input_wired
    AudioInput.BLUETOOTH -> R.string.audio_input_bluetooth
}

@StringRes
fun videoCodecLabel(codec: VideoCodec): Int = when (codec) {
    VideoCodec.H264 -> R.string.codec_h264
    VideoCodec.H265 -> R.string.codec_h265
}

@StringRes
fun resolutionLabel(resolution: Resolution): Int = when (resolution) {
    Resolution.HD_720 -> R.string.resolution_720p
    Resolution.FHD_1080 -> R.string.resolution_1080p
    Resolution.UHD_4K -> R.string.resolution_4k
}

@StringRes
fun srtModeLabel(mode: SrtMode): Int = when (mode) {
    SrtMode.CALLER -> R.string.srt_mode_caller
    SrtMode.LISTENER -> R.string.srt_mode_listener
    SrtMode.RENDEZVOUS -> R.string.srt_mode_rendezvous
}

@StringRes
fun srtModeHint(mode: SrtMode): Int = when (mode) {
    SrtMode.CALLER -> R.string.srt_mode_caller_hint
    SrtMode.LISTENER -> R.string.srt_mode_listener_hint
    SrtMode.RENDEZVOUS -> R.string.srt_mode_rendezvous_hint
}

@StringRes
fun keyLengthLabel(length: SrtKeyLength): Int = when (length) {
    SrtKeyLength.AES_128 -> R.string.key_length_128
    SrtKeyLength.AES_192 -> R.string.key_length_192
    SrtKeyLength.AES_256 -> R.string.key_length_256
}

@StringRes
fun orientationLockLabel(lock: OrientationLock): Int = when (lock) {
    OrientationLock.AUTO -> R.string.orientation_auto
    OrientationLock.PORTRAIT -> R.string.orientation_portrait
    OrientationLock.LANDSCAPE -> R.string.orientation_landscape
}

@StringRes
fun lensLabel(facing: LensFacing): Int = when (facing) {
    LensFacing.BACK -> R.string.lens_back
    LensFacing.FRONT -> R.string.lens_front
}
