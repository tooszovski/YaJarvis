package local.yajarvis.connected.transport

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SNIHostName
import javax.net.ssl.SNIServerName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import local.yajarvis.remote.MonotonicClock
import local.yajarvis.remote.RemoteHost
import local.yajarvis.remote.SendPermit

/*
 * TEST ONLY: the T2 loopback fixture (YJ-186). Nothing here is in the main sources, and nothing here changes a JVM-wide
 * setting: no default SSLContext, no default trust store, no system property, no security property, no proxy setting.
 * All key material is ephemeral (made by the JDK keytool of java.home, loaded into RAM, files deleted at once). All
 * sockets bind or connect to the loopback address only. The only "credential" is the synthetic TEST_CANARY.
 */

/** A secret-shaped synthetic value: visible ASCII, no real key format. It must appear once on the wire and nowhere else. */
const val TEST_CANARY = "t2LoopbackTEST_CANARY.9f2c-0000-aaaa-bbbb"

/**
 * The name that the test certificate carries (DNS SAN) and that the test adapter verifies by default. TEST ONLY: the
 * production channel verifies the fixed [RemoteHost.authority], never this name.
 */
const val LOOPBACK_TEST_NAME = "localhost"

/** A monotonic clock that moves only when a test moves it. Thread-safe: the watchdog thread reads it. */
class SteppedClock(start: Long = 50_000L) : MonotonicClock {
    private val now = AtomicLong(start)

    override fun nowMillis(): Long = now.get()

    fun advance(millis: Long) {
        now.addAndGet(millis)
    }
}

/**
 * Ephemeral PKI for one test class, made with the JDK keytool of `java.home` (no download, no dependency):
 * - a trusted test CA, and a rogue CA that the client does not trust;
 * - one EC P-256 leaf key with three certificates: trusted CA + SAN `DNS:localhost`, trusted CA + SAN
 *   `DNS:wrong-name.invalid`, rogue CA + SAN `DNS:localhost`.
 * The files live in a new temporary directory only while keytool runs; everything is then held in RAM.
 */
