package app.srtstreamer

import app.srtstreamer.core.model.AppSettings
import app.srtstreamer.core.model.Resolution
import app.srtstreamer.core.model.SettingsProblem
import app.srtstreamer.core.model.SrtMode
import app.srtstreamer.core.settings.SettingsValidator
import app.srtstreamer.fake.FakeStreamingEngine
import app.srtstreamer.media.camera.LensFacing
import app.srtstreamer.ui.SettingsField
import app.srtstreamer.ui.settings.BandwidthUnit
import app.srtstreamer.ui.settings.FieldError
import app.srtstreamer.ui.settings.ModeSupportTable
import app.srtstreamer.ui.settings.TextDraft
import app.srtstreamer.ui.settings.bandwidthText
import app.srtstreamer.ui.settings.bandwidthUnitFor
import app.srtstreamer.ui.settings.evaluateDraft
import app.srtstreamer.ui.settings.kbpsText
import app.srtstreamer.ui.settings.parseBandwidth
import app.srtstreamer.ui.settings.parseKbps
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UnitConversionTest {
    @Test
    fun bandwidthParsesInBothUnits() {
        assertEquals(2_500_000L, parseBandwidth("2.5", BandwidthUnit.MBPS))
        assertEquals(2_500_000L, parseBandwidth(" 2,5 ", BandwidthUnit.MBPS))
        assertEquals(800_000L, parseBandwidth("800", BandwidthUnit.KBPS))
        assertEquals(0L, parseBandwidth("0", BandwidthUnit.MBPS))
        assertEquals(1_500L, parseBandwidth("1.4996", BandwidthUnit.KBPS))
        assertEquals(-1_000_000L, parseBandwidth("-1", BandwidthUnit.MBPS))
    }

    @Test
    fun bandwidthRejectsTextEmptyAndOverflow() {
        assertNull(parseBandwidth("", BandwidthUnit.MBPS))
        assertNull(parseBandwidth("fast", BandwidthUnit.MBPS))
        assertNull(parseBandwidth("99999999999999999999", BandwidthUnit.MBPS))
    }

    @Test
    fun bandwidthIsShownInTheFriendliestLosslessUnit() {
        assertEquals(BandwidthUnit.MBPS, bandwidthUnitFor(0))
        assertEquals(BandwidthUnit.MBPS, bandwidthUnitFor(2_500_000))
        assertEquals(BandwidthUnit.KBPS, bandwidthUnitFor(2_550_000))
        assertEquals(BandwidthUnit.KBPS, bandwidthUnitFor(800_000))
        assertEquals("0", bandwidthText(0, BandwidthUnit.MBPS))
        assertEquals("2.5", bandwidthText(2_500_000, BandwidthUnit.MBPS))
        assertEquals("10", bandwidthText(10_000_000, BandwidthUnit.MBPS))
        assertEquals("2550", bandwidthText(2_550_000, BandwidthUnit.KBPS))
        assertEquals("0.5", bandwidthText(500, BandwidthUnit.KBPS))
    }

    @Test
    fun bandwidthRoundTrips() {
        for (bps in listOf(0L, 500L, 64_000L, 800_000L, 2_500_000L, 2_550_000L, 40_000_000L, 1_000_000_000L)) {
            val unit = bandwidthUnitFor(bps)
            assertEquals(bps, parseBandwidth(bandwidthText(bps, unit), unit))
        }
    }

    @Test
    fun bitrateInKbps() {
        assertEquals(4_000_000, parseKbps("4000"))
        assertEquals(4_500_500, parseKbps("4500.5"))
        assertNull(parseKbps("9999999999"))
        assertNull(parseKbps(""))
        assertEquals("4000", kbpsText(4_000_000))
        assertEquals("128", kbpsText(128_000))
    }
}

class SettingsDraftTest {
    private val base = validSettings

    @Test
    fun draftOfStoredSettingsIsCleanAndUnchanged() {
        val evaluation = evaluateDraft(TextDraft.from(base), base)
        assertEquals(base, evaluation.candidate)
        assertTrue(evaluation.errors.isEmpty())
        assertTrue(evaluation.unsaved.isEmpty())
    }

