package local.yajarvis.remote.ai

import local.yajarvis.remote.AuthScheme
import local.yajarvis.remote.CredentialSlot
import local.yajarvis.remote.CredentialState
import local.yajarvis.remote.CredentialStatus
import local.yajarvis.remote.CredentialStatusSource
import local.yajarvis.remote.FakeClock
import local.yajarvis.remote.HttpMethod
import local.yajarvis.remote.Json
import local.yajarvis.remote.RecordingTransport
import local.yajarvis.remote.RemoteBinding
import local.yajarvis.remote.RemoteBudget
import local.yajarvis.remote.RemoteHost
import local.yajarvis.remote.StrictJson
import local.yajarvis.remote.WireRequest
import local.yajarvis.remote.bodyText
import local.yajarvis.remote.response
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * YJ-191 / G5: golden fixtures of the reviewed model profiles. The request goldens are the exact bytes. The response
 * goldens follow the field shapes of the saved official documentation (PROVIDER-EVIDENCE.md); every value in them
 * is an invented test value, not a captured provider answer. Nothing here opens a connection.
 */
class ReviewedProfileTest {
    private val openAi = ModelRegistry.OPENAI_GPT_6_1_TERRA
    private val gemini = ModelRegistry.GEMINI_4_HYDROGEN
    private val grok = ModelRegistry.GROK_4_20_NON_REASONING

    private fun decode(provider: AiProvider, json: String, status: Int = 200) =
        AiCodecs.decode(provider, status, json.toByteArray(Charsets.UTF_8))

    private fun keys(json: Json?): Set<String> = (json as Json.Obj).fields.keys

    private fun parsed(request: WireRequest): Json.Obj =
        StrictJson.parse(bodyText(request)!!, RemoteBudget.EXTERNAL_AI.json) as Json.Obj

    // Registry: closed, one exact ID per provider.

    @Test
    fun theRegistryHoldsExactlyTheThreeReviewedProfiles() {
        val reviewed = ModelRegistry.REVIEWED
        assertEquals(listOf(openAi, gemini, grok), reviewed.profiles)
        for (provider in AiProvider.entries) assertEquals(provider.name, 1, reviewed.forProvider(provider).size)
        assertSame(openAi, reviewed.find(AiProvider.OPENAI, "gpt-6.1-terra"))
        assertSame(gemini, reviewed.find(AiProvider.GEMINI, "gemini-4-hydrogen"))
        assertSame(grok, reviewed.find(AiProvider.GROK, "grok-4.20-0309-non-reasoning"))
        assertEquals("gpt-6.1-terra", openAi.wireModel)
        assertEquals("gemini-4-hydrogen", gemini.wireModel)
        assertEquals("grok-4.20-0309-non-reasoning", grok.wireModel)
        assertSame(ReasoningControl.OPENAI_EFFORT_NONE, openAi.reasoning)
        assertSame(ReasoningControl.GEMINI_THINKING_LOW, gemini.reasoning)
        assertSame(ReasoningControl.NOT_SENT, grok.reasoning)
        for (profile in reviewed.profiles) assertEquals(profile.provider, AiProvider.entries[reviewed.profiles.indexOf(profile)])
    }

    @Test
    fun aliasesOtherVersionsAndForeignIdsAreNeverFound() {
        val refused: List<Pair<AiProvider, String?>> = listOf(
            AiProvider.OPENAI to null, AiProvider.OPENAI to "", AiProvider.OPENAI to "GPT-6.1-terra",
            AiProvider.OPENAI to "gpt-6.1-terra-latest", AiProvider.OPENAI to "gpt-5-mini", AiProvider.OPENAI to "gpt-6.3-astra",
            AiProvider.OPENAI to "gemini-4-hydrogen", AiProvider.OPENAI to "grok-4.20-0309-non-reasoning",
            AiProvider.GEMINI to "models/gemini-4-hydrogen", AiProvider.GEMINI to "gemini-4-hydrogen-latest",
            AiProvider.GEMINI to "gemini-helium", AiProvider.GEMINI to "gpt-6.1-terra",
            AiProvider.GROK to "grok-4.20-non-reasoning", AiProvider.GROK to "grok-4.20-non-reasoning-latest",
            AiProvider.GROK to "grok-4.20-0309-reasoning", AiProvider.GROK to "grok-4.7", AiProvider.GROK to "latest",
            AiProvider.GROK to "gpt-6.1-terra"
        )
        for ((provider, id) in refused) assertNull("$provider $id", ModelRegistry.REVIEWED.find(provider, id))
    }

