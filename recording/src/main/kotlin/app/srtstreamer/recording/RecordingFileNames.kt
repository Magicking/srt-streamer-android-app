package app.srtstreamer.recording

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal object RecordingFileNames {
    const val VIDEO_EXTENSION = ".mp4"
    const val AUDIO_EXTENSION = ".m4a"

    private val FORMAT = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss", Locale.US)

    /** For example `SRT_20261212_174501.mp4`, or `.m4a` for an audio-only recording. */
    fun create(epochMillis: Long, zone: ZoneId, audioOnly: Boolean): String {
        val stamp = FORMAT.format(Instant.ofEpochMilli(epochMillis).atZone(zone))
        return "SRT_$stamp" + if (audioOnly) AUDIO_EXTENSION else VIDEO_EXTENSION
    }

    /** `name.ext` becomes `name_2.ext`; used when a file of that name already exists. */
    fun withSuffix(fileName: String, n: Int): String {
        val dot = fileName.lastIndexOf('.')
        return if (dot <= 0) "${fileName}_$n" else fileName.substring(0, dot) + "_$n" + fileName.substring(dot)
    }
}
