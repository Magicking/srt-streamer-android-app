package app.srtstreamer.recording

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import app.srtstreamer.core.model.VideoCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer

/**
 * Where recordings go:
 * - API 29+: shared storage through MediaStore, no permission needed. Video in
 *   `Movies/SrtStreamer/`; audio-only as `.m4a` in `Recordings/SrtStreamer/` (API 31+) or
 *   `Music/SrtStreamer/` (API 29 and 30).
 * - API 26 to 28: the app-specific external directory (`Android/data/<package>/files/Movies` or
 *   `.../Music`), because the public directories would need WRITE_EXTERNAL_STORAGE there.
 */
internal class AndroidRecordingTargetFactory(private val context: Context) : RecordingTargetFactory {
    override fun open(fileName: String, audioOnly: Boolean): RecordingTarget =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStoreTarget.open(context.contentResolver, fileName, audioOnly)
        } else {
            FileTarget.open(context, fileName, audioOnly)
        }

    companion object {
        const val SUBDIRECTORY = "SrtStreamer"
        const val MIME_VIDEO = "video/mp4"
        const val MIME_AUDIO = "audio/mp4"
    }
}

/** The MediaMuxer half, shared by both storage strategies. */
internal abstract class MuxerTarget(private val muxer: MediaMuxer) : RecordingTarget {
    private val bufferInfo = MediaCodec.BufferInfo()
    private var started = false
    private var hasVideo = false

    override fun addVideoTrack(codec: VideoCodec, csd: List<ByteArray>, width: Int, height: Int): Int {
        val mime = if (codec == VideoCodec.H265) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
        val format = MediaFormat.createVideoFormat(mime, width, height)
        csd.forEachIndexed { i, data -> format.setByteBuffer("csd-$i", ByteBuffer.wrap(data)) }
        hasVideo = true
        return muxer.addTrack(format)
    }

    override fun addAudioTrack(audioSpecificConfig: ByteArray, sampleRate: Int, channelCount: Int): Int {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channelCount)
        format.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
        format.setByteBuffer("csd-0", ByteBuffer.wrap(audioSpecificConfig))
        return muxer.addTrack(format)
    }

    override fun start(rotationDegrees: Int) {
        if (hasVideo) muxer.setOrientationHint(rotationDegrees)
        muxer.start()
        started = true
    }

    override fun writeSample(trackIndex: Int, data: ByteArray, ptsUs: Long, keyFrame: Boolean) {
        bufferInfo.set(0, data.size, ptsUs, if (keyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
        muxer.writeSampleData(trackIndex, ByteBuffer.wrap(data), bufferInfo)
    }

    final override fun close(keep: Boolean) {
        var error: Throwable? = null
        if (started) {
            try {
                muxer.stop() // writes the moov box; throws if the file cannot be completed
            } catch (t: Throwable) {
                error = t
            }
        }
        try {
            muxer.release()
        } catch (_: Throwable) {
        }
        val publish = keep && error == null
        try {
            finalizeOutput(publish)
        } catch (t: Throwable) {
            if (publish) {
                error = t
                try {
                    finalizeOutput(false)
                } catch (_: Throwable) {
                }
            }
        }
        if (keep && error != null) throw IOException("Could not finalize the recording: ${error.message}", error)
    }

    /** Closes the file and either publishes it or removes it. Runs after the muxer is released. */
    protected abstract fun finalizeOutput(publish: Boolean)
}

@RequiresApi(Build.VERSION_CODES.Q)
internal class MediaStoreTarget private constructor(
    private val resolver: ContentResolver,
    private val uri: Uri,
    private val pfd: ParcelFileDescriptor,
    muxer: MediaMuxer,
    override val displayName: String,
) : MuxerTarget(muxer) {
    private var closed = false

    override fun freeSpaceBytes(): Long? = try {
        @Suppress("DEPRECATION")
        StatFs(Environment.getExternalStorageDirectory().path).availableBytes
    } catch (_: Throwable) {
        null
    }

    override fun finalizeOutput(publish: Boolean) {
        if (!closed) {
            closed = true
            try {
                pfd.close()
            } catch (_: Throwable) {
            }
        }
        if (publish) {
            val values = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            if (resolver.update(uri, values, null, null) < 1) throw IOException("Recording entry disappeared")
        } else {
            resolver.delete(uri, null, null)
        }
    }

    companion object {
        fun open(resolver: ContentResolver, fileName: String, audioOnly: Boolean): MediaStoreTarget {
            val volume = MediaStore.VOLUME_EXTERNAL_PRIMARY
            val collection: Uri
            val directory: String
            val mime: String
            if (audioOnly) {
                collection = MediaStore.Audio.Media.getContentUri(volume)
                directory = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    Environment.DIRECTORY_RECORDINGS
                } else {
                    Environment.DIRECTORY_MUSIC
                }
                mime = AndroidRecordingTargetFactory.MIME_AUDIO
            } else {
                collection = MediaStore.Video.Media.getContentUri(volume)
                directory = Environment.DIRECTORY_MOVIES
                mime = AndroidRecordingTargetFactory.MIME_VIDEO
            }
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, directory + "/" + AndroidRecordingTargetFactory.SUBDIRECTORY)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = resolver.insert(collection, values) ?: throw IOException("Could not create the recording file")
            var pfd: ParcelFileDescriptor? = null
            try {
                // MediaMuxer seeks back to patch box sizes, so the descriptor must be read-write.
                pfd = resolver.openFileDescriptor(uri, "rw") ?: throw IOException("Could not open the recording file")
                val muxer = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                return MediaStoreTarget(resolver, uri, pfd, muxer, queryDisplayName(resolver, uri) ?: fileName)
            } catch (t: Throwable) {
                try {
                    pfd?.close()
                } catch (_: Throwable) {
                }
                try {
                    resolver.delete(uri, null, null)
                } catch (_: Throwable) {
                }
                throw t
            }
        }

        /** MediaStore renames on collision (`name (1).mp4`), so read back what it chose. */
        private fun queryDisplayName(resolver: ContentResolver, uri: Uri): String? = try {
            resolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        } catch (_: Throwable) {
            null
        }
    }
}

/** API 26 to 28: a plain file in the app-specific external directory. */
internal class FileTarget private constructor(private val file: File, muxer: MediaMuxer) : MuxerTarget(muxer) {
    override val displayName: String get() = file.name

    override fun freeSpaceBytes(): Long? = try {
        file.parentFile?.usableSpace
    } catch (_: Throwable) {
        null
    }

    override fun finalizeOutput(publish: Boolean) {
        if (!publish) file.delete()
    }

    companion object {
        fun open(context: Context, fileName: String, audioOnly: Boolean): FileTarget {
            val type = if (audioOnly) Environment.DIRECTORY_MUSIC else Environment.DIRECTORY_MOVIES
            val dir = context.getExternalFilesDir(type) ?: throw IOException("External storage is not available")
            if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Could not create ${dir.path}")
            var file = File(dir, fileName)
            var n = 2
            while (file.exists()) file = File(dir, RecordingFileNames.withSuffix(fileName, n++))
            try {
                return FileTarget(file, MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4))
            } catch (t: Throwable) {
                file.delete()
                throw t
            }
        }
    }
}
