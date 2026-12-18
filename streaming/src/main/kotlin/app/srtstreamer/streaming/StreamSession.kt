package app.srtstreamer.streaming

import app.srtstreamer.core.model.VideoCodec
import app.srtstreamer.core.model.AppSettings
import app.srtstreamer.core.model.AudioLevel
import app.srtstreamer.core.model.Clock
import app.srtstreamer.core.model.EncodedFrame
import app.srtstreamer.core.model.FrameSink
import app.srtstreamer.core.model.StreamError
import app.srtstreamer.core.model.StreamEvent
import app.srtstreamer.core.model.StreamState
import app.srtstreamer.core.model.StreamStats
import app.srtstreamer.core.model.StreamTransport
import app.srtstreamer.core.model.TrackType
import app.srtstreamer.core.model.TransportException
import app.srtstreamer.core.sync.AvDriftMeter
import app.srtstreamer.media.tsmux.TsMuxer
import app.srtstreamer.media.tsmux.TsMuxerConfig
import app.srtstreamer.transport.abr.BitrateController
import app.srtstreamer.transport.srt.BackoffPolicy
import java.nio.ByteBuffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The capture and encode half of a session, as the session logic sees it. The real one wraps the
 * camera, microphone and MediaCodec; tests use a fake.
 *
 * It is created once per session and lives through every reconnect: the session timebase, the
 * PTS normalizers and the encoders inside it are what keep timestamps continuous across an outage.
 */
internal interface MediaPipeline {
    val audioLevel: AudioLevel

    fun requestKeyFrame()

    /** Returns the bitrate applied after clamping, or 0 when nothing was changed. */
    fun setVideoBitrate(bitrateBps: Int): Int

    fun counters(): MediaCounters

    /** Stops capture into the encoders: microphone off, encoder surface detached from the camera. Non-blocking. */
    fun detach()

    /** Frees the encoders once the camera has let go of their surface. Blocks for codec teardown. */
    suspend fun release()
}

/**
 * Where encoder output goes: the drift meter, the recorder when one is attached, and through the
 * muxer into the [SendQueue]. Called on both encoder threads.
 */
internal class FrameRouter(
    hasVideo: Boolean,
    private val queue: SendQueue,
    private val drift: AvDriftMeter,
    videoCodec: VideoCodec = VideoCodec.H264,
) : FrameSink {
    private class CachedConfig(val track: TrackType, val data: ByteArray, val ptsUs: Long) {
        fun toFrame() = EncodedFrame(track, ByteBuffer.wrap(data), ptsUs, isConfig = true)
    }

    private val muxer = TsMuxer(TsMuxerConfig(hasVideo = hasVideo, hasAudio = true, videoCodec = videoCodec), queue)

    /** Serializes frames so that [SendQueue.beginFrame] and the chunks that follow belong together. */
    private val muxLock = Any()
    private val configLock = Any()
    private var videoConfig: CachedConfig? = null
    private var audioConfig: CachedConfig? = null

    @Volatile
    private var recorder: FrameSink? = null

    /** Frames the muxer refused or failed on. */
    @Volatile
    var muxErrors = 0L
        private set

    override fun onFrame(frame: EncodedFrame) {
        if (frame.isConfig) {
            synchronized(configLock) {
                val copy = ByteArray(frame.data.remaining())
                frame.data.duplicate().get(copy)
                val cached = CachedConfig(frame.track, copy, frame.ptsUs)
                if (frame.track == TrackType.VIDEO) videoConfig = cached else audioConfig = cached
                recorder?.onFrame(frame)
            }
        } else {
            drift.onFrame(frame.track, frame.ptsUs)
            recorder?.onFrame(frame)
        }
        synchronized(muxLock) {
            // Frames that will not be sent are not muxed either: the decision is per frame, so
            // nothing is lost by skipping the packetizing, and the muxer's continuity counters
            // then carry on unbroken when sending resumes.
            if (frame.isConfig || queue.beginFrame(frame.track, frame.isKeyFrame)) {
                try {
                    muxer.onFrame(frame)
                } catch (e: RuntimeException) {
                    muxErrors++
                } finally {
                    if (!frame.isConfig) queue.endFrame()
                }
            } else {
                queue.endFrame()
            }
        }
    }

    fun forcePsi() {
        synchronized(muxLock) { muxer.forcePsi() }
    }

    /** Opens [queue] and sends PAT/PMT first, with no frame able to slip in between. */
    fun openWithPsi(queue: SendQueue) {
        synchronized(muxLock) {
            queue.open()
            muxer.forcePsi()
        }
    }

    /** Replays the codec configs seen so far to [sink], then feeds it every following frame. */
    fun attachRecorder(sink: FrameSink) {
        synchronized(configLock) {
            videoConfig?.let { sink.onFrame(it.toFrame()) }
            audioConfig?.let { sink.onFrame(it.toFrame()) }
            recorder = sink
        }
    }

    fun detachRecorder() {
        synchronized(configLock) { recorder = null }
    }
}

/**
 * One streaming session, minus everything Android: frame routing, the send queue, the link
 * (connect, send, reconnect), adaptive bitrate and statistics.
 *
 * Its coroutines run in [scope]: one for the link, one ticker, one that turns queue overflows
 * into keyframe requests. [Callbacks] are invoked from those coroutines.
 */
