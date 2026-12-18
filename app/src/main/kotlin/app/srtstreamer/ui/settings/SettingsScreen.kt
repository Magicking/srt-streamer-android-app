package app.srtstreamer.ui.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.withResumed
import app.srtstreamer.R
import app.srtstreamer.core.model.AudioInput
import app.srtstreamer.core.model.AudioSettings
import app.srtstreamer.core.model.OrientationLock
import app.srtstreamer.core.model.Resolution
import app.srtstreamer.core.model.SrtKeyLength
import app.srtstreamer.core.model.SrtMode
import app.srtstreamer.core.model.VideoCodec
import app.srtstreamer.core.model.VideoSettings
import app.srtstreamer.core.settings.SettingsLimits
import app.srtstreamer.ui.SettingsField
import app.srtstreamer.ui.audioInputLabel
import app.srtstreamer.ui.fieldLabel
import app.srtstreamer.ui.keyLengthLabel
import app.srtstreamer.ui.lensLabel
import app.srtstreamer.ui.orientationLockLabel
import app.srtstreamer.ui.permissions.AppPermission
import app.srtstreamer.ui.permissions.PermissionController
import app.srtstreamer.ui.permissions.PermissionStatus
import app.srtstreamer.ui.problemMessage
import app.srtstreamer.ui.resolutionLabel
import app.srtstreamer.ui.videoCodecLabel
import app.srtstreamer.ui.resolve
import app.srtstreamer.ui.srtModeHint
import app.srtstreamer.ui.srtModeLabel

/** Audio bitrates offered as choices. A stored value outside this list is shown as an extra choice. */
val AUDIO_BITRATE_CHOICES_BPS = listOf(64_000, 96_000, 128_000, 160_000, 192_000, 256_000, 320_000)

private enum class BluetoothDialog { NONE, EXPLAIN, BLOCKED }

