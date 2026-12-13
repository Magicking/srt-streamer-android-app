package app.srtstreamer.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import app.srtstreamer.SrtStreamerApp
import app.srtstreamer.core.model.AppSettings
import app.srtstreamer.core.model.OrientationLock
import app.srtstreamer.core.model.Resolution
import app.srtstreamer.core.model.SrtKeyLength
import app.srtstreamer.core.model.SrtMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Debug-build hook for scripted QA. Examples:
 *
 *     adb shell am broadcast -a app.srtstreamer.debug.CONTROL -p app.srtstreamer \
 *         --es cmd set --es host 10.0.2.2 --ei port 9000 --es passphrase secret12345 --ez audio_only false
 *     adb shell am broadcast -a app.srtstreamer.debug.CONTROL -p app.srtstreamer --es cmd start
 *
 * Commands: set, start, stop, mute, unmute, record, stoprecord, dump. `set` takes any of: host,
 * port (int), mode (caller|listener|rendezvous), stream_id, passphrase, keylen (16|24|32),
 * latency (int ms), maxbw (long bps), res (720|1080|2160), fps (int), vbitrate (int bps),
 * keyint (int s), rate (int Hz), channels (int), abitrate (int bps), audio_only, abr, record,
 * ns, aec, agc (booleans), orientation (auto|portrait|landscape).
 *
 * `start` needs the app in the foreground on Android 14+, as with the real button. Results are
 * logged under the SrtDebug and SrtEngine tags.
 */
class DebugControlReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val container = (context.applicationContext as SrtStreamerApp).container
        val engine = container.engine
        val store = container.settingsStore
        val extras = intent.extras ?: Bundle()
        val cmd = extras.getString("cmd") ?: "dump"
        val pending = goAsync()
        scope.launch {
            try {
                when (cmd) {
                    "set" -> {
                        val updated = store.update { apply(it, extras) }
                        Log.i(TAG, "settings $updated")
                    }
                    "start" -> {
                        val settings = store.settings.first()
                        Log.i(TAG, "start with $settings")
                        engine.start(settings)
                    }
                    "stop" -> engine.stop()
                    "mute" -> engine.setMuted(true)
                    "unmute" -> engine.setMuted(false)
                    "record" -> engine.startRecording()
                    "stoprecord" -> engine.stopRecording()
                    "dump" -> Log.i(
                        TAG,
                        "state=${engine.state.value} muted=${engine.isMuted.value} " +
                            "camera=${engine.camera.value} stats=${engine.stats.value}",
                    )
                    else -> Log.w(TAG, "unknown cmd $cmd")
                }
            } catch (e: Exception) {
                Log.e(TAG, "cmd $cmd failed", e)
            } finally {
                pending.finish()
            }
        }
    }

    private fun apply(s: AppSettings, e: Bundle): AppSettings {
        var srt = s.srt
        var video = s.video
        var audio = s.audio
        e.getString("host")?.let { srt = srt.copy(host = it) }
        if (e.containsKey("port")) srt = srt.copy(port = e.getInt("port"))
        e.getString("mode")?.let { srt = srt.copy(mode = SrtMode.valueOf(it.uppercase())) }
        e.getString("stream_id")?.let { srt = srt.copy(streamId = it) }
        e.getString("passphrase")?.let { srt = srt.copy(passphrase = it) }
        if (e.containsKey("keylen")) {
            srt = srt.copy(keyLength = SrtKeyLength.entries.first { it.bytes == e.getInt("keylen") })
        }
        if (e.containsKey("latency")) srt = srt.copy(latencyMs = e.getInt("latency"))
        if (e.containsKey("maxbw")) srt = srt.copy(maxBandwidthBps = e.getLong("maxbw"))
        if (e.containsKey("res")) {
            val h = e.getInt("res")
            video = video.copy(resolution = Resolution.entries.first { it.height == h })
        }
        if (e.containsKey("fps")) video = video.copy(fps = e.getInt("fps"))
        if (e.containsKey("vbitrate")) video = video.copy(bitrateBps = e.getInt("vbitrate"))
        if (e.containsKey("keyint")) video = video.copy(keyframeIntervalSec = e.getInt("keyint"))
        if (e.containsKey("rate")) audio = audio.copy(sampleRate = e.getInt("rate"))
        if (e.containsKey("channels")) audio = audio.copy(channelCount = e.getInt("channels"))
        if (e.containsKey("abitrate")) audio = audio.copy(bitrateBps = e.getInt("abitrate"))
        if (e.containsKey("ns")) audio = audio.copy(noiseSuppression = e.getBoolean("ns"))
        if (e.containsKey("aec")) audio = audio.copy(echoCancellation = e.getBoolean("aec"))
        if (e.containsKey("agc")) audio = audio.copy(autoGainControl = e.getBoolean("agc"))
        var out = s.copy(srt = srt, video = video, audio = audio)
        if (e.containsKey("audio_only")) out = out.copy(audioOnly = e.getBoolean("audio_only"))
        if (e.containsKey("abr")) out = out.copy(adaptiveBitrate = e.getBoolean("abr"))
        if (e.containsKey("record")) out = out.copy(recordLocally = e.getBoolean("record"))
        e.getString("orientation")?.let { out = out.copy(orientationLock = OrientationLock.valueOf(it.uppercase())) }
        return out
    }

    private companion object {
        const val TAG = "SrtDebug"
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    }
}
