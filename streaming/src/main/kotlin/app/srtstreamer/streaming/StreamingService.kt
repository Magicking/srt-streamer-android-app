package app.srtstreamer.streaming

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import app.srtstreamer.core.model.StreamError
import app.srtstreamer.core.model.StreamState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

internal enum class NotificationStatus { CONNECTING, LIVE, RECONNECTING }

/** What the notification shows. Equal models mean no update, so it changes on state changes only. */
internal data class NotificationModel(
    val status: NotificationStatus,
    /** `SystemClock.elapsedRealtime()` of going live, for the chronometer. Only with [NotificationStatus.LIVE]. */
    val liveSinceElapsedMs: Long = 0,
    val micInterrupted: Boolean = false,
)

/** Null when the stream is not active and the service has no reason to exist. */
internal fun notificationModel(state: StreamState, micInterrupted: Boolean): NotificationModel? = when (state) {
    is StreamState.Connecting -> NotificationModel(NotificationStatus.CONNECTING, micInterrupted = micInterrupted)
    is StreamState.Live -> NotificationModel(NotificationStatus.LIVE, state.sinceElapsedMs, micInterrupted)
    // Attempt number and delay are left out on purpose: they change with every retry.
    is StreamState.Reconnecting -> NotificationModel(NotificationStatus.RECONNECTING, micInterrupted = micInterrupted)
    is StreamState.Idle, is StreamState.Error -> null
}

/**
 * Keeps the process in the foreground while a stream runs, so the camera and microphone stay
 * available with the screen off or the app in the background. Started by the engine; it holds no
 * stream state of its own and follows the engine's: it leaves the foreground and stops itself when
 * the stream is no longer active.
 */
