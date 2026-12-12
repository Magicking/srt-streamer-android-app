package app.srtstreamer.transport.srt

import app.srtstreamer.core.model.StreamError

/** Mirror of libsrt's SRT_ERRNO names, so the error mapping stays free of native classes. */
internal enum class SrtErrorCode {
    UNKNOWN, SUCCESS, ECONNSETUP, ENOSERVER, ECONNREJ, ESOCKFAIL, ESECFAIL, ESCLOSED, ECONNFAIL,
    ECONNLOST, ENOCONN, ERESOURCE, ETHREAD, ENOBUF, ESYSOBJ, EFILE, EINVRDOFF, ERDPERM, EINVWROFF,
    EWRPERM, EINVOP, EBOUNDSOCK, ECONNSOCK, EINVPARAM, EINVSOCK, EUNBOUNDSOCK, ENOLISTEN,
    ERDVNOSERV, ERDVUNBOUND, EINVALMSGAPI, EINVALBUFFERAPI, EDUPLISTEN, ELARGEMSG, EINVPOLLID,
    EPOLLEMPTY, EBINDCONFLICT, EASYNCFAIL, EASYNCSND, EASYNCRCV, ETIMEOUT, ECONGEST, EPEERERR;

    companion object {
        fun fromName(name: String?): SrtErrorCode =
            entries.firstOrNull { it.name == name } ?: UNKNOWN
    }
}

/**
 * Mirror of libsrt's SRT_REJECT_REASON names, plus the two ranges above the internal codes:
 * [PREDEFINED] (1000..1999, HTTP-like codes sent by the peer application) and [USERDEFINED]
 * (2000 and up).
 */
internal enum class SrtRejectReason {
    UNKNOWN, SYSTEM, PEER, RESOURCE, ROGUE, BACKLOG, IPE, CLOSE, VERSION, RDVCOOKIE, BADSECRET,
    UNSECURE, MESSAGEAPI, CONGESTION, FILTER, GROUP, TIMEOUT, PREDEFINED, USERDEFINED;

    companion object {
        fun fromName(name: String?): SrtRejectReason =
            entries.firstOrNull { it.name == name } ?: UNKNOWN
    }
}

/** What the transport was doing when the socket failed. */
internal enum class SrtPhase { RESOLVE, CONFIGURE, BIND, CONNECT, ACCEPT, SEND }

/** Everything known about one socket failure, captured on the thread where it happened. */
internal data class SrtFailure(
    val phase: SrtPhase,
    val code: SrtErrorCode = SrtErrorCode.UNKNOWN,
    val rejectReason: SrtRejectReason = SrtRejectReason.UNKNOWN,
    val message: String? = null,
)

/** Thrown by the socket seam. The transport turns it into a `TransportException`. */
internal class SrtSocketException(val failure: SrtFailure, cause: Throwable? = null) :
    Exception("${failure.phase}: ${failure.code} / ${failure.rejectReason}: ${failure.message}", cause)

private val PASSPHRASE_REJECTS = setOf(SrtRejectReason.BADSECRET, SrtRejectReason.UNSECURE)

/** Reject reasons that mean the peer (or its application) refused this connection. */
private val PEER_REJECTS = setOf(
    SrtRejectReason.PEER,
    SrtRejectReason.ROGUE,
    SrtRejectReason.BACKLOG,
    SrtRejectReason.CLOSE,
    SrtRejectReason.VERSION,
    SrtRejectReason.RDVCOOKIE,
    SrtRejectReason.MESSAGEAPI,
    SrtRejectReason.CONGESTION,
    SrtRejectReason.FILTER,
    SrtRejectReason.GROUP,
    SrtRejectReason.PREDEFINED,
    SrtRejectReason.USERDEFINED,
)

/**
 * Maps a socket failure to the error shown to the user. Pure: no native code involved.
 *
 * Connect phase, in priority order:
 * 1. reject reason BADSECRET or UNSECURE: [StreamError.WrongPassphrase];
 * 2. reject reason TIMEOUT, or error ENOSERVER / ETIMEOUT: [StreamError.ConnectionTimeout]. SRT
 *    runs over UDP, so a host that is down or filtered also ends up here;
 * 3. any reject reason that comes from the peer, or error ECONNREJ / ESECFAIL:
 *    [StreamError.ConnectionRejected];
 * 4. anything else (socket or route failure): [StreamError.HostUnreachable].
 *
 * A failed name resolution is [StreamError.HostUnreachable]; any send failure is
 * [StreamError.ConnectionLost]; a bind failure is [StreamError.PortUnavailable] (retried, since
 * the port may free up); option and accept failures are local problems reported as
 * [StreamError.Unknown] with the libsrt message.
 */
internal fun mapSrtFailure(failure: SrtFailure, host: String, port: Int): StreamError =
    when (failure.phase) {
        SrtPhase.RESOLVE -> StreamError.HostUnreachable(host, port)
        SrtPhase.SEND -> StreamError.ConnectionLost
        SrtPhase.CONNECT -> when {
            failure.rejectReason in PASSPHRASE_REJECTS -> StreamError.WrongPassphrase
            failure.rejectReason == SrtRejectReason.TIMEOUT ||
                failure.code == SrtErrorCode.ENOSERVER ||
                failure.code == SrtErrorCode.ETIMEOUT -> StreamError.ConnectionTimeout
            failure.rejectReason in PEER_REJECTS ||
                failure.code == SrtErrorCode.ECONNREJ ||
                failure.code == SrtErrorCode.ESECFAIL -> StreamError.ConnectionRejected
            else -> StreamError.HostUnreachable(host, port)
        }
        SrtPhase.BIND -> StreamError.PortUnavailable(port)
        SrtPhase.CONFIGURE, SrtPhase.ACCEPT ->
            StreamError.Unknown("${failure.phase.name.lowercase()} failed: ${failure.message ?: failure.code.name}")
    }
