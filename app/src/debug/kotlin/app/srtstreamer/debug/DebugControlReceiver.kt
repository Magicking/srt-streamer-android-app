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
import app.srtstreamer.core.model.VideoCodec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Debug-build hook for scripted QA. Examples:
 *
 *     adb shell am broadcast -a app.srtstreamer.debug.CONTROL -p eu.apps6120.srtstreamer \
 *         --es cmd set --es host 10.0.2.2 --ei port 9000 --es passphrase secret12345 --ez audio_only false
 *     adb shell am broadcast -a app.srtstreamer.debug.CONTROL -p eu.apps6120.srtstreamer --es cmd start
 *
 * Commands: set, start, stop, mute, unmute, record, stoprecord, dump, list, select, add. `set`
 * changes the active profile and takes any of: host,
 * port (int), mode (caller|listener|rendezvous), stream_id, passphrase, keylen (16|24|32),
 * latency (int ms), maxbw (long bps), codec (h264|h265), res (720|1080|2160), fps (int), vbitrate (int bps),
 * keyint (int s), rate (int Hz), channels (int), abitrate (int bps), audio_only, abr, record,
 * ns, aec, agc (booleans), orientation (auto|portrait|landscape).
 *
 * Server profiles:
 *
 *     adb shell am broadcast -a app.srtstreamer.debug.CONTROL -p eu.apps6120.srtstreamer --es cmd list
 *     adb shell am broadcast -a app.srtstreamer.debug.CONTROL -p eu.apps6120.srtstreamer --es cmd select --es name "Studio A"
 *     adb shell am broadcast -a app.srtstreamer.debug.CONTROL -p eu.apps6120.srtstreamer --es cmd add --es name "Studio B"
 *
 * - `list` logs one line per profile in list order: id, name, host:port, mode, and `*` on the
 *   active one.
 * - `select` makes the profile with that name (case ignored) active. Like the screen, it is
 *   refused while a stream is active.
 * - `add` appends a profile with default settings (the name made unique if taken) and logs its id.
 *   It does not become active; follow with `select`, then `set`.
 *
 * `start` needs the app in the foreground on Android 14+, as with the real button. Results are
 * logged under the SrtDebug and SrtEngine tags.
 */
class DebugControlReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val container = (context.applicationContext as SrtStreamerApp).container
        val engine = container.engine
        val store = container.settingsStore
        val profiles = container.profileStore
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
                    "list" -> {
                        val state = profiles.state.first()
                        for (p in state.profiles) {
                            val srt = p.settings.srt
                            val marker = if (p.id == state.active.id) "*" else " "
                            Log.i(TAG, "$marker id=${p.id} name=\"${p.name}\" ${srt.host}:${srt.port} mode=${srt.mode}")
                        }
                    }
                    "select" -> {
                        val name = extras.getString("name")
                        val target = profiles.state.first().profiles.firstOrNull { it.name.equals(name?.trim(), ignoreCase = true) }
                        when {
                            target == null -> Log.w(TAG, "select: no profile named \"$name\"")
                            engine.state.value.isActive -> Log.w(TAG, "select: refused while streaming")
                            else -> {
                                profiles.select(target.id)
                                Log.i(TAG, "selected id=${target.id} name=\"${target.name}\"")
                            }
                        }
                    }
                    "add" -> {
                        val added = profiles.add(extras.getString("name") ?: "Server")
                        Log.i(TAG, "added id=${added.id} name=\"${added.name}\"")
                    }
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
        e.getString("codec")?.let { video = video.copy(codec = VideoCodec.valueOf(it.uppercase())) }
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
