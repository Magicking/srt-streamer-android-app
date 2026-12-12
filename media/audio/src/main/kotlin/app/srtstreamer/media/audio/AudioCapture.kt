package app.srtstreamer.media.audio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.MediaRecorder
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.util.Log
import app.srtstreamer.core.model.AudioInput
import app.srtstreamer.core.model.AudioLevel
import app.srtstreamer.core.model.AudioSettings
import app.srtstreamer.core.model.StreamError
import app.srtstreamer.core.model.StreamEvent
import app.srtstreamer.core.sync.AudioTimestamper
import app.srtstreamer.core.sync.SessionTimebase
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport

/**
 * Receives captured PCM on the capture thread.
 *
 * [pcm] is 16-bit interleaved, native byte order, [sampleCount] samples long (samples, not
 * frames), and is reused for the next buffer: copy what must outlive the call. [ptsUs] is the
 * session-clock time of the first frame. Must return quickly; a slow sink delays capture.
 */
fun interface PcmSink {
    fun onPcm(pcm: ShortArray, sampleCount: Int, ptsUs: Long)
}

sealed interface AudioCaptureState {
    data object Idle : AudioCaptureState

    /** [AudioCapture.start] was called; the microphone is being opened on the capture thread. */
    data object Starting : AudioCaptureState

    data object Running : AudioCaptureState

    /**
     * The microphone could not be opened. [error] is [StreamError.PermissionDenied] when
     * `RECORD_AUDIO` is not granted and [StreamError.MicUnavailable] otherwise. Nothing is left
     * running; call [AudioCapture.start] again to retry.
     */
    data class Failed(val error: StreamError) : AudioCaptureState
}

/**
 * Microphone capture for the streaming engine: 16-bit PCM in buffers of [FRAMES_PER_BUFFER]
 * frames (one AAC frame), each stamped on the session clock, delivered to a [PcmSink].
 *
 * Once running it does not stop producing buffers until [stop]: while the user has muted, while
 * something else holds the microphone, and while the recorder is being reopened, the buffers are
 * digital silence on the same timeline.
 *
 * All methods are safe from any thread and none blocks: the microphone is opened and closed on
 * the capture thread, system callbacks run on a private handler thread.
 *
 * @param audioSource a `MediaRecorder.AudioSource`. The default, `CAMCORDER`, is the source
 *   tuned for video recording (far-field, microphones oriented with the camera, stereo where the
 *   device has it) and, unlike `VOICE_COMMUNICATION`, does not have echo cancellation and noise
 *   suppression applied by the platform regardless of the effect toggles, while `UNPROCESSED` is
 *   optional on devices and too quiet to use without gain. So with `CAMCORDER` the three toggles
 *   add processing to a signal that starts with none beyond the device's own tuning.
 */
