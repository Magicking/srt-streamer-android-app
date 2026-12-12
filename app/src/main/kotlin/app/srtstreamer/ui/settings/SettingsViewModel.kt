package app.srtstreamer.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.srtstreamer.core.model.AppSettings
import app.srtstreamer.core.model.AudioInput
import app.srtstreamer.core.model.OrientationLock
import app.srtstreamer.core.model.Resolution
import app.srtstreamer.core.model.SrtKeyLength
import app.srtstreamer.core.model.SrtMode
import app.srtstreamer.data.SettingsStore
import app.srtstreamer.media.audio.AudioEffectsAvailability
import app.srtstreamer.streaming.StreamingEngine
import app.srtstreamer.ui.SettingsField
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class SettingsUiState(
    /** What is stored right now. Choices and switches show this directly. */
    val settings: AppSettings,
    val draft: TextDraft,
    val errors: Map<SettingsField, FieldError>,
    val unsaved: Set<SettingsField>,
    /** While true only the live settings (audio input and effects) can be changed. */
    val streamActive: Boolean,
    /** Null until the cameras have been queried, or when that failed. */
    val modeSupport: ModeSupportTable?,
    val connectedInputs: Set<AudioInput>,
    val effects: AudioEffectsAvailability,
)

/** Everything the settings screen can ask for. */
interface SettingsActions {
    fun onTextChange(field: SettingsField, text: String)
    fun onBandwidthUnitChange(unit: BandwidthUnit)
    fun setMode(mode: SrtMode)
    fun setKeyLength(length: SrtKeyLength)
    fun setResolution(resolution: Resolution)
    fun setFps(fps: Int)
    fun setAdaptiveBitrate(enabled: Boolean)
    fun setAudioOnly(enabled: Boolean)
    fun setSampleRate(sampleRate: Int)
    fun setChannelCount(count: Int)
    fun setAudioBitrate(bitrateBps: Int)
    fun setAudioInput(input: AudioInput)
    fun setNoiseSuppression(enabled: Boolean)
    fun setEchoCancellation(enabled: Boolean)
    fun setAutoGainControl(enabled: Boolean)
    fun setRecordLocally(enabled: Boolean)
    fun setOrientationLock(lock: OrientationLock)

    /** Throws away typed values that could not be saved. */
    fun discardUnsaved()
}

/**
 * Save model: every valid change is stored at once. Choices and switches write straight through;
 * text fields are a draft, and each field is stored as soon as it parses and validates. A field in
 * error keeps its stored value and is reported in [SettingsUiState.unsaved], which the screen uses
 * to stop the user from leaving without noticing.
 *
 * Writes go through [saveScope], which must outlive the ViewModel, so that leaving the screen
 * right after an edit cannot cancel the write.
 */
class SettingsViewModel(
    private val engine: StreamingEngine,
    private val store: SettingsStore,
    private val saveScope: CoroutineScope,
    ioDispatcher: CoroutineDispatcher,
) : ViewModel(), SettingsActions {

    private val draft = MutableStateFlow<TextDraft?>(null)
    private val modeSupport = MutableStateFlow<ModeSupportTable?>(null)
    private val writes = Channel<Write>(Channel.UNLIMITED)

    private class Write(val live: Boolean, val transform: (AppSettings) -> AppSettings)

    val state: StateFlow<SettingsUiState?> = combine(
        store.settings,
        draft,
        engine.state,
        modeSupport,
        engine.availableAudioInputs,
    ) { settings, draft, streamState, support, inputs ->
        if (draft == null) return@combine null
        val evaluation = evaluateDraft(draft, settings)
        SettingsUiState(
            settings = settings,
            draft = draft,
            errors = evaluation.errors,
            unsaved = evaluation.unsaved,
            streamActive = streamState.isActive,
            modeSupport = support,
            connectedInputs = inputs,
            effects = engine.audioEffects,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    init {
        viewModelScope.launch { draft.value = TextDraft.from(store.settings.first()) }
        viewModelScope.launch {
            modeSupport.value = try {
                ModeSupportTable(withContext(ioDispatcher) { engine.cameraCapabilities() })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
        }
        saveScope.launch {
            for (write in writes) {
                val active = engine.state.value.isActive
                // Only live settings may change during a stream; the screen disables the rest.
                if (active && !write.live) continue
                val updated = store.update(write.transform)
                if (active) engine.applyLiveSettings(updated)
            }
        }
    }

    override fun onTextChange(field: SettingsField, text: String) = editDraft { it.with(field, text) }

    override fun onBandwidthUnitChange(unit: BandwidthUnit) = editDraft { it.copy(bandwidthUnit = unit) }

    private fun editDraft(change: (TextDraft) -> TextDraft) {
        if (engine.state.value.isActive) return
        val current = draft.value ?: return
        val edited = change(current)
        draft.value = edited
        save { stored -> evaluateDraft(edited, stored).candidate }
    }

    override fun discardUnsaved() {
        val current = state.value ?: return
        val stored = TextDraft.from(current.settings)
        draft.update { typed ->
            current.unsaved.fold(typed ?: stored) { acc, field -> acc.with(field, stored.text(field).orEmpty()) }
                .let { if (SettingsField.MAX_BANDWIDTH in current.unsaved) it.copy(bandwidthUnit = stored.bandwidthUnit) else it }
        }
    }

    override fun setMode(mode: SrtMode) = save { it.copy(srt = it.srt.copy(mode = mode)) }

    override fun setKeyLength(length: SrtKeyLength) = save { it.copy(srt = it.srt.copy(keyLength = length)) }

    override fun setResolution(resolution: Resolution) = save { it.copy(video = it.video.copy(resolution = resolution)) }

    override fun setFps(fps: Int) = save { it.copy(video = it.video.copy(fps = fps)) }

    override fun setAdaptiveBitrate(enabled: Boolean) = save { it.copy(adaptiveBitrate = enabled) }

    override fun setAudioOnly(enabled: Boolean) = save { it.copy(audioOnly = enabled) }

    override fun setSampleRate(sampleRate: Int) = save { it.copy(audio = it.audio.copy(sampleRate = sampleRate)) }

    override fun setChannelCount(count: Int) = save { it.copy(audio = it.audio.copy(channelCount = count)) }

    override fun setAudioBitrate(bitrateBps: Int) = save { it.copy(audio = it.audio.copy(bitrateBps = bitrateBps)) }

    override fun setAudioInput(input: AudioInput) = save(live = true) { it.copy(audio = it.audio.copy(input = input)) }

    override fun setNoiseSuppression(enabled: Boolean) =
        save(live = true) { it.copy(audio = it.audio.copy(noiseSuppression = enabled)) }

    override fun setEchoCancellation(enabled: Boolean) =
        save(live = true) { it.copy(audio = it.audio.copy(echoCancellation = enabled)) }

    override fun setAutoGainControl(enabled: Boolean) =
        save(live = true) { it.copy(audio = it.audio.copy(autoGainControl = enabled)) }

    override fun setRecordLocally(enabled: Boolean) = save { it.copy(recordLocally = enabled) }

    override fun setOrientationLock(lock: OrientationLock) = save { it.copy(orientationLock = lock) }

    private fun save(live: Boolean = false, transform: (AppSettings) -> AppSettings) {
        writes.trySend(Write(live, transform))
    }

    override fun onCleared() {
        // Queued writes are still delivered; the writer loop ends after the last one.
        writes.close()
    }
}
