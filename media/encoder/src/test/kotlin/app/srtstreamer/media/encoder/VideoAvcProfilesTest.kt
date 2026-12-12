package app.srtstreamer.media.encoder

import android.media.MediaCodecInfo.CodecProfileLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class VideoAvcProfilesTest {
    @Test
    fun constantsMirrorThePlatform() {
        assertEquals(CodecProfileLevel.AVCProfileBaseline, VideoAvcProfiles.PROFILE_BASELINE)
        assertEquals(CodecProfileLevel.AVCProfileMain, VideoAvcProfiles.PROFILE_MAIN)
        assertEquals(CodecProfileLevel.AVCProfileHigh, VideoAvcProfiles.PROFILE_HIGH)
        assertEquals(CodecProfileLevel.AVCLevel3, VideoAvcProfiles.LEVEL_3)
        assertEquals(CodecProfileLevel.AVCLevel31, VideoAvcProfiles.LEVEL_3_1)
        assertEquals(CodecProfileLevel.AVCLevel32, VideoAvcProfiles.LEVEL_3_2)
        assertEquals(CodecProfileLevel.AVCLevel4, VideoAvcProfiles.LEVEL_4)
        assertEquals(CodecProfileLevel.AVCLevel41, VideoAvcProfiles.LEVEL_4_1)
        assertEquals(CodecProfileLevel.AVCLevel42, VideoAvcProfiles.LEVEL_4_2)
        assertEquals(CodecProfileLevel.AVCLevel5, VideoAvcProfiles.LEVEL_5)
        assertEquals(CodecProfileLevel.AVCLevel51, VideoAvcProfiles.LEVEL_5_1)
        assertEquals(CodecProfileLevel.AVCLevel52, VideoAvcProfiles.LEVEL_5_2)
    }

    @Test
    fun highIsPreferredThenMainThenBaseline() {
        val all = listOf(CodecProfileLevel.AVCProfileBaseline, CodecProfileLevel.AVCProfileMain, CodecProfileLevel.AVCProfileHigh, CodecProfileLevel.AVCProfileConstrainedHigh)
        assertEquals(listOf(8, 2, 1), VideoAvcProfiles.preferenceOrder(all))
        assertEquals(listOf(2, 1), VideoAvcProfiles.preferenceOrder(listOf(1, 2)))
        assertEquals(listOf(1), VideoAvcProfiles.preferenceOrder(listOf(1, 1, CodecProfileLevel.AVCProfileConstrainedBaseline)))
        assertEquals(emptyList<Int>(), VideoAvcProfiles.preferenceOrder(emptyList()))
    }

    @Test
    fun levelsForTheAppsModes() {
        val high = VideoAvcProfiles.PROFILE_HIGH
        assertEquals(VideoAvcProfiles.LEVEL_3_1, VideoAvcProfiles.requiredLevel(1280, 720, 30, 4_000_000, high))
        assertEquals(VideoAvcProfiles.LEVEL_3_2, VideoAvcProfiles.requiredLevel(1280, 720, 60, 6_000_000, high))
        assertEquals(VideoAvcProfiles.LEVEL_4, VideoAvcProfiles.requiredLevel(1920, 1080, 30, 8_000_000, high))
        assertEquals(VideoAvcProfiles.LEVEL_4_2, VideoAvcProfiles.requiredLevel(1920, 1080, 60, 12_000_000, high))
        assertEquals(VideoAvcProfiles.LEVEL_5_1, VideoAvcProfiles.requiredLevel(3840, 2160, 30, 20_000_000, high))
        assertEquals(VideoAvcProfiles.LEVEL_5_2, VideoAvcProfiles.requiredLevel(3840, 2160, 60, 40_000_000, high))
    }

    @Test
    fun portraitNeedsTheSameLevelAsLandscape() {
        val main = VideoAvcProfiles.PROFILE_MAIN
        assertEquals(
            VideoAvcProfiles.requiredLevel(1920, 1080, 30, 8_000_000, main),
            VideoAvcProfiles.requiredLevel(1080, 1920, 30, 8_000_000, main),
        )
    }

    @Test
    fun bitrateCanRaiseTheLevel() {
        // 1080p30 fits level 4 up to 20 Mbit/s on Main and 25 Mbit/s on High.
        assertEquals(VideoAvcProfiles.LEVEL_4, VideoAvcProfiles.requiredLevel(1920, 1080, 30, 20_000_000, VideoAvcProfiles.PROFILE_MAIN))
        assertEquals(VideoAvcProfiles.LEVEL_4_1, VideoAvcProfiles.requiredLevel(1920, 1080, 30, 24_000_000, VideoAvcProfiles.PROFILE_MAIN))
        assertEquals(VideoAvcProfiles.LEVEL_4, VideoAvcProfiles.requiredLevel(1920, 1080, 30, 24_000_000, VideoAvcProfiles.PROFILE_HIGH))
    }

    @Test
    fun beyondTheTableTheTopLevelIsUsed() {
        assertEquals(VideoAvcProfiles.LEVEL_5_2, VideoAvcProfiles.requiredLevel(7680, 4320, 60, 40_000_000, VideoAvcProfiles.PROFILE_HIGH))
    }

    @Test
    fun requestedLevelIsCappedAtWhatTheCodecLists() {
        assertEquals(VideoAvcProfiles.LEVEL_4, VideoAvcProfiles.levelToRequest(VideoAvcProfiles.LEVEL_4, VideoAvcProfiles.LEVEL_5_1))
        assertEquals(VideoAvcProfiles.LEVEL_4, VideoAvcProfiles.levelToRequest(VideoAvcProfiles.LEVEL_5_1, VideoAvcProfiles.LEVEL_4))
        assertEquals(VideoAvcProfiles.LEVEL_4_2, VideoAvcProfiles.levelToRequest(VideoAvcProfiles.LEVEL_4_2, 0))
    }

    private fun assertMaps(matrix: FloatArray, x: Float, y: Float, expectedX: Float, expectedY: Float) {
        val (ax, ay) = VideoRotationMath.transform(matrix, x, y)
        assertEquals(expectedX, ax, 1e-6f)
        assertEquals(expectedY, ay, 1e-6f)
    }

    @Test
    fun noRotationIsTheIdentity() {
        val m = VideoRotationMath.positionMatrix(0, mirror = false)
        assertMaps(m, 0.3f, -0.7f, 0.3f, -0.7f)
    }

    @Test
    fun quarterTurnsMoveTheTopClockwise() {
        // Clip space: +y is the top of the picture, +x its right.
        assertMaps(VideoRotationMath.positionMatrix(90, mirror = false), 0f, 1f, 1f, 0f)
        assertMaps(VideoRotationMath.positionMatrix(180, mirror = false), 0f, 1f, 0f, -1f)
        assertMaps(VideoRotationMath.positionMatrix(270, mirror = false), 0f, 1f, -1f, 0f)
        assertMaps(VideoRotationMath.positionMatrix(90, mirror = false), 1f, 0f, 0f, -1f)
    }

    @Test
    fun mirrorFlipsHorizontallyAfterRotating() {
        assertMaps(VideoRotationMath.positionMatrix(0, mirror = true), 1f, 0.5f, -1f, 0.5f)
        // Top goes to the right by the rotation, then to the left by the flip.
        assertMaps(VideoRotationMath.positionMatrix(90, mirror = true), 0f, 1f, -1f, 0f)
        // Right goes to the bottom; the flip leaves the vertical axis alone.
        assertMaps(VideoRotationMath.positionMatrix(90, mirror = true), 1f, 0f, 0f, -1f)
    }

    @Test
    fun fullScreenQuadStaysFullScreen() {
        for (rotation in listOf(0, 90, 180, 270)) {
            for (mirror in listOf(false, true)) {
                val m = VideoRotationMath.positionMatrix(rotation, mirror)
                val corners = listOf(-1f to -1f, 1f to -1f, -1f to 1f, 1f to 1f)
                    .map { VideoRotationMath.transform(m, it.first, it.second) }
                    .map { Math.round(it.first) to Math.round(it.second) }
                    .toSet()
                assertEquals(setOf(-1 to -1, 1 to -1, -1 to 1, 1 to 1), corners)
            }
        }
    }

    @Test
    fun oddAnglesAreRejected() {
        assertThrows(IllegalArgumentException::class.java) { VideoRotationMath.positionMatrix(45, mirror = false) }
        assertThrows(IllegalArgumentException::class.java) { VideoRotationMath.positionMatrix(360, mirror = false) }
    }
}
