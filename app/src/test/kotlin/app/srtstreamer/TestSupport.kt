package app.srtstreamer

import app.srtstreamer.core.model.AppSettings
import app.srtstreamer.core.model.SrtSettings
import app.srtstreamer.data.SettingsStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.rules.TestWatcher
import org.junit.runner.Description

val validSettings = AppSettings(srt = SrtSettings(host = "receiver.example.com"))

class FakeSettingsStore(initial: AppSettings = validSettings) : SettingsStore {
    override val settings = MutableStateFlow(initial)
    var updateCount = 0

    override suspend fun update(transform: (AppSettings) -> AppSettings): AppSettings {
        updateCount++
        val updated = transform(settings.value)
        settings.value = updated
        return updated
    }
}

/** Makes `viewModelScope` run on the test dispatcher. */
@OptIn(ExperimentalCoroutinesApi::class)
class MainDispatcherRule(val dispatcher: TestDispatcher = UnconfinedTestDispatcher()) : TestWatcher() {
    override fun starting(description: Description) = Dispatchers.setMain(dispatcher)
    override fun finished(description: Description) = Dispatchers.resetMain()
}
