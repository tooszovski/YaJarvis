package local.yajarvis.remote.ai

import local.yajarvis.remote.AuthScheme
import local.yajarvis.remote.CredentialSlot
import local.yajarvis.remote.HttpMethod
import local.yajarvis.remote.RemoteHost
import local.yajarvis.remote.bodyText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Synthetic model profiles and answers. They claim no model availability. */
internal object AiFixtures {
    val OPENAI = ModelProfile(AiProvider.OPENAI, "synthetic-openai", "synthetic-model-a", "Синтетическая A")
    val GEMINI = ModelProfile(AiProvider.GEMINI, "synthetic-gemini", "synthetic-model-b", "Синтетическая B")
    val GROK = ModelProfile(AiProvider.GROK, "synthetic-grok", "synthetic-model-c", "Синтетическая C")
    val REGISTRY = ModelRegistry(listOf(OPENAI, GEMINI, GROK))

    fun model(provider: AiProvider) = when (provider) {
        AiProvider.OPENAI -> OPENAI
        AiProvider.GEMINI -> GEMINI
        AiProvider.GROK -> GROK
    }

    const val OPENAI_OK = """{"id":"resp_synthetic","object":"response","status":"completed","error":null,""" +
        """"incomplete_details":null,"output":[{"type":"reasoning","id":"rs_1","summary":[]},""" +
        """{"type":"message","id":"msg_1","status":"completed","role":"assistant",""" +
        """"content":[{"type":"output_text","text":"Синтетический ответ","annotations":[]}]}]}"""

    const val GEMINI_OK = """{"candidates":[{"content":{"role":"model","parts":[""" +
        """{"text":"скрытое размышление","thought":true},{"text":"Синтетический ответ"}]},""" +
        """"finishReason":"STOP","index":0}],"usageMetadata":{"promptTokenCount":3}}"""

    const val GROK_OK = """{"id":"synthetic","object":"chat.completion","choices":[{"index":0,""" +
        """"message":{"role":"assistant","content":"Синтетический ответ","refusal":null},""" +
        """"finish_reason":"stop"}],"usage":{"prompt_tokens":3}}"""

    fun ok(provider: AiProvider) = when (provider) {
        AiProvider.OPENAI -> OPENAI_OK
        AiProvider.GEMINI -> GEMINI_OK
        AiProvider.GROK -> GROK_OK
    }
}

class AiCodecTest {
    private fun decode(provider: AiProvider, json: String, status: Int = 200) =
        AiCodecs.decode(provider, status, json.toByteArray(Charsets.UTF_8))

    @Test
    fun openAiRequestIsTheMinimalResponsesCall() {
        val request = OpenAiCodec.request(AiFixtures.OPENAI, "Привет, Джарвис", 5)
        assertSame(RemoteHost.OPENAI, request.host)
        assertEquals("api.openai.com", request.host.authority)
        assertEquals(HttpMethod.POST, request.method)
        assertEquals("/v1/responses", request.path)
        assertSame(AuthScheme.BEARER, request.auth)
        assertSame(CredentialSlot.OPENAI_OWNER_KEY, request.credential)
        assertEquals(5, request.credentialGeneration)
        assertEquals("application/json", request.contentType)
        assertEquals(
            """{"model":"synthetic-model-a","input":"Привет, Джарвис","store":false,"stream":false,"max_output_tokens":512}""",
            bodyText(request)
        )
    }

    @Test
    fun geminiRequestUsesTheHeaderKeyAndTheReviewedModelPath() {
        val request = GeminiCodec.request(AiFixtures.GEMINI, "Привет, Джарвис", 5)
        assertEquals("generativelanguage.googleapis.com", request.host.authority)
        assertEquals("/v1beta/models/synthetic-model-b:generateContent", request.path)
        assertSame(AuthScheme.GOOGLE_API_KEY, request.auth)
        assertEquals("x-goog-api-key", request.auth.headerName)
        assertEquals("", request.auth.valuePrefix)
        assertSame(CredentialSlot.GEMINI_OWNER_KEY, request.credential)
        assertTrue(!request.path.contains("key") && !request.path.contains("?"))
        assertEquals(
            """{"contents":[{"role":"user","parts":[{"text":"Привет, Джарвис"}]}],""" +
                """"generationConfig":{"candidateCount":1,"maxOutputTokens":512}}""",
            bodyText(request)
        )
    }

    @Test
    fun grokRequestUsesTheDocumentedHost() {
        val request = GrokCodec.request(AiFixtures.GROK, "Привет, Джарвис", 5)
        assertEquals("api.grok.com", request.host.authority)
        assertEquals("/v1/chat/completions", request.path)
        assertSame(AuthScheme.BEARER, request.auth)
        assertSame(CredentialSlot.GROK_OWNER_KEY, request.credential)
        assertEquals(
            """{"model":"synthetic-model-c","messages":[{"role":"user","content":"Привет, Джарвис"}],""" +
                """"stream":false,"deferred":false,"n":1,"max_completion_tokens":512}""",
            bodyText(request)
        )
    }