internal class StreamSession(
    private val settings: AppSettings,
    private val transport: StreamTransport,
    private val scope: CoroutineScope,
    private val clock: Clock,
    private val elapsedRealtimeMs: () -> Long,
    private val callbacks: Callbacks,
    private val isRecording: () -> Boolean = { false },
    private val rate: RateControl = BitrateControllerRateControl(BitrateController(settings.video.bitrateBps)),
    backoff: BackoffPolicy = BackoffPolicy(),
) {
    interface Callbacks {
        fun onState(state: StreamState)

        fun onStats(stats: StreamStats)

        fun onEvent(event: StreamEvent)

        /** The link failed in a way retrying cannot fix. The session keeps nothing running on the link. */
        fun onFatal(error: StreamError)
    }

    private val hasVideo = !settings.audioOnly
    private val keyFrameRequests = Channel<Unit>(Channel.CONFLATED)
    private val drift = AvDriftMeter()

    internal val queue = SendQueue(
        hasVideo = hasVideo,
        clock = clock,
        maxBytes = SendQueue.maxBytesFor(if (hasVideo) settings.video.bitrateBps else 0, settings.audio.bitrateBps),
        onOverflow = { keyFrameRequests.trySend(Unit) },
    )
    private val router = FrameRouter(hasVideo, queue, drift, settings.video.codec)

    /** Give this to the encoders. Frames are dropped until the link is up. */
    val frameSink: FrameSink get() = router

    private val aggregator = StatsAggregator(clock.nanoTime())
    private val throttle = BitrateEventThrottle(settings.video.bitrateBps)

    private var media: MediaPipeline? = null
    private var job: Job? = null

    @Volatile
    private var live = false

    @Volatile
    private var firstLiveElapsedMs = -1L

    // Ticker coroutine only.
    private var requestedBitrate = settings.video.bitrateBps
    private var appliedBitrate = settings.video.bitrateBps

    private val supervisor = LinkSupervisor(
        transport, settings.srt, queue, backoff, clock,
        object : LinkSupervisor.Listener {
            override fun openQueue(queue: SendQueue) = router.openWithPsi(queue)

            override fun onConnected(reconnected: Boolean) {
                // A receiver that has just joined needs the tables and an IDR frame before it
                // can show anything; openQueue has already sent the PAT/PMT.
                media?.requestKeyFrame()
                if (reconnected) {
                    rate.onReconnect(clock.nanoTime())
                    aggregator.onNewConnection()
                }
                if (firstLiveElapsedMs < 0) firstLiveElapsedMs = elapsedRealtimeMs()
                live = true
                // The time of first going live, kept across reconnects, so a duration display
                // built on it does not start over after an outage.
                callbacks.onState(StreamState.Live(firstLiveElapsedMs))
            }

            override fun onRetryScheduled(attempt: Int, delayMs: Long, cause: StreamError) {
                live = false
                callbacks.onState(StreamState.Reconnecting(attempt, delayMs, cause))
            }
        },
    )

    fun start(media: MediaPipeline) {
        check(job == null) { "session already started" }
        this.media = media
        job = scope.launch {
            launch {
                try {
                    supervisor.run()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: TransportException) {
                    live = false
                    callbacks.onFatal(e.error)
                } catch (e: Exception) {
                    live = false
                    callbacks.onFatal(StreamError.Unknown(e.toString()))
                }
            }
            launch {
                while (true) {
                    delay(TICK_MS)
                    tick()
                }
            }
            launch {
                for (request in keyFrameRequests) media.requestKeyFrame()
            }
        }
    }

    /**
     * Ends the link and the ticker. Returns promptly even when a connect or a send is blocked:
     * cancelling alone does not interrupt a send inside libsrt, closing the transport does.
     */
    suspend fun stop() {
        val running = job
        job = null
        live = false
        running?.cancel()
        try {
            transport.close()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Nothing to do about a transport that will not close.
        }
        running?.join()
        queue.close()
        router.detachRecorder()
        media = null
    }

    /** Cuts a backoff wait short, for when the network has just come back. */
    fun retryNow() = supervisor.retryNow()

    fun attachRecorder(sink: FrameSink) {
        router.attachRecorder(sink)
        media?.requestKeyFrame()
    }

    fun detachRecorder() = router.detachRecorder()

    /** One statistics and bitrate step. The only caller of [StreamTransport.stats]. */
    internal fun tick() {
        val pipeline = media ?: return
        val nowNs = clock.nanoTime()
        val srt = if (live) transport.stats() else null
        if (srt != null) {
            val wanted = rate.update(srt, nowNs)
            if (settings.adaptiveBitrate && hasVideo && wanted != requestedBitrate) {
                requestedBitrate = wanted
                val applied = pipeline.setVideoBitrate(wanted)
                if (applied > 0 && applied != appliedBitrate) {
                    val lowered = applied < appliedBitrate
                    appliedBitrate = applied
                    if (throttle.shouldEmit(applied, lowered, nowNs)) {
                        callbacks.onEvent(StreamEvent.BitrateAdapted(applied, lowered))
                    }
                }
            }
        }
        val since = firstLiveElapsedMs
        callbacks.onStats(
            aggregator.sample(
                nowNs = nowNs,
                counters = pipeline.counters(),
                queueDroppedFrames = queue.droppedFrames,
                srt = srt,
                inputs = StatsInputs(
                    targetBitrateBps = if (hasVideo) appliedBitrate else 0,
                    lossPercent = rate.lastLossPercent,
                    audioLevel = pipeline.audioLevel,
                    avDriftMs = if (hasVideo) drift.driftMs else 0f,
                    durationMs = if (since >= 0) (elapsedRealtimeMs() - since).coerceAtLeast(0) else 0,
                    isRecording = isRecording(),
                ),
            ),
        )
    }

    companion object {
        const val TICK_MS = 1_000L
    }
}
