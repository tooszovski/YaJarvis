package local.yajarvis.remote.ai

import local.yajarvis.remote.AuthScheme
import local.yajarvis.remote.CredentialSlot
import local.yajarvis.remote.HttpMethod
import local.yajarvis.remote.Json
import local.yajarvis.remote.PlainText
import local.yajarvis.remote.RemoteBudget
import local.yajarvis.remote.RemoteHost
import local.yajarvis.remote.StrictJson
import local.yajarvis.remote.WireRequest
import local.yajarvis.remote.arr
import local.yajarvis.remote.bool
import local.yajarvis.remote.isNullOrAbsent
import local.yajarvis.remote.obj
import local.yajarvis.remote.parseOrNull
import local.yajarvis.remote.str
import local.yajarvis.remote.wellFormedUtf16

/**
 * One non-streaming POST per provider, from the YJ-057 contract. One user text, no history, no system prompt,
 * no tools, no stream, no background mode, one candidate, at most [AiCodecs.MAX_OUTPUT_TOKENS] output tokens,
 * and the fixed [ReasoningControl] of the reviewed profile (YJ-191). Field names and values come from the
 * official documentation in android/remote-contract/PROVIDER-EVIDENCE.md.
 * The decoder accepts only plain assistant text. Tool calls, executable parts and other modalities are a
 * protocol failure; nothing is executed and nothing is sent back to the provider.
 */
internal interface AiCodec {
    /** [credentialGeneration]: the approved key generation. The transport refuses another one before the send. */
    fun request(model: ModelProfile, text: String, credentialGeneration: Long): WireRequest

    /** Decodes an HTTP 200 body. HTTP 200 alone is not a success. */
    fun decode(body: ByteArray): AiOutcome
}

internal object AiCodecs {
    const val MAX_OUTPUT_TOKENS = 512
    const val MAX_RESPONSE_UNITS = 4096

    fun of(provider: AiProvider): AiCodec = when (provider) {
        AiProvider.OPENAI -> OpenAiCodec
        AiProvider.GEMINI -> GeminiCodec
        AiProvider.GROK -> GrokCodec
    }

    fun decode(provider: AiProvider, status: Int, body: ByteArray): AiOutcome = when (status) {
        200 -> of(provider).decode(body)
        401, 403 -> AiOutcome.AuthenticationRejected
        429 -> AiOutcome.RateLimited
        in 500..599 -> AiOutcome.TransportFailure(mayHaveReachedProvider = true)
        else -> AiOutcome.ProtocolFailure
    }

    fun json(body: String): ByteArray = body.toByteArray(Charsets.UTF_8)

    fun root(body: ByteArray): Json.Obj? = parseOrNull(body, RemoteBudget.EXTERNAL_AI.json).obj()

    /** Empty, blank or malformed text is a failure; text above the display limit is incomplete. Never truncated. */
    fun finish(text: CharSequence): AiOutcome {
        if (text.isEmpty() || text.isBlank() || !wellFormedUtf16(text)) return AiOutcome.ProtocolFailure
        if (text.length > MAX_RESPONSE_UNITS) return AiOutcome.Incomplete
        return AiOutcome.Text(PlainText.displayable(text.toString()))
    }
}

/**
 * OpenAI Responses API: POST https://api.openai.com/v1/responses, "Authorization: Bearer".
 * `store:false` only stops the storage of the response for a later API read; it is not a promise of no retention.
 * `max_output_tokens` counts visible and reasoning tokens, so the reviewed profile fixes `reasoning.effort` to `none`.
 */
internal object OpenAiCodec : AiCodec {
    const val PATH = "/v1/responses"

    override fun request(model: ModelProfile, text: String, credentialGeneration: Long): WireRequest {
        require(model.provider == AiProvider.OPENAI)
        val reasoning =
            if (model.reasoning == ReasoningControl.OPENAI_EFFORT_NONE) "\"reasoning\":{\"effort\":\"none\"}," else ""
        val body = "{\"model\":${StrictJson.quote(model.wireModel)},\"input\":${StrictJson.quote(text)},$reasoning" +
            "\"store\":false,\"stream\":false,\"max_output_tokens\":${AiCodecs.MAX_OUTPUT_TOKENS}}"
        return WireRequest(
            RemoteHost.OPENAI, HttpMethod.POST, PATH, AuthScheme.BEARER,
            CredentialSlot.OPENAI_OWNER_KEY, credentialGeneration, AiCodecs.json(body), RemoteBudget.EXTERNAL_AI
        )
    }