class LoopbackPki private constructor(
    private val password: CharArray,
    private val trustedCa: X509Certificate,
    private val rogueCa: X509Certificate,
    private val leafKey: PrivateKey,
    private val good: X509Certificate,
    private val wrongSan: X509Certificate,
    private val rogue: X509Certificate
) {
    enum class ServerCert { GOOD, WRONG_SAN, ROGUE }

    /** A private trust manager with the test CA only. The JVM default trust is not read and not changed. */
    fun clientTrust(): X509TrustManager {
        val store = KeyStore.getInstance("PKCS12")
        store.load(null, null)
        store.setCertificateEntry("t2-test-ca", trustedCa)
        val factory = TrustManagerFactory.getInstance("PKIX")
        factory.init(store)
        return factory.trustManagers.filterIsInstance<X509TrustManager>().single()
    }

    /** A private server context with one of the three leaf certificates. */
    fun serverContext(cert: ServerCert): SSLContext {
        val (leaf, issuer) = when (cert) {
            ServerCert.GOOD -> good to trustedCa
            ServerCert.WRONG_SAN -> wrongSan to trustedCa
            ServerCert.ROGUE -> rogue to rogueCa
        }
        val store = KeyStore.getInstance("PKCS12")
        store.load(null, null)
        store.setKeyEntry("server", leafKey, password, arrayOf<Certificate>(leaf, issuer))
        val keys = KeyManagerFactory.getInstance("PKIX")
        keys.init(store, password)
        val context = SSLContext.getInstance("TLS")
        // No client authentication: an empty trust manager list, never the JVM default.
        context.init(keys.keyManagers, arrayOf<TrustManager>(), SecureRandom())
        return context
    }

    companion object {
        private const val PASSWORD_ENV = "YJ_T2_STOREPASS"
        private const val KEYTOOL_WAIT_SECONDS = 60L

        fun create(): LoopbackPki {
            val dir = Files.createTempDirectory("yajarvis-t2-pki-").toFile()
            val password = randomPassword()
            try {
                val keytool = Keytool(dir, password)
                for ((alias, name) in listOf("ca" to "YaJarvis T2 loopback test CA", "rogue" to "YaJarvis T2 loopback rogue CA")) {
                    keytool.exec(
                        "-genkeypair", "-alias", alias, "-keyalg", "EC", "-groupname", "secp256r1",
                        "-dname", "CN=$name", "-ext", "bc:c", "-validity", "2",
                        "-storetype", "PKCS12", "-keystore", "$alias.p12"
                    )
                    keytool.exec("-exportcert", "-alias", alias, "-keystore", "$alias.p12", "-rfc", "-file", "$alias.pem")
                }
                keytool.exec(
                    "-genkeypair", "-alias", "leaf", "-keyalg", "EC", "-groupname", "secp256r1",
                    "-dname", "CN=t2-loopback-leaf", "-validity", "2", "-storetype", "PKCS12", "-keystore", "leaf.p12"
                )
                keytool.exec("-certreq", "-alias", "leaf", "-keystore", "leaf.p12", "-file", "leaf.csr")
                for ((issuer, san, out) in listOf(
                    Triple("ca", "dns:$LOOPBACK_TEST_NAME", "good.pem"),
                    Triple("ca", "dns:wrong-name.invalid", "wrong-san.pem"),
                    Triple("rogue", "dns:$LOOPBACK_TEST_NAME", "rogue-leaf.pem")
                )) {
                    keytool.exec(
                        "-gencert", "-alias", issuer, "-keystore", "$issuer.p12", "-infile", "leaf.csr",
                        "-outfile", out, "-rfc", "-validity", "2", "-ext", "san=$san", "-ext", "eku=serverAuth"
                    )
                }
                val factory = CertificateFactory.getInstance("X.509")
                fun cert(name: String) = File(dir, name).inputStream().use { factory.generateCertificate(it) as X509Certificate }
                val leafStore = KeyStore.getInstance("PKCS12")
                File(dir, "leaf.p12").inputStream().use { leafStore.load(it, password) }
                val key = leafStore.getKey("leaf", password) as PrivateKey
                return LoopbackPki(
                    password, cert("ca.pem"), cert("rogue.pem"), key, cert("good.pem"), cert("wrong-san.pem"),
                    cert("rogue-leaf.pem")
                )
            } finally {
                dir.deleteRecursively()
            }
        }

        private fun randomPassword(): CharArray {
            val bytes = ByteArray(18)
            SecureRandom().nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }.toCharArray()
        }
    }

    /** The JDK keytool of `java.home`. The store password goes through the environment, not the command line. */
    private class Keytool(private val dir: File, private val password: CharArray) {
        private val tool: File = File(
            File(requireNotNull(System.getProperty("java.home")) { "java.home is not set" }),
            if (System.getProperty("os.name").orEmpty().startsWith("Windows")) "bin/keytool.exe" else "bin/keytool"
        )

        fun exec(vararg args: String) {
            check(tool.isFile && tool.canExecute()) { "the JDK keytool is not under java.home: ${tool.path}" }
            // No prompt is expected; stdin is closed, so a prompt fails instead of hanging.
            val builder = ProcessBuilder(listOf(tool.path) + args + listOf("-storepass:env", PASSWORD_ENV))
                .directory(dir)
                .redirectErrorStream(true)
            builder.environment()[PASSWORD_ENV] = String(password)
            val process = builder.start()
            process.outputStream.close()
            val output = process.inputStream.readBytes().toString(Charsets.UTF_8)
            check(process.waitFor(KEYTOOL_WAIT_SECONDS, TimeUnit.SECONDS)) { "keytool ${args.first()} did not end" }
            check(process.exitValue() == 0) { "keytool ${args.first()} failed: $output" }
        }
    }
}

/**
 * A JSSE test server on an ephemeral loopback port. It counts each accepted connection and each application byte, and
 * keeps the received request in RAM for the assertions. One connection at a time.
 */
