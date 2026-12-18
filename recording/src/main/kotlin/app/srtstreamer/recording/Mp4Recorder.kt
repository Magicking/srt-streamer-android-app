package app.srtstreamer.recording

import android.content.Context
import app.srtstreamer.core.model.EncodedFrame
import app.srtstreamer.core.model.FrameSink
import app.srtstreamer.core.model.StreamEvent
import app.srtstreamer.core.model.VideoCodec
import java.time.ZoneId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/** What one recording contains. The engine supplies the encoder parameters; nothing is parsed from the bitstream. */
data class RecordingConfig(
    val hasVideo: Boolean = true,
    val hasAudio: Boolean = true,
    /** Encoded picture size, before rotation. Ignored without video. */
    val width: Int = 0,
    val height: Int = 0,
    /** Clockwise rotation a player must apply: 0, 90, 180 or 270. Other values are treated as 0. */
    val rotationDegrees: Int = 0,
    val sampleRate: Int = 48_000,
    val channelCount: Int = 2,
    /** Codec of the video frames; decides the MP4 track type (avc1 or hvc1). */
    val videoCodec: VideoCodec = VideoCodec.H264,
) {
    internal val normalizedRotation: Int
        get() = (((rotationDegrees % 360) + 360) % 360).let { if (it % 90 == 0) it else 0 }
}

sealed interface RecorderState {
    data object Idle : RecorderState

    /** From [Mp4Recorder.start] until the file is finalized (so it still holds while stopping). */
    data class Recording(val displayName: String) : RecorderState
}

/** Counters for the current recording, or the last one when idle. */
data class RecordingStats(
    /** Video frames dropped because storage could not keep up (always whole runs up to a keyframe). */
    val droppedVideoFrames: Long = 0,
    /** Audio frames dropped because storage could not keep up. */
    val droppedAudioFrames: Long = 0,
)

/**
 * Optional local MP4 recording fed by the live encoders.
 *
 * Register it as a second [FrameSink] next to the TS muxer. [onFrame] only copies the frame into
 * a bounded queue; a writer thread per recording does all muxing and file I/O, and no failure in
 * here propagates to the caller. Results arrive as [StreamEvent.RecordingStarted],
 * [StreamEvent.RecordingSaved] and [StreamEvent.RecordingFailed].
 *
 * All methods are safe from any thread.
 */
