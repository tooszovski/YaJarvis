package local.yajarvis.kotlin.app.remoteui

import androidx.compose.runtime.Immutable
import local.yajarvis.remote.CredentialSlot
import local.yajarvis.remote.CredentialStatus
import local.yajarvis.remote.PlainText
import local.yajarvis.remote.ai.AiBlock
import local.yajarvis.remote.ai.AiOutcome
import local.yajarvis.remote.ai.AiProvider
import local.yajarvis.remote.ai.ModelProfile
import local.yajarvis.remote.ai.RequestPreview
import local.yajarvis.remote.scenario.BindRefusal
import local.yajarvis.remote.scenario.CatalogResult
import local.yajarvis.remote.scenario.ScenarioOutcome
import local.yajarvis.remote.scenario.ScenarioPreview
import local.yajarvis.remote.scenario.ScenarioRefusal
import local.yajarvis.remote.scenario.ScenarioStatus

/*
 * YJ-198 / C8a: the immutable UI projection of the connected screens. The state adapter of C5/C7 builds one
 * [RemoteUiState] for each change and gives it to [RemoteScreen]; the screen never changes it and holds no other
 * remote state. See RemoteUiAction.kt for the actions and the exact calls behind each one.
 *
 * Rules:
 * - No secret. A credential appears as its status and, during entry, as a character count only.
 * - Result and preview values are the reviewed contract types of `:remote-contract` ([RequestPreview], [AiOutcome],
 *   [ScenarioPreview], [ScenarioOutcome], [CatalogResult], [ModelProfile]). Their constructors are internal to that
 *   module, so only a real coordinator can make a preview, an answer text or a reviewed profile: this UI cannot show
 *   a provider success that no coordinator produced.
 * - `toString` of each view with owner content (draft, scenario names) shows sizes only.
 * - Each `init` check is a guard against an adapter mistake; it never runs in a Compose frame.
 */

/** The pages. Only the adapter changes the page; [RemoteAction.Open] and [RemoteAction.Back] ask for it. */
internal enum class RemotePage { OVERVIEW, CREDENTIALS, CREDENTIAL_ENTRY, SCENARIOS, EXTERNAL_AI }

/**
 * A read-only copy of the four constants of `RuntimeGates.kt` (architecture D6), for display and for a second
 * enable check in the UI. The UI never opens a gate and has no action for it.
 */
@Immutable
internal data class RuntimeGateView(val transport: Boolean, val vault: Boolean, val yandex: Boolean, val ai: Boolean) {
    /** D6: credential entry, replacement and removal stay closed while TRANSPORT or VAULT is false. */
    val credentials: Boolean get() = transport && vault
    val scenarios: Boolean get() = transport && vault && yandex
    val externalAi: Boolean get() = transport && vault && ai
}

/** One remote operation or its cleanup is running. While it holds, every action except Back and stop is disabled. */
internal enum class RemoteWork { CREDENTIAL_WRITE, CATALOG_LOAD, SCENARIO_LAUNCH, AI_SEND, CLEANUP }

@Immutable
internal data class RemoteUiState(
    val page: RemotePage,
    val gates: RuntimeGateView,
    /** `RemoteFeatures.blocked`: a cleanup was not confirmed; remote stays closed until the process ends. */
    val blocked: Boolean,
    val work: RemoteWork?,
    val credentials: CredentialsView,
    val scenarios: ScenariosView,
    val ai: AiView
) {
    init {
        require((page == RemotePage.CREDENTIAL_ENTRY) == (credentials.entry != null)) {
            "the entry view exists exactly on the entry page"
        }
    }

    /** No operation runs and remote is not blocked: owner actions may be enabled. */
    val idle: Boolean get() = work == null && !blocked
}

// --- Credentials ------------------------------------------------------------------------------------------------

/** Why "Ввести" and "Удалить" are closed for a slot. */
internal enum class CredentialLock {
    /** TRANSPORT or VAULT is false (D6). */
    GATES_CLOSED,

    /** `RemoteFeatures.blocked`, or the state writer is closed (`MutationRefusal.CLOSED`). */
    REMOTE_CLOSED,

    /** The store could not be read at open (YJ-111 F4): every write is refused until restart. */
    STORAGE_UNAVAILABLE,

