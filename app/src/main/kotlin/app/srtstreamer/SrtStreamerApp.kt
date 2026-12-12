package app.srtstreamer

import android.app.Application
import android.content.Context
import app.srtstreamer.core.settings.SettingsRepository
import app.srtstreamer.data.RepositorySettingsStore
import app.srtstreamer.data.SettingsStore
import app.srtstreamer.streaming.Streaming
import app.srtstreamer.streaming.StreamingEngine
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/** Manual dependency wiring: one instance per process, created by [SrtStreamerApp]. */
class AppContainer(context: Context) {
    private val appContext = context.applicationContext

    /** The process-wide engine; it outlives activities and keeps streaming in the background. */
    val engine: StreamingEngine by lazy { Streaming.engine(appContext) }

    val settingsStore: SettingsStore by lazy { RepositorySettingsStore(SettingsRepository.create(appContext)) }

    /** For work that must finish even if the screen that started it goes away (settings writes). */
    val applicationScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
}

class SrtStreamerApp : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
    }
}