class LoopbackTlsServer(
    private val mode: Mode,
    private val context: SSLContext?,
    private val protocols: Array<String>? = null
) : AutoCloseable {
    enum class Mode(val tls: Boolean) {
        /** TLS, read one request, write one 200 answer. */
        ANSWER(true),

        /** TLS, read one request, never answer. */
        SILENT_ANSWER(true),

        /** Plain TCP: read the client hello, never answer. */
        STALL_HANDSHAKE(false),

        /** Plain TCP: answer the client hello with plaintext HTTP bytes. */
        PLAINTEXT(false)
    }

    init {
        require(mode.tls == (context != null))
    }

    private val listener = ServerSocket(0, BACKLOG, InetAddress.getLoopbackAddress())
    private val open = ConcurrentLinkedQueue<Socket>()

    val port: Int = listener.localPort
    val accepted = AtomicInteger()
    val handshakes = AtomicInteger()
    val applicationBytes = AtomicInteger()

    /** The first bytes of the client hello arrived (plain modes). */
    val clientBytesSeen = CountDownLatch(1)

    /** One full request arrived (TLS modes). */
    val requestReceived = CountDownLatch(1)

    /** The first connection ended on the server side. */
    val connectionDone = CountDownLatch(1)

    /** Runs on the server thread when the first application byte arrives. */
    @Volatile var onFirstApplicationByte: () -> Unit = {}

    @Volatile var request: ByteArray = ByteArray(0)
        private set

    private val thread = Thread({ serve() }, "t2-loopback-server").apply {
        isDaemon = true
        start()
    }

    private fun serve() {
        try {
            while (!listener.isClosed) {
                val socket = listener.accept()
                accepted.incrementAndGet()
                open += socket
                try {
                    socket.soTimeout = SERVER_IO_MILLIS
                    handle(socket)
                } catch (_: Exception) {
                    // A refused handshake or a closed client ends this connection only.
                } finally {
                    closeQuietly(socket)
                    connectionDone.countDown()
                }
            }
        } catch (_: IOException) {
            // The listener closed.
        }
    }

    private fun handle(socket: Socket) {
        when (mode) {
            Mode.STALL_HANDSHAKE -> {
                val input = socket.getInputStream()
                if (input.read(ByteArray(BUFFER)) > 0) clientBytesSeen.countDown()
                drain(input)
            }
            Mode.PLAINTEXT -> {
                val input = socket.getInputStream()
                if (input.read(ByteArray(BUFFER)) > 0) clientBytesSeen.countDown()
                socket.getOutputStream().apply {
                    write(PLAINTEXT_ANSWER)
                    flush()
                }
                drain(input)
            }
            Mode.ANSWER, Mode.SILENT_ANSWER -> tls(socket)
        }
    }

    private fun tls(socket: Socket) {
        val layered = requireNotNull(context).socketFactory.createSocket(socket, null as InputStream?, true) as SSLSocket
        open += layered
        layered.useClientMode = false
        layered.soTimeout = SERVER_IO_MILLIS
        protocols?.let { layered.enabledProtocols = it }
        val parameters = layered.sslParameters
        parameters.applicationProtocols = arrayOf(BoundedTlsTransport.ALPN_HTTP_11)
        layered.sslParameters = parameters
        layered.startHandshake()
        handshakes.incrementAndGet()
        val input = layered.inputStream
        val received = ByteArrayOutputStream()
        val chunk = ByteArray(BUFFER)
        var complete = false
        try {
            while (!complete) {
                val n = input.read(chunk)
                if (n < 0) break
                if (n == 0) continue
                if (received.size() == 0) onFirstApplicationByte()
                received.write(chunk, 0, n)
                applicationBytes.addAndGet(n)
                complete = requestComplete(received.toByteArray())
            }
        } finally {
            request = received.toByteArray()
        }
        if (!complete) return
        requestReceived.countDown()
        if (mode == Mode.ANSWER) {
            layered.outputStream.apply {
                write(ANSWER_BYTES)
                flush()
            }
        }
        drain(input)
    }

    override fun close() {
        closeQuietly(listener)
        while (true) closeQuietly(open.poll() ?: break)
        thread.join(JOIN_MILLIS)
    }

    companion object {
        private const val BACKLOG = 4
        private const val BUFFER = 4096
        const val SERVER_IO_MILLIS = 10_000
        private const val JOIN_MILLIS = 5_000L
        private val ANSWER_BYTES =
            "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}".toByteArray(Charsets.ISO_8859_1)
        private val PLAINTEXT_ANSWER =
            "HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\n\r\n".toByteArray(Charsets.ISO_8859_1)

        /** Reads until the client closes, or until the server read timeout. */
        private fun drain(input: InputStream) {
            val sink = ByteArray(BUFFER)
            while (input.read(sink) >= 0) {
                // Discard.
            }
        }

        /** A full head and exactly Content-Length body bytes (0 when absent). */
        fun requestComplete(bytes: ByteArray): Boolean {
            val text = bytes.toString(Charsets.ISO_8859_1)
            val end = text.indexOf("\r\n\r\n")
            if (end < 0) return false
            val length = text.substring(0, end).split("\r\n")
                .firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }
                ?.substringAfter(':')?.trim()?.toIntOrNull() ?: 0
            return bytes.size >= end + 4 + length
        }

        private fun closeQuietly(closeable: AutoCloseable) {
            try {
                closeable.close()
            } catch (_: Exception) {
                // Test cleanup.
            }
        }
    }
}

