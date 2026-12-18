package app.srtstreamer.streaming

import app.srtstreamer.core.model.AppSettings
import app.srtstreamer.core.model.AudioInput
import app.srtstreamer.core.model.AudioSettings
import app.srtstreamer.core.model.InterruptionReason
import app.srtstreamer.core.model.OrientationLock
import app.srtstreamer.core.model.Resolution
import app.srtstreamer.core.model.SettingsProblem
import app.srtstreamer.core.model.SrtSettings
import app.srtstreamer.core.model.SrtStats
import app.srtstreamer.core.model.StreamError
import app.srtstreamer.core.model.StreamEvent
import app.srtstreamer.core.model.StreamState
import app.srtstreamer.core.model.StreamStats
import app.srtstreamer.core.model.VideoCodec
import app.srtstreamer.core.model.VideoSettings
import app.srtstreamer.media.audio.AudioCaptureState
import app.srtstreamer.media.camera.CameraState
import app.srtstreamer.media.camera.LensFacing
import app.srtstreamer.media.camera.PixelSize
import app.srtstreamer.recording.RecorderState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DefaultStreamingEngineTest {
    private val clock = FakeClock()
    private val transport = ScriptedTransport()
    private val camera = FakeCamera(mapOf(LensFacing.BACK to lens(LensFacing.BACK), LensFacing.FRONT to lens(LensFacing.FRONT)))
    private val audio = FakeAudio()
    private val recorder = FakeRecorder()
    private val service = FakeService()
    private val network = FakeNetwork()
    private val pipelines = FakePipelines()
    private var transportsCreated = 0

    private val settings = AppSettings(
        video = VideoSettings(resolution = Resolution.HD_720),
        srt = SrtSettings(host = "example.org"),
    )

    private var deviceCodecs = setOf(VideoCodec.H264, VideoCodec.H265)

    private fun TestScope.engine(): DefaultStreamingEngine {
        val ports = EnginePorts(
            camera, audio, recorder, service, network, pipelines,
            transportFactory = { transportsCreated++; transport },
            clock = clock,
            elapsedRealtimeMs = { 5_000 },
            videoCodecs = { deviceCodecs },
        )
        return DefaultStreamingEngine(ports, backgroundScope).also { runCurrent() }
    }

    private fun TestScope.liveEngine(s: AppSettings = settings): DefaultStreamingEngine =
        engine().also {
            it.start(s)
            runCurrent()
            assertEquals(StreamState.Live(5_000), it.state.value)
        }

    private fun assertReleased() {
        val pipeline = pipelines.pipelines.last()
        assertTrue(pipeline.detached)
        assertTrue(pipeline.released)
        assertTrue(transport.closeCalls > 0)
        assertFalse(service.running)
        assertNull(network.onAvailable)
    }

    // ---- start ----

    @Test
    fun `invalid settings fail before anything is started`() = runTest {
        val engine = engine()
        engine.start(settings.copy(srt = SrtSettings(host = "")))
        runCurrent()
        assertEquals(StreamState.Error(StreamError.InvalidSettings(listOf(SettingsProblem.HOST_EMPTY))), engine.state.value)
        assertTrue(service.starts.isEmpty())
        assertTrue(pipelines.plans.isEmpty())
        assertEquals(0, transportsCreated)
    }

    @Test
    fun `H265 without an HEVC encoder fails before anything starts`() = runTest {
        deviceCodecs = setOf(VideoCodec.H264)
        val engine = engine()
        engine.start(settings.copy(video = settings.video.copy(codec = VideoCodec.H265)))
        runCurrent()
        assertEquals(StreamState.Error(StreamError.VideoCodecUnsupported(VideoCodec.H265)), engine.state.value)
        assertTrue(service.starts.isEmpty())
        assertEquals(0, transportsCreated)
        assertEquals(setOf(VideoCodec.H264), engine.supportedVideoCodecs())
    }

    @Test
    fun `H265 goes live and reaches the pipeline when the device has HEVC`() = runTest {
        val engine = liveEngine(settings.copy(video = settings.video.copy(codec = VideoCodec.H265)))
        assertEquals(VideoCodec.H265, pipelines.plans.last().settings.video.codec)
        assertEquals(setOf(VideoCodec.H264, VideoCodec.H265), engine.supportedVideoCodecs())
    }

    @Test
    fun `a mode the lens cannot capture fails as unsupported`() = runTest {
        val engine = engine()
        engine.start(settings.copy(video = VideoSettings(resolution = Resolution.UHD_4K)))
        runCurrent()
        assertEquals(StreamState.Error(StreamError.UnsupportedResolution(Resolution.UHD_4K, 30)), engine.state.value)
        assertTrue(service.starts.isEmpty())
        // Audio-only does not care about the camera.
        engine.start(settings.copy(video = VideoSettings(resolution = Resolution.UHD_4K), audioOnly = true))
        runCurrent()
        assertEquals(StreamState.Live(5_000), engine.state.value)
    }

    @Test
    fun `start brings up service, camera, pipeline and link`() = runTest {
        val engine = engine()
        val states = ArrayList<StreamState>()
        backgroundScope.launch { engine.state.collect { states += it } }
        engine.start(settings)
        runCurrent()
        assertEquals(listOf(StreamState.Idle, StreamState.Connecting, StreamState.Live(5_000)), states)
        assertEquals(listOf(false), service.starts)
        assertEquals(listOf("start(BACK,30)"), camera.calls)
        assertEquals(LensFacing.BACK, pipelines.plans.single().video!!.lens.facing)
        assertTrue(network.onAvailable != null)
    }

    @Test
    fun `start while active is ignored`() = runTest {
        val engine = liveEngine()
        engine.start(settings.copy(audioOnly = true))
        runCurrent()
        assertEquals(1, pipelines.plans.size)
        assertEquals(1, transportsCreated)
        assertEquals(StreamState.Live(5_000), engine.state.value)
    }

    @Test
    fun `a refused foreground service is an error and nothing else starts`() = runTest {
        service.startError = StreamError.PermissionDenied
        val engine = engine()
        engine.start(settings)
        runCurrent()
        assertEquals(StreamState.Error(StreamError.PermissionDenied), engine.state.value)
        assertTrue(pipelines.plans.isEmpty())
        assertTrue(camera.calls.isEmpty())
    }

    @Test
    fun `a pipeline that cannot be built ends in error with everything released`() = runTest {
        pipelines.failWith = StreamError.EncoderFailure("no codec")
        val engine = engine()
        engine.start(settings)
        runCurrent()
        assertEquals(StreamState.Error(StreamError.EncoderFailure("no codec")), engine.state.value)
        assertFalse(service.running)
        assertFalse(camera.running)
        assertEquals(0, transport.connectCalls)
    }

    // ---- stop ----

    @Test
    fun `stop while connecting returns to idle and releases everything`() = runTest {
        transport.connectScript += ScriptedTransport.HANG
        val engine = engine()
        engine.start(settings)
        runCurrent()
        assertEquals(StreamState.Connecting, engine.state.value)
        engine.stop()
        runCurrent()
        assertEquals(StreamState.Idle, engine.state.value)
        assertReleased()
        assertFalse(camera.running)
    }

    @Test
    fun `stop while reconnecting cancels the retry`() = runTest {
        transport.connectScript += listOf(StreamError.ConnectionTimeout, StreamError.ConnectionTimeout)
        val engine = engine()
        engine.start(settings)
        runCurrent()
        assertTrue(engine.state.value is StreamState.Reconnecting)
        engine.stop()
        runCurrent()
        assertEquals(StreamState.Idle, engine.state.value)
        assertReleased()
        advanceTimeBy(120_000)
        assertEquals(1, transport.connectCalls)
        assertEquals(StreamState.Idle, engine.state.value)
    }

    @Test
    fun `stop while a send is blocked is not held up`() = runTest {
        val engine = liveEngine(settings.copy(audioOnly = true))
        val sink = pipelines.sink!!
        sink.onFrame(Frames.audioConfig())
        transport.blockSends = true
        sink.onFrame(Frames.audio(0))
        runCurrent()
        assertTrue(transport.isSendBlocked)
        engine.stop()
        runCurrent()
        assertEquals(StreamState.Idle, engine.state.value)
        assertReleased()
    }

    @Test
    fun `stop when idle does nothing and stop after an error clears it`() = runTest {
        val engine = engine()
        engine.stop()
        runCurrent()
        assertEquals(StreamState.Idle, engine.state.value)
        engine.start(settings.copy(srt = SrtSettings(host = "")))
        runCurrent()
        engine.stop()
        runCurrent()
        assertEquals(StreamState.Idle, engine.state.value)
    }

    @Test
    fun `stats are published while live and reset on stop`() = runTest {
        val engine = liveEngine()
        pipelines.pipelines.single().counters = MediaCounters(videoFrames = 30, videoBytes = 125_000)
        clock.advanceMs(1_000)
        advanceTimeBy(1_001)
        assertEquals(1_000_000, engine.stats.value.videoBitrateBps)
        engine.stop()
        runCurrent()
        assertEquals(StreamStats(), engine.stats.value)
    }

    // ---- errors ----

    @Test
    fun `a recoverable connect error reconnects, a non-recoverable one is an error`() = runTest {
        transport.connectScript += listOf(StreamError.HostUnreachable("example.org", 9000), StreamError.WrongPassphrase)
        val engine = engine()
        engine.start(settings)
        runCurrent()
        val reconnecting = engine.state.value as StreamState.Reconnecting
        assertEquals(1, reconnecting.attempt)
        assertEquals(StreamError.HostUnreachable("example.org", 9000), reconnecting.cause)
        assertTrue(service.running)

        advanceTimeBy(reconnecting.nextRetryInMs + 1)
        assertEquals(StreamState.Error(StreamError.WrongPassphrase), engine.state.value)
        assertReleased()

        // The engine is usable again.
        engine.start(settings)
        runCurrent()
        assertEquals(StreamState.Live(5_000), engine.state.value)
        assertEquals(2, pipelines.pipelines.size)
    }

    @Test
    fun `network coming back retries at once`() = runTest {
        transport.connectScript += StreamError.ConnectionTimeout
        val engine = engine()
        engine.start(settings)
        runCurrent()
        assertTrue(engine.state.value is StreamState.Reconnecting)
        network.onAvailable!!.invoke()
        runCurrent()
        assertEquals(StreamState.Live(5_000), engine.state.value)
    }

    @Test
    fun `a camera eviction keeps the stream alive, a lost camera ends it`() = runTest {
        val engine = liveEngine()
        camera.state.value = CameraState.Failed(StreamError.CameraInUse, waitingForCamera = true)
        camera.errors.emit(StreamError.CameraInUse)
        runCurrent()
        assertEquals(StreamState.Live(5_000), engine.state.value)
        assertFalse(pipelines.pipelines.single().detached)

        camera.errors.emit(StreamError.CameraUnavailable)
        runCurrent()
        assertEquals(StreamState.Error(StreamError.CameraUnavailable), engine.state.value)
        assertReleased()
    }

    @Test
    fun `camera failures do not touch an audio-only stream`() = runTest {
        val engine = liveEngine(settings.copy(audioOnly = true))
        camera.errors.emit(StreamError.CameraUnavailable)
        runCurrent()
        assertEquals(StreamState.Live(5_000), engine.state.value)
    }

    @Test
    fun `a failed microphone, an encoder error and a service failure each end the stream`() = runTest {
        val engine = liveEngine()
        audio.state.value = AudioCaptureState.Failed(StreamError.MicUnavailable)
        runCurrent()
        assertEquals(StreamState.Error(StreamError.MicUnavailable), engine.state.value)
        assertReleased()
        audio.state.value = AudioCaptureState.Idle

        engine.start(settings)
        runCurrent()
        pipelines.onError!!.invoke(StreamError.EncoderFailure("codec died"))
        runCurrent()
        assertEquals(StreamState.Error(StreamError.EncoderFailure("codec died")), engine.state.value)
        assertReleased()

        engine.start(settings)
        runCurrent()
        engine.onServiceFailure(StreamError.PermissionDenied)
        runCurrent()
        assertEquals(StreamState.Error(StreamError.PermissionDenied), engine.state.value)
        assertReleased()
    }

    @Test
    fun `errors of a finished session do not disturb the next one`() = runTest {
        val engine = liveEngine()
        val staleOnError = pipelines.onError!!
        engine.stop()
        runCurrent()
        engine.start(settings)
        runCurrent()
        staleOnError(StreamError.EncoderFailure("late"))
        runCurrent()
        assertEquals(StreamState.Live(5_000), engine.state.value)
    }

    // ---- preview and camera ----

    @Test
    fun `audio-only stream needs no camera and leaves a running preview alone`() = runTest {
        val engine = engine()
        engine.startPreview(settings)
        runCurrent()
        engine.start(settings.copy(audioOnly = true))
        runCurrent()
        assertEquals(StreamState.Live(5_000), engine.state.value)
        assertEquals(listOf(true), service.starts)
        assertNull(pipelines.plans.single().video)
        engine.stop()
        runCurrent()
        assertEquals(listOf("start(BACK,30)"), camera.calls)
        assertTrue(camera.running)
    }

    @Test
    fun `stopPreview during a stream keeps the camera, and stopping the stream then closes it`() = runTest {
        val engine = engine()
        engine.startPreview(settings)
        engine.start(settings)
        runCurrent()
        engine.setPreviewSurface(null)
        engine.stopPreview()
        runCurrent()
        assertTrue(camera.running)
        assertEquals(StreamState.Live(5_000), engine.state.value)
        engine.stop()
        runCurrent()
        assertFalse(camera.running)
    }

    @Test
    fun `stopping the stream leaves a wanted preview running at the preview rate`() = runTest {
        camera.lenses = mapOf(LensFacing.BACK to lens(LensFacing.BACK))
        val engine = engine()
        engine.startPreview(settings.copy(video = settings.video.copy(fps = 24)))
        runCurrent()
        engine.start(settings)
        runCurrent()
        engine.stop()
        runCurrent()
        assertEquals(listOf("start(BACK,24)", "start(BACK,30)", "start(BACK,24)"), camera.calls)
        assertTrue(camera.running)
        engine.stopPreview()
        runCurrent()
        assertFalse(camera.running)
    }

    @Test
    fun `camera ui state follows the controller and the lens`() = runTest {
        val engine = engine()
        assertEquals(LensFacing.BACK, engine.camera.value.facing)
        assertFalse(engine.camera.value.isOpen)
        engine.startPreview(settings)
        engine.setZoom(3f)
        engine.setTorch(true)
        runCurrent()
        with(engine.camera.value) {
            assertTrue(isOpen)
            assertTrue(canSwitch)
            assertEquals(3f, zoomRatio, 0f)
            assertEquals(8f, maxZoom, 0f)
            assertTrue(torchAvailable)
            assertTrue(torchOn)
            assertTrue(canFocus)
            assertEquals(1280, previewBufferWidth)
            assertEquals(720, previewBufferHeight)
            assertEquals(720f / 1280f, previewAspectRatio, 0.001f) // Portrait display.
        }
        engine.setDisplayRotation(90)
        runCurrent()
        assertEquals(1280f / 720f, engine.camera.value.previewAspectRatio, 0.001f)

        engine.switchCamera()
        runCurrent()
        assertEquals(LensFacing.FRONT, engine.camera.value.facing)
        assertFalse(engine.camera.value.torchAvailable)
        assertEquals("start(FRONT,30)", camera.calls.last())

        engine.focusAt(0.5f, 0.5f)
        assertEquals("focus(1)", camera.calls.last())
        assertEquals(2, engine.cameraCapabilities().size)
    }

    @Test
    fun `switching lens during a stream is refused when the other lens cannot carry it`() = runTest {
        camera.lenses = mapOf(
            LensFacing.BACK to lens(LensFacing.BACK),
            LensFacing.FRONT to lens(LensFacing.FRONT, resolutions = listOf(Resolution.FHD_1080)),
        )
        val engine = liveEngine()
        assertFalse(engine.camera.value.canSwitch)
        engine.switchCamera()
        runCurrent()
        assertEquals(listOf("start(BACK,30)"), camera.calls)
        engine.stop()
        runCurrent()
        assertTrue(engine.camera.value.canSwitch)
    }

    // ---- orientation ----

    @Test
    fun `stream orientation is taken from the display rotation at start`() = runTest {
        val engine = engine()
        engine.setDisplayRotation(90)
        engine.start(settings)
        runCurrent()
        engine.setDisplayRotation(0) // Later rotations do not change the running session.
        val landscape = pipelines.plans.single().video!!
        assertEquals(PixelSize(1280, 720), landscape.encodedSize)
        assertFalse(landscape.useRotator)
        engine.stop()
        runCurrent()

        engine.start(settings)
        runCurrent()
        val portrait = pipelines.plans.last().video!!
        assertEquals(PixelSize(720, 1280), portrait.encodedSize)
        assertTrue(portrait.useRotator)
        assertEquals(0, portrait.orientation.textureRotationDegrees)
    }

    @Test
    fun `geometry - locks, upside-down landscape and odd sensors`() {
        val back = lens(LensFacing.BACK)
        val front = lens(LensFacing.FRONT)
        val both = listOf(back, front)
        fun plan(lock: OrientationLock, rotation: Int, lenses: List<app.srtstreamer.media.camera.LensCapabilities> = both) =
            StreamGeometry.plan(settings.copy(orientationLock = lock), lenses.first(), lenses, rotation)

        assertEquals(PixelSize(1280, 720), plan(OrientationLock.LANDSCAPE, 0).encodedSize)
        assertEquals(90, plan(OrientationLock.LANDSCAPE, 0).displayRotationDegrees)
        assertEquals(270, plan(OrientationLock.LANDSCAPE, 270).displayRotationDegrees)
        assertEquals(PixelSize(720, 1280), plan(OrientationLock.PORTRAIT, 90).encodedSize)

        val upsideDown = plan(OrientationLock.AUTO, 270)
        assertEquals(PixelSize(1280, 720), upsideDown.encodedSize)
        assertTrue(upsideDown.useRotator)
        assertEquals(90, upsideDown.orientation.textureRotationDegrees)

        // A front sensor mounted like the back one needs rotating in landscape although the
        // back lens does not: the GL stage is there from the start so a switch can work.
        val oddFront = lens(LensFacing.FRONT, sensorOrientation = 90)
        val mixed = plan(OrientationLock.AUTO, 90, listOf(back, oddFront))
        assertTrue(mixed.useRotator)
        assertTrue(StreamGeometry.canSwitchTo(mixed, oddFront, settings))
        assertTrue(StreamGeometry.canSwitchTo(plan(OrientationLock.AUTO, 90), front, settings))

        assertEquals(270, StreamGeometry.normalizeRotation(270))
        assertEquals(0, StreamGeometry.normalizeRotation(360))
        assertEquals(270, StreamGeometry.normalizeRotation(-90))
    }

    // ---- audio controls, events, recording ----

    @Test
    fun `mute and live settings are forwarded`() = runTest {
        val engine = engine()
        engine.setMuted(true)
        assertTrue(engine.isMuted.value)
        engine.applyLiveSettings(settings.copy(audio = AudioSettings(input = AudioInput.BLUETOOTH, noiseSuppression = true)))
        assertEquals(listOf("input(BLUETOOTH)", "effects(true,false,false)"), audio.calls)
        assertEquals(setOf(AudioInput.BUILT_IN), engine.availableAudioInputs.value)
        assertTrue(engine.audioEffects.noiseSuppression)
    }

    @Test
    fun `events from microphone, recorder and bitrate adaptation arrive on one flow`() = runTest {
        val engine = liveEngine()
        val events = ArrayList<StreamEvent>()
        backgroundScope.launch { engine.events.collect { events += it } }
        runCurrent()

        audio.events.emit(StreamEvent.AudioInterrupted(InterruptionReason.PHONE_CALL))
        runCurrent()
        assertTrue(engine.audioInterrupted.value)
        audio.events.emit(StreamEvent.AudioResumed)
        recorder.events.emit(StreamEvent.RecordingSaved("a.mp4"))
        runCurrent()
        assertFalse(engine.audioInterrupted.value)

        // Heavy loss over two samples makes the real controller cut.
        transport.statsValue = SrtStats(packetsSent = 1_000)
        clock.advanceMs(1_000)
        advanceTimeBy(1_001)
        transport.statsValue = SrtStats(packetsSent = 2_000, packetsLost = 300)
        clock.advanceMs(1_000)
        advanceTimeBy(1_000)

        assertEquals(StreamEvent.AudioInterrupted(InterruptionReason.PHONE_CALL), events[0])
        assertEquals(StreamEvent.AudioResumed, events[1])
        assertEquals(StreamEvent.RecordingSaved("a.mp4"), events[2])
        val adapted = events[3] as StreamEvent.BitrateAdapted
        assertTrue(adapted.lowered)
        assertEquals(listOf(adapted.newBitrateBps), pipelines.pipelines.single().bitrates)
        assertEquals(adapted.newBitrateBps, engine.stats.value.videoTargetBitrateBps)
        assertEquals(30f, engine.stats.value.packetLossPercent, 0.01f)
    }

    @Test
    fun `recordLocally starts a recording with the upright size and it stops with the stream`() = runTest {
        val engine = engine()
        engine.start(settings.copy(recordLocally = true))
        runCurrent()
        val config = recorder.configs.single()
        assertTrue(config.hasVideo)
        assertEquals(720, config.width)
        assertEquals(1280, config.height)
        assertEquals(0, config.rotationDegrees)
        assertTrue(engine.isRecording.value)

        pipelines.sink!!.onFrame(Frames.audioConfig())
        assertEquals(1, recorder.frames.size)

        engine.stop()
        runCurrent()
        assertEquals(1, recorder.stops)
        assertFalse(engine.isRecording.value)
        assertReleased()
    }

    @Test
    fun `manual recording only works during a stream`() = runTest {
        val engine = engine()
        engine.startRecording()
        runCurrent()
        assertTrue(recorder.configs.isEmpty())

        engine.start(settings.copy(audioOnly = true))
        runCurrent()
        engine.startRecording()
        engine.startRecording()
        runCurrent()
        assertFalse(recorder.configs.single().hasVideo)
        assertTrue(recorder.state.value is RecorderState.Recording)

        engine.stopRecording()
        runCurrent()
        assertEquals(1, recorder.stops)
        assertEquals(StreamState.Live(5_000), engine.state.value)
    }

    // ---- notification ----

    @Test
    fun `notification model changes with the state, not with every retry`() {
        assertNull(notificationModel(StreamState.Idle, false))
        assertNull(notificationModel(StreamState.Error(StreamError.ConnectionRejected), true))
        assertEquals(NotificationModel(NotificationStatus.CONNECTING), notificationModel(StreamState.Connecting, false))
        assertEquals(NotificationModel(NotificationStatus.LIVE, 42, true), notificationModel(StreamState.Live(42), true))
        assertEquals(
            notificationModel(StreamState.Reconnecting(1, 1_000, StreamError.ConnectionLost), false),
            notificationModel(StreamState.Reconnecting(4, 8_000, StreamError.ConnectionTimeout), false),
        )
    }
}