@Composable
fun SettingsRoute(viewModel: SettingsViewModel, permissions: PermissionController, onBack: () -> Unit) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val deleted by viewModel.profileDeleted.collectAsStateWithLifecycle()
    // The profile was deleted elsewhere (such as the debug hook): nothing is left to edit. Waits
    // until the screen is in front, so a deletion while the app is in the background still closes it.
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(deleted, lifecycleOwner) {
        if (deleted) lifecycleOwner.withResumed { onBack() }
    }
    var bluetoothDialog by rememberSaveable { mutableStateOf(BluetoothDialog.NONE) }
    var confirmLeave by rememberSaveable { mutableStateOf(false) }

    val unsaved = state?.unsaved.orEmpty()
    val leave = { if (unsaved.isEmpty()) onBack() else confirmLeave = true }
    BackHandler(enabled = unsaved.isNotEmpty()) { confirmLeave = true }

    SettingsScreenContent(
        state = state,
        actions = viewModel,
        onBack = leave,
        onSelectAudioInput = { input ->
            // Bluetooth needs its own permission on Android 12+; asked only when it is chosen.
            when {
                input != AudioInput.BLUETOOTH || permissions.status(AppPermission.BLUETOOTH) == PermissionStatus.GRANTED ->
                    viewModel.setAudioInput(input)
                permissions.status(AppPermission.BLUETOOTH) == PermissionStatus.BLOCKED -> bluetoothDialog = BluetoothDialog.BLOCKED
                else -> bluetoothDialog = BluetoothDialog.EXPLAIN
            }
        },
    )

    when (bluetoothDialog) {
        BluetoothDialog.NONE -> Unit
        BluetoothDialog.EXPLAIN -> AlertDialog(
            onDismissRequest = { bluetoothDialog = BluetoothDialog.NONE },
            title = { Text(stringResource(R.string.bluetooth_permission_title)) },
            text = { Text(stringResource(R.string.bluetooth_permission_body)) },
            confirmButton = {
                TextButton(onClick = {
                    bluetoothDialog = BluetoothDialog.NONE
                    permissions.request(setOf(AppPermission.BLUETOOTH)) { granted ->
                        if (AppPermission.BLUETOOTH in granted) {
                            viewModel.setAudioInput(AudioInput.BLUETOOTH)
                        } else if (permissions.status(AppPermission.BLUETOOTH) == PermissionStatus.BLOCKED) {
                            bluetoothDialog = BluetoothDialog.BLOCKED
                        }
                    }
                }) { Text(stringResource(R.string.action_continue)) }
            },
            dismissButton = {
                TextButton(onClick = { bluetoothDialog = BluetoothDialog.NONE }) { Text(stringResource(R.string.action_cancel)) }
            },
        )
        BluetoothDialog.BLOCKED -> AlertDialog(
            onDismissRequest = { bluetoothDialog = BluetoothDialog.NONE },
            title = { Text(stringResource(R.string.bluetooth_permission_title)) },
            text = { Text(stringResource(R.string.bluetooth_permission_blocked)) },
            confirmButton = {
                TextButton(onClick = {
                    bluetoothDialog = BluetoothDialog.NONE
                    permissions.openAppSettings()
                }) { Text(stringResource(R.string.action_open_system_settings)) }
            },
            dismissButton = {
                TextButton(onClick = { bluetoothDialog = BluetoothDialog.NONE }) { Text(stringResource(R.string.action_cancel)) }
            },
        )
    }

    if (confirmLeave && unsaved.isNotEmpty()) {
        AlertDialog(
            onDismissRequest = { confirmLeave = false },
            title = { Text(stringResource(R.string.unsaved_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.unsaved_body))
                    for (field in unsaved) Text(stringResource(R.string.bullet_item, stringResource(fieldLabel(field))))
                }
            },
            confirmButton = { TextButton(onClick = { confirmLeave = false }) { Text(stringResource(R.string.action_keep_editing)) } },
            dismissButton = {
                TextButton(onClick = {
                    confirmLeave = false
                    viewModel.discardUnsaved()
                    onBack()
                }) { Text(stringResource(R.string.action_discard)) }
            },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreenContent(
    state: SettingsUiState?,
    actions: SettingsActions,
    onBack: () -> Unit,
    onSelectAudioInput: (AudioInput) -> Unit,
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            state?.profileName ?: stringResource(R.string.settings_title),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (state != null) {
                            val problems = state.errors.size
                            Text(
                                text = when {
                                    state.unsaved.isNotEmpty() -> stringResource(R.string.settings_status_unsaved, state.unsaved.size)
                                    problems > 0 -> stringResource(R.string.settings_status_problems, problems)
                                    else -> stringResource(R.string.settings_status_saved)
                                },
                                style = MaterialTheme.typography.labelMedium,
                                color = if (problems > 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.action_back))
                    }
                },
            )
        },
        contentWindowInsets = WindowInsets.safeDrawing,
    ) { padding ->
        if (state == null) {
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            return@Scaffold
        }
        // Scaffold's padding already ends above the keyboard (safeDrawing includes the IME inset).
        // Consuming it stops anything inside from adding the keyboard height a second time,
        // which shrank the page and pushed fields under the top bar.
        Box(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding), contentAlignment = Alignment.TopCenter) {
            Column(
                modifier = Modifier
                    .widthIn(max = 640.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                when {
                    state.liveRestricted -> Banner(stringResource(R.string.settings_live_banner))
                    state.streamActive -> Banner(stringResource(R.string.settings_live_other_banner))
                }
                ProfileSection(state, actions)
                ConnectionSection(state, actions)
                VideoSection(state, actions)
                AudioSection(state, actions, onSelectAudioInput)
                GeneralSection(state, actions)
            }
        }
    }
}

@Composable
private fun Banner(text: String) {
    Surface(color = MaterialTheme.colorScheme.primaryContainer, shape = RoundedCornerShape(16.dp)) {
        Text(
            text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onPrimaryContainer,
            modifier = Modifier.fillMaxWidth().padding(16.dp),
        )
    }
}

// Sections

@Composable
private fun ProfileSection(state: SettingsUiState, actions: SettingsActions) {
    Section(R.string.settings_section_profile) {
        DraftField(
            state, actions, SettingsField.NAME, enabled = true,
            hint = stringResource(R.string.settings_profile_name_hint),
            keyboard = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
        )
    }
}

