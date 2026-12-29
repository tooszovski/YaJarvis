package local.yajarvis.panel

import java.io.File
import org.junit.Assert.*
import org.junit.Test

/**
 * The panel core stays pure JVM: no platform API, no network, no process, no file access outside the own
 * classpath assets, no injected page object and no CORS header. android/panel/build.gradle.kts passes the
 * source directory in the system property [PROPERTY] and declares it as a test input.
 */
class PanelSourcePolicyTest {
    private companion object {
        const val PROPERTY = "yajarvis.panelSources"
    }

    private val forbidden = listOf(
        "java.net", "android.", "androidx.", "addJavascriptInterface", "evaluateJavascript", "Socket",
        "ProcessBuilder", "Runtime.getRuntime", "java.io.File", "java.nio.file", "Access-Control", "Thread(",
        "System.getenv", "Class.forName", "local.yajarvis.audio", "local.yajarvis.speech", "local.yajarvis.session",
        "local.yajarvis.kotlin.app", "loadLibrary",
        // InputStream bulk reads need API 33; the app has minSdk 30 (YJ-071 F1). PanelAssets uses a bounded loop.
        "readNBytes", "readAllBytes", "transferTo", "readBytes("
    )

    @Test
    fun panelSourcesHaveNoForbiddenReference() {
        val path = System.getProperty(PROPERTY)
        assertNotNull("System property $PROPERTY is missing", path)
        val dir = File(path!!)
        assertTrue("Missing ${dir.absolutePath}", dir.isDirectory)
        val files = dir.walkTopDown().filter { it.isFile }.toList()
        assertEquals(
            setOf("FlatJson.kt", "PanelApi.kt", "PanelAssets.kt", "BridgeEnvelope.kt", "PanelGate.kt", "PanelSettingsContract.kt"),
            files.map { it.name }.toSet()
        )
        for (file in files) {
            val text = file.readText()
            for (word in forbidden) assertFalse("${file.name} names $word", text.contains(word, ignoreCase = true))
        }
    }

    @Test
    fun assetsUseTheBoundedReadLoop() {
        val dir = File(System.getProperty(PROPERTY) ?: return fail("System property $PROPERTY is missing"))
        val text = File(dir, "PanelAssets.kt").readText()
        assertTrue(text.contains("stream.use { readBounded(it, MAX_ASSET_BYTES + 1) }"))
        assertTrue(text.contains("stream.read(buffer, 0, minOf(buffer.size, limit - out.size()))"))
    }

    @Test
    fun handshakeOriginAndWriteOriginAreExact() {
        val dir = File(System.getProperty(PROPERTY) ?: return fail("System property $PROPERTY is missing"))
        val bridge = File(dir, "BridgeEnvelope.kt").readText()
        assertTrue(bridge.contains("const val HANDSHAKE_TARGET_ORIGIN = PanelApi.ORIGIN"))
        assertTrue(bridge.contains("api.writeMembers(HANDSHAKE_TARGET_ORIGIN, rest)"))
        assertTrue(bridge.contains("fun onMessage(message: String?): String = synchronized(lock)"))
        assertTrue(bridge.contains("synchronized(lock) { closed = true }"))
        val api = File(dir, "PanelApi.kt").readText()
        assertTrue(api.contains("if (headers[\"origin\"] != ORIGIN) return error(403, \"bad_origin\")"))
        assertTrue(api.contains("if (origin != ORIGIN) return WriteOutcome(403, errorJson(\"bad_origin\"))"))
        assertFalse("no public write path without the origin", api.contains("fun writeBody(body: ByteArray)"))
    }