    @Test
    fun aReasoningControlFitsOnlyItsOwnProvider() {
        assertThrows(IllegalArgumentException::class.java) {
            ModelProfile(AiProvider.GROK, "x-grok", "x-grok", "X", ReasoningControl.OPENAI_EFFORT_NONE)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ModelProfile(AiProvider.GROK, "x-grok", "x-grok", "X", ReasoningControl.GEMINI_THINKING_LOW)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ModelProfile(AiProvider.OPENAI, "x-openai", "x-openai", "X", ReasoningControl.GEMINI_THINKING_LOW)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ModelProfile(AiProvider.GEMINI, "x-gemini", "x-gemini", "X", ReasoningControl.OPENAI_EFFORT_NONE)
        }
        for (provider in AiProvider.entries) {
            val id = "x-${provider.name.lowercase()}"
            assertSame(ReasoningControl.NOT_SENT, ModelProfile(provider, id, id, "X").reasoning)
        }
    }

    // Positive request goldens: exact bytes, fixed host, path and credential header.

    @Test
    fun openAiGoldenRequest() {
        val request = OpenAiCodec.request(openAi, "Привет, Джарвис", 5)
        assertSame(RemoteHost.OPENAI, request.host)
        assertEquals(HttpMethod.POST, request.method)
        assertEquals("/v1/responses", request.path)
        assertSame(AuthScheme.BEARER, request.auth)
        assertSame(CredentialSlot.OPENAI_OWNER_KEY, request.credential)
        assertEquals(5, request.credentialGeneration)
        assertEquals(
            """{"model":"gpt-6.1-terra","input":"Привет, Джарвис","reasoning":{"effort":"none"},""" +
                """"store":false,"stream":false,"max_output_tokens":512}""",
            bodyText(request)
        )
    }

    @Test
    fun geminiGoldenRequest() {
        val request = GeminiCodec.request(gemini, "Привет, Джарвис", 5)
        assertSame(RemoteHost.GEMINI, request.host)
        assertEquals("generativelanguage.googleapis.com", request.host.authority)
        assertEquals(HttpMethod.POST, request.method)
        assertEquals("/v1beta/models/gemini-4-hydrogen:generateContent", request.path)
        assertSame(AuthScheme.GOOGLE_API_KEY, request.auth)
        assertEquals("x-goog-api-key", request.auth.headerName)
        assertSame(CredentialSlot.GEMINI_OWNER_KEY, request.credential)
        assertEquals(
            """{"contents":[{"role":"user","parts":[{"text":"Привет, Джарвис"}]}],""" +
                """"generationConfig":{"candidateCount":1,"maxOutputTokens":512,"thinkingConfig":{"thinkingLevel":"LOW"}}}""",
            bodyText(request)
        )
    }

    @Test
    fun grokGoldenRequest() {
        val request = GrokCodec.request(grok, "Привет, Джарвис", 5)
        assertSame(RemoteHost.GROK, request.host)
        assertEquals("api.grok.com", request.host.authority)
        assertEquals(HttpMethod.POST, request.method)
        assertEquals("/v1/chat/completions", request.path)
        assertSame(AuthScheme.BEARER, request.auth)
        assertSame(CredentialSlot.GROK_OWNER_KEY, request.credential)
        assertEquals(
            """{"model":"grok-4.20-0309-non-reasoning","messages":[{"role":"user","content":"Привет, Джарвис"}],""" +
                """"stream":false,"deferred":false,"n":1,"max_completion_tokens":512}""",
            bodyText(request)
        )
    }

