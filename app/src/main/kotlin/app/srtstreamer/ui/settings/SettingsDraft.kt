package app.srtstreamer.ui.settings

import app.srtstreamer.core.model.AppSettings
import app.srtstreamer.core.model.SettingsProblem
import app.srtstreamer.core.settings.SettingsValidator
import app.srtstreamer.ui.SettingsField
import app.srtstreamer.ui.problemField
import java.math.BigDecimal
import java.math.RoundingMode

enum class BandwidthUnit(val bitsPerSecond: Long) { KBPS(1_000), MBPS(1_000_000) }

/** Bits per second from user text in [unit]; decimals allowed. Null when not a number or too large. */
fun parseBandwidth(text: String, unit: BandwidthUnit): Long? {
    val number = text.trim().replace(',', '.').toBigDecimalOrNull() ?: return null
    val bps = number.multiply(BigDecimal(unit.bitsPerSecond)).setScale(0, RoundingMode.HALF_UP)
    return if (bps.abs() > BigDecimal(Long.MAX_VALUE)) null else bps.toLong()
}

/** The friendliest unit that shows [bps] without loss: Mbps for multiples of 0.1 Mbps, else kbps. */
fun bandwidthUnitFor(bps: Long): BandwidthUnit =
    if (bps == 0L || (bps >= 1_000_000 && bps % 100_000 == 0L)) BandwidthUnit.MBPS else BandwidthUnit.KBPS

fun bandwidthText(bps: Long, unit: BandwidthUnit): String =
    BigDecimal(bps).divide(BigDecimal(unit.bitsPerSecond)).stripTrailingZeros().let {
        if (it.scale() < 0) it.setScale(0) else it
    }.toPlainString()

/** Bits per second from whole or fractional kbps text. Null when not a number or outside Int. */
fun parseKbps(text: String): Int? {
    val bps = parseBandwidth(text, BandwidthUnit.KBPS) ?: return null
    return if (bps in Int.MIN_VALUE..Int.MAX_VALUE) bps.toInt() else null
}

fun kbpsText(bps: Int): String = bandwidthText(bps.toLong(), BandwidthUnit.KBPS)

/** The text inputs of the settings screen exactly as typed. [name] is the profile's name. */
data class TextDraft(
    val name: String,
    val host: String,
    val port: String,
    val streamId: String,
    val passphrase: String,
    val latencyMs: String,
    val maxBandwidth: String,
    val bandwidthUnit: BandwidthUnit,
    val videoBitrateKbps: String,
    val keyframeIntervalSec: String,
) {
    fun text(field: SettingsField): String? = when (field) {
        SettingsField.NAME -> name
        SettingsField.HOST -> host
        SettingsField.PORT -> port
        SettingsField.STREAM_ID -> streamId
        SettingsField.PASSPHRASE -> passphrase
        SettingsField.LATENCY -> latencyMs
        SettingsField.MAX_BANDWIDTH -> maxBandwidth
        SettingsField.VIDEO_BITRATE -> videoBitrateKbps
        SettingsField.KEYFRAME_INTERVAL -> keyframeIntervalSec
        SettingsField.FPS, SettingsField.AUDIO_BITRATE, SettingsField.SAMPLE_RATE, SettingsField.CHANNELS -> null
    }

    fun with(field: SettingsField, text: String): TextDraft = when (field) {
        SettingsField.NAME -> copy(name = text)
        SettingsField.HOST -> copy(host = text)
        SettingsField.PORT -> copy(port = text)
        SettingsField.STREAM_ID -> copy(streamId = text)
        SettingsField.PASSPHRASE -> copy(passphrase = text)
        SettingsField.LATENCY -> copy(latencyMs = text)
        SettingsField.MAX_BANDWIDTH -> copy(maxBandwidth = text)
        SettingsField.VIDEO_BITRATE -> copy(videoBitrateKbps = text)
        SettingsField.KEYFRAME_INTERVAL -> copy(keyframeIntervalSec = text)
        SettingsField.FPS, SettingsField.AUDIO_BITRATE, SettingsField.SAMPLE_RATE, SettingsField.CHANNELS -> this
    }

    companion object {
        val TEXT_FIELDS = SettingsField.entries.filter {
            it !in setOf(SettingsField.FPS, SettingsField.AUDIO_BITRATE, SettingsField.SAMPLE_RATE, SettingsField.CHANNELS)
        }

        fun from(settings: AppSettings, name: String = ""): TextDraft {
            val unit = bandwidthUnitFor(settings.srt.maxBandwidthBps)
            return TextDraft(
                name = name,
                host = settings.srt.host,
                port = settings.srt.port.toString(),
                streamId = settings.srt.streamId,
                passphrase = settings.srt.passphrase,
                latencyMs = settings.srt.latencyMs.toString(),
                maxBandwidth = bandwidthText(settings.srt.maxBandwidthBps, unit),
                bandwidthUnit = unit,
                videoBitrateKbps = kbpsText(settings.video.bitrateBps),
                keyframeIntervalSec = settings.video.keyframeIntervalSec.toString(),
            )
        }
    }
}

