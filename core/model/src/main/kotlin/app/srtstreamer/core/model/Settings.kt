package app.srtstreamer.core.model

/** Video resolutions offered in settings. Availability is checked per device at runtime. */
enum class Resolution(val width: Int, val height: Int) {
    HD_720(1280, 720),
    FHD_1080(1920, 1080),
    UHD_4K(3840, 2160),
}

/** Video compression. H.265 needs an HEVC encoder on the phone and HEVC support at the receiver. */
enum class VideoCodec { H264, H265 }

data class VideoSettings(
    val resolution: Resolution = Resolution.FHD_1080,
    val fps: Int = 30,
    val bitrateBps: Int = 4_000_000,
    val keyframeIntervalSec: Int = 2,
    val codec: VideoCodec = VideoCodec.H264,
) {
    companion object {
        val FPS_OPTIONS = listOf(24, 30, 60)
        const val MIN_BITRATE_BPS = 300_000
        const val MAX_BITRATE_BPS = 40_000_000
    }
}

enum class AudioInput { BUILT_IN, WIRED_OR_USB, BLUETOOTH }

data class AudioSettings(
    val sampleRate: Int = 48_000,
    val channelCount: Int = 2,
    val bitrateBps: Int = 128_000,
    val input: AudioInput = AudioInput.BUILT_IN,
    val noiseSuppression: Boolean = false,
    val echoCancellation: Boolean = false,
    val autoGainControl: Boolean = false,
) {
    companion object {
        val SAMPLE_RATES = listOf(44_100, 48_000)
        const val MIN_BITRATE_BPS = 64_000
        const val MAX_BITRATE_BPS = 320_000
    }
}

enum class SrtMode { CALLER, LISTENER, RENDEZVOUS }

enum class SrtKeyLength(val bytes: Int) { AES_128(16), AES_192(24), AES_256(32) }

data class SrtSettings(
    val host: String = "",
    val port: Int = 9000,
    val mode: SrtMode = SrtMode.CALLER,
    val streamId: String = "",
    /** Empty means no encryption. SRT requires 10 to 79 characters otherwise. */
    val passphrase: String = "",
    val keyLength: SrtKeyLength = SrtKeyLength.AES_128,
    val latencyMs: Int = 120,
    /** Bits per second. 0 means unlimited (SRT relative mode driven by input rate). */
    val maxBandwidthBps: Long = 0,
) {
    companion object {
        const val PASSPHRASE_MIN = 10
        const val PASSPHRASE_MAX = 79
        const val STREAM_ID_MAX = 512
    }
}

enum class OrientationLock { AUTO, PORTRAIT, LANDSCAPE }

data class AppSettings(
    val video: VideoSettings = VideoSettings(),
    val audio: AudioSettings = AudioSettings(),
    val srt: SrtSettings = SrtSettings(),
    val audioOnly: Boolean = false,
    val adaptiveBitrate: Boolean = true,
    val recordLocally: Boolean = false,
    val orientationLock: OrientationLock = OrientationLock.AUTO,
)
