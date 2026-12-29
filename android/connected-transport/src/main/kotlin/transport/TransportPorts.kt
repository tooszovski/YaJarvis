package local.yajarvis.connected.transport

import java.io.Closeable
import java.io.IOException
import local.yajarvis.remote.CredentialSlot
import local.yajarvis.remote.RemoteHost

/*
 * Narrow ports of the bounded transport (YJ-173). They hold no URL, no port number, no proxy, no trust setting and no
 * header. The engine (BoundedTlsTransport) owns the send order; the ports only do one step each.
 */

/**
 * The credential lease port. The vault (YJ-111 C3) or a test implements it; the connected composition adapts the vault
 * lease to it. It never returns a value as a String and never logs.
 */
fun interface CredentialLeases {
    /**
     * One atomic store operation: a lease bound to the value of [slot] at [generation], or null when the slot is empty,
     * holds another generation, is rejected, or the store is unavailable. The lease must pin the value of that
     * generation: a later replacement of the slot must not change what [CredentialLease.copyInto] gives.
     * The transport calls it before any network step, so a stale generation opens no connection.
     */
    fun leaseIfGeneration(slot: CredentialSlot, generation: Long): CredentialLease?
}

/**
 * A short-lived handle on one credential value. The transport calls [copyInto] at most once, only after the TLS checks
 * passed, and then [close]. The lease should decrypt only inside [copyInto] and keep no plaintext copy after it.
 */
interface CredentialLease : Closeable {
    /**
     * Copies the value into [target] from [offset] and returns the number of bytes, or -1 when the value is gone or
     * is longer than [maxLength]. The transport accepts only bytes 0x21..0x7E, 1 to [BoundedTlsTransport.MAX_SECRET_BYTES].
     */
    fun copyInto(target: ByteArray, offset: Int, maxLength: Int): Int

    /** Erases what the lease holds. Idempotent. */
    override fun close()
}

/**
 * Opens one channel object for [RemoteHost]. No I/O happens here. The real implementation is [PlatformTlsChannels];
 * it always uses https port 443 of [RemoteHost.authority], no proxy, platform trust and HTTPS endpoint identification.
 */
fun interface SecureChannelFactory {
    fun open(host: RemoteHost): SecureChannel
}

/**
 * One connection to one fixed host, one step at a time. Each step blocks up to its timeout and throws
 * [PhaseTimeoutException] at the timeout, or another exception on failure. [close] is idempotent, callable from any
 * thread, and makes a blocked step fail soon. No step adds an HTTP byte: only [write] sends application data.
 */
interface SecureChannel : Closeable {
    /** DNS lookup of the fixed host. The first address only. */
    fun resolve(timeoutMillis: Long)

    /** A direct TCP connection to the resolved address, port 443, without any proxy. */
    fun connect(timeoutMillis: Long)

    /** The TLS handshake with SNI, platform trust and HTTPS endpoint identification. No application byte. */
    fun handshake(timeoutMillis: Long): TlsFacts

    /** The read timeout for the next [read]. */
    fun setReadTimeout(timeoutMillis: Long)

    /** Writes all bytes and flushes. */
    fun write(bytes: ByteArray, offset: Int, length: Int)

    /** Like [java.io.InputStream.read]: -1 at the end of the stream. */
    fun read(target: ByteArray, offset: Int, length: Int): Int

    /**
     * Stops the connection at once. The watchdog calls it from its own thread while a step can still block. It closes
     * the plain connection first and does nothing that can wait for a blocked step.
     */
    override fun close()

    /**
     * The end of the attempt. The engine calls it once, on the thread of the attempt, after the watch stopped and
     * after the last step returned. It does what [close] does (plain connection first), then frees the layered
     * resources that [close] does not touch because they can wait for a blocked step. Never throws.
     */
    fun release() = close()
}

/**
 * What the handshake established. The engine accepts only TLS 1.3 or 1.2, ALPN `http/1.1` or none, at least one peer
 * certificate, and a positive result of the platform host name check.
 */
class TlsFacts(
    val protocol: String,
    val applicationProtocol: String?,
    val peerCertificates: Int,
    val hostnameVerified: Boolean
) {
    override fun toString() =
        "TlsFacts($protocol, alpn=$applicationProtocol, certificates=$peerCertificates, hostname=$hostnameVerified)"
}

/** A step reached its timeout. No message: no network detail ever reaches a text. */
class PhaseTimeoutException : IOException()

/** What the watchdog checks and does. The engine implements it for one attempt. */
interface WatchGuard {
    /** True when the attempt must stop: cancel, deadline, connect deadline, or a revoke before the send boundary. */
    fun shouldAbort(): Boolean

    /** Closes the channel of the attempt. Never blocks for long and never throws. */
    fun abort()
}

/**
 * Runs a [WatchGuard] while one attempt is in a blocking step. [PollingWatchdog] is the real one; tests poll by hand.
 * The returned handle stops the watch; it is closed before the channel.
 */
fun interface Watchdog {
    fun start(guard: WatchGuard): AutoCloseable
}