sealed interface FieldError {
    /** The text is empty or not a number. */
    data object NotANumber : FieldError
    data class Invalid(val problem: SettingsProblem) : FieldError

    /** The profile name is empty. */
    data object NameBlank : FieldError

    /** Another profile already has this name. */
    data object NameTaken : FieldError
}

data class DraftEvaluation(
    /** [base] with every draft field that is valid applied; fields in error keep the base value. */
    val candidate: AppSettings,
    val errors: Map<SettingsField, FieldError>,
    /** Text fields whose typed value is in error and differs from what is stored: edits that would be lost. */
    val unsaved: Set<SettingsField>,
)

/**
 * Checks [draft] against the stored settings [base]. Every problem [SettingsValidator] reports is
 * attached to its field, including problems of stored values that are not text fields. The
 * profile name is not part of the settings and is checked by the caller.
 */
fun evaluateDraft(draft: TextDraft, base: AppSettings): DraftEvaluation {
    val errors = LinkedHashMap<SettingsField, FieldError>()

    fun <T> parsed(field: SettingsField, value: T?, fallback: T): T {
        if (value == null) errors[field] = FieldError.NotANumber
        return value ?: fallback
    }

    val parsedSrt = base.srt.copy(
        host = draft.host.trim(),
        port = parsed(SettingsField.PORT, draft.port.trim().toIntOrNull(), base.srt.port),
        streamId = draft.streamId,
        passphrase = draft.passphrase,
        latencyMs = parsed(SettingsField.LATENCY, draft.latencyMs.trim().toIntOrNull(), base.srt.latencyMs),
        maxBandwidthBps = parsed(
            SettingsField.MAX_BANDWIDTH,
            parseBandwidth(draft.maxBandwidth, draft.bandwidthUnit),
            base.srt.maxBandwidthBps,
        ),
    )
    val parsedVideo = base.video.copy(
        bitrateBps = parsed(SettingsField.VIDEO_BITRATE, parseKbps(draft.videoBitrateKbps), base.video.bitrateBps),
        keyframeIntervalSec = parsed(
            SettingsField.KEYFRAME_INTERVAL,
            draft.keyframeIntervalSec.trim().toIntOrNull(),
            base.video.keyframeIntervalSec,
        ),
    )
    val full = base.copy(srt = parsedSrt, video = parsedVideo)

    for (problem in SettingsValidator.validate(full)) {
        errors.putIfAbsent(problemField(problem), FieldError.Invalid(problem))
    }

    fun <T> pick(field: SettingsField, typed: T, stored: T): T = if (field in errors) stored else typed

    val candidate = base.copy(
        srt = base.srt.copy(
            host = pick(SettingsField.HOST, parsedSrt.host, base.srt.host),
            port = pick(SettingsField.PORT, parsedSrt.port, base.srt.port),
            streamId = pick(SettingsField.STREAM_ID, parsedSrt.streamId, base.srt.streamId),
            passphrase = pick(SettingsField.PASSPHRASE, parsedSrt.passphrase, base.srt.passphrase),
            latencyMs = pick(SettingsField.LATENCY, parsedSrt.latencyMs, base.srt.latencyMs),
            maxBandwidthBps = pick(SettingsField.MAX_BANDWIDTH, parsedSrt.maxBandwidthBps, base.srt.maxBandwidthBps),
        ),
        video = base.video.copy(
            bitrateBps = pick(SettingsField.VIDEO_BITRATE, parsedVideo.bitrateBps, base.video.bitrateBps),
            keyframeIntervalSec = pick(
                SettingsField.KEYFRAME_INTERVAL,
                parsedVideo.keyframeIntervalSec,
                base.video.keyframeIntervalSec,
            ),
        ),
    )

    val stored = TextDraft.from(base)
    val unsaved = TextDraft.TEXT_FIELDS.filterTo(LinkedHashSet()) { field ->
        field in errors && draft.text(field)?.trim() != stored.text(field)?.trim()
    }
    return DraftEvaluation(candidate, errors, unsaved)
}
