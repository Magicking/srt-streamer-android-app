package app.srtstreamer.transport.srt

import app.srtstreamer.core.model.SrtSettings
import app.srtstreamer.core.model.SrtStats
import app.srtstreamer.core.model.StreamError
import app.srtstreamer.core.model.StreamTransport
import app.srtstreamer.core.model.TransportException
import app.srtstreamer.core.model.TransportState
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow

/** Fails with the scripted errors in order, then connects. A null entry hangs until cancelled. */
class FakeTransport(private val script: List<StreamError?> = emptyList()) : StreamTransport {
    override val connectionState = MutableStateFlow(TransportState.DISCONNECTED)
    var connectCalls = 0
        private set

    override suspend fun connect(settings: SrtSettings) {
        val step = connectCalls++
        connectionState.value = TransportState.CONNECTING
        if (step < script.size) {
            val error = script[step]
            try {
                if (error == null) awaitCancellation()
            } finally {
                connectionState.value = TransportState.DISCONNECTED
            }
            throw TransportException(error)
        }
        connectionState.value = TransportState.CONNECTED
    }

    override suspend fun send(packet: ByteArray, offset: Int, length: Int) = Unit

    override fun stats(): SrtStats? = null

    override suspend fun close() {
        connectionState.value = TransportState.DISCONNECTED
    }
}
