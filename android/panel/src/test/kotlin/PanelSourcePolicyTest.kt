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
        "local.yajarvis.kotlin.app", "loadLibrary"
    )

    @Test
    fun panelSourcesHaveNoForbiddenReference() {
        val path = System.getProperty(PROPERTY)
        assertNotNull("System property $PROPERTY is missing", path)
        val dir = File(path!!)
        assertTrue("Missing ${dir.absolutePath}", dir.isDirectory)
        val files = dir.walkTopDown().filter { it.isFile }.toList()
        assertEquals(setOf("FlatJson.kt", "PanelApi.kt", "PanelAssets.kt", "BridgeEnvelope.kt"), files.map { it.name }.toSet())
        for (file in files) {
            val text = file.readText()
            for (word in forbidden) assertFalse("${file.name} names $word", text.contains(word, ignoreCase = true))
        }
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
