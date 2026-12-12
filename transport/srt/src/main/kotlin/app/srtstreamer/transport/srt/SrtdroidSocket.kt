package app.srtstreamer.transport.srt

import io.github.thibaultbee.srtdroid.core.enums.KMState
import io.github.thibaultbee.srtdroid.core.enums.SockOpt
import io.github.thibaultbee.srtdroid.core.enums.Transtype
import io.github.thibaultbee.srtdroid.core.models.SrtError
import io.github.thibaultbee.srtdroid.core.models.SrtSocket
import io.github.thibaultbee.srtdroid.core.models.rejectreason.InternalRejectReason
import io.github.thibaultbee.srtdroid.core.models.rejectreason.PredefinedRejectReason
import io.github.thibaultbee.srtdroid.core.models.rejectreason.UserDefinedRejectReason
import java.net.InetSocketAddress
import java.nio.ByteBuffer

/**
 * [SrtSocketSeam] over srtdroid's blocking core socket. The only file that touches srtdroid, and
 * therefore the only one that needs the native library.
 *
 * libsrt keeps its last error per thread, so each failure is captured in the same call that
 * failed, before the thread can be reused for anything else.
 */
internal class SrtdroidSocket(private val socket: SrtSocket = SrtSocket()) : SrtSocketSeam {
    private val closeLock = Any()
    private var closed = false

    /** Direct buffer for the JNI send path, which avoids copying the caller's whole array. */
    private var sendBuffer: ByteBuffer? = null

    override fun configure(options: List<SrtOption>) {
        for (option in options) {
            guarded(SrtPhase.CONFIGURE, detail = option.key.name) {
                val value = if (option.key == SrtOptionKey.TRANSTYPE) Transtype.LIVE else option.value
                socket.setSockFlag(SockOpt.valueOf(option.key.name), value)
            }
        }
    }

    override fun connect(remote: InetSocketAddress) =
        guarded(SrtPhase.CONNECT) { socket.connect(remote) }

    override fun bindAndListen(local: InetSocketAddress) = guarded(SrtPhase.BIND) {
        socket.bind(local)
        socket.listen(1)
    }

    override fun accept(): SrtSocketSeam =
        guarded(SrtPhase.ACCEPT) { SrtdroidSocket(socket.accept().first) }

    override fun rendezvous(local: InetSocketAddress, remote: InetSocketAddress) =
        guarded(SrtPhase.CONNECT) { socket.rendezVous(local, remote) }

    override fun keyExchangeFailed(): Boolean = try {
        when (socket.getSockFlag(SockOpt.SNDKMSTATE)) {
            KMState.KM_S_BADSECRET, KMState.KM_S_NOSECRET -> true
            else -> false
        }
    } catch (_: Throwable) {
        false
    }

    override fun send(data: ByteArray, offset: Int, length: Int) = guarded(SrtPhase.SEND) {
        val buffer = sendBuffer?.takeIf { it.capacity() >= length }
            ?: ByteBuffer.allocateDirect(maxOf(length, SEND_BUFFER_BYTES)).also { sendBuffer = it }
        buffer.clear()
        buffer.put(data, offset, length)
        buffer.flip()
        socket.send(buffer)
        Unit
    }

    override fun stats(): RawSrtStats? = synchronized(closeLock) {
        // The native call does not report failure, so never run it against a closed socket.
        if (closed) return null
        val s = try {
            socket.bstats(true)
        } catch (_: Throwable) {
            return null
        }
        RawSrtStats(
            msRtt = s.msRTT,
            pktSentTotal = s.pktSentTotal,
            pktSndLossTotal = s.pktSndLossTotal,
            pktRetransTotal = s.pktRetransTotal,
            pktSndDropTotal = s.pktSndDropTotal,
            byteSentTotal = s.byteSentTotal,
            mbpsSendRate = s.mbpsSendRate,
            mbpsBandwidth = s.mbpsBandwidth,
            msSndBuf = s.msSndBuf,
        )
    }

    override fun close() {
        synchronized(closeLock) {
            if (closed) return
            closed = true
            try {
                socket.close()
            } catch (_: Throwable) {
                // Already closed by libsrt (broken link): nothing left to release.
            }
        }
    }

    private inline fun <T> guarded(phase: SrtPhase, detail: String? = null, block: () -> T): T =
        try {
            block()
        } catch (e: Exception) {
            val message = listOfNotNull(detail, e.message).joinToString(": ")
            throw SrtSocketException(
                SrtFailure(
                    phase = phase,
                    code = lastErrorCode(),
                    rejectReason = if (phase == SrtPhase.CONNECT) rejectReason() else SrtRejectReason.UNKNOWN,
                    message = message.ifEmpty { null },
                ),
                e,
            )
        }

    /** srtdroid's enum lacks some libsrt codes (EBINDCONFLICT), in which case the lookup throws. */
    private fun lastErrorCode(): SrtErrorCode = try {
        SrtErrorCode.fromName(SrtError.lastError.name)
    } catch (_: Throwable) {
        SrtErrorCode.UNKNOWN
    }

    /** srtdroid indexes its enum by the raw code and throws on codes newer than the enum. */
    private fun rejectReason(): SrtRejectReason = try {
        when (val reason = socket.rejectReason) {
            is InternalRejectReason -> SrtRejectReason.fromName(reason.code.name)
            is PredefinedRejectReason -> SrtRejectReason.PREDEFINED
            is UserDefinedRejectReason -> SrtRejectReason.USERDEFINED
        }
    } catch (_: Throwable) {
        SrtRejectReason.UNKNOWN
    }

    private companion object {
        const val SEND_BUFFER_BYTES = 1316
    }
}
