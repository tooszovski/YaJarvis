package local.yajarvis.connected.session

import java.io.File
import local.yajarvis.remote.ai.DraftResult
import local.yajarvis.remote.ai.TypedDraft
import local.yajarvis.remote.scenario.ScenarioSlot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Privacy of every text and source rules of the main sources (YJ-184). */
class SessionPolicyTest {

    private val secrets = listOf(TOKEN_CANARY, NEW_TOKEN_CANARY, KEY_CANARY)

    private fun assertClean(rig: Rig, where: String) {
        val p = rig.projection()
        for (text in texts(p) + listOf(rig.session.toString(), rig.leases.toString(), rig.health.toString(), rig.vault.toString())) {
            for (secret in secrets) assertFalse("$where: a secret in '$text'", text.contains(secret))
        }
        // Owner content never reaches a toString.
        for (content in listOf(PROMPT, ANSWER, "Свет", "scn-light")) {
            assertFalse("$where: owner content in toString", p.toString().contains(content))
            assertFalse("$where: owner content in toString", p.scenarios.toString().contains(content))
            assertFalse("$where: owner content in toString", p.ai.toString().contains(content))
        }
    }

    @Test
    fun noSecretReachesAnyTextToStringOrRecordAlongTheWholeFlow() {
        val rig = Rig()
        rig.session.enter(SessionScreen.CREDENTIALS)
        accepted(rig.session.beginCredentialEntry(YANDEX))
        accepted(rig.session.acceptEntryNotice())
        for (c in TOKEN_CANARY) {
            accepted(rig.session.typeCredentialChar(c))
            assertClean(rig, "typing")
        }
        accepted(rig.session.saveCredentialEntry())
        assertClean(rig, "saved, writer pending")
        rig.writer.runAll()
        assertClean(rig, "saved")
        rig.saveCredential(YANDEX, NEW_TOKEN_CANARY)
        assertClean(rig, "replaced")
        val catalog = rig.loadCatalog()
        assertClean(rig, "catalog")
        accepted(rig.session.bindScenario(ScenarioSlot.ONE, catalog.serial, 0))
        rig.writer.runAll()
        accepted(rig.session.previewScenario(ScenarioSlot.ONE))
        assertClean(rig, "card")
        accepted(rig.session.launchScenario(checkNotNull(rig.projection().scenarios.card).serial))
        rig.remote.runAll()
        rig.writer.runAll()
        assertClean(rig, "launched")
        rig.readyAi()
        val draft = (TypedDraft.fromAiKeyboard(PROMPT) as DraftResult.Valid).draft
        accepted(rig.session.previewAi(draft))
        assertClean(rig, "preview")
        accepted(rig.session.sendAi(checkNotNull(rig.projection().ai.preview).serial))
        rig.remote.runAll()
        rig.writer.runAll()
        assertClean(rig, "answer")
        rig.transport.status = { 401 }
        accepted(rig.session.previewAi(draft))
        accepted(rig.session.sendAi(checkNotNull(rig.projection().ai.preview).serial))
        rig.remote.runAll()
        rig.writer.runAll()
        assertClean(rig, "rejected")
        rig.session.enter(SessionScreen.CREDENTIALS)
        accepted(rig.session.requestCredentialRemoval(YANDEX))
        accepted(rig.session.confirmCredentialRemoval(YANDEX))
        rig.writer.runAll()
        assertClean(rig, "removed")
        // The vault records hold no plaintext of any value.
        for (record in rig.files.allBytes()) {
            val text = record.toString(Charsets.ISO_8859_1)
            for (secret in secrets) assertFalse(text.contains(secret))
        }
        // The secrets reached only the transport, as the request credential.
        assertEquals(setOf(NEW_TOKEN_CANARY, KEY_CANARY), rig.transport.sent.map { it.secret }.toSet())
    }

    @Test
    fun mainSourcesFollowTheSessionRules() {
        val path = System.getProperty("yajarvis.connectedSessionSources")
        assertTrue("yajarvis.connectedSessionSources is not set", !path.isNullOrEmpty())
        val files = File(path).walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        assertTrue("no main sources found in $path", files.isNotEmpty())
        val all = files.associate { it.name to it.readText() }
        for ((name, text) in all) {
            for (word in FORBIDDEN) assertFalse("$name contains '$word'", text.contains(word))
            // No String made from a secret buffer.
            assertFalse("$name makes a String from chars", Regex("(?<![A-Za-z0-9_])String\\(").containsMatchIn(text))
        }
        val joined = all.values.joinToString("\n")
        // One call site each: the open, the rejection report, the explicit cleanup retry, the stage and the sends.
        for (call in listOf(
            "repository.open(", ".rejectCredential(", "provisioning.retryKeyCleanup(", "provisioning.stage(",
            "scenario.loadCatalog(", "scenario.launch(", "ai.send("
        )) {
            assertEquals("call sites of $call", 1, Regex(Regex.escape(call)).findAll(joined).count())
        }
        // The check GET before each launch is never switched off.
        assertTrue(joined.contains("verifyBeforeLaunch = true"))
        assertFalse(joined.contains("verifyBeforeLaunch = false"))
        // Closed by default: the gates, the binding.
        val session = all.getValue("ConnectedSession.kt")
        assertTrue(session.contains("val gates: SessionGates = SessionGates.CLOSED"))
        assertTrue(session.contains("binding: RemoteBinding = RemoteBinding.UnavailableInBuild"))
        val ports = all.getValue("SessionPorts.kt")
        for (gate in listOf("transport", "vault", "yandex", "ai")) {
            assertTrue("gate $gate is not false by default", ports.contains("val $gate: Boolean = false"))
        }
        // The credential buffer is a CharArray in one place; the only String of the session never holds it.
        assertTrue(all.getValue("CredentialEntry.kt").contains("private val buffer = CharArray(MAX_LENGTH)"))
    }

    private companion object {
        val FORBIDDEN = listOf(
            // No network code of its own: the transport is a port.
            "java.net", "javax.net", "Socket", "HttpURLConnection", "OkHttp", "http://", "https://",
            // No platform storage, crypto, key store, UI state or clipboard.
            "javax.crypto", "java.security", "KeyStore", "android.", "SharedPreferences", "DataStore", "Bundle",
            "rememberSaveable", "Clipboard", "java.io", "java.nio", "kotlin.io", "Serializable",
            // No log, telemetry, sleep, reflection or test double.
            "println", "Log.", "printStackTrace", "Telemetry", "Analytics", "Firebase", "Thread.sleep", "reflect",
            "Class.forName", "Fake", "canary",
            // No secret conversion, no send boundary of its own, no binding of its own, no draft of its own.
            "toCharArray", "toByteArray", "concatToString", ".consume()", "RemoteBinding.Connected(", "fromAiKeyboard(",
            // No background work and no retry loop of its own.
            "ScheduledExecutor", "Timer(", "while (true)"
        )
    }
}
