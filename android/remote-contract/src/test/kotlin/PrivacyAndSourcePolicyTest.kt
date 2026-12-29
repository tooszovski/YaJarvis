package local.yajarvis.remote

import java.io.File
import local.yajarvis.remote.ai.AiBlock
import local.yajarvis.remote.ai.AiCodecs
import local.yajarvis.remote.ai.AiConfiguration
import local.yajarvis.remote.ai.AiOutcome
import local.yajarvis.remote.ai.AiProvider
import local.yajarvis.remote.ai.AiText
import local.yajarvis.remote.ai.ApprovalResult
import local.yajarvis.remote.ai.DraftResult
import local.yajarvis.remote.ai.ExternalAiCoordinator
import local.yajarvis.remote.ai.ModelProfile
import local.yajarvis.remote.ai.ModelRegistry
import local.yajarvis.remote.ai.TypedDraft
import local.yajarvis.remote.scenario.CatalogResult
import local.yajarvis.remote.scenario.ScenarioCodec
import local.yajarvis.remote.scenario.ScenarioFailure
import local.yajarvis.remote.scenario.ScenarioId
import local.yajarvis.remote.scenario.ScenarioOutcome
import local.yajarvis.remote.scenario.ScenarioRefusal
import local.yajarvis.remote.scenario.ScenarioText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PrivacyAndSourcePolicyTest {
    private fun assertClean(vararg values: Any?) {
        for (value in values) {
            val text = value.toString()
            assertFalse(text, text.contains(USER_CANARY))
            assertFalse(text, text.contains(CREDENTIAL_CANARY))
        }
    }

    @Test
    fun userTextNeverAppearsInToStringOfAnyContractValue() {
        val model = ModelProfile(AiProvider.OPENAI, "synthetic-openai", "synthetic-model-a", "Синтетическая A")
        val clock = FakeClock()
        val transport = RecordingTransport { _, _ ->
            response(200, """{"status":"completed","error":null,"output":[{"type":"message","role":"assistant",""" +
                """"content":[{"type":"output_text","text":"$USER_CANARY"}]}]}""")
        }
        val coordinator = ExternalAiCoordinator(
            clock,
            { AiConfiguration(AiProvider.OPENAI, model.id, enabled = true, generation = 1) },
            { CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 1) },
            RemoteBinding.Connected(transport),
            ModelRegistry(listOf(model))
        )
        coordinator.enterForeground()
        val draft = (TypedDraft.fromAiKeyboard(USER_CANARY) as DraftResult.Valid).draft
        val preview = coordinator.preview(draft)
        val ask = (coordinator.approve(preview) as ApprovalResult.Approved).ask
        val outcome = coordinator.send(ask)
        // The answer is shown on purpose, but no toString leaks it.
        assertEquals(USER_CANARY, AiText.outcome(outcome))
        val request = transport.requests.single()
        assertTrue(bodyText(request)!!.contains(USER_CANARY))
        assertClean(draft, preview, ask, outcome, request, transport.requests, coordinator)
    }

    @Test
    fun statusTextsCarryNoUserTextOrCredential() {
        val texts = AiBlock.entries.map(AiText::block) +
            ScenarioRefusal.entries.map(ScenarioText::refusal) +
            ScenarioFailure.entries.map(ScenarioText::failure) +
            listOf(
                AiText.outcome(AiOutcome.Refused), AiText.outcome(AiOutcome.ProtocolFailure),
                ScenarioText.outcome(ScenarioOutcome.Unknown)
            )
        for (text in texts) {
            assertClean(text)
            assertFalse(text, text.contains("Готово"))
            assertFalse(text, text.contains("включён"))
        }
    }

    @Test
    fun noContractTypeCanHoldACredentialValue() {
        // Status and generation only.
        assertEquals(setOf("status", "generation"), CredentialState::class.java.declaredFields.map { it.name }.toSet())
        // No request carries a credential header; the transport adds it from a scoped accessor.
        val requests = listOf(ScenarioCodec.catalogRequest(1)) + AiProvider.entries.map { provider ->
            AiCodecs.of(provider).request(
                ModelProfile(provider, "synthetic-${provider.name.lowercase()}", "synthetic-model", "Синтетическая"),
                "x",
                1
            )
        }
        for (request in requests) {
            assertTrue(request.fixedHeaders.none { (name, _) ->
                name.equals("Authorization", ignoreCase = true) || name.equals("x-goog-api-key", ignoreCase = true) ||
                    name.equals("Cookie", ignoreCase = true)
            })
            assertEquals(request.credential.namespace == CredentialNamespace.SCENARIOS, request.host == RemoteHost.YANDEX_IOT)
        }
    }

    @Test
    fun scenarioAndAiNamespacesNeverShareASlot() {
        assertEquals(CredentialNamespace.SCENARIOS, ScenarioCodec.catalogRequest(1).credential.namespace)
        for (provider in AiProvider.entries) assertEquals(CredentialNamespace.EXTERNAL_AI, provider.credential.namespace)
        assertEquals(AiProvider.entries.size, AiProvider.entries.map { it.credential }.toSet().size)
    }

    @Test
    fun catalogFailureNeverLeaksBody() {
        val body = """{"status":"error","message":"$USER_CANARY"}"""
        val result = ScenarioCodec.decodeCatalog(200, body.toByteArray(), 1)
        assertClean(result, (result as CatalogResult.Failed).failure, ScenarioText.catalog(result))
    }

    @Test
    fun mainSourcesHoldNoNetworkLoggingOrTestDoubleCode() {
        val root = File(requireNotNull(System.getProperty("yajarvis.remoteContractSources")) {
            "android/remote-contract/build.gradle.kts passes yajarvis.remoteContractSources"
        })
        val files = root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        assertTrue("no main sources found in $root", files.size >= 10)
        val forbidden = listOf(
            "java.net", "javax.net", "HttpURLConnection", "okhttp", "ktor", "retrofit", "WebView",
            "println(", "printStackTrace", "System.getenv", "System.getProperty", "ProcessBuilder",
            "Runtime.getRuntime", "Thread.sleep", "android.util", "Log.d(", "Log.i(", "Log.e(", "Log.w(",
            "SharedPreferences", "KeyStore", "synthetic", "RemoteBinding.Connected("
        )
        val doubles = Regex("""\b(class|object)\s+\w*(Mock|Fake|Stub|Recording)\w*""")
        for (file in files) {
            val text = file.readText()
            for (token in forbidden) assertFalse("${file.name} contains $token", text.contains(token, ignoreCase = true))
            assertFalse("${file.name} declares a test double", doubles.containsMatchIn(text))
            // Only the codecs build requests, so a caller can never pass a host, a path or a header.
            if (CONSTRUCTOR_CALL.containsMatchIn(text) && file.name !in setOf("ScenarioCodec.kt", "AiCodecs.kt")) {
                throw AssertionError("${file.name} builds a WireRequest")
            }
            // Only exchange() calls a transport, so every call has a send permit and the checks that do not trust it.
            if (Regex("""\.execute\s*\(""").containsMatchIn(text) && file.name != "RemoteContract.kt") {
                throw AssertionError("${file.name} calls a transport outside exchange()")
            }
        }
    }

    @Test
    fun constructorGuardFindsEveryCallFormAndNothingElse() {
        // Positive fixtures: each form that calls or references the constructor.
        val calls = listOf(
            "WireRequest(", "WireRequest (", "WireRequest\n(", "= local.yajarvis.remote.WireRequest(host",
            "::WireRequest", ":: WireRequest", "map(::WireRequest)"
        )
        for (call in calls) assertTrue(call, CONSTRUCTOR_CALL.containsMatchIn(call))
        // Negative fixtures: the declaration, type uses, KDoc links, other names and the redacted toString form.
        val others = listOf(
            "class WireRequest internal constructor(",
            "fun request(model: ModelProfile): WireRequest {",
            "val list: List<WireRequest> = emptyList()",
            "[WireRequest.credentialGeneration]",
            "MyWireRequest(",
            "\"WireRequest[\$method \${host.authority}\$path, body=\$bodySize bytes]\""
        )
        for (other in others) assertFalse(other, CONSTRUCTOR_CALL.containsMatchIn(other))
        // The redacted form of a real request does not look like a constructor call.
        val id = requireNotNull(ScenarioId.parse("aaaaaaaa-0000-4000-8000-000000000001"))
        for (request in listOf(ScenarioCodec.catalogRequest(1), ScenarioCodec.launchRequest(id, 1))) {
            val text = request.toString()
            assertTrue(text, text.startsWith("WireRequest["))
            assertFalse(text, CONSTRUCTOR_CALL.containsMatchIn(text))
        }
    }

    private companion object {
        /** A call or a reference of the WireRequest constructor. Strings are not exempt: the redacted form avoids it. */
        val CONSTRUCTOR_CALL = Regex("""\bWireRequest\s*\(|::\s*WireRequest\b""")
    }
}