class StreamingService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var watcher: Job? = null
    private var lastStartId = 0
    private var inForeground = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        val engine = EngineHolder.engine
        when (intent?.action) {
            ACTION_START -> {
                // Always enter the foreground first: the system requires it of a service started
                // with startForegroundService, even one that is about to stop.
                val model = engine?.let { notificationModel(it.state.value, it.audioInterrupted.value) }
                val entered = enterForeground(
                    model ?: NotificationModel(NotificationStatus.CONNECTING),
                    audioOnly = intent.getBooleanExtra(EXTRA_AUDIO_ONLY, false),
                )
                when {
                    engine == null -> finish()
                    !entered -> finish()
                    else -> {
                        acquireLocks()
                        watch(engine)
                    }
                }
            }
            ACTION_STOP -> {
                if (engine != null) engine.stop()
                if (engine == null || !engine.state.value.isActive) finish()
            }
            // Restarted by the system after the process was killed: the engine and its stream
            // are gone and cannot be resumed from here.
            else -> finish()
        }
        return START_NOT_STICKY
    }

    /** Swiping the app away does not end the stream; the notification's Stop action does. */
    override fun onTaskRemoved(rootIntent: Intent?) = Unit

    override fun onDestroy() {
        scope.cancel()
        releaseLocks()
        super.onDestroy()
    }

    private fun watch(engine: DefaultStreamingEngine) {
        if (watcher?.isActive == true) return
        watcher = scope.launch {
            combine(engine.state, engine.audioInterrupted, ::notificationModel)
                .distinctUntilChanged()
                .collect { model ->
                    if (model == null) {
                        finish()
                    } else if (inForeground) {
                        notificationManager().notify(NOTIFICATION_ID, buildNotification(model))
                    }
                }
        }
    }

    /**
     * Leaves the foreground and stops, unless a newer start command is already queued (a stream
     * restarted right after stopping), in which case that command brings the service back up.
     */
    private fun finish() {
        releaseLocks()
        if (inForeground) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            inForeground = false
        }
        stopSelf(lastStartId)
    }

    private fun enterForeground(model: NotificationModel, audioOnly: Boolean): Boolean {
        createChannel()
        val notification = buildNotification(model)
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                if (!audioOnly) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            inForeground = true
            true
        } catch (e: SecurityException) {
            // API 34+: a camera or microphone service without the runtime permission.
            Log.w(TAG, "startForeground refused", e)
            EngineHolder.engine?.onServiceFailure(StreamError.PermissionDenied)
            false
        } catch (e: IllegalStateException) {
            // ForegroundServiceStartNotAllowedException: the app left the foreground meanwhile.
            Log.w(TAG, "startForeground not allowed", e)
            EngineHolder.engine?.onServiceFailure(StreamError.Unknown("foreground service not allowed: ${e.message}"))
            false
        }
    }

    private fun buildNotification(model: NotificationModel): Notification {
        val status = getString(
            when (model.status) {
                NotificationStatus.CONNECTING -> R.string.streaming_notification_connecting
                NotificationStatus.LIVE -> R.string.streaming_notification_live
                NotificationStatus.RECONNECTING -> R.string.streaming_notification_reconnecting
            },
        )
        val text = if (model.micInterrupted) {
            getString(R.string.streaming_notification_with_mic_interrupted, status, getString(R.string.streaming_notification_mic_interrupted))
        } else {
            status
        }
        val immutable = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val stop = PendingIntent.getService(
            this, REQUEST_STOP, Intent(this, StreamingService::class.java).setAction(ACTION_STOP), immutable,
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.streaming_ic_notification)
            .setContentTitle(getString(R.string.streaming_notification_title))
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, getString(R.string.streaming_notification_stop), stop)
        packageManager.getLaunchIntentForPackage(packageName)?.let { launch ->
            builder.setContentIntent(PendingIntent.getActivity(this, REQUEST_OPEN, launch, immutable))
        }
        if (model.status == NotificationStatus.LIVE) {
            // The chronometer counts by itself, so a running duration costs no updates.
            val liveForMs = (SystemClock.elapsedRealtime() - model.liveSinceElapsedMs).coerceAtLeast(0)
            builder.setWhen(System.currentTimeMillis() - liveForMs).setShowWhen(true).setUsesChronometer(true)
        } else {
            builder.setShowWhen(false)
        }
        return builder.build()
    }

    private fun createChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID, getString(R.string.streaming_notification_channel), NotificationManager.IMPORTANCE_LOW,
        )
        channel.description = getString(R.string.streaming_notification_channel_description)
        channel.setShowBadge(false)
        notificationManager().createNotificationChannel(channel)
    }

    private fun notificationManager() = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    @SuppressLint("WakelockTimeout") // Held for as long as the stream runs; released in finish().
    private fun acquireLocks() {
        try {
            if (wakeLock == null) {
                val power = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "srtstreamer:stream").apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
            if (wifiLock == null) {
                val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                // LOW_LATENCY only works with the screen on and the app in front; HIGH_PERF is
                // the mode that keeps the radio awake with the screen off.
                @Suppress("DEPRECATION")
                wifiLock = wifi?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "srtstreamer:stream")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        } catch (e: RuntimeException) {
            Log.w(TAG, "could not take wake or Wi-Fi lock", e)
        }
    }

    private fun releaseLocks() {
        try {
            wakeLock?.takeIf { it.isHeld }?.release()
            wifiLock?.takeIf { it.isHeld }?.release()
        } catch (e: RuntimeException) {
            Log.w(TAG, "lock release failed", e)
        }
        wakeLock = null
        wifiLock = null
    }

    internal companion object {
        private const val TAG = "StreamingService"
        private const val CHANNEL_ID = "streaming"
        private const val NOTIFICATION_ID = 0x5352
        private const val REQUEST_STOP = 1
        private const val REQUEST_OPEN = 2
        private const val ACTION_START = "app.srtstreamer.streaming.action.START"
        private const val ACTION_STOP = "app.srtstreamer.streaming.action.STOP"
        private const val EXTRA_AUDIO_ONLY = "audioOnly"

        fun startIntent(context: Context, audioOnly: Boolean): Intent =
            Intent(context, StreamingService::class.java).setAction(ACTION_START).putExtra(EXTRA_AUDIO_ONLY, audioOnly)
    }
}