    @Test
    fun genericRequestCoreConstructorsAndStateReadAreInternal() {
        val dir = File(System.getProperty(PROPERTY) ?: return fail("System property $PROPERTY is missing"))
        val api = File(dir, "PanelApi.kt").readText()
        assertTrue(api.contains("internal class PanelRequest("))
        assertTrue(api.contains("internal fun handle(request: PanelRequest): PanelResponse = synchronized(lock)"))
        assertTrue(api.contains("class PanelApi internal constructor("))
        assertTrue(api.contains("internal fun stateJsonOrNull(): String? = synchronized(lock) { if (closed) null else stateJson() }"))
        assertTrue(api.contains("private fun stateJson(): String? = settings.stateJsonOrNull()"))
        assertFalse("no public state read without the closed check", Regex("(?m)^    fun stateJson\\(").containsMatchIn(api))
        val bridge = File(dir, "BridgeEnvelope.kt").readText()
        assertTrue(bridge.contains("class PanelBridge internal constructor("))
        assertTrue(bridge.contains("api.stateJsonOrNull() ?: return reply(id, 410, PanelApi.errorJson(\"closed\"))"))
        assertFalse(bridge.contains("api.stateJson()"))
        val gate = File(dir, "PanelGate.kt").readText()
        assertTrue(gate.contains("class Opened internal constructor(val api: PanelApi, val bridge: PanelBridge)"))
        assertEquals("the factory is the only creator outside tests", 1, Regex("PanelApi\\(repository").findAll(gate + api + bridge).count())
    }

    /**
     * YJ-114: the settings contract is transport-independent. It knows no origin, host, header, bridge or WebView
     * rule, it writes only as the web writer, and the WebView session keeps its own private contract instance.
     */
    @Test
    fun settingsContractHasNoTransportRuleAndAPrivateWebViewInstance() {
        val dir = File(System.getProperty(PROPERTY) ?: return fail("System property $PROPERTY is missing"))
        val contract = File(dir, "PanelSettingsContract.kt").readText()
        for (word in listOf("ORIGIN", "HOST", "Origin", "Host", "HANDSHAKE", "PanelApi", "PanelBridge", "PanelIntercept", "intercept(", "header", "Writer.NATIVE", "Cookie")) {
            assertFalse("PanelSettingsContract.kt names $word", contract.contains(word))
        }
        assertEquals("one write call, as the web writer", 1, contract.occurrences("repository.update("))
        assertTrue(contract.contains("repository.update(revision.value, patch, Writer.WEB)"))
        assertTrue(contract.contains("class PanelSettingsContract internal constructor("))
        assertTrue(contract.contains("fun read(): WriteOutcome = synchronized(lock)"))
        assertTrue(contract.contains("fun update(body: ByteArray): WriteOutcome = synchronized(lock)"))
        assertTrue(contract.contains("internal fun updateMembers(members: Map<String, JsonValue>): WriteOutcome = synchronized(lock)"))
        assertTrue(contract.contains("internal fun stateJsonOrNull(): String? = synchronized(lock) { if (closed) null else stateJson() }"))
        assertTrue(contract.contains("synchronized(lock) { closed = true }"))

        val api = File(dir, "PanelApi.kt").readText()
        assertTrue(api.contains("private val settings = PanelSettingsContract(repository, available)"))
        assertTrue("closing the WebView session closes its contract", api.contains("synchronized(lock) { closed = true; settings.close() }"))
        assertFalse("the WebView session never exposes its contract", Regex("(?m)^    (val|var|fun|internal val|internal fun) settings").containsMatchIn(api))
        val bridge = File(dir, "BridgeEnvelope.kt").readText()
        assertFalse("the bridge writes only through the origin check of the API", bridge.contains("PanelSettingsContract"))
        assertFalse(bridge.contains("updateMembers"))
        val gate = File(dir, "PanelGate.kt").readText()
        assertTrue(gate.contains("class Opened internal constructor(val settings: PanelSettingsContract) : SettingsOpen"))
        assertEquals(
            "PanelApi and PanelGate.openSettings are the only creators outside tests",
            2, Regex("PanelSettingsContract\\(repository").findAll(gate + api + bridge + contract).count()
        )
    }

    @Test
    fun onlyPanelAssetsReadsTheClasspath() {
        val dir = File(System.getProperty(PROPERTY) ?: return fail("System property $PROPERTY is missing"))
        for (file in dir.walkTopDown().filter { it.isFile }) {
            val reads = file.readText().contains("getResourceAsStream")
            assertEquals(file.name, file.name == "PanelAssets.kt", reads)
        }
    }
}
