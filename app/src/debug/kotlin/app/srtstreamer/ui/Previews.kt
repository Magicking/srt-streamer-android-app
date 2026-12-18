package app.srtstreamer.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.tooling.preview.Preview
import app.srtstreamer.core.model.AppSettings
import app.srtstreamer.core.model.AudioInput
import app.srtstreamer.core.model.AudioLevel
import app.srtstreamer.core.model.OrientationLock
import app.srtstreamer.core.model.Resolution
import app.srtstreamer.core.model.SrtKeyLength
import app.srtstreamer.core.model.SrtMode
import app.srtstreamer.core.model.SrtSettings
import app.srtstreamer.core.model.StreamError
import app.srtstreamer.core.model.StreamState
import app.srtstreamer.core.model.StreamStats
import app.srtstreamer.core.settings.ProfilesState
import app.srtstreamer.core.settings.ServerProfile
import app.srtstreamer.fake.FakeStreamingEngine
import app.srtstreamer.ui.camera.CameraCallbacks
import app.srtstreamer.ui.camera.CameraScreenContent
import app.srtstreamer.ui.camera.CameraScreenState
import app.srtstreamer.ui.camera.PermissionPrompt
import app.srtstreamer.ui.camera.toStatusUi
import app.srtstreamer.ui.permissions.AppPermission
import app.srtstreamer.ui.servers.ServersCallbacks
import app.srtstreamer.ui.servers.ServersScreenContent
import app.srtstreamer.ui.servers.ServersUiState
import app.srtstreamer.ui.servers.summaries
import app.srtstreamer.ui.settings.BandwidthUnit
import app.srtstreamer.ui.settings.ModeSupportTable
import app.srtstreamer.ui.settings.SettingsActions
import app.srtstreamer.ui.settings.SettingsScreenContent
import app.srtstreamer.ui.settings.SettingsUiState
import app.srtstreamer.ui.settings.TextDraft
import app.srtstreamer.ui.settings.evaluateDraft
import app.srtstreamer.ui.theme.SrtStreamerTheme

private val previewSettings = AppSettings(srt = SrtSettings(host = "ingest.example.com", passphrase = "correct horse"))

private val previewServers = ProfilesState(
    profiles = listOf(
        ServerProfile("a", "Studio", previewSettings),
        ServerProfile("b", "Field kit, long name that does not fit", AppSettings(srt = SrtSettings(host = "2001:db8::7", port = 7001))),
        ServerProfile("c", "OBS on laptop", AppSettings(srt = SrtSettings(mode = SrtMode.LISTENER, port = 9710))),
    ),
    activeId = "a",
).summaries()

private val previewStats = StreamStats(
    videoBitrateBps = 3_740_000,
    videoTargetBitrateBps = 4_000_000,
    audioBitrateBps = 128_000,
    fps = 29.8f,
    rttMs = 23.4,
    packetLossPercent = 0.2f,
    retransmittedPackets = 14,
    droppedFrames = 2,
    audioLevel = AudioLevel(-18f, -9f),
    avDriftMs = 3.5f,
    durationMs = 754_000,
    isRecording = true,
)

@Composable
private fun CameraPreview(
    streamState: StreamState,
    settings: AppSettings = previewSettings,
    statsVisible: Boolean = false,
    muted: Boolean = false,
    prompt: PermissionPrompt? = null,
) {
    val camera = remember { FakeStreamingEngine().apply { startPreview(settings) }.camera.value.copy(zoomRatio = 2.4f) }
    SrtStreamerTheme {
        CameraScreenContent(
            state = CameraScreenState(
                settings = settings,
                status = streamState.toStatusUi(nowElapsedMs = 0),
                streamActive = streamState.isActive,
                camera = camera,
                muted = muted,
                recording = streamState is StreamState.Live,
                statsVisible = statsVisible,
                servers = previewServers,
            ),
            audioLevel = { AudioLevel(-18f, -9f) },
            stats = { previewStats },
            nowMs = { 754_000L },
            permissionPrompt = prompt,
            snackbarHostState = remember { SnackbarHostState() },
            callbacks = CameraCallbacks(),
        ) {
            Box(Modifier.fillMaxSize().background(Brush.linearGradient(listOf(Color(0xFF35546B), Color(0xFF8A6E4B)))))
        }
    }
}

@Preview(name = "Idle")
@Composable
private fun CameraIdlePreview() = CameraPreview(StreamState.Idle)

@Preview(name = "Live with stats")
@Composable
private fun CameraLivePreview() = CameraPreview(StreamState.Live(sinceElapsedMs = 0), statsVisible = true)