class AudioCapture(
    context: Context,
    private val audioSource: Int = MediaRecorder.AudioSource.CAMCORDER,
) {
    private val appContext: Context = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private val lock = Any()
    private var session: Session? = null
    private var lastThread: Thread? = null

    private val _state = MutableStateFlow<AudioCaptureState>(AudioCaptureState.Idle)
    private val _level = MutableStateFlow(AudioLevel())
    private val _isMuted = MutableStateFlow(false)
    private val _events = MutableSharedFlow<StreamEvent>(
        extraBufferCapacity = 16,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    private val gate = AudioMuteGate { _events.tryEmit(it) }
    private val restarts = AtomicLong()

    val state: StateFlow<AudioCaptureState> = _state.asStateFlow()

    /**
     * Level of what is being sent, about 15 times a second: measured after mute, so it reads
     * [AudioLevel.SILENCE_DB] while muted or interrupted.
     */
    val level: StateFlow<AudioLevel> = _level.asStateFlow()

    /** The user's mute. Independent of interruptions. */
    val isMuted: StateFlow<Boolean> = _isMuted.asStateFlow()

    /**
     * [StreamEvent.AudioInterrupted], [StreamEvent.AudioResumed] and
     * [StreamEvent.AudioInputChanged]. No replay; the last 16 are kept for a slow collector.
     */
    val events: SharedFlow<StreamEvent> = _events.asSharedFlow()

    /** How many times the recorder had to be reopened since this object was created. */
    val recorderRestarts: Long get() = restarts.get()

    /**
     * Starts capturing with [settings] and delivers to [sink] on the capture thread. Returns at
     * once; watch [state] for [AudioCaptureState.Running] or [AudioCaptureState.Failed]. Does
     * nothing when already started.
     */
    fun start(settings: AudioSettings, timebase: SessionTimebase, sink: PcmSink) {
        synchronized(lock) {
            if (session != null) return
            val s = Session(settings, timebase, sink, lastThread)
            session = s
            lastThread = s.thread
            _state.value = AudioCaptureState.Starting
            s.thread.start()
        }
    }

    /**
     * Stops capturing. Returns at once; the capture thread releases the recorder, effects,
     * Bluetooth link, focus and callbacks on its way out, and a following [start] waits for that
     * on its own thread. Does nothing when not started.
     */
    fun stop() {
        val s: Session
        synchronized(lock) {
            s = session ?: run {
                if (_state.value is AudioCaptureState.Failed) _state.value = AudioCaptureState.Idle
                return
            }
            session = null
            _state.value = AudioCaptureState.Idle
            _level.value = AudioLevel()
        }
        s.requestStop()
    }

    /** Replaces the audio with silence (or stops doing so). Timestamps are unaffected. */
    fun setMuted(muted: Boolean) {
        gate.setUserMuted(muted)
        _isMuted.value = muted
    }

    /**
     * Switches input on the running capture. The outcome arrives as
     * [StreamEvent.AudioInputChanged], with `fellBack = true` if the input was not usable.
     * Ignored when not started.
     */
    fun setInput(input: AudioInput) {
        synchronized(lock) { session }?.setInput(input)
    }

    /** Switches the effects on the running capture, without a restart. Ignored when not started. */
    fun setEffects(noiseSuppression: Boolean, echoCancellation: Boolean, autoGainControl: Boolean) {
        synchronized(lock) { session }?.setEffects(noiseSuppression, echoCancellation, autoGainControl)
    }

    private fun sessionEnded(s: Session, error: StreamError?) {
        synchronized(lock) {
            if (session !== s) return
            session = null
            _level.value = AudioLevel()
            _state.value = if (error != null) AudioCaptureState.Failed(error) else AudioCaptureState.Idle
        }
    }

    private fun sessionRunning(s: Session) {
        synchronized(lock) {
            if (session === s) _state.value = AudioCaptureState.Running
        }
    }

    private fun publishLevel(s: Session, level: AudioLevel) {
        // Unsynchronized on purpose (capture thread). A stale write after stop() is corrected by
        // the check below.
        _level.value = level
        if (!s.running) _level.value = AudioLevel()
    }

    /** One start-to-stop run. Owns the capture thread and everything acquired on it. */
    private inner class Session(
        private val settings: AudioSettings,
        private val timebase: SessionTimebase,
        private val sink: PcmSink,
        private val previous: Thread?,
    ) : Runnable {
        val thread = Thread(this, "audio-capture")

        @Volatile
        var running = true
            private set

        private val channelCount = if (settings.channelCount >= 2) 2 else 1
        private val samplesPerBuffer = FRAMES_PER_BUFFER * channelCount
        private val buffer = ShortArray(samplesPerBuffer)
        private val timeline = AudioCaptureTimeline(settings.sampleRate, FRAMES_PER_BUFFER)
        private val meter = AudioLevelMeter(settings.sampleRate, channelCount)
        private val hwTimestamp = AudioTimestamp()
        private val effects = AudioEffectsController()

        private val recordLock = Any()
        private var record: AudioRecord? = null // written on the capture thread under recordLock
        private var framesRead = 0L

        @Volatile
        private var lastReadNs = 0L

        @Volatile
        private var stalled = false

        private var downSignalled = false
        private var lastReopenNs = 0L
        private var sinkFailureLogged = false

        @Volatile
        private var noiseSuppression = settings.noiseSuppression

        @Volatile
        private var echoCancellation = settings.echoCancellation

        @Volatile
        private var autoGainControl = settings.autoGainControl

        // Set on the capture thread before anything can reach them from another thread through
        // the handler; setInput() from outside reads them volatile and tolerates null.
        @Volatile
        private var handler: Handler? = null

        @Volatile
        private var routing: AudioRouting? = null
        private var monitor: AudioInterruptionMonitor? = null
        private var controlThread: HandlerThread? = null

        private val watchdog = object : Runnable {
            override fun run() {
                if (!running) return
                if (System.nanoTime() - lastReadNs > STALL_NS) {
                    synchronized(recordLock) {
                        val r = record
                        if (r != null && !stalled) {
                            // read() has not returned for far longer than a buffer: the input
                            // was taken from under us without an error. Stopping the recorder
                            // makes the blocked read return, and the loop takes it from there.
                            Log.w(TAG, "capture stalled, restarting recorder")
                            stalled = true
                            stopQuietly(r)
                        }
                    }
                }
                handler?.postDelayed(this, WATCHDOG_MS)
            }
        }

        fun requestStop() {
            running = false
            synchronized(recordLock) { record?.let(::stopQuietly) }
            LockSupport.unpark(thread)
        }

        fun setInput(input: AudioInput) {
            routing?.requestInput(input)
        }

        fun setEffects(ns: Boolean, aec: Boolean, agc: Boolean) {
            noiseSuppression = ns
            echoCancellation = aec
            autoGainControl = agc
            effects.apply(ns, aec, agc)
        }

        override fun run() {
            var error: StreamError? = null
            try {
                joinPrevious()
                if (!running) return
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                if (appContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    error = StreamError.PermissionDenied
                    return
                }
                val control = HandlerThread("audio-control").also { it.start() }
                controlThread = control
                val h = Handler(control.looper)
                handler = h
                val m = AudioInterruptionMonitor(audioManager, h, gate)
                monitor = m
                m.start()
                val r = AudioRouting(appContext, audioManager, h, settings.input) { _events.tryEmit(it) }
                routing = r
                r.start()

                if (!openRecord()) {
                    error = StreamError.MicUnavailable
                    return
                }
                h.postDelayed(watchdog, WATCHDOG_MS)
                sessionRunning(this)
                loop()
            } catch (t: Throwable) {
                Log.e(TAG, "audio capture failed", t)
                error = StreamError.MicUnavailable
            } finally {
                running = false
                cleanUp()
                sessionEnded(this, error)
            }
        }

        private fun joinPrevious() {
            val p = previous ?: return
            while (p.isAlive) {
                try {
                    p.join()
                } catch (e: InterruptedException) {
                    // Nobody interrupts this thread on purpose; keep waiting.
                }
            }
        }

        private fun loop() {
            while (running) {
                val r = record
                if (r == null) {
                    whileDown()
                    continue
                }
                val n = r.read(buffer, 0, samplesPerBuffer, AudioRecord.READ_BLOCKING)
                lastReadNs = System.nanoTime()
                if (!running) break
                if (n == samplesPerBuffer && !stalled) {
                    if (downSignalled) {
                        downSignalled = false
                        gate.setCause(InterruptionCause.RECORD_DOWN, false)
                    }
                    val nowUs = timebase.nowUs()
                    val pts = timeline.stampCaptured(nowUs, hardwareStartUs(r))
                    framesRead += FRAMES_PER_BUFFER
                    deliver(pts, silent = gate.isSilenced)
                } else {
                    // An error code (ERROR_DEAD_OBJECT, ERROR_INVALID_OPERATION, ...), or a short
                    // read, which a blocking read only gives when the recorder stopped.
                    Log.w(TAG, "AudioRecord.read returned $n, reopening")
                    recordWentDown()
                }
            }
        }

        /** Capture time of the first frame of the buffer just read, from the audio HAL. */
        private fun hardwareStartUs(r: AudioRecord): Long {
            val ok = try {
                r.getTimestamp(hwTimestamp, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS
            } catch (e: RuntimeException) {
                false
            }
            if (!ok) return AudioTimestamper.NO_REFERENCE
            // TIMEBASE_MONOTONIC is CLOCK_MONOTONIC, the clock behind System.nanoTime(), which is
            // the session clock: no offset.
            return AudioTimestamper.bufferStartUs(
                hwFramePosition = hwTimestamp.framePosition,
                hwTimeUs = timebase.toSessionUs(hwTimestamp.nanoTime),
                bufferStartFramePosition = framesRead,
                sampleRate = settings.sampleRate,
            )
        }

        private fun deliver(ptsUs: Long, silent: Boolean) {
            val level = if (silent) {
                buffer.fill(0)
                meter.addSilence(samplesPerBuffer)
            } else {
                meter.add(buffer, samplesPerBuffer)
            }
            if (level != null) publishLevel(this, level)
            try {
                sink.onPcm(buffer, samplesPerBuffer, ptsUs)
            } catch (t: Throwable) {
                // The consumer's failure is the consumer's to report; capture carries on.
                if (!sinkFailureLogged) {
                    sinkFailureLogged = true
                    Log.e(TAG, "PCM sink threw", t)
                }
            }
        }

        private fun recordWentDown() {
            val wasStalled = stalled
            releaseRecord()
            restarts.incrementAndGet()
            lastReopenNs = System.nanoTime()
            // A plain error is usually cured by reopening at once, and then nobody needs to hear
            // about it. A stall is not: the input is held by something else, so go straight to
            // paced silence and keep trying in the background.
            if (!wasStalled && running && openRecord()) return
            if (!downSignalled) {
                downSignalled = true
                gate.setCause(InterruptionCause.RECORD_DOWN, true)
            }
        }

        /** One round of the loop without a recorder: emit the silence that is due, retry, wait. */
        private fun whileDown() {
            while (running && timeline.silenceDue(timebase.nowUs())) {
                deliver(timeline.stampSilence(), silent = true)
            }
            if (!running) return
            val nowNs = System.nanoTime()
            if (nowNs - lastReopenNs >= REOPEN_INTERVAL_NS) {
                lastReopenNs = nowNs
                // RECORD_DOWN is cleared by the first full read, not here: a recorder that opens
                // but delivers nothing has not recovered.
                if (openRecord()) return
            }
            val waitUs = timeline.untilNextSilenceUs(timebase.nowUs()).coerceAtMost(MAX_PARK_US)
            if (waitUs > 0) LockSupport.parkNanos(waitUs * 1_000L)
        }

        @SuppressLint("MissingPermission") // checked in run(); a revocation shows up as a failed open
        private fun openRecord(): Boolean {
            val channelMask = if (channelCount == 2) AudioFormat.CHANNEL_IN_STEREO else AudioFormat.CHANNEL_IN_MONO
            var r: AudioRecord? = null
            try {
                val minBytes = AudioRecord.getMinBufferSize(settings.sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
                if (minBytes <= 0) {
                    Log.w(TAG, "getMinBufferSize returned $minBytes")
                    return false
                }
                val bufferBytes = maxOf(minBytes, samplesPerBuffer * 2 * RECORD_BUFFER_COUNT)
                r = AudioRecord.Builder()
                    .setAudioSource(audioSource)
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(settings.sampleRate)
                            .setChannelMask(channelMask)
                            .build(),
                    )
                    .setBufferSizeInBytes(bufferBytes)
                    .build()
                if (r.state != AudioRecord.STATE_INITIALIZED) {
                    Log.w(TAG, "AudioRecord is uninitialized")
                    r.release()
                    return false
                }
                // Route before starting so the first buffers already come from the right device.
                routing?.attachRecord(r)
                r.startRecording()
                if (r.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    Log.w(TAG, "AudioRecord did not start")
                    routing?.detachRecord()
                    r.release()
                    return false
                }
            } catch (e: RuntimeException) {
                // UnsupportedOperationException from build(), IllegalStateException from
                // startRecording(), SecurityException when the permission went away.
                Log.w(TAG, "AudioRecord could not be opened", e)
                routing?.detachRecord()
                try {
                    r?.release()
                } catch (ignored: RuntimeException) {
                }
                return false
            }
            effects.attach(r.audioSessionId, noiseSuppression, echoCancellation, autoGainControl)
            framesRead = 0L
            lastReadNs = System.nanoTime()
            synchronized(recordLock) {
                record = r
                stalled = false
            }
            monitor?.setRecordSession(r.audioSessionId)
            if (!running) stopQuietly(r) // stop() raced with the open: make the first read return
            return true
        }

        private fun releaseRecord() {
            val r = record ?: return
            monitor?.setRecordSession(AudioInterruptionMonitor.NO_SESSION)
            routing?.detachRecord()
            effects.release()
            synchronized(recordLock) {
                record = null
                stalled = false
                stopQuietly(r)
                try {
                    r.release()
                } catch (e: RuntimeException) {
                    Log.w(TAG, "AudioRecord.release failed", e)
                }
            }
        }

        private fun stopQuietly(r: AudioRecord) {
            try {
                if (r.recordingState == AudioRecord.RECORDSTATE_RECORDING) r.stop()
            } catch (e: RuntimeException) {
                Log.w(TAG, "AudioRecord.stop failed", e)
            }
        }

        private fun cleanUp() {
            try {
                handler?.removeCallbacks(watchdog)
                releaseRecord()
                effects.release()
                routing?.stop()
                monitor?.stop()
            } catch (t: Throwable) {
                Log.e(TAG, "audio capture cleanup failed", t)
            } finally {
                controlThread?.quitSafely()
            }
        }
    }

    companion object {
        private const val TAG = "AudioCapture"

        /** Frames per delivered buffer: one AAC-LC frame. */
        const val FRAMES_PER_BUFFER = 1024

        /** Recorder buffer, in delivered buffers: room for about 85 ms at 48 kHz before overrun. */
        private const val RECORD_BUFFER_COUNT = 4

        private const val WATCHDOG_MS = 200L
        private const val STALL_NS = 1_000_000_000L
        private const val REOPEN_INTERVAL_NS = 500_000_000L
        private const val MAX_PARK_US = 50_000L

        /** Which effects exist on this device. Static device capability; cheap, any thread. */
        fun effectsAvailability(): AudioEffectsAvailability = AudioEffectsController.availability()
    }
}
