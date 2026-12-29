package local.yajarvis.settings

import java.io.File
import org.junit.Assert.*
import org.junit.Test

/**
 * The settings package stays pure: no platform, file, network, process, thread or text-format code, and no
 * reference to the audio, speech or session runners. Gradle runs the tests of :domain with the module directory
 * as the working directory, so the relative path below is exact; the test fails when the directory is missing.
 */
class SettingsSourcePolicyTest {
    private val dir = File("src/main/kotlin/settings")

    private val forbidden = listOf(
        "android.", "java.io", "java.nio", "java.net", "javax.", "Thread", "Runtime.", "ProcessBuilder",
        "Socket", "URL(", "kotlinx.", "org.json", "local.yajarvis.audio", "local.yajarvis.speech",
        "local.yajarvis.session", "local.yajarvis.kotlin.app", "Permission", "token", "prompt", "password"
    )

    @Test
    fun settingsSourcesHaveNoForbiddenReference() {
        assertTrue("Missing ${dir.absolutePath}", dir.isDirectory)
        val files = dir.walkTopDown().filter { it.isFile && it.name.endsWith(".kt") }.toList()
        assertEquals(setOf("Settings.kt", "SettingsRepository.kt", "DisplayPreferences.kt", "StagedSettingsStore.kt"), files.map { it.name }.toSet())
        for (file in files) {
            val text = file.readText()
            for (word in forbidden) assertFalse("${file.name} names $word", text.contains(word, ignoreCase = true))
        }
    }
}