@Composable
private fun ConnectionSection(state: SettingsUiState, actions: SettingsActions) {
    val editable = !state.liveRestricted
    val srt = state.settings.srt
    var showPassphrase by rememberSaveable { mutableStateOf(false) }
    Section(R.string.settings_section_srt) {
        Choice(
            label = R.string.settings_mode,
            options = SrtMode.entries,
            selected = srt.mode,
            optionLabel = { stringResource(srtModeLabel(it)) },
            onSelect = actions::setMode,
            enabled = editable,
            hint = stringResource(srtModeHint(srt.mode)),
        )
        DraftField(
            state, actions, SettingsField.HOST, editable,
            label = stringResource(if (srt.mode == SrtMode.LISTENER) R.string.settings_host_optional else R.string.settings_host),
            hint = stringResource(if (srt.mode == SrtMode.LISTENER) R.string.settings_host_hint_listener else R.string.settings_host_hint),
            keyboard = KeyboardOptions(keyboardType = KeyboardType.Uri, capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false),
        )
        DraftField(
            state, actions, SettingsField.PORT, editable,
            hint = stringResource(R.string.settings_port_hint, SettingsLimits.PORT_RANGE.first, SettingsLimits.PORT_RANGE.last),
            keyboard = NumberKeyboard,
        )
        DraftField(
            state, actions, SettingsField.STREAM_ID, editable,
            hint = stringResource(R.string.settings_stream_id_hint),
            keyboard = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false),
        )
        DraftField(
            state, actions, SettingsField.PASSPHRASE, editable,
            hint = stringResource(R.string.settings_passphrase_hint),
            keyboard = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
            visualTransformation = if (showPassphrase) VisualTransformation.None else PasswordVisualTransformation(),
            trailing = {
                IconButton(onClick = { showPassphrase = !showPassphrase }) {
                    Icon(
                        if (showPassphrase) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                        contentDescription = stringResource(if (showPassphrase) R.string.action_hide_passphrase else R.string.action_show_passphrase),
                    )
                }
            },
        )
        val encrypted = state.draft.passphrase.isNotEmpty()
        Choice(
            label = R.string.settings_key_length,
            options = SrtKeyLength.entries,
            selected = srt.keyLength,
            optionLabel = { stringResource(keyLengthLabel(it)) },
            onSelect = actions::setKeyLength,
            enabled = editable && encrypted,
            hint = if (encrypted) null else stringResource(R.string.settings_key_length_disabled),
        )
        DraftField(
            state, actions, SettingsField.LATENCY, editable,
            hint = stringResource(R.string.settings_latency_hint, SettingsLimits.LATENCY_MS_RANGE.first, SettingsLimits.LATENCY_MS_RANGE.last),
            keyboard = NumberKeyboard,
            suffix = stringResource(R.string.unit_ms),
        )
        DraftField(
            state, actions, SettingsField.MAX_BANDWIDTH, editable,
            hint = stringResource(R.string.settings_max_bandwidth_hint),
            keyboard = DecimalKeyboard,
        )
        Choice(
            label = R.string.settings_max_bandwidth_unit,
            options = BandwidthUnit.entries,
            selected = state.draft.bandwidthUnit,
            optionLabel = { stringResource(if (it == BandwidthUnit.MBPS) R.string.unit_mbps else R.string.unit_kbps) },
            onSelect = actions::onBandwidthUnitChange,
            enabled = editable,
        )
    }
}

@Composable
private fun VideoSection(state: SettingsUiState, actions: SettingsActions) {
    val editable = !state.liveRestricted
    val video = state.settings.video
    val support = state.modeSupport
    Section(R.string.settings_section_video) {
        SwitchRow(R.string.settings_audio_only, R.string.settings_audio_only_hint, state.settings.audioOnly, actions::setAudioOnly, editable)
        val codecs = state.videoCodecs
        Choice(
            label = R.string.settings_codec,
            options = VideoCodec.entries,
            selected = video.codec,
            optionLabel = { stringResource(videoCodecLabel(it)) },
            onSelect = actions::setVideoCodec,
            enabled = editable,
            optionEnabled = { codecs == null || it in codecs },
            hint = when {
                codecs != null && VideoCodec.H265 !in codecs -> stringResource(R.string.settings_codec_no_hevc)
                video.codec == VideoCodec.H265 -> stringResource(R.string.settings_codec_hevc_hint)
                else -> stringResource(R.string.settings_codec_hint)
            },
            error = stringResource(R.string.settings_codec_no_hevc).takeIf { codecs != null && video.codec !in codecs },
        )
        val currentSupported = support?.isSupported(video.resolution, video.fps) != false
        val onlyLens = support?.onlyLens(video.resolution, video.fps)
        val modeHint = when {
            !currentSupported -> stringResource(R.string.settings_mode_unsupported, stringResource(resolutionLabel(video.resolution)), video.fps)
            onlyLens != null -> stringResource(R.string.settings_mode_one_lens, stringResource(lensLabel(onlyLens)))
            support == null -> null
            else -> stringResource(R.string.settings_mode_greyed_hint)
        }
        Choice(
            label = R.string.settings_resolution,
            options = Resolution.entries,
            selected = video.resolution,
            optionLabel = { stringResource(resolutionLabel(it)) },
            onSelect = actions::setResolution,
            enabled = editable,
            optionEnabled = { support?.isSupported(it, video.fps) != false },
        )
        Choice(
            label = R.string.settings_fps,
            options = VideoSettings.FPS_OPTIONS,
            selected = video.fps,
            optionLabel = { stringResource(R.string.settings_fps_value, it) },
            onSelect = actions::setFps,
            enabled = editable,
            optionEnabled = { support?.isSupported(video.resolution, it) != false },
            hint = modeHint,
            error = errorText(state, SettingsField.FPS) ?: modeHint.takeIf { !currentSupported },
        )
        DraftField(
            state, actions, SettingsField.VIDEO_BITRATE, editable,
            hint = stringResource(R.string.settings_video_bitrate_hint, VideoSettings.MIN_BITRATE_BPS / 1000, VideoSettings.MAX_BITRATE_BPS / 1000),
            keyboard = NumberKeyboard,
            suffix = stringResource(R.string.unit_kbps),
        )
        SwitchRow(R.string.settings_adaptive_bitrate, R.string.settings_adaptive_bitrate_hint, state.settings.adaptiveBitrate, actions::setAdaptiveBitrate, editable)
        DraftField(
            state, actions, SettingsField.KEYFRAME_INTERVAL, editable,
            hint = stringResource(
                R.string.settings_keyframe_interval_hint,
                SettingsLimits.KEYFRAME_INTERVAL_SEC_RANGE.first,
                SettingsLimits.KEYFRAME_INTERVAL_SEC_RANGE.last,
            ),
            keyboard = NumberKeyboard,
            suffix = stringResource(R.string.unit_seconds),
        )
    }
}