    @Test
    fun requestTextIsEscapedAndStaysUnderTheBodyLimit() {
        val request = OpenAiCodec.request(AiFixtures.OPENAI, "Скажи \"да\" \\ нет", 5)
        // Raw string: the expected JSON is ,"input":"Скажи \"да\" \\ нет", with JSON escapes.
        val expected = ""","input":"Скажи \"да\" \\ нет","""
        assertTrue(bodyText(request)!!.contains(expected))
        // The worst case of 256 quotes doubles in JSON and still fits in 4 KiB.
        val worst = GrokCodec.request(AiFixtures.GROK, "\"".repeat(256), 5)
        assertTrue(worst.bodySize <= 4 * 1024)
    }

    @Test
    fun aCodecRefusesAModelOfAnotherProvider() {
        assertThrows(IllegalArgumentException::class.java) { OpenAiCodec.request(AiFixtures.GEMINI, "x", 5) }
        assertThrows(IllegalArgumentException::class.java) { GeminiCodec.request(AiFixtures.GROK, "x", 5) }
        assertThrows(IllegalArgumentException::class.java) { GrokCodec.request(AiFixtures.OPENAI, "x", 5) }
    }

    @Test
    fun eachProviderDecodesOnlyAssistantText() {
        for (provider in AiProvider.entries) {
            val outcome = decode(provider, AiFixtures.ok(provider)) as AiOutcome.Text
            assertEquals(provider.name, "Синтетический ответ", outcome.value)
        }
    }

    @Test
    fun httpStatusMapping() {
        for (provider in AiProvider.entries) {
            assertSame(AiOutcome.AuthenticationRejected, decode(provider, "{}", 401))
            assertSame(AiOutcome.AuthenticationRejected, decode(provider, "{}", 403))
            assertSame(AiOutcome.RateLimited, decode(provider, "{}", 429))
            assertTrue((decode(provider, "{}", 503) as AiOutcome.TransportFailure).mayHaveReachedProvider)
            assertSame(AiOutcome.ProtocolFailure, decode(provider, AiFixtures.ok(provider), 400))
            assertSame(AiOutcome.ProtocolFailure, decode(provider, AiFixtures.ok(provider), 404))
            assertSame(AiOutcome.ProtocolFailure, decode(provider, AiFixtures.ok(provider), 302))
            assertSame(AiOutcome.ProtocolFailure, decode(provider, "", 200))
            assertSame(AiOutcome.ProtocolFailure, decode(provider, "not json", 200))
            assertSame(AiOutcome.ProtocolFailure, decode(provider, AiFixtures.ok(provider) + " {}", 200))
        }
    }

    @Test
    fun openAiRefusalIncompleteToolsAndErrors() {
        fun body(status: String = "completed", content: String = """{"type":"output_text","text":"т"}""", extra: String = "") =
            """{"status":"$status","error":null,$extra"output":[{"type":"message","role":"assistant","content":[$content]}]}"""
        assertSame(AiOutcome.Refused, decode(AiProvider.OPENAI, body(content = """{"type":"refusal","refusal":"нет"}""")))
        assertSame(AiOutcome.Incomplete, decode(AiProvider.OPENAI, body(status = "incomplete")))
        assertSame(AiOutcome.ProtocolFailure, decode(AiProvider.OPENAI, body(status = "failed")))
        assertSame(AiOutcome.ProtocolFailure, decode(AiProvider.OPENAI, body(status = "in_progress")))
        assertSame(AiOutcome.ProtocolFailure, decode(AiProvider.OPENAI, body(content = """{"type":"output_text","text":""}""")))
        assertSame(AiOutcome.ProtocolFailure, decode(AiProvider.OPENAI, body(content = """{"type":"output_text","text":"   "}""")))
        assertSame(AiOutcome.ProtocolFailure, decode(AiProvider.OPENAI, body(content = """{"type":"output_audio"}""")))
        val tool = """{"status":"completed","error":null,"output":[{"type":"function_call","name":"run","arguments":"{}"}]}"""
        assertSame(AiOutcome.ProtocolFailure, decode(AiProvider.OPENAI, tool))
        val withError = """{"status":"completed","error":{"code":"x"},"output":[]}"""
        assertSame(AiOutcome.ProtocolFailure, decode(AiProvider.OPENAI, withError))
        val user = """{"status":"completed","error":null,"output":[{"type":"message","role":"user","content":[{"type":"output_text","text":"т"}]}]}"""
        assertSame(AiOutcome.ProtocolFailure, decode(AiProvider.OPENAI, user))
    }