    @Test
    fun validEditsReachTheCandidate() {
        val draft = TextDraft.from(base).copy(
            host = "  10.1.2.3 ",
            port = "7001",
            streamId = "live/one",
            passphrase = "0123456789",
            latencyMs = "250",
            maxBandwidth = "6.5",
            bandwidthUnit = BandwidthUnit.MBPS,
            videoBitrateKbps = "2500",
            keyframeIntervalSec = "1",
        )
        val evaluation = evaluateDraft(draft, base)
        assertTrue(evaluation.errors.isEmpty())
        val srt = evaluation.candidate.srt
        assertEquals("10.1.2.3", srt.host)
        assertEquals(7001, srt.port)
        assertEquals("live/one", srt.streamId)
        assertEquals("0123456789", srt.passphrase)
        assertEquals(250, srt.latencyMs)
        assertEquals(6_500_000L, srt.maxBandwidthBps)
        assertEquals(2_500_000, evaluation.candidate.video.bitrateBps)
        assertEquals(1, evaluation.candidate.video.keyframeIntervalSec)
        assertTrue(SettingsValidator.validate(evaluation.candidate).isEmpty())
    }

    @Test
    fun eachInvalidFieldIsReportedAndKeepsItsStoredValue() {
        val draft = TextDraft.from(base).copy(
            host = "",
            port = "70000",
            streamId = "x".repeat(513),
            passphrase = "short",
            latencyMs = "5",
            maxBandwidth = "-1",
            videoBitrateKbps = "100",
            keyframeIntervalSec = "30",
        )
        val evaluation = evaluateDraft(draft, base)
        assertEquals(
            mapOf(
                SettingsField.HOST to FieldError.Invalid(SettingsProblem.HOST_EMPTY),
                SettingsField.PORT to FieldError.Invalid(SettingsProblem.PORT_OUT_OF_RANGE),
                SettingsField.PASSPHRASE to FieldError.Invalid(SettingsProblem.PASSPHRASE_LENGTH),
                SettingsField.STREAM_ID to FieldError.Invalid(SettingsProblem.STREAM_ID_TOO_LONG),
                SettingsField.LATENCY to FieldError.Invalid(SettingsProblem.LATENCY_OUT_OF_RANGE),
                SettingsField.MAX_BANDWIDTH to FieldError.Invalid(SettingsProblem.MAX_BANDWIDTH_NEGATIVE),
                SettingsField.VIDEO_BITRATE to FieldError.Invalid(SettingsProblem.VIDEO_BITRATE_OUT_OF_RANGE),
                SettingsField.KEYFRAME_INTERVAL to FieldError.Invalid(SettingsProblem.KEYFRAME_INTERVAL_OUT_OF_RANGE),
            ),
            evaluation.errors,
        )
        assertEquals(base, evaluation.candidate)
        assertEquals(evaluation.errors.keys, evaluation.unsaved)
    }

    @Test
    fun unparsableNumbersAreTheirOwnError() {
        val draft = TextDraft.from(base).copy(port = "", latencyMs = "12a", maxBandwidth = "", videoBitrateKbps = "x", keyframeIntervalSec = " ")
        val evaluation = evaluateDraft(draft, base)
        for (field in listOf(SettingsField.PORT, SettingsField.LATENCY, SettingsField.MAX_BANDWIDTH, SettingsField.VIDEO_BITRATE, SettingsField.KEYFRAME_INTERVAL)) {
            assertEquals(field.name, FieldError.NotANumber, evaluation.errors[field])
        }
        assertEquals(base, evaluation.candidate)
        assertEquals(5, evaluation.unsaved.size)
    }

    @Test
    fun validFieldsAreSavedNextToInvalidOnes() {
        val draft = TextDraft.from(base).copy(port = "99999", latencyMs = "300")
        val evaluation = evaluateDraft(draft, base)
        assertEquals(base.srt.port, evaluation.candidate.srt.port)
        assertEquals(300, evaluation.candidate.srt.latencyMs)
        assertEquals(setOf(SettingsField.PORT), evaluation.unsaved)
    }

    @Test
    fun hostIsRequiredExceptForListener() {
        val empty = TextDraft.from(base).copy(host = " ")
        assertEquals(FieldError.Invalid(SettingsProblem.HOST_EMPTY), evaluateDraft(empty, base).errors[SettingsField.HOST])

        val listener = base.copy(srt = base.srt.copy(mode = SrtMode.LISTENER))
        val evaluation = evaluateDraft(empty, listener)
        assertNull(evaluation.errors[SettingsField.HOST])
        assertEquals("", evaluation.candidate.srt.host)
    }

