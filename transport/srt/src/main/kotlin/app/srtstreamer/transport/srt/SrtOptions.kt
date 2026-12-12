package app.srtstreamer.transport.srt

import app.srtstreamer.core.model.SrtSettings
import app.srtstreamer.core.model.StreamTransport

/** Socket options the transport sets. Names match libsrt's SRTO_* (and srtdroid's SockOpt). */
internal enum class SrtOptionKey {
    TRANSTYPE, PAYLOADSIZE, SENDER, STREAMID, RCVLATENCY, PEERLATENCY, MAXBW, PASSPHRASE,
    PBKEYLEN, CONNTIMEO, SNDTIMEO, TLPKTDROP, IPV6ONLY,
}

/**
 * One pre-connect socket option. The Kotlin type of [value] selects the native width, which
 * libsrt checks: Int is a 32-bit int, Long a 64-bit int, Boolean a bool, String a char buffer.
 * [SrtOptionKey.TRANSTYPE] carries [TRANSTYPE_LIVE] and is converted by the socket seam.
 */
internal data class SrtOption(val key: SrtOptionKey, val value: Any)

internal const val TRANSTYPE_LIVE = "live"

/** Handshake timeout. libsrt's default is 3 s; rendezvous mode multiplies the value by 10. */
internal const val CONNECT_TIMEOUT_MS = 5_000

/** Bits per second to libsrt's MAXBW unit (bytes per second), rounded up. */
/**
 * Upper bound on one blocking send. With too-late packet drop the send buffer normally drains on
 * its own, so hitting this means the link is stalled; the send fails and the session reconnects.
 */
internal const val SEND_TIMEOUT_MS = 3_000

internal fun maxBandwidthBytesPerSecond(bitsPerSecond: Long): Long = (bitsPerSecond + 7) / 8

/**
 * Options to apply before connect, in order. TRANSTYPE comes first because libsrt resets the
 * options it governs when it is set.
 */
internal fun SrtSettings.toSocketOptions(): List<SrtOption> = buildList {
    add(SrtOption(SrtOptionKey.TRANSTYPE, TRANSTYPE_LIVE))
    add(SrtOption(SrtOptionKey.PAYLOADSIZE, StreamTransport.MAX_PAYLOAD_BYTES))
    add(SrtOption(SrtOptionKey.SENDER, true))
    add(SrtOption(SrtOptionKey.TLPKTDROP, true))
    add(SrtOption(SrtOptionKey.CONNTIMEO, CONNECT_TIMEOUT_MS))
    add(SrtOption(SrtOptionKey.SNDTIMEO, SEND_TIMEOUT_MS))
    add(SrtOption(SrtOptionKey.RCVLATENCY, latencyMs))
    add(SrtOption(SrtOptionKey.PEERLATENCY, latencyMs))
    if (streamId.isNotEmpty()) add(SrtOption(SrtOptionKey.STREAMID, streamId))
    // 0 leaves libsrt's default; MAXBW is a 64-bit option in bytes per second.
    if (maxBandwidthBps > 0) {
        add(SrtOption(SrtOptionKey.MAXBW, maxBandwidthBytesPerSecond(maxBandwidthBps)))
    }
    if (passphrase.isNotEmpty()) {
        add(SrtOption(SrtOptionKey.PBKEYLEN, keyLength.bytes))
        add(SrtOption(SrtOptionKey.PASSPHRASE, passphrase))
    }
}