    override fun decode(body: ByteArray): AiOutcome {
        val root = AiCodecs.root(body) ?: return AiOutcome.ProtocolFailure
        if (!root["error"].isNullOrAbsent) return AiOutcome.ProtocolFailure
        when (root["status"].str()) {
            "completed" -> Unit
            // The documented incomplete reason "content_filter" is a provider refusal; every other reason is a stop.
            "incomplete" -> return if (root["incomplete_details"].obj()?.get("reason").str() == "content_filter") {
                AiOutcome.Refused
            } else AiOutcome.Incomplete
            // failed, in_progress, queued, cancelled and any new value.
            else -> return AiOutcome.ProtocolFailure
        }
        val output = root["output"].arr() ?: return AiOutcome.ProtocolFailure
        val text = StringBuilder()
        var refused = false
        for (item in output) {
            val fields = item.obj() ?: return AiOutcome.ProtocolFailure
            when (fields["type"].str()) {
                // Reasoning metadata is never shown and never continued.
                "reasoning" -> Unit
                "message" -> {
                    if (fields["role"].str() != "assistant") return AiOutcome.ProtocolFailure
                    // Documented phases: absent, "final_answer" (shown) and "commentary" (intermediate, never shown).
                    val phase = fields["phase"]
                    val shown = when {
                        phase.isNullOrAbsent || phase.str() == "final_answer" -> true
                        phase.str() == "commentary" -> false
                        else -> return AiOutcome.ProtocolFailure
                    }
                    val content = fields["content"].arr() ?: return AiOutcome.ProtocolFailure
                    for (part in content) {
                        val partFields = part.obj() ?: return AiOutcome.ProtocolFailure
                        when (partFields["type"].str()) {
                            "output_text" -> {
                                val value = partFields["text"].str() ?: return AiOutcome.ProtocolFailure
                                if (shown) text.append(value)
                            }
                            "refusal" -> refused = true
                            else -> return AiOutcome.ProtocolFailure
                        }
                    }
                }
                // function_call, web_search_call and every other item type.
                else -> return AiOutcome.ProtocolFailure
            }
        }
        if (refused) return AiOutcome.Refused
        return AiCodecs.finish(text)
    }
}

/**
 * Gemini API: POST https://generativelanguage.googleapis.com/v1beta/models/{model}:generateContent,
 * header "x-goog-api-key". Never the key in the query string, never a fallback to it.
 * The reviewed profile adds `thinkingConfig.thinkingLevel` `LOW`. No `includeThoughts`, no `thinkingBudget`.
 */
internal object GeminiCodec : AiCodec {
    private val PART_KEYS = setOf("text", "thought", "thoughtSignature")

    /** Documented finish reasons that mean "the provider refused or filtered the content". */
    private val REFUSALS = setOf(
        "SAFETY", "RECITATION", "LANGUAGE", "BLOCKLIST", "PROHIBITED_CONTENT", "SPII", "IMAGE_SAFETY",
        "IMAGE_PROHIBITED_CONTENT", "IMAGE_RECITATION", "ESCALATION", "PUP_LIMITED_DISABLED"
    )

    /** Documented stops at a token limit. CONTINUATION is never continued: one request, no continuation token. */
    private val LENGTH_STOPS = setOf("MAX_TOKENS", "CONTINUATION")

    fun path(model: ModelProfile): String = "/v1beta/models/${model.wireModel}:generateContent"

    override fun request(model: ModelProfile, text: String, credentialGeneration: Long): WireRequest {
        require(model.provider == AiProvider.GEMINI)
        val thinking = if (model.reasoning == ReasoningControl.GEMINI_THINKING_LOW) {
            ",\"thinkingConfig\":{\"thinkingLevel\":\"LOW\"}"
        } else ""
        val body = "{\"contents\":[{\"role\":\"user\",\"parts\":[{\"text\":${StrictJson.quote(text)}}]}]," +
            "\"generationConfig\":{\"candidateCount\":1,\"maxOutputTokens\":${AiCodecs.MAX_OUTPUT_TOKENS}$thinking}}"
        return WireRequest(
            RemoteHost.GEMINI, HttpMethod.POST, path(model), AuthScheme.GOOGLE_API_KEY,
            CredentialSlot.GEMINI_OWNER_KEY, credentialGeneration, AiCodecs.json(body), RemoteBudget.EXTERNAL_AI
        )
    }