class Mp4Recorder internal constructor(
    private val targetFactory: RecordingTargetFactory,
    private val onEvent: ((StreamEvent) -> Unit)? = null,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
    private val maxQueuedFrames: Int = DEFAULT_MAX_QUEUED_FRAMES,
    private val maxQueuedBytes: Long = DEFAULT_MAX_QUEUED_BYTES,
    private val minFreeBytes: Long = RecordingPipeline.DEFAULT_MIN_FREE_BYTES,
) : FrameSink {

    /**
     * @param onEvent optional direct callback, invoked on the writer thread in addition to
     *   [events]. It must not block; calling [stop] from it does not wait.
     */
    constructor(context: Context, onEvent: ((StreamEvent) -> Unit)? = null) :
        this(AndroidRecordingTargetFactory(context.applicationContext), onEvent)

    private val lock = Any()

    @Volatile private var session: Session? = null

    @Volatile private var lastQueue: FrameQueue? = null

    private val _state = MutableStateFlow<RecorderState>(RecorderState.Idle)
    val state: StateFlow<RecorderState> = _state.asStateFlow()

    private val _events = MutableSharedFlow<StreamEvent>(
        extraBufferCapacity = 16,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** Recording notices, ready to forward into `StreamController.events`. No replay. */
    val events: SharedFlow<StreamEvent> = _events.asSharedFlow()

    val isRecording: Boolean get() = session != null

    val stats: RecordingStats
        get() = lastQueue?.let { RecordingStats(it.droppedVideoFrames, it.droppedAudioFrames) } ?: RecordingStats()

    /**
     * Begins a recording and returns at once; the file is created on the writer thread. Returns
     * false, changing nothing, when a recording is already active (or still finalizing) or
     * [config] has no track. After this the engine should replay the cached config frames and
     * request a video keyframe; frames before the configs and the first keyframe are discarded.
     */
    fun start(config: RecordingConfig): Boolean {
        if (!config.hasVideo && !config.hasAudio) return false
        synchronized(lock) {
            if (session != null) return false
            val fileName = RecordingFileNames.create(nowMillis(), zone(), audioOnly = !config.hasVideo)
            val s = Session(config, fileName)
            lastQueue = s.queue
            _state.value = RecorderState.Recording(fileName)
            session = s
            try {
                s.thread.start()
            } catch (t: Throwable) { // out of threads or memory
                session = null
                _state.value = RecorderState.Idle
                emit(StreamEvent.RecordingFailed(RecordingPipeline.describe(t)))
                return false
            }
            return true
        }
    }

    /**
     * Stops the recording, writes out what is still queued, finalizes the file and returns after
     * [StreamEvent.RecordingSaved] or [StreamEvent.RecordingFailed] has been emitted. Does
     * nothing when idle; concurrent calls all wait for the same finalization.
     */
    suspend fun stop() {
        val s = requestStop() ?: return
        s.done.await()
    }

    /** [stop] for non-coroutine callers. Blocks on file I/O, so keep it off the main thread. */
    fun stopBlocking() {
        val s = requestStop() ?: return
        try {
            s.thread.join()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun requestStop(): Session? {
        val s = session ?: return null
        s.queue.close()
        // Called from the event callback: the writer thread cannot wait for itself.
        return if (Thread.currentThread() === s.thread) null else s
    }

    override fun onFrame(frame: EncodedFrame) {
        val s = session ?: return
        try {
            s.queue.offer(frame)
        } catch (_: Throwable) {
            // Out of memory while copying, or a misbehaving buffer: the stream must not notice.
        }
    }

    private fun emit(event: StreamEvent) {
        _events.tryEmit(event)
        try {
            onEvent?.invoke(event)
        } catch (_: Throwable) {
        }
    }

    private inner class Session(private val config: RecordingConfig, private val fileName: String) {
        val queue = FrameQueue(maxQueuedFrames, maxQueuedBytes)
        val done = CompletableDeferred<Unit>()
        val thread = Thread(::run, "mp4-recorder")

        private fun run() {
            val outcome = try {
                record()
            } catch (t: Throwable) {
                RecordingOutcome.Failed(RecordingPipeline.describe(t))
            }
            queue.close(discardPending = true)
            synchronized(lock) {
                if (session === this) session = null
                _state.value = RecorderState.Idle
            }
            emit(
                when (outcome) {
                    is RecordingOutcome.Saved -> StreamEvent.RecordingSaved(outcome.displayName)
                    is RecordingOutcome.Failed -> StreamEvent.RecordingFailed(
                        if (outcome.keptDisplayName == null) outcome.detail
                        else "${outcome.detail} (partial recording kept as ${outcome.keptDisplayName})",
                    )
                },
            )
            done.complete(Unit)
        }

        private fun record(): RecordingOutcome {
            val target = targetFactory.open(fileName, audioOnly = !config.hasVideo)
            val pipeline = RecordingPipeline(config, target, minFreeBytes)
            try {
                val displayName = target.displayName
                _state.value = RecorderState.Recording(displayName)
                emit(StreamEvent.RecordingStarted(displayName))
                while (true) {
                    val frame = queue.take() ?: break
                    if (!pipeline.process(frame)) break
                }
            } catch (t: Throwable) {
                // Nothing above is expected to throw, but the file must not be left dangling.
                val outcome = pipeline.finish()
                return outcome as? RecordingOutcome.Failed ?: RecordingOutcome.Failed(RecordingPipeline.describe(t))
            }
            return pipeline.finish()
        }
    }

    companion object {
        const val DEFAULT_MAX_QUEUED_FRAMES = 1024
        const val DEFAULT_MAX_QUEUED_BYTES = 24L * 1024 * 1024
    }
}