    @Test
    fun emptyHostOnAFreshInstallIsAnErrorButNotALostEdit() {
        val fresh = AppSettings()
        val evaluation = evaluateDraft(TextDraft.from(fresh), fresh)
        assertEquals(setOf(SettingsField.HOST), evaluation.errors.keys)
        assertTrue(evaluation.unsaved.isEmpty())
    }

    @Test
    fun passphraseLimitsAreInBytesAndEmptyMeansNone() {
        fun error(passphrase: String) = evaluateDraft(TextDraft.from(base).copy(passphrase = passphrase), base).errors[SettingsField.PASSPHRASE]
        assertNull(error(""))
        assertNull(error("a".repeat(10)))
        assertNull(error("a".repeat(79)))
        assertEquals(FieldError.Invalid(SettingsProblem.PASSPHRASE_LENGTH), error("a".repeat(9)))
        assertEquals(FieldError.Invalid(SettingsProblem.PASSPHRASE_LENGTH), error("a".repeat(80)))
        assertEquals(FieldError.Invalid(SettingsProblem.PASSPHRASE_LENGTH), error("é".repeat(40)))
    }

    @Test
    fun problemsOfStoredChoicesAreReportedOnTheirFields() {
        val odd = base.copy(video = base.video.copy(fps = 25), audio = base.audio.copy(sampleRate = 22_050, channelCount = 6, bitrateBps = 8_000))
        val evaluation = evaluateDraft(TextDraft.from(odd), odd)
        assertEquals(
            setOf(SettingsField.FPS, SettingsField.AUDIO_BITRATE, SettingsField.SAMPLE_RATE, SettingsField.CHANNELS),
            evaluation.errors.keys,
        )
        assertTrue(evaluation.unsaved.isEmpty())
        assertEquals(odd, evaluation.candidate)
    }

    @Test
    fun bandwidthUnitChangesTheValue() {
        val draft = TextDraft.from(base).copy(maxBandwidth = "1500", bandwidthUnit = BandwidthUnit.KBPS)
        assertEquals(1_500_000L, evaluateDraft(draft, base).candidate.srt.maxBandwidthBps)
        assertEquals(1_500_000_000L, evaluateDraft(draft.copy(bandwidthUnit = BandwidthUnit.MBPS), base).candidate.srt.maxBandwidthBps)
    }

    @Test
    fun draftTextAccessorsCoverEveryTextField() {
        val draft = TextDraft.from(base)
        for (field in TextDraft.TEXT_FIELDS) {
            assertEquals(field.name, "edited", draft.with(field, "edited").text(field))
        }
        assertEquals(8, TextDraft.TEXT_FIELDS.size)
        assertNull(draft.text(SettingsField.FPS))
        assertEquals(draft, draft.with(SettingsField.FPS, "x"))
    }
}

class ModeSupportTableTest {
    private val fourK = setOf(Resolution.UHD_4K to 24, Resolution.UHD_4K to 30, Resolution.UHD_4K to 60)

    @Test
    fun supportedWhenEitherLensCanDoIt() {
        val table = ModeSupportTable(
            mapOf(
                LensFacing.BACK to FakeStreamingEngine.fakeLens(LensFacing.BACK, unsupported = setOf(Resolution.UHD_4K to 60)),
                LensFacing.FRONT to FakeStreamingEngine.fakeLens(LensFacing.FRONT, unsupported = fourK),
            ),
        )
        assertTrue(table.isSupported(Resolution.FHD_1080, 60))
        assertNull(table.onlyLens(Resolution.FHD_1080, 60))
        assertTrue(table.isSupported(Resolution.UHD_4K, 30))
        assertEquals(LensFacing.BACK, table.onlyLens(Resolution.UHD_4K, 30))
        assertFalse(table.isSupported(Resolution.UHD_4K, 60))
        assertNull(table.onlyLens(Resolution.UHD_4K, 60))
    }

    @Test
    fun singleLensDeviceNeedsNoHint() {
        val table = ModeSupportTable(mapOf(LensFacing.BACK to FakeStreamingEngine.fakeLens(LensFacing.BACK, unsupported = fourK)))
        assertNull(table.onlyLens(Resolution.FHD_1080, 30))
        assertFalse(table.isSupported(Resolution.UHD_4K, 30))
    }

    @Test
    fun withoutLensDataNothingIsRuledOut() {
        assertTrue(ModeSupportTable(emptyMap()).isSupported(Resolution.UHD_4K, 60))
    }
}
