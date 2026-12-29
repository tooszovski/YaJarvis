package local.yajarvis.connected.transport

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source rules of YJ-111 C4 for this module: network tokens only in PlatformTls.kt, no own trust, key or host name
 * verifier code, no proxy or cookie handling, no log, no test double, no request construction, one consume.
 */
class SourcePolicyTest {
    private val files: Map<String, String> by lazy {
        val root = File(requireNotNull(System.getProperty("yajarvis.connectedTransportSources")) {
            "android/connected-transport/build.gradle.kts passes yajarvis.connectedTransportSources"
        })
        root.walkTopDown().filter { it.isFile && it.extension == "kt" }.associate { it.name to it.readText() }
    }

    @Test
    fun theExpectedFilesExist() {
        assertEquals(
            setOf(
                "BoundedTlsTransport.kt", "HttpResponseReader.kt", "PlatformTls.kt", "PollingWatchdog.kt",
                "RouteTable.kt", "TransportPorts.kt", "HandshakeDiagnostic.kt"
            ),
            files.keys
        )
    }

    @Test
    fun networkTokensOccurOnlyInPlatformTls() {
        for ((name, text) in files) {
            if (name == PLATFORM) continue
            for (token in listOf("java.net", "javax.net", "socket", "inetaddress", "ssl")) {
                assertFalse("$name contains $token", text.contains(token, ignoreCase = true))
            }
        }
        val platform = files.getValue(PLATFORM)
        assertTrue(platform.contains("javax.net.ssl.SSLSocket"))
    }

    @Test
    fun noOwnTrustProxyCookieLogOrClient() {
        val forbidden = listOf(
            "TrustManager", "KeyManager", "HostnameVerifier", "X509", "TrustAll", "ALLOW_ALL", "setDefault",
            "HttpURLConnection", "HttpsURLConnection", "okhttp", "ktor", "retrofit", "URL(", "URI(",
            "CookieHandler", "CookieManager", "ProxySelector", "Proxy.HTTP", "Proxy.Type", "Proxy(",
            "setHostnameVerifier", "setSSLSocketFactory", "KeyStore", "Certificate(", "checkServerTrusted",
            "println(", "printStackTrace", "System.getenv", "System.getProperty", "Thread.sleep", "Log.",
            "SharedPreferences", "synthetic", "RemoteBinding.Connected(", ".message", "localizedMessage", "followRedirects",
            "GZIP", "Inflater", "TLSv1.1", "TLSv1\"", "SSLv3"
        )
        for ((name, text) in files) {
            for (token in forbidden) assertFalse("$name contains $token", text.contains(token, ignoreCase = true))
            assertFalse("$name refers to Android classes", text.contains("android."))
            assertFalse("$name declares a test double", DOUBLES.containsMatchIn(text))
            assertFalse("$name builds a WireRequest", CONSTRUCTOR_CALL.containsMatchIn(text))
            assertFalse("$name calls a transport", Regex("""\.execute\s*\(""").containsMatchIn(text))
        }
    }

    @Test
    fun thePlatformChannelPinsDirectHttpsWithPlatformTrust() {
        val platform = files.getValue(PLATFORM)
        for (pin in listOf(
            "Socket(Proxy.NO_PROXY)",
            "endpointIdentificationAlgorithm = \"HTTPS\"",
            "context.init(null, null, null)",
            "SNIHostName(host.authority)",
            "HTTPS_PORT = 443",
            "listOf(\"TLSv1.3\", \"TLSv1.2\")",
            "applicationProtocols = arrayOf(BoundedTlsTransport.ALPN_HTTP_11)"
        )) {
            assertTrue("PlatformTls.kt lacks $pin", platform.contains(pin))
        }
        // No host, port or address from outside: only the fixed RemoteHost.
        assertFalse(platform.contains("String, port"))
        assertEquals(1, Regex("""\bSocket\(""").findAll(platform).count())
    }

