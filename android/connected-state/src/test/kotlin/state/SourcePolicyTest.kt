package local.yajarvis.connected.state

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The main sources of this module stay a pure state writer: no network, no platform storage or key store, no
 * logging, no sleep, no test double, no value buffer, no file, process or reflection access. Gradle passes the exact
 * directory (see build.gradle.kts).
 */
class SourcePolicyTest {
    @Test
    fun mainSourcesHoldNoNetworkStorageLoggingOrTestDoubles() {
        val path = System.getProperty("yajarvis.connectedStateSources")
        assertTrue("yajarvis.connectedStateSources is not set", !path.isNullOrEmpty())
        val files = File(path).walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        assertTrue("no main sources found in $path", files.isNotEmpty())
        for (file in files) {
            val text = file.readText()
            for (word in FORBIDDEN) assertFalse("${file.name} contains '$word'", text.contains(word))
        }
    }

    private companion object {
        val FORBIDDEN = listOf(
            "java.net", "javax.net", "javax.crypto", "java.security", "java.io", "java.nio", "android.",
            "Socket", "URL", "Http", "KeyStore", "Keystore", "SharedPreferences",
            "println", "Log.", "printStackTrace", "Thread.sleep", "Fake", "canary",
            // YJ-127: no credential retention. The writer holds status and generation only, never a value buffer.
            "CharArray", "ByteArray",
            // YJ-157 (C2 review L7): no process, environment, file, reflection or serialization access. The writer
            // persists nothing, so no secret can reach a settings file or a log through it.
            "System.", "Runtime.getRuntime", "ProcessBuilder", "kotlin.io", "File", "reflect", "Class.forName",
            "Preferences", "DataStore", "Serializable", "toCharArray", "toByteArray"
        )
    }
}