/**
 * TEST ONLY: a [SecureChannelFactory] that adapts ONE JSSE loopback connection per [open] for the T2 gate. It is NOT
 * [PlatformTlsChannels] and it proves nothing about PlatformTlsChannel (that is T3). Differences, all test-only:
 * - resolve: no DNS; the loopback address only;
 * - connect: `Socket(Proxy.NO_PROXY)` to the ephemeral port of the test server, not port 443;
 * - trust: a new SSLContext with the private per-test [trust] (never the JVM default, never a global setting);
 * - name: SNI and HTTPS endpoint identification use [verifiedName]. By default it is [LOOPBACK_TEST_NAME], the name of
 *   the test certificate, and not the fixed [RemoteHost.authority] that production verifies;
 * - host name fact: an exact DNS SAN match of the leaf against the verified name (production uses [HostnameCheck]);
 * - [honorStepTimeouts] false replaces each step timeout with [STALL_GUARD_MILLIS], so only the watchdog can end a
 *   stalled step within the test bounds.
 * Like PlatformTlsChannel after YJ-186: TLS 1.3/1.2, ALPN `http/1.1`; [SecureChannel.close] closes only the plain
 * socket, and [SecureChannel.release] closes the plain socket again and then the SSLSocket.
 */
class LoopbackChannels(
    private val port: Int,
    private val trust: X509TrustManager,
    private val verifiedName: (RemoteHost) -> String = { LOOPBACK_TEST_NAME },
    private val honorStepTimeouts: Boolean = true
) : SecureChannelFactory {
    val hosts = CopyOnWriteArrayList<RemoteHost>()

    /** `kind:thread` entries: close, release, plain-close, tls-close. */
    val events = CopyOnWriteArrayList<String>()
    val connects = AtomicInteger()
    val writes = AtomicInteger()
    val writesBeforeConsume = AtomicInteger()

    /** The permit of the attempt, to see at each write whether the send boundary was passed. */
    @Volatile var permit: SendPermit? = null

    @Volatile var facts: TlsFacts? = null
        private set

    override fun open(host: RemoteHost): SecureChannel {
        hosts += host
        return Channel(host)
    }

    private fun event(kind: String) {
        events += "$kind:${Thread.currentThread().name}"
    }

    private fun stepTimeout(millis: Long): Int =
        if (honorStepTimeouts) millis.coerceIn(1L, Int.MAX_VALUE.toLong()).toInt() else STALL_GUARD_MILLIS

    private inner class Channel(private val host: RemoteHost) : SecureChannel {
        private val closed = AtomicBoolean(false)
        @Volatile private var address: InetAddress? = null
        @Volatile private var plain: Socket? = null
        @Volatile private var tls: SSLSocket? = null

        override fun resolve(timeoutMillis: Long) {
            ensureOpen()
            address = InetAddress.getLoopbackAddress()
        }

        override fun connect(timeoutMillis: Long) {
            ensureOpen()
            val target = address ?: throw IOException()
            val socket = Socket(Proxy.NO_PROXY)
            plain = socket
            if (closed.get()) {
                closePlain(socket)
                throw IOException()
            }
            connects.incrementAndGet()
            socket.tcpNoDelay = true
            try {
                socket.connect(InetSocketAddress(target, port), stepTimeout(timeoutMillis))
            } catch (_: SocketTimeoutException) {
                throw PhaseTimeoutException()
            }
        }

        override fun handshake(timeoutMillis: Long): TlsFacts {
            ensureOpen()
            val socket = plain ?: throw IOException()
            val name = verifiedName(host)
            val context = SSLContext.getInstance("TLS")
            context.init(null, arrayOf<TrustManager>(trust), null)
            val layered = context.socketFactory.createSocket(socket, name, port, true) as SSLSocket
            tls = layered
            if (closed.get()) throw IOException()
            val supported = layered.supportedProtocols.toSet()
            val parameters = layered.sslParameters
            parameters.protocols = BoundedTlsTransport.TLS_PROTOCOLS.filter { it in supported }.toTypedArray()
            parameters.endpointIdentificationAlgorithm = "HTTPS"
            parameters.serverNames = listOf<SNIServerName>(SNIHostName(name))
            parameters.applicationProtocols = arrayOf(BoundedTlsTransport.ALPN_HTTP_11)
            layered.sslParameters = parameters
            layered.soTimeout = stepTimeout(timeoutMillis)
            try {
                layered.startHandshake()
            } catch (_: SocketTimeoutException) {
                throw PhaseTimeoutException()
            }
            val session = layered.session
            val peers: Array<Certificate> = try {
                session.peerCertificates
            } catch (_: SSLPeerUnverifiedException) {
                emptyArray()
            }
            val result = TlsFacts(session.protocol, layered.applicationProtocol, peers.size, sanMatches(peers.firstOrNull(), name))
            facts = result
            return result
        }

        override fun setReadTimeout(timeoutMillis: Long) {
            (tls ?: throw IOException()).soTimeout = stepTimeout(timeoutMillis)
        }

        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            ensureOpen()
            writes.incrementAndGet()
            // A permit that is still armed was not consumed: a byte now would be a byte before the send boundary.
            if (permit?.revoked == false) writesBeforeConsume.incrementAndGet()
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

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            event("close")
            plain?.let { closePlain(it) }
        }

        override fun release() {
            event("release")
            close()
            plain?.let { closePlain(it) }
            tls?.let { closeTls(it) }
        }

        private fun ensureOpen() {
            if (closed.get()) throw IOException()
        }

        private fun closePlain(socket: Socket) {
            event("plain-close")
            try {
                socket.close()
            } catch (_: IOException) {
                // Test adapter: the attempt ends anyway.
            }
        }

        private fun closeTls(socket: SSLSocket) {
            event("tls-close")
            try {
                socket.close()
            } catch (_: IOException) {
                // Test adapter: the attempt ends anyway.
            }
        }
    }

    companion object {
        /** The step timeout when [honorStepTimeouts] is false: far above every test bound. */
        const val STALL_GUARD_MILLIS = 15_000

        /** Exact DNS SAN match (type 2). No wildcard, no common name. */
        fun sanMatches(cert: Certificate?, name: String): Boolean {
            val names = (cert as? X509Certificate)?.subjectAlternativeNames ?: return false
            return names.any { it.size >= 2 && it[0] == 2 && it[1] == name }
        }
    }
}
