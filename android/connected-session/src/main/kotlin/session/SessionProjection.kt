package local.yajarvis.connected.session

import local.yajarvis.connected.state.AiConsentPrompt
import local.yajarvis.credential.vault.KeyCleanup
import local.yajarvis.remote.CredentialSlot
import local.yajarvis.remote.CredentialStatus
import local.yajarvis.remote.ai.AiProvider
import local.yajarvis.remote.scenario.ScenarioSlot

/*
 * The immutable projection of the connected session for the native UI (YJ-184, for C8). Each instance is a complete
 * picture at one moment; the UI renders it and keeps nothing else. It holds no credential value, no part of the
 * credential buffer (its length only), no request bytes and no provider error text. Owner content (scenario names,
 * the exact AI text, the AI answer) appears only in the fields that the screen shows, and never in a toString.
 */

/** The state of the session itself. */
enum class SessionPhase { NEW, STARTING, READY, STORAGE_UNAVAILABLE, SHUT_DOWN }

class SessionProjection internal constructor(
    /** Grows at each change. The UI drops an older projection. */
    val version: Long,
    val phase: SessionPhase,
    val screen: SessionScreen?,
    val gates: SessionGates,
    /** For the app admission predicates (`!remote.busy`, YJ-111 D4): a remote operation is active. */
    val remoteBusy: Boolean,
    /** Remote operations are closed until the process ends (hung cleanup). */
    val remoteClosed: Boolean,
    val operation: OperationView?,
    /** The result text of the last owner write, or null. Content-free. */
    val notice: String?,
    /** A warning that survives leaving the screen: an earlier request may have reached a provider. */
    val warning: String?,
    val credentials: List<CredentialSlotView>,
    val entry: CredentialEntryView?,
    val removal: RemovalView?,
    val scenarios: ScenarioView,
    val ai: AiView
) {
    override fun toString() =
        "SessionProjection(version=$version, $phase, screen=$screen, busy=$remoteBusy, closed=$remoteClosed, " +
            "operation=$operation, entry=$entry)"
}

/** The active remote operation. [cancelLabel]: the button that cancels exactly [ticket]. */
class OperationView internal constructor(
    val ticket: OperationTicket,
    val text: String,
    val cancelLabel: String,
    val cancelRequested: Boolean
) {
    override fun toString() = "OperationView($ticket, cancelRequested=$cancelRequested)"
}

/** One credential slot row: provider, host as text, status, cleanup, and which buttons may show. */
class CredentialSlotView internal constructor(
    val slot: CredentialSlot,
    val providerLabel: String,
    val host: String,
    val status: CredentialStatus,
    val statusText: String,
    val floorUnknown: Boolean,
    /** The stored value could not be read for a request (lost key, damaged record). */
    val unreadable: Boolean,
    /** Null until the vault reported it. */
    val keyCleanup: KeyCleanup?,
    /**
     * Logical revocation and key cleanup as two separate statements, or null when nothing was revoked in this process
     * and no cleanup is pending.
     */
    val revocationText: String?,
    val canEnter: Boolean,
    val canRemove: Boolean,
    val canRetryCleanup: Boolean
) {
    override fun toString() = "CredentialSlotView($slot, $status, cleanup=$keyCleanup)"
}

enum class EntryStep { NOTICE, TYPING, CONFIRM_REPLACE }

/** The embedded credential keyboard. Only the number of characters; never a character. */
class CredentialEntryView internal constructor(
    val slot: CredentialSlot,
    val step: EntryStep,
    /** The slot notice: the Yandex owner pilot text or the AI key text. */
    val noticeText: String,
    val length: Int,
    val maxLength: Int,
    /** Only for [EntryStep.CONFIRM_REPLACE]: what the replacement changes. */
    val effectText: String?
) {
    override fun toString() = "CredentialEntryView($slot, $step, length=$length)"
}

class RemovalView internal constructor(val slot: CredentialSlot, val effectText: String) {
    override fun toString() = "RemovalView($slot)"
}

class ScenarioView internal constructor(
    val available: Boolean,
    val statusText: String,
    val allowlistNote: String,
    val warning: String,
    val bindings: List<BindingView>,
    val catalogNotice: CatalogNoticeView?,
    val catalog: CatalogView?,
    val card: LaunchCardView?,
    val result: String?
) {
    override fun toString() =
        "ScenarioView(available=$available, bindings=${bindings.size}, notice=${catalogNotice != null}, " +
            "catalog=$catalog, card=$card)"
}

class BindingView internal constructor(val slot: ScenarioSlot, val slotLabel: String, val name: String, val id: String) {
    override fun toString() = "BindingView($slot)"
}

/** The notice before the one catalog GET. [serial] goes back with the confirmation. */
class CatalogNoticeView internal constructor(val serial: Long, val text: String, val confirmLabel: String) {
    override fun toString() = "CatalogNoticeView(#$serial)"
}

/** The loaded catalog, RAM only, only on the scenario screen. [serial] goes back with a bind. */
class CatalogView internal constructor(val serial: Long, val entries: List<CatalogEntryView>, val skipped: Int) {
    override fun toString() = "CatalogView(#$serial, ${entries.size} entries, skipped=$skipped)"
}

/** Only [active] entries can be bound. */
class CatalogEntryView internal constructor(val index: Int, val id: String, val name: String, val active: Boolean) {
    override fun toString() = "CatalogEntryView(#$index, active=$active)"
}

/** The 30 s one-shot launch card. [serial] goes back with the launch tap. */
class LaunchCardView internal constructor(
    val serial: Long,
    val slot: ScenarioSlot,
    val slotLabel: String,
    val name: String,
    val id: String,
    val checkText: String,
    val validityText: String,
    val buttonLabel: String,
    val remainingMillis: Long
) {
    override fun toString() = "LaunchCardView(#$serial, $slot, remaining=$remainingMillis)"
}

class AiView internal constructor(
    val available: Boolean,
    val title: String,
    val inputNote: String,
    val providers: List<AiProviderView>,
    val consent: AiConsentView?,
    val preview: AiPreviewView?,
    val result: AiResultView?
) {
    override fun toString() =
        "AiView(available=$available, consent=$consent, preview=$preview, result=$result)"
}

class AiProviderView internal constructor(
    val provider: AiProvider,
    val label: String,
    val host: String,
    val selected: Boolean,
    val profiles: List<AiProfileView>
) {
    override fun toString() = "AiProviderView($provider, selected=$selected)"
}

class AiProfileView internal constructor(val id: String, val label: String, val selected: Boolean) {
    override fun toString() = "AiProfileView($id, selected=$selected)"
}

/** Render [text] from [prompt]; give the same [prompt] back with the grant (YJ-157 M1). */
class AiConsentView internal constructor(val prompt: AiConsentPrompt, val text: String, val granted: Boolean) {
    override fun toString() = "AiConsentView(${prompt.provider}, granted=$granted)"
}

/** The exact request the owner checks before the separate send button. [serial] goes back with the send tap. */
class AiPreviewView internal constructor(
    val serial: Long,
    val providerLabel: String,
    val modelLabel: String?,
    val host: String,
    val exactText: String,
    val warning: String,
    val blockedText: String?,
    val sendLabel: String,
    val sendable: Boolean
) {
    override fun toString() = "AiPreviewView(#$serial, length=${exactText.length}, sendable=$sendable)"
}

/** Plain display text only: no link, no action, no speech, no copy. [isAnswer]: the provider answer itself. */
class AiResultView internal constructor(val text: String, val isAnswer: Boolean) {
    override fun toString() = "AiResultView(length=${text.length}, answer=$isAnswer)"
}
