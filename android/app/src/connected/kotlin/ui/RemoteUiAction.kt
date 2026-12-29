package local.yajarvis.kotlin.app.remoteui

import local.yajarvis.remote.CredentialSlot
import local.yajarvis.remote.ai.AiProvider
import local.yajarvis.remote.scenario.ScenarioSlot

/*
 * YJ-198 / C8a: the typed owner actions of the connected screens, and the contract of the state adapter that C5/C7
 * write. This UI is not wired yet: ConnectedRemoteFeatures.kt (C6) stays the closed stub, and nothing here reads a
 * runtime gate, starts work, opens a window or touches the network.
 *
 * Integration (for the parent, C7/C5). These are obligations of the adapter and the session controller; this UI does
 * not implement or prove any of them.
 * 1. The adapter lives in src/connected outside the ui directory. It owns one [RemoteUiState] on the main thread and
 *    publishes a new instance for each change; MainActivity shows `RemoteScreen(state, display, actions)` while
 *    `RemoteFeatures.busy` holds, inside the existing secure Activity window, with `display` from its settings
 *    snapshot (the same text scale as every screen).
 * 2. Three execution contexts, never mixed (architecture F7; C5 "no mutation on the main thread or the network
 *    worker"):
 *    - Main thread: `dispatch`, page changes, buffer and draft edits, publication. It never blocks.
 *    - One network worker: `loadCatalog`, `launch`, `send` and their cleanup only. It never writes state.
 *    - One dedicated `state-writer` thread, separate from the network worker: every ConnectedStateRepository write
 *      (`replaceCredential`, `removeCredential`, `rejectCredential`, `bindScenario`, `unbindScenario`,
 *      `clearScenarios`, `selectAiModel`, `grantAiConsent`, `revokeAiConsent`) and the vault staging. The network
 *      worker hands `rejectedGeneration()` and the `unbind` of an outcome to this thread; it does not call them.
 *    `dispatch` only records the request, publishes `work` and posts the job to the correct thread.
 * 3. Credential buffer: one `CharArray(CredentialKeys.MAX_CHARS)` and a length in the adapter. Never Compose state,
 *    a `String`, a Bundle or the clipboard. Erase it (fill with 0, length 0) on save, cancel, Back, `leave(*)`, focus
 *    loss, recreation and after 120 s without a key; publish [CredentialResult.ERASED_IDLE] or
 *    [CredentialResult.ERASED_INTERRUPTED]. The save stages the value in the vault under a [StageId], then calls
 *    `replaceCredential(stage)`; no request follows a save.
 * 4. AI draft: the adapter holds the draft text (max `TypedDraft.MAX_UNITS`) and calls `ExternalAiCoordinator
 *    .invalidate()` after each edit. `TypedDraft.fromAiKeyboard` has exactly one call site: the adapter
 *    handler of [AiAction.ShowPreview].
 * 5. Back: on [RemotePage.OVERVIEW], `RemoteFeatures.leave(RemoteLeave.BACK)`; on another page, the adapter drops
 *    the transient state of that page (buffer, card, preview), applies item 6 for that page, and opens the overview
 *    or the credential list.
 * 6. Coordinator exit. Each departure from SCENARIOS calls `scenario.leave()`; each departure from EXTERNAL_AI calls
 *    `ai.leave()`. A departure is Back, a page change, and each `RemoteFeatures.leave(*)` (BACK, USER, WINDOW, PAUSE,
 *    BACKGROUND), which MainActivity calls at focus loss, pause and stop. `close()` leaves first. Dropping UI state
 *    alone is not an exit. A later visit calls `enterForeground()` again.
 * 7. Result filter. A worker result is published only when its epoch, operation ID, page, Activity resumed and
 *    window focus all still match the values at the start (architecture SE). Otherwise the adapter drops it and shows
 *    nothing; the rejected generation is still reported (item 2) before the next admission.
 * 8. Cleanup lockout. After a departure or a stop, `work` stays CLEANUP until the worker confirms its cleanup. If the
 *    cleanup is not confirmed in 2 s, the adapter sets `RemoteFeatures.blocked` ([RemoteUiState.blocked]); remote
 *    operations stay closed until the process ends, and the local features continue (architecture D4).
 *
 * Exact calls behind each action (repository = ConnectedStateRepository, scenario = ScenarioCoordinator,
 * ai = ExternalAiCoordinator):
 * - [RemoteAction.Open]: page change only. EXTERNAL_AI and SCENARIOS: `enterForeground()` of that coordinator.
 * - [CredentialAction.BeginEntry]: refuse unless `RuntimeGates.TRANSPORT && RuntimeGates.VAULT` and the row has no
 *   lock; then a new empty buffer, page CREDENTIAL_ENTRY, `replacing = status != MISSING`.
 * - [CredentialAction.Key], [CredentialAction.Backspace], [CredentialAction.Clear]: buffer edit; publish the count.
 * - [CredentialAction.Save]: `replacing` → `confirmReplace = true`; otherwise stage and `replaceCredential(stage)`.
 * - [CredentialAction.ConfirmReplace]: stage and `replaceCredential(stage)`. [CredentialAction.ReturnToEntry]:
 *   `confirmReplace = false`, buffer kept.
 * - [CredentialAction.CancelEntry]: erase, page CREDENTIALS, [CredentialResult.CANCELLED].
 * - [CredentialAction.AskRemove] / [CredentialAction.CancelRemove]: the inline confirmation only.
 *   [CredentialAction.ConfirmRemove]: `removeCredential(slot)`.
 * - Receipt mapping: Applied → SAVED / REMOVED with `alreadySending`; Refused(STORAGE_UNAVAILABLE, NOT_OPEN,
 *   STAGE_UNKNOWN) → REFUSED_STORAGE; Refused(FLOOR_UNKNOWN) → REFUSED_FLOOR; Refused(BUSY) → REFUSED_BUSY;
 *   Refused(CLOSED, GENERATION_EXHAUSTED) and Failed(ANNOUNCE_FAILED, INTERNAL_ERROR) → REFUSED_CLOSED;
 *   Failed(STORAGE_COMMIT_FAILED) → COMMIT_FAILED.
 * - [ScenarioAction.ShowCatalogNotice] → CatalogView.Notice. [ScenarioAction.ConfirmCatalogLoad] → network worker
 *   `scenario.loadCatalog()`, then `rejectedGeneration()` to `rejectCredential(YANDEX_SCENARIO_TOKEN, it)` on the
 *   state writer before the next admission; keep the loaded catalog instance under a new revision.
 * - [ScenarioAction.Bind] → `repository.bindScenario(slot, catalog.entries[entryIndex], catalog)` only when
 *   `catalogRevision` is the held revision. [ScenarioAction.Unbind] → `unbindScenario(slot)`.
 *   [ScenarioAction.ClearBindings] → `clearScenarios()`.
 * - [ScenarioAction.PreviewLaunch] → `scenario.preview(slot)`; Ready → a new [LaunchCardView] with a 30 s timer that
 *   sets `expired`. [ScenarioAction.ConfirmLaunch] → only for the shown, not expired revision, once: clear the card,
 *   then on the network worker `scenario.confirm(preview)` and at once `scenario.launch(approval)`; then
 *   `rejectedGeneration()` as above; an outcome with `unbind` → `unbindScenario(slot)` on the state writer.
 * - [AiAction.SelectProvider] / [AiAction.SelectModel] → `repository.selectAiModel(provider, id)` (a provider change
 *   turns consent off, F5). [AiAction.GrantConsent] → `grantAiConsent(prompt)` with the prompt of `revision`, else
 *   [AiNotice.ConsentStale]. [AiAction.RevokeConsent] → `revokeAiConsent()`.
 * - [AiAction.Key], [AiAction.Space], [AiAction.Backspace], [AiAction.ClearDraft], [AiAction.EditAgain] → draft
 *   edit, phase Editing, `ai.invalidate()`.
 * - [AiAction.ShowPreview] → `TypedDraft.fromAiKeyboard` with the draft; Valid → `ai.preview(draft)` as [AiPhase.Preview].
 * - [AiAction.Send] → only for the shown revision: `ai.approve(preview)`; Approved → phase Waiting and on the network
 *   worker `ai.send(ask)`, then `ai.rejectedGeneration(provider)` to `rejectCredential(provider.credential, it)` on
 *   the state writer.
 * - [AiAction.StopWaiting] → `ai.stopWaiting()`. [AiAction.DismissResult] → phase Editing.
 */