    // Negative request checks: exact field sets, so no tool, stream, background, history, instructions or key field.

    @Test
    fun reviewedRequestsHoldExactlyTheDocumentedFields() {
        val openAiBody = parsed(OpenAiCodec.request(openAi, "x", 1))
        assertEquals(setOf("model", "input", "reasoning", "store", "stream", "max_output_tokens"), keys(openAiBody))
        assertEquals(setOf("effort"), keys(openAiBody["reasoning"]))

        val geminiBody = parsed(GeminiCodec.request(gemini, "x", 1))
        assertEquals(setOf("contents", "generationConfig"), keys(geminiBody))
        assertEquals(setOf("candidateCount", "maxOutputTokens", "thinkingConfig"), keys(geminiBody["generationConfig"]))
        assertEquals(setOf("thinkingLevel"), keys((geminiBody["generationConfig"] as Json.Obj)["thinkingConfig"]))

        val grokBody = parsed(GrokCodec.request(grok, "x", 1))
        assertEquals(setOf("model", "messages", "stream", "deferred", "n", "max_completion_tokens"), keys(grokBody))

        for (profile in ModelRegistry.REVIEWED.profiles) {
            val request = AiCodecs.of(profile.provider).request(profile, "x", 1)
            val body = bodyText(request)!!
            assertFalse(profile.id, request.path.contains('?') || request.path.contains("key", ignoreCase = true))
            for (field in listOf(
                "tools", "tool_choice", "\"stream\":true", "background", "previous_response_id", "conversation",
                "instructions", "system", "temperature", "reasoning_effort", "search_parameters", "include",
                "safety_identifier", "\"user\":", "includeThoughts", "thinkingBudget", "service_tier", "api_key"
            )) assertFalse("${profile.id} holds $field", body.contains(field))
        }
    }

    @Test
    fun theWorstTypedTextStaysUnderTheRequestLimit() {
        // A TypedDraft refuses control characters; the codec is checked with them anyway (six bytes each).
        val worst = listOf("\"".repeat(256), "\u0001".repeat(256), "我".repeat(256), "😀".repeat(128))
        for (profile in ModelRegistry.REVIEWED.profiles) for (text in worst) {
            val request = AiCodecs.of(profile.provider).request(profile, text, 1)
            assertTrue(profile.id, request.bodySize <= RemoteBudget.EXTERNAL_AI.maxRequestBytes)
        }
    }

    // The gates stay closed: a reviewed profile alone sends nothing.

