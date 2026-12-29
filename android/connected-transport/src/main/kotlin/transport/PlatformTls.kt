package local.yajarvis.connected.transport

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.Callable
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SNIHostName
import javax.net.ssl.SNIServerName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSocket
import local.yajarvis.remote.RemoteHost

/*
 * The only file of this module with java.net, javax.net and Socket (YJ-111 C4 source rule). SOURCE ONLY: no test
 * calls it, and nothing in this module creates it. The connected composition creates it only behind the TRANSPORT
 * runtime gate (YJ-111 D6), after the loopback (T2), emulator (T3) and owner device (T4) gates.
 *
 * Trust: a new SSLContext per attempt, initialized with the platform defaults (no own key or trust code, no pin, no
 * bypass). On Android the default trust follows the platform CA store and the network security configuration of the
 * app. HTTPS endpoint identification is on, so the platform checks the host name during the handshake; the
 * [HostnameCheck] repeats it after the handshake.
 */

/**
 * The host name check after the handshake (YJ-111 D1 step 6). On Android the composition (YJ-111 C7) passes the
 * default host name verifier of the platform HTTPS stack. This module declares no verifier class and has no
 * "accept all" check.
 */
fun interface HostnameCheck {
    fun matches(host: String, session: SSLSession): Boolean
}

/** The real [SecureChannelFactory]: https port 443 of the fixed [RemoteHost] only. */
class PlatformTlsChannels(private val hostnameCheck: HostnameCheck) : SecureChannelFactory {
    override fun open(host: RemoteHost): SecureChannel = PlatformTlsChannel(host, hostnameCheck)
}