/** Every owner action of the connected screens. Each one comes from one explicit tap; none starts by itself. */
internal sealed interface RemoteAction {
    /** Open a page from the overview. Never starts a request. The entry page opens only by [CredentialAction.BeginEntry]. */
    data class Open(val page: RemotePage) : RemoteAction {
        init {
            require(page != RemotePage.CREDENTIAL_ENTRY)
        }
    }

    /** The system Back or the "Назад" button. */
    data object Back : RemoteAction
}

/** The sink of the owner actions. Main thread only; it must not block. */
internal fun interface RemoteActions {
    fun dispatch(action: RemoteAction)
}

/** Credential entry and removal. A credential character never travels in any other action type. */
internal sealed interface CredentialAction : RemoteAction {
    data class BeginEntry(val slot: CredentialSlot) : CredentialAction

    /** One character for the runtime-owned buffer. Not a data class: [toString] never shows the character. */
    class Key(val char: Char) : CredentialAction {
        init {
            require(CredentialKeys.allowed(char))
        }

        override fun toString() = "CredentialAction.Key"
    }

    data object Backspace : CredentialAction
    data object Clear : CredentialAction
    data object Save : CredentialAction
    data object ConfirmReplace : CredentialAction
    data object ReturnToEntry : CredentialAction
    data object CancelEntry : CredentialAction
    data class AskRemove(val slot: CredentialSlot) : CredentialAction
    data class ConfirmRemove(val slot: CredentialSlot) : CredentialAction
    data object CancelRemove : CredentialAction
    data object DismissNotice : CredentialAction
}