@Composable
private fun AudioSection(state: SettingsUiState, actions: SettingsActions, onSelectAudioInput: (AudioInput) -> Unit) {
    val editable = !state.liveRestricted
    val audio = state.settings.audio
    Section(R.string.settings_section_audio) {
        Column {
            FieldLabel(R.string.settings_audio_input, enabled = true)
            if (state.liveRestricted) Hint(stringResource(R.string.settings_applies_now))
            for (input in AudioInput.entries) {
                val connected = input in state.connectedInputs
                RadioRow(
                    title = stringResource(audioInputLabel(input)),
                    subtitle = stringResource(
                        when {
                            connected -> R.string.audio_input_connected
                            input == AudioInput.BUILT_IN -> R.string.audio_input_unavailable
                            else -> R.string.audio_input_not_connected
                        },
                    ),
                    selected = audio.input == input,
                    onSelect = { onSelectAudioInput(input) },
                )
            }
            Hint(stringResource(R.string.settings_audio_input_hint))
        }
        EffectSwitch(R.string.settings_noise_suppression, R.string.settings_noise_suppression_hint, audio.noiseSuppression, state.effects.noiseSuppression, actions::setNoiseSuppression)
        EffectSwitch(R.string.settings_echo_cancellation, R.string.settings_echo_cancellation_hint, audio.echoCancellation, state.effects.echoCancellation, actions::setEchoCancellation)
        EffectSwitch(R.string.settings_auto_gain, R.string.settings_auto_gain_hint, audio.autoGainControl, state.effects.autoGainControl, actions::setAutoGainControl)
        Choice(
            label = R.string.settings_sample_rate,
            options = (AudioSettings.SAMPLE_RATES + audio.sampleRate).distinct().sorted(),
            selected = audio.sampleRate,
            optionLabel = { stringResource(R.string.settings_sample_rate_value, it) },
            onSelect = actions::setSampleRate,
            enabled = editable,
            error = errorText(state, SettingsField.SAMPLE_RATE),
        )
        Choice(
            label = R.string.settings_channels,
            options = (SettingsLimits.CHANNEL_COUNTS + audio.channelCount).distinct().sorted(),
            selected = audio.channelCount,
            optionLabel = {
                when (it) {
                    1 -> stringResource(R.string.settings_channels_mono)
                    2 -> stringResource(R.string.settings_channels_stereo)
                    else -> stringResource(R.string.settings_channels_other, it)
                }
            },
            onSelect = actions::setChannelCount,
            enabled = editable,
            error = errorText(state, SettingsField.CHANNELS),
        )
        Choice(
            label = R.string.settings_audio_bitrate,
            options = (AUDIO_BITRATE_CHOICES_BPS + audio.bitrateBps).distinct().sorted(),
            selected = audio.bitrateBps,
            optionLabel = { stringResource(R.string.settings_audio_bitrate_value, it / 1000) },
            onSelect = actions::setAudioBitrate,
            enabled = editable,
            error = errorText(state, SettingsField.AUDIO_BITRATE),
        )
    }
}

