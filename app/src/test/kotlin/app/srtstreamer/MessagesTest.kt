package app.srtstreamer

import app.srtstreamer.core.model.AudioInput
import app.srtstreamer.core.model.InterruptionReason
import app.srtstreamer.core.model.Resolution
import app.srtstreamer.core.model.SettingsProblem
import app.srtstreamer.core.model.StreamError
import app.srtstreamer.core.model.StreamEvent
import app.srtstreamer.core.model.StreamState
import app.srtstreamer.ui.ErrorFix
import app.srtstreamer.ui.SettingsField
import app.srtstreamer.ui.UiText
import app.srtstreamer.ui.camera.StatusUi
import app.srtstreamer.ui.camera.toStatusUi
import app.srtstreamer.ui.errorFix
import app.srtstreamer.ui.errorMessage
import app.srtstreamer.ui.eventMessage
import app.srtstreamer.ui.fieldLabel
import app.srtstreamer.ui.problemField
import app.srtstreamer.ui.problemMessage
import app.srtstreamer.ui.uiText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MessagesTest {
    private val errors: List<StreamError> = listOf(
        StreamError.HostUnreachable("10.0.0.9", 9000),
        StreamError.ConnectionTimeout,
        StreamError.ConnectionLost,
        StreamError.ConnectionRejected,
        StreamError.PortUnavailable(9000),
        StreamError.WrongPassphrase,
        StreamError.InvalidSettings(listOf(SettingsProblem.PORT_OUT_OF_RANGE)),
        StreamError.UnsupportedResolution(Resolution.UHD_4K, 60),
        StreamError.VideoCodecUnsupported(app.srtstreamer.core.model.VideoCodec.H265),
        StreamError.CameraUnavailable,
        StreamError.CameraInUse,
        StreamError.MicUnavailable,
        StreamError.PermissionDenied,
        StreamError.EncoderFailure("codec"),
        StreamError.Unknown("boom"),
    )

    /** No `else`: a new error type stops this file compiling until it is given an expectation. */
    private fun expectedId(error: StreamError): Int = when (error) {
        is StreamError.HostUnreachable -> R.string.error_host_unreachable
        StreamError.ConnectionTimeout -> R.string.error_connection_timeout
        StreamError.ConnectionLost -> R.string.error_connection_lost
        StreamError.ConnectionRejected -> R.string.error_connection_rejected
        is StreamError.PortUnavailable -> R.string.error_port_unavailable
        StreamError.WrongPassphrase -> R.string.error_wrong_passphrase
        is StreamError.InvalidSettings -> R.string.error_invalid_settings
        is StreamError.UnsupportedResolution -> R.string.error_unsupported_resolution
        is StreamError.VideoCodecUnsupported -> R.string.error_video_codec_unsupported
        StreamError.CameraUnavailable -> R.string.error_camera_unavailable
        StreamError.CameraInUse -> R.string.error_camera_in_use
        StreamError.MicUnavailable -> R.string.error_mic_unavailable
        StreamError.PermissionDenied -> R.string.error_permission_denied
        is StreamError.EncoderFailure -> R.string.error_encoder_failure
        is StreamError.Unknown -> R.string.error_unknown
    }

    @Test
    fun everyErrorHasItsOwnMessage() {
        for (error in errors) assertEquals(error.toString(), expectedId(error), errorMessage(error).id)
        assertEquals(errors.size, errors.map { errorMessage(it).id }.toSet().size)
        assertEquals(errors.size, errors.map { it::class }.toSet().size)
    }

    @Test
    fun errorArgumentsCarryTheDetails() {
        assertEquals(listOf<Any>("10.0.0.9", 9000), errorMessage(StreamError.HostUnreachable("10.0.0.9", 9000)).args)
        assertEquals(listOf<Any>(9000), errorMessage(StreamError.PortUnavailable(9000)).args)
        assertEquals(
            listOf(uiText(R.string.resolution_4k), 60),
            errorMessage(StreamError.UnsupportedResolution(Resolution.UHD_4K, 60)).args,
        )
        assertEquals(
            listOf<Any>(problemMessage(SettingsProblem.PORT_OUT_OF_RANGE)),
            errorMessage(StreamError.InvalidSettings(listOf(SettingsProblem.PORT_OUT_OF_RANGE, SettingsProblem.HOST_EMPTY))).args,
        )
        assertEquals(uiText(R.string.error_invalid_settings_generic), errorMessage(StreamError.InvalidSettings(emptyList())))
        assertEquals(listOf<Any>("codec"), errorMessage(StreamError.EncoderFailure("codec")).args)
    }

    @Test
    fun errorsPointToTheRightPlaceToFixThem() {
        assertEquals(ErrorFix.SETTINGS, errorFix(StreamError.WrongPassphrase))
        assertEquals(ErrorFix.SETTINGS, errorFix(StreamError.ConnectionTimeout))
        assertEquals(ErrorFix.SETTINGS, errorFix(StreamError.UnsupportedResolution(Resolution.UHD_4K, 60)))
        assertEquals(ErrorFix.APP_PERMISSIONS, errorFix(StreamError.PermissionDenied))
        assertEquals(ErrorFix.NONE, errorFix(StreamError.CameraInUse))
        for (error in errors) errorFix(error)
    }

    @Test
    fun everySettingsProblemHasAMessageAndAField() {
        val expected = mapOf(
            SettingsProblem.HOST_EMPTY to (R.string.problem_host_empty to SettingsField.HOST),
            SettingsProblem.PORT_OUT_OF_RANGE to (R.string.problem_port_range to SettingsField.PORT),
            SettingsProblem.PASSPHRASE_LENGTH to (R.string.problem_passphrase_length to SettingsField.PASSPHRASE),
            SettingsProblem.STREAM_ID_TOO_LONG to (R.string.problem_stream_id_too_long to SettingsField.STREAM_ID),
            SettingsProblem.LATENCY_OUT_OF_RANGE to (R.string.problem_latency_range to SettingsField.LATENCY),
            SettingsProblem.MAX_BANDWIDTH_NEGATIVE to (R.string.problem_max_bandwidth_negative to SettingsField.MAX_BANDWIDTH),
            SettingsProblem.VIDEO_BITRATE_OUT_OF_RANGE to (R.string.problem_video_bitrate_range to SettingsField.VIDEO_BITRATE),
            SettingsProblem.FPS_UNSUPPORTED to (R.string.problem_fps_unsupported to SettingsField.FPS),
            SettingsProblem.KEYFRAME_INTERVAL_OUT_OF_RANGE to (R.string.problem_keyframe_range to SettingsField.KEYFRAME_INTERVAL),
            SettingsProblem.AUDIO_BITRATE_OUT_OF_RANGE to (R.string.problem_audio_bitrate_range to SettingsField.AUDIO_BITRATE),
            SettingsProblem.SAMPLE_RATE_UNSUPPORTED to (R.string.problem_sample_rate_unsupported to SettingsField.SAMPLE_RATE),
            SettingsProblem.CHANNEL_COUNT_UNSUPPORTED to (R.string.problem_channel_count_unsupported to SettingsField.CHANNELS),
        )
        assertEquals(SettingsProblem.entries.toSet(), expected.keys)
        for ((problem, want) in expected) {
            assertEquals(problem.name, want.first, problemMessage(problem).id)
            assertEquals(problem.name, want.second, problemField(problem))
        }
        // One problem per field, so a field never needs to show two errors. The name has none:
        // it is checked against the other profiles.
        assertEquals(SettingsField.entries.toSet() - SettingsField.NAME, SettingsProblem.entries.map(::problemField).toSet())
        assertEquals(SettingsField.entries.size, SettingsField.entries.map(::fieldLabel).toSet().size)
    }

    @Test
    fun problemMessagesQuoteTheLimits() {
        assertEquals(listOf<Any>(1, 65_535), problemMessage(SettingsProblem.PORT_OUT_OF_RANGE).args)
        assertEquals(listOf<Any>(10, 79), problemMessage(SettingsProblem.PASSPHRASE_LENGTH).args)
        assertEquals(listOf<Any>(20, 8_000), problemMessage(SettingsProblem.LATENCY_OUT_OF_RANGE).args)
        assertEquals(listOf<Any>(300, 40_000), problemMessage(SettingsProblem.VIDEO_BITRATE_OUT_OF_RANGE).args)
        assertEquals(listOf<Any>(64, 320), problemMessage(SettingsProblem.AUDIO_BITRATE_OUT_OF_RANGE).args)
    }

    private val events: List<StreamEvent> = listOf(
        StreamEvent.AudioInterrupted(InterruptionReason.PHONE_CALL),
        StreamEvent.AudioResumed,
        StreamEvent.AudioInputChanged(AudioInput.WIRED_OR_USB, fellBack = false),
        StreamEvent.BitrateAdapted(2_500_000, lowered = true),
        StreamEvent.RecordingStarted("a.mp4"),
        StreamEvent.RecordingFailed("disk full"),
        StreamEvent.RecordingSaved("a.mp4"),
    )

    private fun expected(event: StreamEvent): UiText = when (event) {
        is StreamEvent.AudioInterrupted -> uiText(R.string.event_audio_interrupted_call)
        StreamEvent.AudioResumed -> uiText(R.string.event_audio_resumed)
        is StreamEvent.AudioInputChanged -> uiText(R.string.event_audio_input_changed, uiText(R.string.audio_input_wired))
        is StreamEvent.BitrateAdapted -> uiText(R.string.event_bitrate_lowered, 2500)
        is StreamEvent.RecordingStarted -> uiText(R.string.event_recording_started, "a.mp4")
        is StreamEvent.RecordingFailed -> uiText(R.string.event_recording_failed, "disk full")
        is StreamEvent.RecordingSaved -> uiText(R.string.event_recording_saved, "a.mp4")
    }

    @Test
    fun everyEventHasItsMessage() {
        for (event in events) assertEquals(expected(event), eventMessage(event))
        assertEquals(events.size, events.map { it::class }.toSet().size)
    }

    @Test
    fun eventVariantsAreDistinguished() {
        val reasons = InterruptionReason.entries.map { eventMessage(StreamEvent.AudioInterrupted(it)).id }
        assertEquals(
            listOf(R.string.event_audio_interrupted_call, R.string.event_audio_interrupted_focus, R.string.event_audio_interrupted_mic_taken),
            reasons,
        )
        assertEquals(
            uiText(R.string.event_audio_input_fell_back, uiText(R.string.audio_input_built_in)),
            eventMessage(StreamEvent.AudioInputChanged(AudioInput.BUILT_IN, fellBack = true)),
        )
        assertEquals(
            uiText(R.string.event_audio_input_changed, uiText(R.string.audio_input_bluetooth)),
            eventMessage(StreamEvent.AudioInputChanged(AudioInput.BLUETOOTH, fellBack = false)),
        )
        assertEquals(uiText(R.string.event_bitrate_restored, 4000), eventMessage(StreamEvent.BitrateAdapted(4_000_000, lowered = false)))
    }

    @Test
    fun everyStreamStateMapsToItsStatus() {
        val states: List<StreamState> = listOf(
            StreamState.Idle,
            StreamState.Connecting,
            StreamState.Live(sinceElapsedMs = 1_234),
            StreamState.Reconnecting(attempt = 3, nextRetryInMs = 4_000, cause = StreamError.ConnectionLost),
            StreamState.Error(StreamError.WrongPassphrase),
        )
        fun expected(state: StreamState): StatusUi = when (state) {
            StreamState.Idle -> StatusUi.Idle
            StreamState.Connecting -> StatusUi.Connecting
            is StreamState.Live -> StatusUi.Live(1_234)
            is StreamState.Reconnecting -> StatusUi.Reconnecting(3, 104_000, uiText(R.string.error_connection_lost))
            is StreamState.Error -> StatusUi.Error(uiText(R.string.error_wrong_passphrase), ErrorFix.SETTINGS)
        }
        for (state in states) assertEquals(expected(state), state.toStatusUi(nowElapsedMs = 100_000))
        assertTrue(states.map { it::class }.toSet().size == states.size)
    }

    @Test
    fun negativeRetryDelayCountsAsNow() {
        val status = StreamState.Reconnecting(1, -500, StreamError.ConnectionTimeout).toStatusUi(nowElapsedMs = 2_000)
        assertEquals(2_000, (status as StatusUi.Reconnecting).retryAtElapsedMs)
    }
}