/** Yandex catalog, allowlist and launch. No action carries a scenario ID: the adapter resolves slot and index. */
internal sealed interface ScenarioAction : RemoteAction {
    data object ShowCatalogNotice : ScenarioAction
    data object ConfirmCatalogLoad : ScenarioAction
    data object CancelCatalogNotice : ScenarioAction
    data class Bind(val slot: ScenarioSlot, val catalogRevision: Long, val entryIndex: Int) : ScenarioAction
    data class Unbind(val slot: ScenarioSlot) : ScenarioAction
    data object ClearBindings : ScenarioAction
    data class PreviewLaunch(val slot: ScenarioSlot) : ScenarioAction

    /** The distinct "Запустить сценарий" tap for the card [revision]. Valid once, for 30 s of that card. */
    data class ConfirmLaunch(val slot: ScenarioSlot, val revision: Long) : ScenarioAction
    data object DismissLaunch : ScenarioAction
    data object DismissOutcome : ScenarioAction
    data object DismissNotice : ScenarioAction
}

/** External AI selection, consent, draft and the one-shot send. */
internal sealed interface AiAction : RemoteAction {
    data class SelectProvider(val provider: AiProvider) : AiAction
    data class SelectModel(val provider: AiProvider, val modelId: String) : AiAction

    /** The owner turned consent on for the text of the consent prompt [revision] of [provider]. */
    data class GrantConsent(val provider: AiProvider, val revision: Long) : AiAction
    data object RevokeConsent : AiAction

    /** One character for the draft. Not a data class: [toString] does not show owner text. */
    class Key(val char: Char) : AiAction {
        init {
            require(PromptKeys.allowed(char))
        }

        override fun toString() = "AiAction.Key"
    }

    data object Space : AiAction
    data object Backspace : AiAction
    data object ClearDraft : AiAction
    data object ShowPreview : AiAction
    data object EditAgain : AiAction

    /** The distinct "Отправить этот текст в …" tap for the preview [revision]. */
    data class Send(val revision: Long) : AiAction
    data object StopWaiting : AiAction
    data object DismissResult : AiAction
    data object DismissNotice : AiAction
}