@Composable
private fun GeneralSection(state: SettingsUiState, actions: SettingsActions) {
    val editable = !state.liveRestricted
    Section(R.string.settings_section_general) {
        SwitchRow(R.string.settings_record_locally, R.string.settings_record_locally_hint, state.settings.recordLocally, actions::setRecordLocally, editable)
        Choice(
            label = R.string.settings_orientation,
            options = OrientationLock.entries,
            selected = state.settings.orientationLock,
            optionLabel = { stringResource(orientationLockLabel(it)) },
            onSelect = actions::setOrientationLock,
            enabled = editable,
            hint = stringResource(R.string.settings_orientation_hint),
        )
    }
}

// Building blocks

private val NumberKeyboard = KeyboardOptions(keyboardType = KeyboardType.Number)
private val DecimalKeyboard = KeyboardOptions(keyboardType = KeyboardType.Decimal)

@Composable
private fun errorText(state: SettingsUiState, field: SettingsField): String? = when (val error = state.errors[field]) {
    null -> null
    FieldError.NotANumber -> stringResource(R.string.problem_not_a_number)
    FieldError.NameBlank -> stringResource(R.string.problem_name_blank)
    FieldError.NameTaken -> stringResource(R.string.problem_name_taken)
    is FieldError.Invalid -> problemMessage(error.problem).resolve()
}

@Composable
private fun Section(title: Int, content: @Composable () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainerLow, shape = RoundedCornerShape(20.dp)) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text(stringResource(title), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
            content()
        }
    }
}

@Composable
private fun FieldLabel(label: Int, enabled: Boolean) {
    Text(
        stringResource(label),
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabled) 1f else 0.5f),
    )
}

@Composable
private fun Hint(text: String, error: Boolean = false) {
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** A text input bound to the draft. Its error replaces the hint; nothing invalid is stored. */
@Composable
private fun DraftField(
    state: SettingsUiState,
    actions: SettingsActions,
    field: SettingsField,
    enabled: Boolean,
    hint: String,
    keyboard: KeyboardOptions,
    label: String = stringResource(fieldLabel(field)),
    suffix: String? = null,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    trailing: (@Composable () -> Unit)? = null,
) {
    val error = errorText(state, field)
    OutlinedTextField(
        value = state.draft.text(field).orEmpty(),
        onValueChange = { actions.onTextChange(field, it) },
        label = { Text(label) },
        supportingText = { Text(error ?: hint) },
        isError = error != null,
        enabled = enabled,
        singleLine = true,
        keyboardOptions = keyboard,
        visualTransformation = visualTransformation,
        trailingIcon = trailing,
        suffix = suffix?.let { { Text(it) } },
        modifier = Modifier.fillMaxWidth(),
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun <T> Choice(
    label: Int,
    options: List<T>,
    selected: T,
    optionLabel: @Composable (T) -> String,
    onSelect: (T) -> Unit,
    enabled: Boolean,
    optionEnabled: (T) -> Boolean = { true },
    hint: String? = null,
    error: String? = null,
) {
    Column {
        FieldLabel(label, enabled)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (option in options) {
                FilterChip(
                    selected = option == selected,
                    onClick = { if (option != selected) onSelect(option) },
                    label = { Text(optionLabel(option)) },
                    enabled = enabled && (optionEnabled(option) || option == selected),
                    modifier = Modifier.heightIn(min = 48.dp),
                )
            }
        }
        if (error != null) Hint(error, error = true) else if (hint != null) Hint(hint)
    }
}

@Composable
private fun SwitchRow(title: Int, subtitle: Int, checked: Boolean, onChange: (Boolean) -> Unit, enabled: Boolean) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                stringResource(title),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabled) 1f else 0.5f),
            )
            Hint(stringResource(subtitle))
        }
        Switch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}

/** An audio effect: changeable during a stream, disabled with the reason when the device lacks it. */
@Composable
private fun EffectSwitch(title: Int, subtitle: Int, checked: Boolean, available: Boolean, onChange: (Boolean) -> Unit) {
    SwitchRow(
        title = title,
        subtitle = if (available) subtitle else R.string.settings_effect_unavailable,
        checked = checked && available,
        onChange = onChange,
        enabled = available,
    )
}

@Composable
private fun RadioRow(title: String, subtitle: String, selected: Boolean, onSelect: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onSelect),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        RadioButton(selected = selected, onClick = null)
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Hint(subtitle)
        }
    }
}