    /** The store reported no generation floor for this slot (`ConnectedSnapshot.floorUnknown`). */
    FLOOR_UNKNOWN
}

@Immutable
internal data class CredentialRowView(
    val slot: CredentialSlot,
    val status: CredentialStatus,
    val lock: CredentialLock?,
    /** The inline removal confirmation of this row is shown (no window outside the Activity). */
    val confirmRemove: Boolean
) {
    val entryAllowed: Boolean get() = lock == null

    /** A corrupt slot (STORAGE_UNAVAILABLE with a known floor) can be removed; an empty one cannot. */
    val removeAllowed: Boolean get() = lock == null && status != CredentialStatus.MISSING
}

/**
 * The entry page of one slot. [count] is the length of the runtime-owned `CharArray`; the characters never leave
 * the runtime. [replacing]: the slot holds a value, so "Сохранить" leads to [confirmReplace] with the consequence.
 */
@Immutable
internal data class CredentialEntryView(
    val slot: CredentialSlot,
    val count: Int,
    val replacing: Boolean,
    val confirmReplace: Boolean
) {
    init {
        require(count in 0..CredentialKeys.MAX_CHARS)
        require(!confirmReplace || replacing)
    }
}

/** The result of the last credential action, as the adapter maps it from the `MutationReceipt`. */
internal enum class CredentialResult {
    SAVED,
    REMOVED,
    CANCELLED,
    /** The buffer was erased after 120 s without a key. */
    ERASED_IDLE,
    /** The buffer was erased at pause, focus loss, Back or recreation. */
    ERASED_INTERRUPTED,
    REFUSED_STORAGE,
    REFUSED_FLOOR,
    REFUSED_BUSY,
    REFUSED_CLOSED,
    /** The fenced state is published, the store did not commit: the slot stays unavailable, the old value is unused. */
    COMMIT_FAILED
}

@Immutable
internal data class CredentialNotice(
    val slot: CredentialSlot,
    val result: CredentialResult,
    /** `MutationReceipt.alreadySending`: one request under the old value may have passed its send boundary. */
    val alreadySending: Boolean
)

@Immutable
internal data class CredentialsView(
    val rows: List<CredentialRowView>,
    val entry: CredentialEntryView?,
    val notice: CredentialNotice?
) {
    init {
        require(rows.map { it.slot } == CredentialSlot.entries) { "one row per slot, in slot order" }
        require(rows.count { it.confirmRemove } <= 1)
    }
}

// --- Yandex scenarios -------------------------------------------------------------------------------------------

/** The catalog section. A load needs [Notice] first and then [ScenarioAction.ConfirmCatalogLoad]. */
internal sealed interface CatalogView {
    data object Absent : CatalogView

    /** The explicit notice (one GET, what the answer holds, what stays in RAM) waits for the confirm. */
    data object Notice : CatalogView

    data object Loading : CatalogView

    /**
     * The last result of `ScenarioCoordinator.loadCatalog()`. [revision] identifies the catalog instance that the
     * adapter holds; a bind names it, so a bind never applies to another catalog (`ScenarioAllowlist.bind` compares
     * the entry by identity).
     */
    class Done(val result: CatalogResult, val revision: Long) : CatalogView {
        override fun toString() = "Done($result, revision=$revision)"
    }
}

/**
 * The launch card of one bound slot. [preview] comes from `ScenarioCoordinator.preview(slot)`. [revision] changes
 * at each new card. [expired]: the adapter found the 30 s of the card over; the button is then disabled.
 */
@Immutable
internal class LaunchCardView(val preview: ScenarioPreview, val revision: Long, val expired: Boolean) {
    override fun toString() = "LaunchCardView(${preview.binding.slot}, revision=$revision, expired=$expired)"
}

/** Why a scenario write of the state writer was refused. Nothing changed. */
internal enum class ScenarioWriteRefusal { CREDENTIAL_UNUSABLE, STORAGE_UNAVAILABLE, BUSY, CLOSED }

internal sealed interface ScenarioNotice {
    /** A preview or a confirm was refused before any request. */
    class Refused(val reason: ScenarioRefusal) : ScenarioNotice

    class BindRefused(val reason: BindRefusal) : ScenarioNotice

    class WriteRefused(val reason: ScenarioWriteRefusal) : ScenarioNotice