private class PlatformTlsChannel(
    private val host: RemoteHost,
    private val hostnameCheck: HostnameCheck
) : SecureChannel, ResolverDrain, CleanupConfirmation {
    private val closed = AtomicBoolean(false)
    @Volatile private var cleanupConfirmed = false
    private val closeFailed = AtomicBoolean(false)

    /** Lookup threads that did not return yet. A cancelled task is no proof: the platform call can still run. */
    private val resolvers = AtomicInteger(0)
    @Volatile private var lookup: FutureTask<InetAddress>? = null
    @Volatile private var address: InetAddress? = null
    @Volatile private var plain: Socket? = null
    @Volatile private var tls: SSLSocket? = null

    init {
        require(host.scheme == "https" && host.port == HTTPS_PORT)
    }

    /**
     * The JDK lookup cannot be interrupted, so it runs on its own daemon thread and this step waits up to the timeout.
     * A lookup that outlives the attempt ends on the resolver timeout of the system; its result is dropped.
     * The thread counts itself in [resolvers] from before the closed check until the platform call returned, so
     * [resolverDrained] never reports a lookup that still runs.
     */
    override fun resolve(timeoutMillis: Long) {
        ensureOpen()
        val authority = host.authority
        val task = FutureTask(Callable { InetAddress.getAllByName(authority).first() })
        lookup = task
        resolvers.incrementAndGet()
        var running = false
        try {
            if (closed.get()) {
                task.cancel(true)
                throw IOException()
            }
            Thread({
                try {
                    task.run()
                } finally {
                    resolvers.decrementAndGet()
                }
            }, DNS_THREAD).apply { isDaemon = true }.start()
            running = true
        } finally {
            if (!running) resolvers.decrementAndGet()
        }
        address = try {
            task.get(timeoutMillis, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            task.cancel(true)
            throw PhaseTimeoutException()
        } catch (_: CancellationException) {
            throw IOException()
        } catch (_: ExecutionException) {
            throw IOException()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            task.cancel(true)
            throw IOException()
        }
    }

    override fun connect(timeoutMillis: Long) {
        ensureOpen()
        val target = address ?: throw IOException()
        // A direct connection: no SOCKS or HTTP proxy, whatever the system settings say.
        val socket = Socket(Proxy.NO_PROXY)
        plain = socket
        if (closed.get()) {
            closeQuietly(socket)
            throw IOException()
        }
        socket.tcpNoDelay = true
        try {
            socket.connect(InetSocketAddress(target, HTTPS_PORT), timeout(timeoutMillis))
        } catch (_: SocketTimeoutException) {
            throw PhaseTimeoutException()
        }
    }

    override fun handshake(timeoutMillis: Long): TlsFacts {
        ensureOpen()
        val socket = plain ?: throw IOException()
        val context = SSLContext.getInstance("TLS")
        // Platform defaults: no client key, the default trust store, the default random source.
        context.init(null, null, null)
        val layered = context.socketFactory.createSocket(socket, host.authority, HTTPS_PORT, true) as SSLSocket
        tls = layered
        if (closed.get()) {
            throw IOException()
        }
        val supported = layered.supportedProtocols.toSet()
        val protocols = PROTOCOLS.filter { it in supported }
        if (protocols.isEmpty()) throw IOException()
        val parameters = layered.sslParameters
        parameters.protocols = protocols.toTypedArray()
        parameters.endpointIdentificationAlgorithm = "HTTPS"
        parameters.serverNames = listOf<SNIServerName>(SNIHostName(host.authority))
        parameters.applicationProtocols = arrayOf(BoundedTlsTransport.ALPN_HTTP_11)
        layered.sslParameters = parameters
        layered.soTimeout = timeout(timeoutMillis)
        try {
            layered.startHandshake()
        } catch (_: SocketTimeoutException) {
            throw PhaseTimeoutException()
        }
        val session = layered.session
        val certificates = try {
            session.peerCertificates.size
        } catch (_: IOException) {
            0
        }
        val alpn: String? = layered.applicationProtocol
        return TlsFacts(session.protocol, alpn, certificates, hostnameCheck.matches(host.authority, session))
    }

    override fun setReadTimeout(timeoutMillis: Long) {
        (tls ?: throw IOException()).soTimeout = timeout(timeoutMillis)
    }

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        ensureOpen()
        val stream = (tls ?: throw IOException()).outputStream
        stream.write(bytes, offset, length)
        stream.flush()
    }

    override fun read(target: ByteArray, offset: Int, length: Int): Int {
        ensureOpen()
        val stream = (tls ?: throw IOException()).inputStream
        return try {
            stream.read(target, offset, length)
        } catch (_: SocketTimeoutException) {
            throw PhaseTimeoutException()
        }
    }

    /**
     * The watchdog path. The plain socket closes first: a blocked connect, handshake or read then fails at once. The
     * layered SSLSocket is not closed here, because its close can wait for a lock that a blocked step holds.
     */
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        plain?.let { closeQuietly(it) }
        lookup?.cancel(true)
    }

    /**
     * The worker path, after the last step returned: no step holds a lock of the layered socket now. The plain socket
     * closes again (idempotent), because a concurrent [close] can hold the flag and not have closed it yet. Only then
     * the layered SSLSocket closes; over a closed plain socket its close does not wait for the peer.
     */
    override fun release() {
        close()
        val plainClosed = plain?.let { closeAndConfirm(it) } ?: true
        val tlsClosed = tls?.let { closeAndConfirm(it) } ?: true
        cleanupConfirmed = plainClosed && tlsClosed && !closeFailed.get()
    }

    override fun cleanupConfirmed(): Boolean = cleanupConfirmed && !closeFailed.get()

    /** Diagnostic only: closed (no new lookup can start) and no lookup thread still runs. */
    override fun resolverDrained(): Boolean = closed.get() && resolvers.get() == 0

    private fun closeQuietly(socket: Socket) {
        if (!closeAndConfirm(socket)) closeFailed.set(true)
    }

    private fun ensureOpen() {
        if (closed.get()) throw IOException()
    }

    private companion object {
        const val HTTPS_PORT = 443
        const val DNS_THREAD = "remote-dns"
        val PROTOCOLS = listOf("TLSv1.3", "TLSv1.2")

        /** 0 means "no timeout" on the JDK, so the smallest value is 1 ms. */
        fun timeout(millis: Long): Int = millis.coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()

    }
}

internal fun closeAndConfirm(socket: Socket): Boolean = try {
    socket.close()
    socket.isClosed
} catch (_: IOException) {
    false
}
