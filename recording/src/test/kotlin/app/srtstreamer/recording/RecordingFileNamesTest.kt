package app.srtstreamer.recording

import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import org.junit.Assert.assertEquals
import org.junit.Test

class RecordingFileNamesTest {
    private val millis = ZonedDateTime.of(2026, 12, 12, 17, 45, 1, 0, ZoneOffset.UTC).toInstant().toEpochMilli()

    @Test fun `video name carries the local timestamp`() {
        assertEquals("SRT_20261212_174501.mp4", RecordingFileNames.create(millis, ZoneOffset.UTC, audioOnly = false))
    }

    @Test fun `audio-only recordings are m4a`() {
        assertEquals("SRT_20261212_174501.m4a", RecordingFileNames.create(millis, ZoneOffset.UTC, audioOnly = true))
    }

    @Test fun `uses the given time zone`() {
        assertEquals(
            "SRT_20261213_024501.mp4",
            RecordingFileNames.create(millis, ZoneId.of("Asia/Tokyo"), audioOnly = false),
        )
    }

    @Test fun `fields are zero padded`() {
        val early = ZonedDateTime.of(2027, 1, 2, 3, 4, 5, 0, ZoneOffset.UTC).toInstant().toEpochMilli()
        assertEquals("SRT_20270102_030405.mp4", RecordingFileNames.create(early, ZoneOffset.UTC, audioOnly = false))
    }

    @Test fun `collision suffix goes before the extension`() {
        assertEquals("SRT_20261212_174501_2.mp4", RecordingFileNames.withSuffix("SRT_20261212_174501.mp4", 2))
        assertEquals("noext_3", RecordingFileNames.withSuffix("noext", 3))
    }
}