    /**
     * YJ-186 close order (a source pin only: no test runs PlatformTlsChannel). The watchdog close closes the plain socket
     * and never the SSLSocket; the worker release closes the plain socket again and only then the SSLSocket.
     */
    @Test
    fun thePlatformCloseLeavesTheLayeredSocketToTheWorkerRelease() {
        val platform = files.getValue(PLATFORM)
        val close = platform.substringAfter("override fun close() {").substringBefore("\n    }")
        assertTrue(close, close.contains("plain?.let { closeQuietly(it) }"))
        assertFalse(close, close.contains("tls"))
        val release = platform.substringAfter("override fun release() {").substringBefore("\n    }")
        assertTrue(release, release.trimStart().startsWith("close()"))
        val plain = release.indexOf("plain?.let { closeAndConfirm(it) }")
        assertTrue(release, plain >= 0 && plain < release.indexOf("tls?.let { closeAndConfirm(it) }"))
        // The engine releases the channel once, on its own thread; the watchdog guard only closes it.
        val engine = files.getValue("BoundedTlsTransport.kt")
        assertEquals(1, Regex("""channel\?\.release\(\)""").findAll(engine).count())
        assertEquals(1, Regex("""channel\?\.close\(\)""").findAll(engine).count())
    }

    @Test
    fun theSendBoundaryIsOneConsumeInTheEngine() {
        val consumes = files.mapValues { (_, text) -> Regex("""\.consume\(\)""").findAll(text).count() }.filterValues { it > 0 }
        assertEquals(mapOf("BoundedTlsTransport.kt" to 1), consumes)
        // The engine never turns bytes into text, so the secret never becomes a String.
        val engine = files.getValue("BoundedTlsTransport.kt")
        for (token in listOf("String(", "toString(Charsets", "decodeToString", "Charsets")) {
            assertFalse("BoundedTlsTransport.kt contains $token", engine.contains(token))
        }
        // Only the reader builds an answer.
        val answers = files.mapValues { (_, text) -> text.contains("TransportResult.Response(") }.filterValues { it }
        assertEquals(setOf("HttpResponseReader.kt"), answers.keys)
    }

    /**
     * YJ-234: the diagnostic sends and reads no application byte, opens one channel (no retry), and uses one process
     * lock. The platform channel counts each lookup thread until the platform call returned, not until the task cancel.
     */
    @Test
    fun theDiagnosticIsHandshakeOnlyAndTheDrainIsReal() {
        val diagnostic = files.getValue("HandshakeDiagnostic.kt")
        for (token in listOf(".write(", ".read(", "setReadTimeout", "CredentialLease", "consume", "permit")) {
            assertFalse("HandshakeDiagnostic.kt contains $token", diagnostic.contains(token, ignoreCase = true))
        }
        assertEquals(1, Regex("""channels\.open\(""").findAll(diagnostic).count())
        assertEquals(1, Regex("""DiagnosticLock\(\)""").findAll(diagnostic).count())
        val platform = files.getValue(PLATFORM)
        val resolve = platform.substringAfter("override fun resolve(timeoutMillis: Long) {").substringBefore("\n    }")
        val counted = resolve.indexOf("resolvers.incrementAndGet()")
        assertTrue(resolve, counted >= 0 && counted < resolve.indexOf("if (closed.get())"))
        assertTrue(resolve, Regex("""task\.run\(\)\s*}\s*finally\s*\{\s*resolvers\.decrementAndGet\(\)""").containsMatchIn(resolve))
        assertTrue(platform.contains("override fun resolverDrained(): Boolean = closed.get() && resolvers.get() == 0"))
    }

    private companion object {
        const val PLATFORM = "PlatformTls.kt"
        val DOUBLES = Regex("""\b(class|object)\s+\w*(Mock|Fake|Stub|Recording)\w*""")
        val CONSTRUCTOR_CALL = Regex("""\bWireRequest\s*\(|::\s*WireRequest\b""")
    }
}