    override fun decode(body: ByteArray): AiOutcome {
        val root = AiCodecs.root(body) ?: return AiOutcome.ProtocolFailure
        val feedback = root["promptFeedback"]
        if (!feedback.isNullOrAbsent) {
            val feedbackFields = feedback.obj() ?: return AiOutcome.ProtocolFailure
            if (!feedbackFields["blockReason"].isNullOrAbsent) return AiOutcome.Refused
        }
        val candidates = root["candidates"].arr() ?: return AiOutcome.ProtocolFailure
        if (candidates.size != 1) return AiOutcome.ProtocolFailure
        val candidate = candidates[0].obj() ?: return AiOutcome.ProtocolFailure
        val reason = candidate["finishReason"].str() ?: return AiOutcome.ProtocolFailure
        when (reason) {
            "STOP" -> Unit
            in LENGTH_STOPS -> return AiOutcome.Incomplete
            in REFUSALS -> return AiOutcome.Refused
            // MALFORMED_FUNCTION_CALL, UNEXPECTED_TOOL_CALL, TOO_MANY_TOOL_CALLS, MISSING_THOUGHT_SIGNATURE,
            // MALFORMED_RESPONSE, OTHER, FINISH_REASON_UNSPECIFIED and any new value.
            else -> return AiOutcome.ProtocolFailure
        }
        val content = candidate["content"].obj() ?: return AiOutcome.ProtocolFailure
        val role = content["role"]
        if (!role.isNullOrAbsent && role.str() != "model") return AiOutcome.ProtocolFailure
        val parts = content["parts"].arr() ?: return AiOutcome.ProtocolFailure
        val text = StringBuilder()
        for (part in parts) {
            val fields = part.obj() ?: return AiOutcome.ProtocolFailure
            // functionCall, executableCode, codeExecutionResult, inlineData, fileData and any other part.
            if (fields.fields.keys.any { it !in PART_KEYS }) return AiOutcome.ProtocolFailure
            val thought = fields["thought"]
            if (!thought.isNullOrAbsent && thought.bool() == null) return AiOutcome.ProtocolFailure
            // Thought summaries are never shown.
            if (thought.bool() == true) continue
            text.append(fields["text"].str() ?: return AiOutcome.ProtocolFailure)
        }
        return AiCodecs.finish(text)
    }
}

/**
 * Grok Chat Completions: POST https://api.grok.com/v1/chat/completions, "Authorization: Bearer".
 * The documented host is api.grok.com; there is no automatic switch to another domain.
 * `max_completion_tokens` caps the visible tokens only, so the reviewed profile is a non-reasoning model and sends no
 * `reasoning_effort`. `message.reasoning_content` and `citations` are never read and never shown.
 * The documented final finish reasons are "stop" and "length"; "end_turn" and any other value are refused.
 */
internal object GrokCodec : AiCodec {
    const val PATH = "/v1/chat/completions"

    override fun request(model: ModelProfile, text: String, credentialGeneration: Long): WireRequest {
        require(model.provider == AiProvider.GROK)
        val body = "{\"model\":${StrictJson.quote(model.wireModel)}," +
            "\"messages\":[{\"role\":\"user\",\"content\":${StrictJson.quote(text)}}]," +
            "\"stream\":false,\"deferred\":false,\"n\":1,\"max_completion_tokens\":${AiCodecs.MAX_OUTPUT_TOKENS}}"
        return WireRequest(
            RemoteHost.GROK, HttpMethod.POST, PATH, AuthScheme.BEARER,
            CredentialSlot.GROK_OWNER_KEY, credentialGeneration, AiCodecs.json(body), RemoteBudget.EXTERNAL_AI
        )
    }

    override fun decode(body: ByteArray): AiOutcome {
        val root = AiCodecs.root(body) ?: return AiOutcome.ProtocolFailure
        if (!root["error"].isNullOrAbsent) return AiOutcome.ProtocolFailure
        val choices = root["choices"].arr() ?: return AiOutcome.ProtocolFailure
        if (choices.size != 1) return AiOutcome.ProtocolFailure
        val choice = choices[0].obj() ?: return AiOutcome.ProtocolFailure
        val message = choice["message"].obj() ?: return AiOutcome.ProtocolFailure
        if (message["role"].str() != "assistant") return AiOutcome.ProtocolFailure
        val toolCalls = message["tool_calls"]
        if (!toolCalls.isNullOrAbsent && toolCalls.arr()?.isEmpty() != true) return AiOutcome.ProtocolFailure
        if (!message["function_call"].isNullOrAbsent) return AiOutcome.ProtocolFailure
        val refusal = message["refusal"]
        if (!refusal.isNullOrAbsent) return if (refusal.str() != null) AiOutcome.Refused else AiOutcome.ProtocolFailure
        when (choice["finish_reason"].str()) {
            "stop" -> Unit
            "length" -> return AiOutcome.Incomplete
            "content_filter" -> return AiOutcome.Refused
            else -> return AiOutcome.ProtocolFailure
        }
        return AiCodecs.finish(message["content"].str() ?: return AiOutcome.ProtocolFailure)
    }
}
