package app.srtstreamer.core.model

sealed interface StreamState {
    data object Idle : StreamState
    data object Connecting : StreamState
    data class Live(val sinceElapsedMs: Long) : StreamState
    data class Reconnecting(val attempt: Int, val nextRetryInMs: Long, val cause: StreamError) : StreamState
    data class Error(val error: StreamError) : StreamState

    val isActive: Boolean get() = this is Connecting || this is Live || this is Reconnecting
}

/** Every failure the user can be told about. The UI maps each to a string resource. */
sealed interface StreamError {
    /** True when retrying without user action can succeed. */
    val recoverable: Boolean

    data class HostUnreachable(val host: String, val port: Int) : StreamError { override val recoverable = true }
    data object ConnectionTimeout : StreamError { override val recoverable = true }
    data object ConnectionLost : StreamError { override val recoverable = true }
    data object ConnectionRejected : StreamError { override val recoverable = false }
    /** The local port could not be bound (listener or rendezvous), usually because it is in use. */
    data class PortUnavailable(val port: Int) : StreamError { override val recoverable = true }
    data object WrongPassphrase : StreamError { override val recoverable = false }
    data class InvalidSettings(val problems: List<SettingsProblem>) : StreamError { override val recoverable = false }
    data class UnsupportedResolution(val resolution: Resolution, val fps: Int) : StreamError { override val recoverable = false }
    /** The phone has no encoder for this codec (an H.265 setting imported from another device). */
    data class VideoCodecUnsupported(val codec: VideoCodec) : StreamError { override val recoverable = false }
    data object CameraUnavailable : StreamError { override val recoverable = false }
    data object CameraInUse : StreamError { override val recoverable = true }
    data object MicUnavailable : StreamError { override val recoverable = false }
    data object PermissionDenied : StreamError { override val recoverable = false }
    data class EncoderFailure(val detail: String) : StreamError { override val recoverable = false }
    data class Unknown(val detail: String) : StreamError { override val recoverable = false }
}

enum class SettingsProblem {
    HOST_EMPTY,
    PORT_OUT_OF_RANGE,
    PASSPHRASE_LENGTH,
    STREAM_ID_TOO_LONG,
    LATENCY_OUT_OF_RANGE,
    MAX_BANDWIDTH_NEGATIVE,
    VIDEO_BITRATE_OUT_OF_RANGE,
    FPS_UNSUPPORTED,
    KEYFRAME_INTERVAL_OUT_OF_RANGE,
    AUDIO_BITRATE_OUT_OF_RANGE,
    SAMPLE_RATE_UNSUPPORTED,
    CHANNEL_COUNT_UNSUPPORTED,
}

/** One-shot notices for the user that are not failures of the stream itself. */
sealed interface StreamEvent {
    data class AudioInterrupted(val reason: InterruptionReason) : StreamEvent
    data object AudioResumed : StreamEvent
    data class AudioInputChanged(val input: AudioInput, val fellBack: Boolean) : StreamEvent
    data class BitrateAdapted(val newBitrateBps: Int, val lowered: Boolean) : StreamEvent
    data class RecordingStarted(val displayName: String) : StreamEvent
    data class RecordingFailed(val detail: String) : StreamEvent
    data class RecordingSaved(val displayName: String) : StreamEvent
}

enum class InterruptionReason { PHONE_CALL, FOCUS_LOST, MIC_TAKEN_BY_OTHER_APP }
