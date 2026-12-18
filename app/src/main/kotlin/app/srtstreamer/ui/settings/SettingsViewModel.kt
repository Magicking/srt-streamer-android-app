package app.srtstreamer.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.srtstreamer.core.model.AppSettings
import app.srtstreamer.core.model.AudioInput
import app.srtstreamer.core.model.OrientationLock
import app.srtstreamer.core.model.Resolution
import app.srtstreamer.core.model.SrtKeyLength
import app.srtstreamer.core.model.SrtMode
import app.srtstreamer.core.model.VideoCodec
import app.srtstreamer.core.settings.ProfileNames
import app.srtstreamer.core.settings.ProfilesState
import app.srtstreamer.core.settings.RenameResult
import app.srtstreamer.data.ProfileStore
import app.srtstreamer.data.SettingsStore
import app.srtstreamer.media.audio.AudioEffectsAvailability
import app.srtstreamer.streaming.StreamingEngine
import app.srtstreamer.ui.SettingsField
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class SettingsUiState(
    /** What is stored right now. Choices and switches show this directly. */
    val settings: AppSettings,
    /** The profile's stored name. */
    val profileName: String,
    val draft: TextDraft,
    val errors: Map<SettingsField, FieldError>,
    val unsaved: Set<SettingsField>,
    /** A stream is running (with whichever profile is active). */
    val streamActive: Boolean,
    /** This profile is the one streams start with. */
    val isActiveProfile: Boolean,
    /** Null until the cameras have been queried, or when that failed. */
    val modeSupport: ModeSupportTable?,
    /** Codecs this phone can encode; null until known. */
    val videoCodecs: Set<VideoCodec>? = null,
    val connectedInputs: Set<AudioInput>,
    val effects: AudioEffectsAvailability,
) {
    /**
     * While true only the live settings (audio input and effects) and the name can be changed:
     * this profile is streaming. Other profiles stay fully editable during a stream.
     */
    val liveRestricted: Boolean get() = streamActive && isActiveProfile
}