    /** A bind, unbind or clear revoked a request that had already passed its send boundary. */
    data object MayHaveBeenSent : ScenarioNotice
}

@Immutable
internal data class ScenariosView(
    /** `ScenarioCoordinator.status()`. Ready holds the bindings (slot, ID, name) of the RAM allowlist. */
    val status: ScenarioStatus,
    val catalog: CatalogView,
    val launch: LaunchCardView?,
    /** The last launch outcome of `ScenarioCoordinator.launch`, shown until dismissed. */
    val outcome: ScenarioOutcome?,
    val notice: ScenarioNotice?
) {
    override fun toString() = "ScenariosView(catalog=$catalog, launch=$launch, outcome=$outcome)"
}

// --- External AI ------------------------------------------------------------------------------------------------

/**
 * One reviewed profile of `ModelRegistry.REVIEWED` (empty in this build) with the cost and retention text of its
 * reviewed patch. Null text: the reviewed patch states nothing; the screen then says so and claims nothing.
 */
@Immutable
internal class AiModelView(val profile: ModelProfile, val costNote: String?, val retentionNote: String?) {
    init {
        costNote?.let { require(PlainText.problem(it, NOTE_MAX_UNITS) == null) }
        retentionNote?.let { require(PlainText.problem(it, NOTE_MAX_UNITS) == null) }
    }

    override fun toString() = "AiModelView(${profile.id})"

    companion object {
        const val NOTE_MAX_UNITS = 240
    }
}

@Immutable
internal data class AiProviderView(val provider: AiProvider, val keyStatus: CredentialStatus, val reviewedModels: Int)

/**
 * The consent block. [provider] comes from `ConnectedSnapshot.aiConsentPrompt().provider`, never from another read.
 * [revision] names the prompt instance that the adapter keeps for the grant (YJ-157 M1).
 */
@Immutable
internal data class AiConsentView(val provider: AiProvider, val enabled: Boolean, val revision: Long)

internal sealed interface AiPhase {
    data object Editing : AiPhase

    /** `ExternalAiCoordinator.preview(draft)`. [revision] changes at each new preview. */
    class Preview(val preview: RequestPreview, val revision: Long) : AiPhase {
        override fun toString() = "Preview($preview, revision=$revision)"
    }

    class Waiting(val provider: AiProvider) : AiPhase {
        override fun toString() = "Waiting($provider)"
    }

    /** `ExternalAiCoordinator.send(ask)`. Shown as plain text only. */
    class Result(val provider: AiProvider, val outcome: AiOutcome) : AiPhase {
        override fun toString() = "Result($provider, $outcome)"
    }
}

internal sealed interface AiNotice {
    /** `ApprovalResult.Refused` or a block found by the adapter. Nothing was sent. */
    class Refused(val reason: AiBlock) : AiNotice

    /** `DraftResult.Invalid` of `TypedDraft.fromAiKeyboard`. */
    class DraftInvalid(val problem: PlainText.Problem) : AiNotice

    /** `MutationRefusal.STALE_CONSENT`: the shown consent text was not current. Consent did not change. */
    data object ConsentStale : AiNotice

    /** The state writer refused a selection or consent change (storage, busy, closed). Nothing changed. */
    data object WriteRefused : AiNotice

    /** A change revoked a request that had already passed its send boundary. */
    data object MayHaveBeenSent : AiNotice
}

@Immutable
internal data class AiView(
    val providers: List<AiProviderView>,
    val selected: AiProvider,
    /** The reviewed profiles of [selected]. Empty in this build: nothing is sendable. */
    val models: List<AiModelView>,
    val selectedModelId: String?,
    val consent: AiConsentView,
    /** The visible draft of the AI keyboard, held by the adapter. Never a transcript or another source. */
    val draft: String,
    val phase: AiPhase,
    val notice: AiNotice?
) {
    init {
        require(providers.map { it.provider } == AiProvider.entries) { "one row per provider, in provider order" }
        require(models.all { it.profile.provider == selected })
        require(selectedModelId == null || models.any { it.profile.id == selectedModelId })
        require(PromptKeys.validDraft(draft))
    }

    override fun toString() =
        "AiView($selected, model=$selectedModelId, consent=${consent.enabled}, draft=${draft.length}, phase=$phase)"
}
