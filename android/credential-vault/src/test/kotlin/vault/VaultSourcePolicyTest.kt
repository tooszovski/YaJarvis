package local.yajarvis.credential.vault

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * YJ-172: the main sources of :credential-vault stay a pure JVM engine. No network, no platform API, no platform key
 * store or crypto provider (only the ports), no file or process access, no log, no sleep, no test double, and no
 * way to turn secret bytes into text. Gradle passes the exact directory (see build.gradle.kts).
 */
class VaultSourcePolicyTest {
    @Test
    fun mainSourcesHoldNoNetworkPlatformLoggingOrTextFromBytes() {
        val path = System.getProperty("yajarvis.credentialVaultSources")
        assertTrue("yajarvis.credentialVaultSources is not set", !path.isNullOrEmpty())
        val files = File(path).walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        assertTrue("no main sources found in $path", files.isNotEmpty())
        for (file in files) {
            val text = file.readText()
            for (word in FORBIDDEN) assertFalse("${file.name} contains '$word'", text.contains(word))
            for (pattern in FORBIDDEN_PATTERNS) {
                assertFalse("${file.name} matches '${pattern.pattern}'", pattern.containsMatchIn(text))
            }
        }
    }

    private companion object {
        val FORBIDDEN = listOf(
            // Network and platform.
            "java.net", "javax.", "android.", "Socket", "URL", "Http", "KeyStore", "Keystore",
            // Files and processes: only the DurableFiles port touches storage.
            "java.io", "java.nio", "kotlin.io", "System.", "Runtime.getRuntime", "ProcessBuilder", "Thread.sleep",
            "reflect", "Class.forName", "Serializable", "Preferences", "DataStore",
            // Logs.
            "println", "Log.", "printStackTrace", "Logger",
            // Secret bytes never become text.
            "decodeToString", "toCharArray", "contentToString", "joinToString(\"\")", "Charsets", "StringBuilder",
            // Test doubles.
            "Fake", "Toy", "Simulated", "canary"
        )

        /** `String(bytes)` and similar constructors; `toString(` does not match because of the word boundary. */
        val FORBIDDEN_PATTERNS = listOf(Regex("""\bString\("""), Regex("""\bCharArray\(\s*\w"""))
    }
}
