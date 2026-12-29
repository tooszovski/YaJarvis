package local.yajarvis.remote.ai

import local.yajarvis.remote.CredentialSlot
import local.yajarvis.remote.PlainText
import local.yajarvis.remote.RemoteHost

/** The closed provider set. Each provider has one fixed host and one credential slot. */
enum class AiProvider(val label: String, val host: RemoteHost, val credential: CredentialSlot) {
    OPENAI("OpenAI", RemoteHost.OPENAI, CredentialSlot.OPENAI_OWNER_KEY),
    GEMINI("Gemini", RemoteHost.GEMINI, CredentialSlot.GEMINI_OWNER_KEY),
    GROK("Grok", RemoteHost.GROK, CredentialSlot.GROK_OWNER_KEY)
}

/**
 * The fixed reasoning setting of a profile (YJ-191). Closed: no free effort value, no token budget, no change per
 * request. [provider] null: the codec sends no reasoning field. Otherwise only a profile of [provider] may hold it.
 */
internal enum class ReasoningControl(val provider: AiProvider?) {
    /** No reasoning field. The reviewed Grok profile uses it: its model page states "Reasoning: No". */
    NOT_SENT(null),

    /**
     * OpenAI Responses `"reasoning":{"effort":"none"}`. `max_output_tokens` counts visible and reasoning tokens, and
     * the model default is `medium`, so without it reasoning could use the small output budget.
     */
    OPENAI_EFFORT_NONE(AiProvider.OPENAI),

    /**
     * Gemini `generationConfig.thinkingConfig.thinkingLevel = "LOW"`: the lowest level on the model page
     * (low, medium, high, xhigh; `MINIMAL` is not listed for it). Thought tokens are billed as output tokens.
     */
    GEMINI_THINKING_LOW(AiProvider.GEMINI)
}

/**
 * A reviewed model profile. The internal constructor keeps model selection closed: the app chooses only among
 * [ModelRegistry.REVIEWED]. A profile states no model availability; only a later owner live test can do that.
 */
class ModelProfile internal constructor(
    val provider: AiProvider,
    val id: String,
    internal val wireModel: String,
    val label: String,
    internal val reasoning: ReasoningControl = ReasoningControl.NOT_SENT
) {
    init {
        require(SAFE.matches(id) && SAFE.matches(wireModel) && PlainText.problem(label, 64) == null)
        require(reasoning.provider == null || reasoning.provider == provider)
    }

    override fun toString() = "ModelProfile($provider, $id)"

    private companion object {
        val SAFE = Regex("[a-z0-9][a-z0-9._-]{0,63}")
    }
}

class ModelRegistry internal constructor(profiles: List<ModelProfile>) {
    val profiles: List<ModelProfile> = profiles.toList()

    init {
        require(this.profiles.map { it.id }.toSet().size == this.profiles.size)
    }

    fun find(provider: AiProvider, id: String?): ModelProfile? =
        profiles.firstOrNull { it.id == id && it.provider == provider }

    fun forProvider(provider: AiProvider): List<ModelProfile> = profiles.filter { it.provider == provider }

    companion object {
        /*
         * YJ-191 / G5: one exact model ID per provider (YJ-057 gate 2). Source: the official public documentation
         * saved on 2026-12-29; URLs, SHA-256 and the facts are in android/remote-contract/PROVIDER-EVIDENCE.md.
         * A profile is a fixed request shape only. It sends nothing and opens no gate: the default build stays
         * RemoteBinding.UnavailableInBuild, and AiConfiguration() stays disabled with no model. Each change of a
         * profile, of its parameters or of this list is a separate reviewed patch with a new evidence receipt.
         */

        /** `gpt-6.1-terra`, Responses API `v1/responses`, text in and out, `reasoning.effort` fixed to `none`. */
        internal val OPENAI_GPT_6_1_TERRA = ModelProfile(
            AiProvider.OPENAI, "gpt-6.1-terra", "gpt-6.1-terra", "GPT-6.1 Terra", ReasoningControl.OPENAI_EFFORT_NONE
        )

        /** `gemini-4-hydrogen` (stable), `v1beta/models/{model}:generateContent`, thinking level fixed to `LOW`. */
        internal val GEMINI_4_HYDROGEN = ModelProfile(
            AiProvider.GEMINI, "gemini-4-hydrogen", "gemini-4-hydrogen", "Gemini Hydrogen",
            ReasoningControl.GEMINI_THINKING_LOW
        )

        /**
         * `grok-4.20-0309-non-reasoning`: the dated name, never an alias that moves. `v1/chat/completions`, no
         * reasoning field. `max_completion_tokens` caps the visible tokens; the model page states no reasoning.
         */
        internal val GROK_4_20_NON_REASONING = ModelProfile(
            AiProvider.GROK, "grok-4.20-0309-non-reasoning", "grok-4.20-0309-non-reasoning",
            "Grok 4.20 без рассуждений", ReasoningControl.NOT_SENT
        )

        /** The reviewed profiles of this build. No other model ID, base address or parameter can be chosen. */
        val REVIEWED = ModelRegistry(listOf(OPENAI_GPT_6_1_TERRA, GEMINI_4_HYDROGEN, GROK_4_20_NON_REASONING))
    }
}

