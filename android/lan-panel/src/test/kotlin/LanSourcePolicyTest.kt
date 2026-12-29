package local.yajarvis.lan

import java.io.File
import org.junit.Assert.*
import org.junit.Test

/**
 * The LAN core stays pure JVM (YJ-122): no listener, no network, no TLS implementation, no platform API, no own
 * time or entropy source, no thread of its own and no log output. android/lan-panel/build.gradle.kts passes the
 * source directory in the system property [PROPERTY] and declares it as a test input.
 */
class LanSourcePolicyTest {
    private companion object {
        const val PROPERTY = "yajarvis.lanPanelSources"
    }

    private val forbidden = listOf(
        "java.net", "javax.net", "javax.crypto", "java.security", "android.", "androidx.", "Socket", "SSLContext",
        "SSLEngine", "ProcessBuilder", "Runtime.getRuntime", "java.io", "java.nio", "Thread(", "Executor",
        "System.getenv", "System.getProperty", "System.currentTimeMillis", "System.nanoTime", "SecureRandom",
        "java.util.Random", "kotlin.random", "Class.forName", "loadLibrary", "println", "printStackTrace",
        "Access-Control", "local.yajarvis.audio", "local.yajarvis.speech", "local.yajarvis.session",
        "local.yajarvis.kotlin.app", "addJavascriptInterface", "readAllBytes", "readNBytes", "transferTo"
    )

    private fun sources(): Map<String, String> {
        val path = System.getProperty(PROPERTY)
        assertNotNull("System property $PROPERTY is missing", path)
        val dir = File(path!!)
        assertTrue("Missing ${dir.absolutePath}", dir.isDirectory)
        return dir.walkTopDown().filter { it.isFile }.associate { it.name to it.readText() }
    }

    @Test
    fun lanSourcesHaveNoForbiddenReference() {
        val files = sources()
        assertEquals(setOf("LanPanelServer.kt", "LanSessionGate.kt", "LanRequestPolicy.kt"), files.keys)
        for ((name, text) in files) {
            for (word in forbidden) assertFalse("$name names $word", text.contains(word, ignoreCase = true))
        }
    }

    /** Settings reach the repository only through the contract of `PanelGate.openSettings`, as the web writer. */
    @Test
    fun settingsGoOnlyThroughTheOpenedContract() {
        val files = sources()
        val all = files.values.joinToString("\n")
        for (word in listOf("SettingsRepository", "repository.update(", "Writer.", "updateMembers", "PanelApi(", "PanelBridge")) {
            assertFalse("LAN sources name $word", all.contains(word))
        }
        val server = files.getValue("LanPanelServer.kt")
        assertEquals("one write call", 1, Regex("\\.contract\\.update\\(").findAll(all).count())
        assertTrue(server.contains("granted.session.contract.update(r.body)"))
        val gate = files.getValue("LanSessionGate.kt")
        assertTrue("sessions come from the injected opener only", gate.contains("openSettings()"))
        assertEquals(1, Regex("openSettings\\(\\)").findAll(all).count())
    }

    /** No path enables the gate from a request: only the native caller of `enable` does. */
    @Test
    fun noRequestPathEnablesTheGate() {
        val server = sources().getValue("LanPanelServer.kt")
        assertFalse(server.contains("gate.enable("))
        assertFalse(server.contains("gate.armPairing("))
        assertFalse(server.contains("gate.approvePairing("))
    }
}