    @Test
    fun geminiSafetyThoughtsAndExecutableParts() {
        assertSame(AiOutcome.Refused, decode(AiProvider.GEMINI, """{"promptFeedback":{"blockReason":"SAFETY"}}"""))
        fun candidate(reason: String, parts: String = """{"text":"т"}""") =
            """{"candidates":[{"content":{"role":"model","parts":[$parts]},"finishReason":"$reason"}]}"""
        assertSame(AiOutcome.Refused, decode(AiProvider.GEMINI, candidate("SAFETY")))
        assertSame(AiOutcome.Refused, decode(AiProvider.GEMINI, candidate("RECITATION")))
        assertSame(AiOutcome.Incomplete, decode(AiProvider.GEMINI, candidate("MAX_TOKENS")))
        assertSame(AiOutcome.ProtocolFailure, decode(AiProvider.GEMINI, candidate("MALFORMED_FUNCTION_CALL")))
        assertSame(AiOutcome.ProtocolFailure, decode(AiProvider.GEMINI, candidate("OTHER")))
        assertSame(AiOutcome.ProtocolFailure, decode(AiProvider.GEMINI, candidate("STOP", """{"functionCall":{"name":"run","args":{}}}""")))
        assertSame(AiOutcome.ProtocolFailure, decode(AiProvider.GEMINI, candidate("STOP", """{"executableCode":{"code":"x"}}""")))
        assertSame(AiOutcome.ProtocolFailure, decode(AiProvider.GEMINI, candidate("STOP", """{"inlineData":{"mimeType":"audio/wav","data":""}}""")))
        // Only thoughts: no visible text.
        assertSame(AiOutcome.ProtocolFailure, decode(AiProvider.GEMINI, candidate("STOP", """{"text":"мысль","thought":true}""")))
        assertSame(AiOutcome.ProtocolFailure, decode(AiProvider.GEMINI, """{"candidates":[]}"""))
        val two = """{"candidates":[{"content":{"parts":[{"text":"a"}]},"finishReason":"STOP"},""" +
            """{"content":{"parts":[{"text":"b"}]},"finishReason":"STOP"}]}"""
        assertSame(AiOutcome.ProtocolFailure, decode(AiProvider.GEMINI, two))
        val noReason = """{"candidates":[{"content":{"parts":[{"text":"a"}]}}]}"""
        assertSame(AiOutcome.ProtocolFailure, decode(AiProvider.GEMINI, noReason))
        val thoughtText = decode(AiProvider.GEMINI, AiFixtures.GEMINI_OK) as AiOutcome.Text
        assertTrue(!thoughtText.value.contains("размышление"))
    }

    @Test
    fun grokRefusalLengthAndToolCalls() {
        fun choice(message: String, reason: String = "stop") =
            """{"choices":[{"index":0,"message":$message,"finish_reason":"$reason"}]}"""
        val plain = """{"role":"assistant","content":"т"}"""
        assertTrue(decode(AiProvider.GROK, choice(plain)) is AiOutcome.Text)
        assertSame(AiOutcome.Incomplete, decode(AiProvider.GROK, choice(plain, "length")))
        assertSame(AiOutcome.Refused, decode(AiProvider.GROK, choice(plain, "content_filter")))
        assertSame(AiOutcome.ProtocolFailure, decode(AiProvider.GROK, choice(plain, "tool_calls")))
        assertSame(AiOutcome.Refused, decode(AiProvider.GROK, choice("""{"role":"assistant","content":null,"refusal":"нет"}""")))
        val tools = """{"role":"assistant","content":"т","tool_calls":[{"id":"c1","type":"function","function":{"name":"run","arguments":"{}"}}]}"""
        assertSame(AiOutcome.ProtocolFailure, decode(AiProvider.GROK, choice(tools)))
        assertTrue(decode(AiProvider.GROK, choice("""{"role":"assistant","content":"т","tool_calls":[]}""")) is AiOutcome.Text)
        assertSame(AiOutcome.ProtocolFailure, decode(AiProvider.GROK, choice("""{"role":"user","content":"т"}""")))
        assertSame(AiOutcome.ProtocolFailure, decode(AiProvider.GROK, choice("""{"role":"assistant","content":null}""")))
        val two = """{"choices":[{"message":$plain,"finish_reason":"stop"},{"message":$plain,"finish_reason":"stop"}]}"""
        assertSame(AiOutcome.ProtocolFailure, decode(AiProvider.GROK, two))
    }

    @Test
    fun responseTextAboveTheDisplayLimitIsIncomplete() {
        fun grok(text: String) =
            """{"choices":[{"message":{"role":"assistant","content":"$text"},"finish_reason":"stop"}]}"""
        assertTrue(decode(AiProvider.GROK, grok("я".repeat(4096))) is AiOutcome.Text)
        assertSame(AiOutcome.Incomplete, decode(AiProvider.GROK, grok("я".repeat(4097))))
    }
}
