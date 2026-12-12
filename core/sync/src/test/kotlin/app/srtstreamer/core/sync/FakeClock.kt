package app.srtstreamer.core.sync

import app.srtstreamer.core.model.Clock

class FakeClock(var ns: Long = 0L) : Clock {
    override fun nanoTime(): Long = ns
}