@Preview(name = "Live landscape", widthDp = 800, heightDp = 360)
@Composable
private fun CameraLiveLandscapePreview() = CameraPreview(StreamState.Live(sinceElapsedMs = 0), muted = true)

@Preview(name = "Reconnecting")
@Composable
private fun CameraReconnectingPreview() =
    CameraPreview(StreamState.Reconnecting(attempt = 3, nextRetryInMs = 4_000, cause = StreamError.ConnectionLost))

@Preview(name = "Error")
@Composable
private fun CameraErrorPreview() = CameraPreview(StreamState.Error(StreamError.ConnectionTimeout))

@Preview(name = "Audio only")
@Composable
private fun CameraAudioOnlyPreview() = CameraPreview(StreamState.Connecting, settings = previewSettings.copy(audioOnly = true))

@Preview(name = "Permission blocked")
@Composable
private fun CameraPermissionPreview() =
    CameraPreview(StreamState.Idle, prompt = PermissionPrompt(setOf(AppPermission.CAMERA, AppPermission.MICROPHONE), blocked = true))

private object NoSettingsActions : SettingsActions {
    override fun setVideoCodec(codec: app.srtstreamer.core.model.VideoCodec) = Unit
    override fun onTextChange(field: SettingsField, text: String) = Unit
    override fun onBandwidthUnitChange(unit: BandwidthUnit) = Unit
    override fun setMode(mode: SrtMode) = Unit
    override fun setKeyLength(length: SrtKeyLength) = Unit
    override fun setResolution(resolution: Resolution) = Unit
    override fun setFps(fps: Int) = Unit
    override fun setAdaptiveBitrate(enabled: Boolean) = Unit
    override fun setAudioOnly(enabled: Boolean) = Unit
    override fun setSampleRate(sampleRate: Int) = Unit
    override fun setChannelCount(count: Int) = Unit
    override fun setAudioBitrate(bitrateBps: Int) = Unit
    override fun setAudioInput(input: AudioInput) = Unit
    override fun setNoiseSuppression(enabled: Boolean) = Unit
    override fun setEchoCancellation(enabled: Boolean) = Unit
    override fun setAutoGainControl(enabled: Boolean) = Unit
    override fun setRecordLocally(enabled: Boolean) = Unit
    override fun setOrientationLock(lock: OrientationLock) = Unit
    override fun discardUnsaved() = Unit
}

@Composable
private fun SettingsPreview(streamActive: Boolean, activeProfile: Boolean = true, draftEdit: (TextDraft) -> TextDraft = { it }) {
    val engine = FakeStreamingEngine()
    val draft = draftEdit(TextDraft.from(previewSettings, "Studio"))
    val evaluation = evaluateDraft(draft, previewSettings)
    SrtStreamerTheme {
        SettingsScreenContent(
            state = SettingsUiState(
                settings = previewSettings,
                profileName = "Studio",
                draft = draft,
                errors = evaluation.errors,
                unsaved = evaluation.unsaved,
                streamActive = streamActive,
                isActiveProfile = activeProfile,
                modeSupport = ModeSupportTable(engine.capabilities),
                connectedInputs = setOf(AudioInput.BUILT_IN, AudioInput.BLUETOOTH),
                effects = engine.audioEffects,
            ),
            actions = NoSettingsActions,
            onBack = {},
            onSelectAudioInput = {},
        )
    }
}

@Preview(name = "Settings", heightDp = 2400)
@Composable
private fun SettingsIdlePreview() = SettingsPreview(streamActive = false)

@Preview(name = "Settings with errors", heightDp = 900)
@Composable
private fun SettingsErrorsPreview() = SettingsPreview(streamActive = false) { it.copy(port = "70000", passphrase = "short") }

@Preview(name = "Settings while live", heightDp = 900)
@Composable
private fun SettingsLivePreview() = SettingsPreview(streamActive = true)

@Preview(name = "Settings of another server while live", heightDp = 900)
@Composable
private fun SettingsOtherLivePreview() = SettingsPreview(streamActive = true, activeProfile = false)

@Composable
private fun ServersPreview(streamActive: Boolean) {
    SrtStreamerTheme {
        ServersScreenContent(
            state = ServersUiState(servers = previewServers, streamActive = streamActive),
            snackbarHostState = remember { SnackbarHostState() },
            callbacks = ServersCallbacks(),
        )
    }
}

@Preview(name = "Servers")
@Composable
private fun ServersIdlePreview() = ServersPreview(streamActive = false)

@Preview(name = "Servers while live", widthDp = 800, heightDp = 360)
@Composable
private fun ServersLivePreview() = ServersPreview(streamActive = true)