/** Everything the settings screen can ask for. */
interface SettingsActions {
    fun onTextChange(field: SettingsField, text: String)
    fun onBandwidthUnitChange(unit: BandwidthUnit)
    fun setMode(mode: SrtMode)
    fun setKeyLength(length: SrtKeyLength)
    fun setVideoCodec(codec: VideoCodec) {}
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
 * Settings of one profile, [profileId].
 *
 * Save model: every valid change is stored at once. Choices and switches write straight through;
 * text fields are a draft, and each field is stored as soon as it parses and validates. The name
 * is stored through [ProfileStore.rename], whose [RenameResult] decides whether it is in error. A
 * field in error keeps its stored value and is reported in [SettingsUiState.unsaved], which the
 * screen uses to stop the user from leaving without noticing.
 *
 * While a stream runs and this is the active profile, only the live settings change, and each
 * change is pushed to the engine. Any other profile is edited as usual and never touches the
 * engine: it is only read at the next start.
 *
 * Writes go through [saveScope], which must outlive the ViewModel, so that leaving the screen
 * right after an edit cannot cancel the write.
 */
class SettingsViewModel(
    private val engine: StreamingEngine,
    private val profiles: ProfileStore,
    private val profileId: String,
    private val saveScope: CoroutineScope,
    ioDispatcher: CoroutineDispatcher,
) : ViewModel(), SettingsActions {

    private val store: SettingsStore = profiles.settingsFor(profileId)
    private val draft = MutableStateFlow<TextDraft?>(null)
    private val modeSupport = MutableStateFlow<ModeSupportTable?>(null)
    private val videoCodecs = MutableStateFlow<Set<VideoCodec>?>(null)
    private val writes = Channel<Write>(Channel.UNLIMITED)

    /** The last name sent to [ProfileStore.rename] and what it answered. */
    private val lastRename = MutableStateFlow<Pair<String, RenameResult>?>(null)

    private sealed interface Write {
        class Settings(val live: Boolean, val transform: (AppSettings) -> AppSettings) : Write
        class Rename(val name: String) : Write
    }

    private val profile: Flow<ProfilesState> = profiles.state

    /** True once the profile no longer exists; the screen then closes. */
    val profileDeleted: StateFlow<Boolean> = profile.map { it.byId(profileId) == null }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    val state: StateFlow<SettingsUiState?> = combine(
        combine(store.settings, profile, ::Pair),
        draft,
        combine(engine.state, lastRename, ::Pair),
        combine(modeSupport, videoCodecs, ::Pair),
        engine.availableAudioInputs,
    ) { (settings, profilesState), draft, (streamState, rename), (support, codecs), inputs ->
        val me = profilesState.byId(profileId)
        if (draft == null || me == null) return@combine null
        val evaluation = evaluateDraft(draft, settings)
        val nameError = nameError(draft.name, me.name, profilesState, rename)
        SettingsUiState(
            settings = settings,
            profileName = me.name,
            draft = draft,
            errors = if (nameError == null) evaluation.errors else mapOf(SettingsField.NAME to nameError) + evaluation.errors,
            unsaved = if (nameError == null) evaluation.unsaved else linkedSetOf(SettingsField.NAME) + evaluation.unsaved,
            streamActive = streamState.isActive,
            isActiveProfile = profilesState.active.id == profileId,
            modeSupport = support,
            videoCodecs = codecs,
            connectedInputs = inputs,
            effects = engine.audioEffects,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    init {
        viewModelScope.launch {
            val settings = store.settings.first()
            val name = profile.first().byId(profileId)?.name.orEmpty()
            draft.value = TextDraft.from(settings, name)
        }
        viewModelScope.launch {
            modeSupport.value = try {
                ModeSupportTable(withContext(ioDispatcher) { engine.cameraCapabilities() })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
        }
        viewModelScope.launch {
            videoCodecs.value = try {
                withContext(ioDispatcher) { engine.supportedVideoCodecs() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
        }
        saveScope.launch {
            for (write in writes) {
                when (write) {
                    is Write.Rename -> lastRename.value = write.name to profiles.rename(profileId, write.name)
                    is Write.Settings -> {
                        val restricted = isLiveRestricted()
                        // Only live settings may change on the streaming profile; the screen disables the rest.
                        if (restricted && !write.live) continue
                        val updated = store.update(write.transform)
                        if (restricted) engine.applyLiveSettings(updated)
                    }
                }
            }
        }
    }

    private suspend fun isLiveRestricted(): Boolean =
        engine.state.value.isActive && profile.first().active.id == profileId

    override fun onTextChange(field: SettingsField, text: String) {
        if (field == SettingsField.NAME) {
            // The name is not a stream setting, so it stays editable during a stream.
            val current = draft.value ?: return
            draft.value = current.copy(name = text)
            val stored = state.value?.profileName
            if (stored == null || ProfileNames.normalize(text) != stored) writes.trySend(Write.Rename(text))
            return
        }
        editDraft { it.with(field, text) }
    }

    override fun onBandwidthUnitChange(unit: BandwidthUnit) = editDraft { it.copy(bandwidthUnit = unit) }

    private fun editDraft(change: (TextDraft) -> TextDraft) {
        if (state.value?.liveRestricted != false) return
        val current = draft.value ?: return
        val edited = change(current)
        draft.value = edited
        save { stored -> evaluateDraft(edited, stored).candidate }
    }

    override fun discardUnsaved() {
        val current = state.value ?: return
        val stored = TextDraft.from(current.settings, current.profileName)
        draft.update { typed ->
            current.unsaved.fold(typed ?: stored) { acc, field -> acc.with(field, stored.text(field).orEmpty()) }
                .let { if (SettingsField.MAX_BANDWIDTH in current.unsaved) it.copy(bandwidthUnit = stored.bandwidthUnit) else it }
        }
    }

    override fun setMode(mode: SrtMode) = save { it.copy(srt = it.srt.copy(mode = mode)) }

    override fun setKeyLength(length: SrtKeyLength) = save { it.copy(srt = it.srt.copy(keyLength = length)) }

    override fun setVideoCodec(codec: VideoCodec) = save { it.copy(video = it.video.copy(codec = codec)) }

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
        writes.trySend(Write.Settings(live, transform))
    }

    private fun nameError(typed: String, stored: String, profilesState: ProfilesState, rename: Pair<String, RenameResult>?): FieldError? {
        val clean = ProfileNames.normalize(typed)
        if (clean == stored) return null
        val result = when {
            clean.isEmpty() -> RenameResult.BLANK
            ProfileNames.isTaken(clean, profilesState.profiles, exceptId = profileId) -> RenameResult.TAKEN
            // The store has the last word: a name taken in the meantime is refused there.
            rename != null && rename.first == typed -> rename.second
            else -> RenameResult.OK
        }
        return when (result) {
            RenameResult.BLANK -> FieldError.NameBlank
            RenameResult.TAKEN -> FieldError.NameTaken
            RenameResult.OK, RenameResult.NOT_FOUND -> null
        }
    }

    override fun onCleared() {
        // Queued writes are still delivered; the writer loop ends after the last one.
        writes.close()
    }
}