    @Test
    fun theDefaultBuildStaysClosedWithReviewedProfiles() {
        val draft = (TypedDraft.fromAiKeyboard("Привет") as DraftResult.Valid).draft
        val configured = CredentialStatusSource { CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 1) }
        // The default binding is UnavailableInBuild, also with a reviewed profile, consent and a configured key.
        for (profile in ModelRegistry.REVIEWED.profiles) {
            val coordinator = ExternalAiCoordinator(
                FakeClock(), { AiConfiguration(profile.provider, profile.id, enabled = true, generation = 1) }, configured
            )
            coordinator.enterForeground()
            val preview = coordinator.preview(draft)
            assertEquals(profile.id, AiBlock.UNAVAILABLE_IN_BUILD, preview.blocked)
            assertEquals(AiBlock.UNAVAILABLE_IN_BUILD, (coordinator.approve(preview) as ApprovalResult.Refused).reason)
        }
        // The default configuration is disabled and selects no model, even with a test-only connected binding.
        val transport = RecordingTransport { _, _ -> throw AssertionError("nothing may be sent") }
        var config = AiConfiguration()
        val connected = ExternalAiCoordinator(FakeClock(), { config }, configured, RemoteBinding.Connected(transport))
        connected.enterForeground()
        assertEquals(AiBlock.DISABLED, connected.preview(draft).blocked)
        config = config.copy(enabled = true)
        assertEquals(AiBlock.MODEL_UNREVIEWED, connected.preview(draft).blocked)
        assertTrue(transport.requests.isEmpty())
    }

    @Test
    fun aConnectedTestBindingSendsExactlyTheGoldenBytes() {
        val goldens = mapOf(
            AiProvider.OPENAI to bodyText(OpenAiCodec.request(openAi, "Привет", 2)),
            AiProvider.GEMINI to bodyText(GeminiCodec.request(gemini, "Привет", 2)),
            AiProvider.GROK to bodyText(GrokCodec.request(grok, "Привет", 2))
        )
        for (profile in ModelRegistry.REVIEWED.profiles) {
            val transport = RecordingTransport { _, _ -> response(200, docShapeOk(profile.provider)) }
            val coordinator = ExternalAiCoordinator(
                FakeClock(), { AiConfiguration(profile.provider, profile.id, enabled = true, generation = 1) },
                { CredentialState(CredentialStatus.CONFIGURED_UNVERIFIED, 2) }, RemoteBinding.Connected(transport),
                ModelRegistry.REVIEWED
            )
            coordinator.enterForeground()
            val preview = coordinator.preview((TypedDraft.fromAiKeyboard("Привет") as DraftResult.Valid).draft)
            val ask = (coordinator.approve(preview) as ApprovalResult.Approved).ask
            val outcome = coordinator.send(ask)
            assertEquals(profile.id, "Тестовый ответ", (outcome as AiOutcome.Text).value)
            val request = transport.sent.single()
            assertEquals(profile.id, goldens.getValue(profile.provider), bodyText(request))
            assertSame(profile.provider.host, request.host)
            assertSame(profile.provider.credential, request.credential)
        }
    }

    // Positive response goldens in the documented shapes.

    private fun docShapeOk(provider: AiProvider) = when (provider) {
        AiProvider.OPENAI -> OPENAI_DOC_OK
        AiProvider.GEMINI -> GEMINI_DOC_OK
        AiProvider.GROK -> GROK_DOC_OK
    }

    @Test
    fun documentedResponseShapesDecodeToThePlainAnswerOnly() {
        for (provider in AiProvider.entries) {
            assertEquals(provider.name, "Тестовый ответ", (decode(provider, docShapeOk(provider)) as AiOutcome.Text).value)
        }
    }

    @Test
    fun openAiShowsOnlyTheFinalAnswerPhase() {
        fun message(phase: String?, text: String) =
            """{"type":"message","role":"assistant","status":"completed",""" +
                (if (phase == null) "" else """"phase":$phase,""") +
                """"content":[{"type":"output_text","text":"$text","annotations":[]}]}"""
        fun body(vararg items: String) = """{"status":"completed","error":null,"output":[${items.joinToString(",")}]}"""
        val both = decode(AiProvider.OPENAI, body(message("\"commentary\"", "промежуточно"), message("\"final_answer\"", "итог")))
        assertEquals("итог", (both as AiOutcome.Text).value)
        assertEquals("итог", (decode(AiProvider.OPENAI, body(message(null, "итог"))) as AiOutcome.Text).value)
        // Only commentary: nothing to show.
        assertSame(AiOutcome.ProtocolFailure, decode(AiProvider.OPENAI, body(message("\"commentary\"", "промежуточно"))))
        // An undocumented phase or a phase of the wrong type is refused.
        assertSame(AiOutcome.ProtocolFailure, decode(AiProvider.OPENAI, body(message("\"draft\"", "т"))))
        assertSame(AiOutcome.ProtocolFailure, decode(AiProvider.OPENAI, body(message("1", "т"))))
    }

    // Negative response goldens.

    @Test
    fun openAiDocumentedStopsAndUnknownStates() {
        fun incomplete(reason: String) =
            """{"status":"incomplete","error":null,"incomplete_details":{"reason":"$reason"},"output":[]}"""
        assertSame(AiOutcome.Incomplete, decode(AiProvider.OPENAI, incomplete("max_output_tokens")))
        assertSame(AiOutcome.Refused, decode(AiProvider.OPENAI, incomplete("content_filter")))
        assertSame(AiOutcome.Incomplete, decode(AiProvider.OPENAI, incomplete("reasoning_deadline_exceeded")))
        for (status in listOf("queued", "cancelled", "failed", "in_progress", "COMPLETED")) {
            assertSame(status, AiOutcome.ProtocolFailure, decode(AiProvider.OPENAI, OPENAI_DOC_OK.replace("\"completed\",\"error\"", "\"$status\",\"error\"")))
        }
        val search = """{"status":"completed","error":null,"output":[{"type":"web_search_call","id":"ws","status":"completed"}]}"""
        assertSame(AiOutcome.ProtocolFailure, decode(AiProvider.OPENAI, search))
    }

    @Test
    fun geminiDocumentedFinishReasons() {
        fun candidate(reason: String, parts: String = """{"text":"т"}""", role: String = "model") =
            """{"candidates":[{"content":{"role":"$role","parts":[$parts]},"finishReason":"$reason","index":0}]}"""
        assertSame(AiOutcome.Incomplete, decode(AiProvider.GEMINI, candidate("CONTINUATION")))
        for (reason in listOf("LANGUAGE", "ESCALATION", "PUP_LIMITED_DISABLED", "IMAGE_PROHIBITED_CONTENT", "IMAGE_RECITATION")) {
            assertSame(reason, AiOutcome.Refused, decode(AiProvider.GEMINI, candidate(reason)))
        }
        for (reason in listOf(
            "UNEXPECTED_TOOL_CALL", "TOO_MANY_TOOL_CALLS", "MISSING_THOUGHT_SIGNATURE", "MALFORMED_RESPONSE",
            "FINISH_REASON_UNSPECIFIED", "NO_IMAGE", "IMAGE_OTHER", "stop"
        )) assertSame(reason, AiOutcome.ProtocolFailure, decode(AiProvider.GEMINI, candidate(reason)))
        // A server-side tool call, part metadata or a user turn is never plain model text.
        val toolCall = """{"toolCall":{"toolType":"GOOGLE_SEARCH_WEB","args":{}}}"""
        assertSame(AiOutcome.ProtocolFailure, decode(AiProvider.GEMINI, candidate("STOP", toolCall)))
        assertSame(AiOutcome.ProtocolFailure, decode(AiProvider.GEMINI, candidate("STOP", """{"text":"т","partMetadata":{}}""")))
        assertSame(AiOutcome.ProtocolFailure, decode(AiProvider.GEMINI, candidate("STOP", role = "user")))
        // A signed thought is never shown.
        val signed = candidate("STOP", """{"text":"мысль","thought":true,"thoughtSignature":"c2ln"},{"text":"ответ"}""")
        assertEquals("ответ", (decode(AiProvider.GEMINI, signed) as AiOutcome.Text).value)
    }

    @Test
    fun grokReasoningTraceAndCitationsAreNeverShown() {
        val traced = GROK_DOC_OK.replace("\"reasoning_content\":null", "\"reasoning_content\":\"скрытый след\"")
        assertEquals("Тестовый ответ", (decode(AiProvider.GROK, traced) as AiOutcome.Text).value)
        val cited = GROK_DOC_OK.replace("\"service_tier\"", "\"citations\":[\"https://example.invalid/a\"],\"service_tier\"")
        assertEquals("Тестовый ответ", (decode(AiProvider.GROK, cited) as AiOutcome.Text).value)
        // Only "stop" and "length" are documented final reasons; "end_turn", null and any other value are refused.
        for (reason in listOf("\"end_turn\"", "null", "\"tool_calls\"", "\"STOP\"")) {
            val body = GROK_DOC_OK.replace("\"finish_reason\":\"stop\"", "\"finish_reason\":$reason")
            assertSame(reason, AiOutcome.ProtocolFailure, decode(AiProvider.GROK, body))
        }
        assertSame(AiOutcome.Incomplete, decode(AiProvider.GROK, GROK_DOC_OK.replace("\"finish_reason\":\"stop\"", "\"finish_reason\":\"length\"")))
    }

    // Consent texts: third-party processing, cost, retention; no promise of no retention.

    @Test
    fun consentTextsStateProcessingCostAndRetentionWithoutPromises() {
        for (provider in AiProvider.entries) {
            val text = AiText.consent(provider)
            assertTrue(text, text.contains("на своих серверах по своим правилам"))
            val lower = text.lowercase()
            for (promise in listOf(
                "не хранит", "не сохраня", "не сохранит", "без хранения", "удаляет", "удалит", "безопасн", "гарант",
                "конфиденциальн", "не передаёт", "не использует"
            )) assertFalse("$provider: $promise", lower.contains(promise))
        }
        assertTrue(AiText.consent(AiProvider.OPENAI).contains("store=false"))
        assertTrue(AiText.consent(AiProvider.OPENAI).contains("OpenAI может хранить данные"))
        assertTrue(AiText.consent(AiProvider.GEMINI).contains("бесплатном уровне"))
        assertTrue(AiText.consent(AiProvider.GEMINI).contains("улучшения своих продуктов"))
        assertTrue(AiText.consent(AiProvider.GEMINI).contains("токены размышления"))
        assertTrue(AiText.consent(AiProvider.GROK).contains("30 дней"))
        assertTrue(AiText.COST.contains("Оплата") && AiText.COST.contains("отказ"))
        for (profile in ModelRegistry.REVIEWED.profiles) {
            val preview = RequestPreview(profile.provider, profile, "x", null, 0, 0, 0)
            val warning = AiText.warning(preview)
            assertTrue(warning, warning.startsWith("Точный текст уйдёт в ${profile.provider.label} (${profile.label})."))
            assertTrue(warning.contains(AiText.consent(profile.provider)) && warning.endsWith(AiText.COST))
        }
    }

    private companion object {
        /** Responses API shape: a reasoning item, then a final-answer message. Invented values. */
        const val OPENAI_DOC_OK = """{"id":"resp_test","object":"response","created_at":0,"status":"completed",""" +
            """"error":null,"incomplete_details":null,"model":"gpt-6.1-terra","output":[""" +
            """{"id":"rs_test","type":"reasoning","summary":[]},""" +
            """{"id":"msg_test","type":"message","status":"completed","role":"assistant","phase":"final_answer",""" +
            """"content":[{"type":"output_text","text":"Тестовый ответ","annotations":[],"logprobs":[]}]}],""" +
            """"reasoning":{"effort":"none","summary":null},"store":false,"max_output_tokens":512,""" +
            """"usage":{"input_tokens":5,"input_tokens_details":{"cached_tokens":0},"output_tokens":3,""" +
            """"output_tokens_details":{"reasoning_tokens":0},"total_tokens":8}}"""

        /** GenerateContentResponse shape: one candidate, a signed text part, thought token usage. Invented values. */
        const val GEMINI_DOC_OK = """{"candidates":[{"content":{"role":"model","parts":[""" +
            """{"text":"Тестовый ответ","thoughtSignature":"c2ln"}]},"finishReason":"STOP","index":0,"safetyRatings":[]}],""" +
            """"usageMetadata":{"promptTokenCount":5,"candidatesTokenCount":3,"thoughtsTokenCount":40,"totalTokenCount":48},""" +
            """"modelVersion":"gemini-4-hydrogen","responseId":"test-response"}"""

        /** Chat Completions shape: one choice, null reasoning trace and refusal, usage. Invented values. */
        const val GROK_DOC_OK = """{"id":"test-id","object":"chat.completion","created":0,""" +
            """"model":"grok-4.20-0309-non-reasoning","choices":[{"index":0,"message":{"role":"assistant",""" +
            """"content":"Тестовый ответ","reasoning_content":null,"refusal":null},"finish_reason":"stop"}],""" +
            """"usage":{"prompt_tokens":5,"completion_tokens":3,"total_tokens":8,""" +
            """"completion_tokens_details":{"reasoning_tokens":0}},"service_tier":"default","system_fingerprint":"fp_test"}"""
    }
}