/**
 * The owner configuration. No URL, header, body, system prompt, temperature, tool, proxy or free model ID.
 * [generation] changes at each change of provider, model, key or enabled state. Enabling sends nothing.
 */
data class AiConfiguration(
    val provider: AiProvider = AiProvider.OPENAI,
    val modelProfileId: String? = null,
    val enabled: Boolean = false,
    val generation: Long = 0
)

fun interface AiConfigurationSource {
    fun current(): AiConfiguration
}

/**
 * New text from the embedded keyboard of the external AI screen. The app must not create it from a transcript,
 * a Rust answer, a scenario command, the panel, a share intent, a deep link or the clipboard. Normalization
 * (trim) happens here, before the preview; the approved text is never changed later.
 */
class TypedDraft private constructor(val text: String) {
    override fun toString() = "TypedDraft(length=${text.length})"

    companion object {
        const val MAX_UNITS = 256

        fun fromAiKeyboard(raw: String): DraftResult {
            if (raw.length > MAX_UNITS) return DraftResult.Invalid(PlainText.Problem.TOO_LONG)
            val text = raw.trim()
            return when (val problem = PlainText.problem(text, MAX_UNITS)) {
                null -> DraftResult.Valid(TypedDraft(text))
                else -> DraftResult.Invalid(problem)
            }
        }
    }
}

sealed interface DraftResult {
    class Valid(val draft: TypedDraft) : DraftResult
    class Invalid(val problem: PlainText.Problem) : DraftResult
}

/** Why a text cannot be approved or sent. */
enum class AiBlock {
    UNAVAILABLE_IN_BUILD,
    DISABLED,
    MODEL_UNREVIEWED,
    CREDENTIAL_MISSING,
    CREDENTIAL_REJECTED,
    STORAGE_UNAVAILABLE,
    NOT_FOREGROUND,
    BUSY,
    STALE,
    EXPIRED,
    ALREADY_USED
}

/** The exact text, provider and model the owner checks. [blocked] null means the separate send button may show. */
class RequestPreview internal constructor(
    val provider: AiProvider,
    val model: ModelProfile?,
    val text: String,
    val blocked: AiBlock?,
    internal val configurationGeneration: Long,
    internal val credentialGeneration: Long,
    internal val epoch: Long
) {
    val sendable: Boolean get() = blocked == null
    override fun toString() = "RequestPreview($provider, ${model?.id}, length=${text.length}, blocked=$blocked)"
}

/** An immutable one-shot approval of one exact text for [expiresAtMillis]. Only the coordinator creates it. */
class ApprovedTextAsk internal constructor(
    val provider: AiProvider,
    val model: ModelProfile,
    val text: String,
    internal val configurationGeneration: Long,
    internal val credentialGeneration: Long,
    internal val epoch: Long,
    val expiresAtMillis: Long
) {
    override fun toString() = "ApprovedTextAsk($provider, ${model.id}, length=${text.length})"
}

sealed interface ApprovalResult {
    class Approved(val ask: ApprovedTextAsk) : ApprovalResult
    class Refused(val reason: AiBlock) : ApprovalResult
}

/**
 * The typed result. No raw HTTP body, no provider error text, no credential. [Text] is plain display text: it is
 * not an intent and never reaches a scenario executor.
 */
sealed interface AiOutcome {
    class Text internal constructor(val value: String) : AiOutcome {
        override fun toString() = "Text(length=${value.length})"
    }

    /** An answer after the send (HTTP 200 refusal or safety stop). The provider had the text and may charge. */
    data object Refused : AiOutcome

    /** An answer after the send (length stop or text above the display limit). The provider may charge. */
    data object Incomplete : AiOutcome
    data object AuthenticationRejected : AiOutcome
    data object RateLimited : AiOutcome

    /**
     * An answer came after the send, but it is not plain assistant text or has an unexpected status (YJ-173 M3).
     * The provider had the text and may charge. Never a failure before the send: that is `TransportFailure(false)`.
     */
    data object ProtocolFailure : AiOutcome

    /** No usable answer. [mayHaveReachedProvider]: the provider may have received the text and charged for it. */
    class TransportFailure(val mayHaveReachedProvider: Boolean) : AiOutcome {
        override fun toString() = "TransportFailure(mayHaveReachedProvider=$mayHaveReachedProvider)"
    }

    /** The wait stopped. It does not withdraw a text that the provider may already have. */
    class Cancelled(val mayHaveReachedProvider: Boolean) : AiOutcome {
        override fun toString() = "Cancelled(mayHaveReachedProvider=$mayHaveReachedProvider)"
    }

    /** Nothing was sent. */
    class Blocked(val reason: AiBlock) : AiOutcome {
        override fun toString() = "Blocked($reason)"
    }
}
