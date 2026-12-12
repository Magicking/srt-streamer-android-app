package app.srtstreamer.transport.srt

import app.srtstreamer.core.model.StreamError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SrtErrorMappingTest {
    private fun map(
        phase: SrtPhase,
        code: SrtErrorCode = SrtErrorCode.UNKNOWN,
        reject: SrtRejectReason = SrtRejectReason.UNKNOWN,
        message: String? = null,
    ) = mapSrtFailure(SrtFailure(phase, code, reject, message), "example.test", 9000)

    private val unreachable = StreamError.HostUnreachable("example.test", 9000)

    @Test
    fun `unresolved host is unreachable`() {
        assertEquals(unreachable, map(SrtPhase.RESOLVE, message = "Unable to resolve host"))
    }

    @Test
    fun `generic connect failures are unreachable`() {
        for (code in listOf(SrtErrorCode.ECONNSETUP, SrtErrorCode.ESOCKFAIL, SrtErrorCode.ECONNFAIL, SrtErrorCode.UNKNOWN)) {
            assertEquals(code.name, unreachable, map(SrtPhase.CONNECT, code))
        }
    }

    @Test
    fun `handshake timeout is a connection timeout`() {
        assertEquals(StreamError.ConnectionTimeout, map(SrtPhase.CONNECT, SrtErrorCode.ENOSERVER))
        assertEquals(StreamError.ConnectionTimeout, map(SrtPhase.CONNECT, SrtErrorCode.ETIMEOUT))
        assertEquals(
            StreamError.ConnectionTimeout,
            map(SrtPhase.CONNECT, SrtErrorCode.ECONNREJ, SrtRejectReason.TIMEOUT),
        )
    }

    @Test
    fun `peer rejection is connection rejected`() {
        assertEquals(StreamError.ConnectionRejected, map(SrtPhase.CONNECT, SrtErrorCode.ECONNREJ))
        assertEquals(StreamError.ConnectionRejected, map(SrtPhase.CONNECT, SrtErrorCode.ESECFAIL))
        val peerReasons = listOf(
            SrtRejectReason.PEER, SrtRejectReason.BACKLOG, SrtRejectReason.CLOSE,
            SrtRejectReason.VERSION, SrtRejectReason.PREDEFINED, SrtRejectReason.USERDEFINED,
        )
        for (reason in peerReasons) {
            assertEquals(reason.name, StreamError.ConnectionRejected, map(SrtPhase.CONNECT, SrtErrorCode.ECONNREJ, reason))
            assertEquals(reason.name, StreamError.ConnectionRejected, map(SrtPhase.CONNECT, SrtErrorCode.ECONNSETUP, reason))
        }
    }

    @Test
    fun `passphrase reject reasons win over the error code`() {
        for (reason in listOf(SrtRejectReason.BADSECRET, SrtRejectReason.UNSECURE)) {
            for (code in listOf(SrtErrorCode.ECONNREJ, SrtErrorCode.ENOSERVER, SrtErrorCode.ECONNSETUP, SrtErrorCode.SUCCESS)) {
                assertEquals("$reason/$code", StreamError.WrongPassphrase, map(SrtPhase.CONNECT, code, reason))
            }
        }
    }

    @Test
    fun `any send failure is a lost connection`() {
        for (code in listOf(SrtErrorCode.ECONNLOST, SrtErrorCode.ENOCONN, SrtErrorCode.ESCLOSED, SrtErrorCode.EINVSOCK, SrtErrorCode.UNKNOWN)) {
            assertEquals(code.name, StreamError.ConnectionLost, map(SrtPhase.SEND, code))
        }
        // A reject reason left over from the handshake must not change that.
        assertEquals(StreamError.ConnectionLost, map(SrtPhase.SEND, SrtErrorCode.ECONNLOST, SrtRejectReason.BADSECRET))
    }

    @Test
    fun `bind failure is a recoverable port error`() {
        val bind = map(SrtPhase.BIND, SrtErrorCode.EBINDCONFLICT, message = "address in use")
        assertEquals(StreamError.PortUnavailable(9000), bind)
        assertTrue(bind.recoverable)
    }

    @Test
    fun `local setup failures are unknown and carry the detail`() {
        assertEquals(
            StreamError.Unknown("configure failed: EINVPARAM"),
            map(SrtPhase.CONFIGURE, SrtErrorCode.EINVPARAM),
        )
        assertTrue(map(SrtPhase.ACCEPT) is StreamError.Unknown)
    }

    @Test
    fun `recoverability follows the mapped error`() {
        assertTrue(map(SrtPhase.RESOLVE).recoverable)
        assertTrue(map(SrtPhase.CONNECT, SrtErrorCode.ENOSERVER).recoverable)
        assertTrue(map(SrtPhase.SEND, SrtErrorCode.ECONNLOST).recoverable)
        assertFalse(map(SrtPhase.CONNECT, SrtErrorCode.ECONNREJ).recoverable)
        assertFalse(map(SrtPhase.CONNECT, SrtErrorCode.ECONNREJ, SrtRejectReason.BADSECRET).recoverable)
    }

    @Test
    fun `unknown native names fall back to UNKNOWN`() {
        assertEquals(SrtErrorCode.ECONNLOST, SrtErrorCode.fromName("ECONNLOST"))
        assertEquals(SrtErrorCode.UNKNOWN, SrtErrorCode.fromName("EUNKNOWN"))
        assertEquals(SrtErrorCode.UNKNOWN, SrtErrorCode.fromName(null))
        assertEquals(SrtRejectReason.BADSECRET, SrtRejectReason.fromName("BADSECRET"))
        assertEquals(SrtRejectReason.UNKNOWN, SrtRejectReason.fromName("CRYPTO"))
    }
}
