package app.srtstreamer.streaming

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Writes the engine's state changes, events and, while a stream is active, a stats line every
 * five seconds to logcat under [TAG]. Low volume; meant for diagnosing field reports with
 * `adb logcat -s SrtEngine`.
 */
internal object EngineLog {
    const val TAG = "SrtEngine"
    private const val STATS_PERIOD_MS = 5_000L

    fun attach(engine: StreamingEngine, scope: CoroutineScope) {
        scope.launch { engine.state.collect { Log.i(TAG, "state $it") } }
        scope.launch { engine.events.collect { Log.i(TAG, "event $it") } }
        scope.launch {
            engine.state.collectLatest { state ->
                while (state.isActive) {
                    delay(STATS_PERIOD_MS)
                    Log.i(TAG, "stats ${engine.stats.value}")
                }
            }
        }
    }
}
