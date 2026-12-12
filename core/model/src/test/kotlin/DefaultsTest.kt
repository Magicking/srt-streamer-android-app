import app.srtstreamer.core.model.AppSettings
import app.srtstreamer.core.model.StreamState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class DefaultsTest {
    @Test
    fun `defaults match the product brief`() {
        val s = AppSettings()
        assertEquals(2, s.video.keyframeIntervalSec)
        assertEquals(128_000, s.audio.bitrateBps)
        assertEquals(120, s.srt.latencyMs)
    }

    @Test
    fun `idle is not active`() {
        assertFalse(StreamState.Idle.isActive)
    }
}
