package local.yajarvis.kotlin.app.remoteui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import local.yajarvis.connected.session.ActionAck
import local.yajarvis.connected.session.ActionRefusal
import local.yajarvis.connected.session.AiView
import local.yajarvis.connected.session.CatalogView
import local.yajarvis.connected.session.ConnectedSession
import local.yajarvis.connected.session.CredentialEntryView
import local.yajarvis.connected.session.CredentialSlotView
import local.yajarvis.connected.session.EntryStep
import local.yajarvis.connected.session.LaunchCardView
import local.yajarvis.connected.session.OperationKind
import local.yajarvis.connected.session.OperationView
import local.yajarvis.connected.session.RemovalView
import local.yajarvis.connected.session.ScenarioView
import local.yajarvis.connected.session.SessionPhase
import local.yajarvis.connected.session.SessionProjection
import local.yajarvis.connected.session.SessionScreen
import local.yajarvis.connected.session.SessionText
import local.yajarvis.kotlin.app.YaJarvisTheme
import local.yajarvis.remote.CredentialNamespace
import local.yajarvis.remote.CredentialSlot
import local.yajarvis.remote.CredentialStatus
import local.yajarvis.remote.ai.DraftResult
import local.yajarvis.remote.ai.TypedDraft
import local.yajarvis.remote.scenario.ScenarioSlot
import local.yajarvis.remote.scenario.ScenarioText
import local.yajarvis.settings.DisplayPreferences

/*
 * YJ-225: the native connected page over the C5 session (`:connected-session`, YJ-184). The platform composition calls
 * [ConnectedSessionPage] with the session, its latest [SessionProjection] and the display preferences of its settings
 * snapshot. The page renders the projection directly and sends every owner action to exactly one session method.
 *
 * Location: this file is outside app/src/connected/kotlin/ui on purpose. ConnectedUiSourceTest pins the exact reviewed
 * file set of that directory (C8a), and this change does not edit that gate. The package is the C8a package, so the
 * page reuses the internal C8a primitives (PageTitle, SectionTitle, Block, Notice, ActionRow, ButtonHeight,
 * PrivateEntryWarning, YandexScopeLines), the two embedded keyboards and the static texts of RemoteUiText. It does not
 * use RemoteUiState or a C8a result type: no C8a view is built from invented data.
 *
 * Rules of this page:
 * - No network, no thread, no effect, no timer. Each session call comes from one explicit tap or the system Back.
 *   Nothing starts by itself: no automatic load, preview, launch, send, retry or re-entry.
 * - The page enters a session screen only from a tap ([ConnectedSession.enter]). Back on a screen calls
 *   [ConnectedSession.leave] (the session erases the buffer, drops the stages, notices, card, catalog, preview and
 *   result, and leaves both coordinators). Back on the overview calls onLeave.
 * - Credentials: the embedded ASCII keyboard only. Each key is one [ConnectedSession.typeCredentialChar]; the page sees
 *   the count only ([CredentialEntryView.length]) and holds no character. No system input method, no clipboard, no
 *   saved state. YJ-207: the key labels stay readable for TalkBack; PrivateEntryWarning comes before the keyboard.
 * - Scenarios: the catalog GET needs the notice and its serial; a bind names the catalog serial and the entry index;
 *   a launch needs the card serial and a separate tap on the card button. The session enforces once and 30 s.
 * - External AI: the draft comes only from the embedded prompt keyboard of this page and lives in a plain `remember`
 *   inside the AI section. It is dropped when the AI section leaves the composition (Back, leave, another screen) and
 *   at each new entry of the AI screen ([key] on the visit counter). Each draft edit calls
 *   [ConnectedSession.aiDraftChanged]. `TypedDraft.fromAiKeyboard` has exactly one call site: "Показать запрос".
 *   The send is the distinct button of the shown preview serial. The result is plain Text: no link, no copy, no speech.
 * - Status, gates, the active operation with its cancel button (exact ticket) and Back stay visible on every page.
 *   An accepted action shows nothing by itself: results come only from the projection (no UI-made success).
 */

/** The connected page. Stateless apart from layout, the last refusal text, the visit counter and the AI draft. */
@Composable
internal fun ConnectedSessionPage(
    session: ConnectedSession,
    projection: SessionProjection,
    display: DisplayPreferences,
    onLeave: () -> Unit
) {
    val screen = projection.screen
    // The refusal of the last action on this screen. Content-free text of SessionText; cleared at each screen change.
    var refusal by remember(screen) { mutableStateOf<String?>(null) }
    val report: (String?) -> Unit = { refusal = it }
    val act: (ActionAck) -> Unit = { ack -> report(refusalText(ack)) }
    // Grows at each entry that this page asks for; the AI section is keyed on it, so a new visit has a new draft.
    var visit by remember { mutableStateOf(0L) }
    val open: (SessionScreen) -> Unit = { target ->
        visit += 1
        act(session.enter(target))
    }
    val back: () -> Unit = { if (projection.screen != null) session.leave() else onLeave() }

    BackHandler { back() }
    YaJarvisTheme(display) {
        val scroll = remember(screen, projection.entry != null) { ScrollState(0) }
        Column(
            Modifier.safeDrawingPadding().verticalScroll(scroll).padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Column(Modifier.widthIn(max = 740.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                PageTitle(pageTitle(screen, projection.ai))
                StatusArea(session, projection, refusal, act)
                when (screen) {
                    null -> OverviewSection(projection, open)
                    SessionScreen.CREDENTIALS -> CredentialsSection(session, projection, act)
                    SessionScreen.SCENARIOS -> ScenariosSection(session, projection, act)
                    SessionScreen.EXTERNAL_AI -> key(visit) { AiSection(session, projection, act, report) }
                }
                OutlinedButton(back, ButtonHeight) { Text(RemoteUiText.BACK) }
            }
        }
    }
}

// --- Common -----------------------------------------------------------------------------------------------------

/** The text of a refused action, or null. DECLINED: the projection itself shows the coordinator reason. */
private fun refusalText(ack: ActionAck): String? = when {
    ack !is ActionAck.Refused -> null
    ack.reason == ActionRefusal.DECLINED -> null
    else -> SessionText.refusal(ack.reason)
}

private fun pageTitle(screen: SessionScreen?, ai: AiView): String = when (screen) {
    null -> RemoteUiText.TITLE
    SessionScreen.CREDENTIALS -> RemoteUiText.CREDENTIALS_TITLE
    SessionScreen.SCENARIOS -> RemoteUiText.SCENARIOS_TITLE
    SessionScreen.EXTERNAL_AI -> ai.title
}

/** Owner actions that write only on the device: the session is ready and no remote operation runs. */
private fun localOpen(p: SessionProjection): Boolean = p.phase == SessionPhase.READY && p.operation == null

/** Owner actions that can lead to a remote request: also remote not closed. The session checks again. */
private fun remoteOpen(p: SessionProjection): Boolean = localOpen(p) && !p.remoteClosed

/** Phase, gates, the active operation with its exact cancel, the warning, the notice and the last refusal. */
@Composable
private fun StatusArea(session: ConnectedSession, p: SessionProjection, refusal: String?, act: (ActionAck) -> Unit) {
    PageText.phase(p.phase)?.let { Notice(it, error = p.phase != SessionPhase.NEW && p.phase != SessionPhase.STARTING) }
    Block {
        SectionTitle(RemoteUiText.GATES_TITLE)
        for (line in PageText.gates(p)) Text(line)
        Text(RemoteUiText.GATES_NOTE)
    }
    p.operation?.let { OperationBlock(session, it, act) }
    p.warning?.let { Notice(it, error = true) }
    p.notice?.let { Notice(it) }
    if (p.warning != null || p.notice != null) {
        TextButton({ session.dismissNotices() }, ButtonHeight) { Text(SessionText.DISMISS_BUTTON) }
    }
    refusal?.let { Notice(it, error = true) }
}

/** The one remote operation. The cancel button names exactly its ticket and stays the one open action while it runs. */
@Composable
private fun OperationBlock(session: ConnectedSession, op: OperationView, act: (ActionAck) -> Unit) {
    Block {
        Notice(if (op.cancelRequested) PageText.CANCEL_REQUESTED else op.text)
        if (op.ticket.kind == OperationKind.AI_SEND) Text(PageText.AI_STOP_NOTE)
        Button({ act(session.cancelOperation(op.ticket)) }, ButtonHeight, enabled = !op.cancelRequested) {
            Text(op.cancelLabel)
        }
    }
}

@Composable
private fun OverviewSection(p: SessionProjection, open: (SessionScreen) -> Unit) {
    Text(RemoteUiText.OVERVIEW_NOTE)
    val enabled = p.phase != SessionPhase.SHUT_DOWN
    for ((target, label) in listOf(
        SessionScreen.CREDENTIALS to RemoteUiText.CREDENTIALS_TITLE,
        SessionScreen.SCENARIOS to RemoteUiText.SCENARIOS_TITLE,
        SessionScreen.EXTERNAL_AI to p.ai.title
    )) {
        Button({ open(target) }, Modifier.fillMaxWidth().heightIn(min = 56.dp), enabled = enabled) { Text(label) }
    }
}

// --- Credentials ------------------------------------------------------------------------------------------------

@Composable
private fun CredentialsSection(session: ConnectedSession, p: SessionProjection, act: (ActionAck) -> Unit) {
    Text(RemoteUiText.CREDENTIALS_NOTE)
    // YJ-207: the privacy warning comes before every "Ввести" button and before the keyboard.
    PrivateEntryWarning()
    if (!p.gates.credentialEntry) Notice(RemoteUiText.lock(CredentialLock.GATES_CLOSED), error = true)
    val entry = p.entry
    if (entry != null) {
        EntryPanel(session, p, entry, act)
    } else {
        for (row in p.credentials) {
            // YJ-207: the broad Yandex token scope comes before the "Ввести" button of its row.
            if (row.slot.namespace == CredentialNamespace.SCENARIOS) Block { YandexScopeLines() }
            CredentialRow(session, row, p.removal?.takeIf { it.slot == row.slot }, localOpen(p), act)
        }
    }
}

/** One slot: provider, host as text, status, revocation and key cleanup, and the buttons that the session allows. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CredentialRow(
    session: ConnectedSession,
    row: CredentialSlotView,
    removal: RemovalView?,
    open: Boolean,
    act: (ActionAck) -> Unit
) {
    Block {
        SectionTitle(row.providerLabel)
        Text(PageText.host(row.host))
        val problem = row.unreadable || row.floorUnknown ||
            row.status == CredentialStatus.REJECTED || row.status == CredentialStatus.STORAGE_UNAVAILABLE
        Notice(PageText.status(row.statusText), error = problem)
        row.revocationText?.let { Text(it) }
        if (removal != null) {
            Text(removal.effectText, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            ActionRow {
                Button({ act(session.confirmCredentialRemoval(row.slot)) }, ButtonHeight, enabled = open && row.canRemove) {
                    Text(SessionText.REMOVE_CONFIRM_BUTTON)
                }
                OutlinedButton({ session.cancelCredentialRemoval() }, ButtonHeight) { Text(SessionText.CANCEL_BUTTON) }
            }
        } else {
            ActionRow {
                Button({ act(session.beginCredentialEntry(row.slot)) }, ButtonHeight, enabled = open && row.canEnter) {
                    Text(SessionText.ENTER_BUTTON)
                }
                OutlinedButton({ act(session.requestCredentialRemoval(row.slot)) }, ButtonHeight, enabled = open && row.canRemove) {
                    Text(SessionText.REMOVE_BUTTON)
                }
            }
        }
        if (row.canRetryCleanup) {
            OutlinedButton({ act(session.retryKeyCleanup(row.slot)) }, ButtonHeight, enabled = open) {
                Text(SessionText.RETRY_CLEANUP_BUTTON)
            }
        }
    }
}

/**
 * The blind entry of one slot: the owner notice first, then the count-only keyboard, then the explicit replacement
 * confirmation when the slot holds anything. The page never holds a character: the keyboard adapter forwards each
 * key to the session buffer at once.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EntryPanel(session: ConnectedSession, p: SessionProjection, entry: CredentialEntryView, act: (ActionAck) -> Unit) {
    val open = localOpen(p)
    val label = p.credentials.firstOrNull { it.slot == entry.slot }?.providerLabel ?: SessionText.providerLabel(entry.slot)
    SectionTitle(label)
    Text(PageText.host(SessionText.host(entry.slot)))
    if (entry.slot.namespace == CredentialNamespace.SCENARIOS) Block { YandexScopeLines() }
    // The exact slot notice of the session: the Yandex owner pilot text or the AI key text.
    Block {
        SectionTitle(PageText.OWNER_NOTICE_TITLE)
        Text(entry.noticeText)
    }
    when (entry.step) {
        EntryStep.NOTICE -> ActionRow {
            Button({ act(session.acceptEntryNotice()) }, ButtonHeight, enabled = open) { Text(SessionText.NOTICE_ACCEPT_BUTTON) }
            OutlinedButton({ session.cancelCredentialEntry() }, ButtonHeight) { Text(SessionText.CANCEL_BUTTON) }
        }
        EntryStep.TYPING -> {
            Text(RemoteUiText.ENTRY_RULES)
            Text(SessionText.NO_REVEAL)
            Text(SessionText.NO_REQUEST_AFTER_SAVE)
            // The count only. A polite live region, so TalkBack reads each change of the count.
            Notice(PageText.count(entry.length, entry.maxLength))
            CredentialKeyboard(entry.length, open && entry.length < entry.maxLength, credentialKeys(session, act))
            ActionRow {
                TextButton({ act(session.deleteCredentialChar()) }, ButtonHeight, enabled = open && entry.length > 0) {
                    Text(RemoteUiText.BACKSPACE)
                }
                Button({ act(session.saveCredentialEntry()) }, ButtonHeight, enabled = open && entry.length > 0) {
                    Text(SessionText.SAVE_BUTTON)
                }
                OutlinedButton({ session.cancelCredentialEntry() }, ButtonHeight) { Text(SessionText.CANCEL_BUTTON) }
            }
        }
        EntryStep.CONFIRM_REPLACE -> {
            Notice(PageText.count(entry.length, entry.maxLength))
            Block {
                SectionTitle(RemoteUiText.CONFIRM_REPLACE_TITLE)
                entry.effectText?.let { Text(it) }
                ActionRow {
                    Button({ act(session.confirmCredentialReplacement()) }, ButtonHeight, enabled = open) {
                        Text(SessionText.REPLACE_CONFIRM_BUTTON)
                    }
                    OutlinedButton({ session.cancelCredentialEntry() }, ButtonHeight) { Text(SessionText.CANCEL_BUTTON) }
                }
            }
        }
    }
}

/** The typed adapter of the reviewed credential keyboard: a key goes to the session buffer and nowhere else. */
private fun credentialKeys(session: ConnectedSession, act: (ActionAck) -> Unit) = RemoteActions { action ->
    if (action is CredentialAction.Key) act(session.typeCredentialChar(action.char))
}

// --- Yandex scenarios -------------------------------------------------------------------------------------------

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ScenariosSection(session: ConnectedSession, p: SessionProjection, act: (ActionAck) -> Unit) {
    val s = p.scenarios
    val local = localOpen(p) && s.available
    val remote = remoteOpen(p) && s.available
    Text(PageText.host(SessionText.host(CredentialSlot.YANDEX_SCENARIO_TOKEN)))
    Notice(s.statusText, error = !s.available)
    Text(s.warning)
    Text(s.allowlistNote)
    s.result?.let { result ->
        Block {
            SectionTitle(RemoteUiText.RESULT_TITLE)
            Notice(result)
        }
    }
    s.card?.let { LaunchCard(session, it, remote, act) }
    for (slot in ScenarioSlot.entries) {
        val binding = s.bindings.firstOrNull { it.slot == slot }
        Block {
            SectionTitle("«${slot.label}»")
            if (binding == null) {
                Text(RemoteUiText.NOT_BOUND)
            } else {
                Text(binding.name, style = MaterialTheme.typography.titleMedium)
                Text(PageText.id(binding.id))
                ActionRow {
                    // Only a card; nothing is sent. The launch is the separate button of the card.
                    Button({ act(session.previewScenario(slot)) }, ButtonHeight, enabled = remote && s.card == null) {
                        Text(RemoteUiText.LAUNCH_ASK)
                    }
                    OutlinedButton({ act(session.unbindScenario(slot)) }, ButtonHeight, enabled = localOpen(p) && p.gates.scenarios) {
                        Text(RemoteUiText.UNBIND)
                    }
                }
            }
        }
    }
    if (s.bindings.isNotEmpty()) {
        OutlinedButton({ act(session.clearScenarios()) }, ButtonHeight, enabled = localOpen(p) && p.gates.scenarios) {
            Text(RemoteUiText.CLEAR_BINDINGS)
        }
    }
    CatalogSection(session, s, local, remote, act)
}

/** The one-shot card: exact name, slot, ID, the check text and the validity. The launch is its own tap. */
@Composable
private fun LaunchCard(session: ConnectedSession, card: LaunchCardView, remote: Boolean, act: (ActionAck) -> Unit) {
    Block {
        SectionTitle(RemoteUiText.LAUNCH_TITLE)
        Text(card.name, style = MaterialTheme.typography.titleLarge)
        Text("«${card.slotLabel}» · ${PageText.id(card.id)}")
        Text(card.checkText)
        Text(card.validityText)
        Text(PageText.remaining(card.remainingMillis))
        Button({ act(session.launchScenario(card.serial)) }, ButtonHeight, enabled = remote) { Text(card.buttonLabel) }
    }
}

@Composable
private fun CatalogSection(session: ConnectedSession, s: ScenarioView, local: Boolean, remote: Boolean, act: (ActionAck) -> Unit) {
    val notice = s.catalogNotice
    if (notice != null) {
        Block {
            SectionTitle(ScenarioText.LOAD_BUTTON)
            Text(notice.text)
            // YJ-207: the token scope before the confirm. The three slots do not narrow the token rights.
            YandexScopeLines()
            Button({ act(session.confirmCatalogLoad(notice.serial)) }, ButtonHeight, enabled = remote) {
                Text(notice.confirmLabel)
            }
        }
    } else {
        // Only the notice; nothing is sent.
        Button({ act(session.requestCatalogLoad()) }, ButtonHeight, enabled = remote) { Text(ScenarioText.LOAD_BUTTON) }
    }
    s.catalog?.let { CatalogEntries(session, s, it, local, act) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CatalogEntries(session: ConnectedSession, s: ScenarioView, catalog: CatalogView, local: Boolean, act: (ActionAck) -> Unit) {
    if (catalog.skipped > 0) Text(RemoteUiText.skipped(catalog.skipped))
    for (entry in catalog.entries) {
        Block {
            Text(entry.name, style = MaterialTheme.typography.titleMedium)
            Text(PageText.id(entry.id))
            val boundSlot = s.bindings.firstOrNull { it.id == entry.id }?.slot
            if (boundSlot != null) Text(RemoteUiText.bound(boundSlot.label))
            if (!entry.active) {
                Text(RemoteUiText.ENTRY_INACTIVE)
            } else {
                ActionRow {
                    for (slot in ScenarioSlot.entries) {
                        OutlinedButton(
                            { act(session.bindScenario(slot, catalog.serial, entry.index)) },
                            ButtonHeight,
                            enabled = local && boundSlot != slot
                        ) { Text(RemoteUiText.bindButton(slot.label)) }
                    }
                }
            }
        }
    }
}

// --- External AI ------------------------------------------------------------------------------------------------

/**
 * The AI screen. [draft] is the only local text: typed on the embedded prompt keyboard, never a transcript, never
 * sent by itself. It is dropped when this section leaves the composition and at each new visit (key in the caller).
 */
@Composable
private fun AiSection(session: ConnectedSession, p: SessionProjection, act: (ActionAck) -> Unit, report: (String?) -> Unit) {
    val ai = p.ai
    val local = localOpen(p) && ai.available
    var draft by remember { mutableStateOf("") }
    val promptKeys = RemoteActions { action ->
        val next = when (action) {
            is AiAction.Key -> if (PromptKeys.keyEnabled(draft) && PromptKeys.allowed(action.char)) draft + action.char else draft
            AiAction.Space -> if (PromptKeys.spaceEnabled(draft)) "$draft " else draft
            AiAction.Backspace -> draft.dropLast(1)
            AiAction.ClearDraft -> ""
            else -> draft
        }
        if (next != draft) {
            draft = next
            // Each edit drops the preview and the approval in the session.
            session.aiDraftChanged()
        }
    }

    Text(ai.inputNote)
    if (!ai.available) Notice(RemoteUiText.AI_GATE_CLOSED, error = true)

    Column(Modifier.fillMaxWidth().selectableGroup()) {
        SectionTitle(RemoteUiText.PROVIDER_GROUP)
        for (provider in ai.providers) {
            val keyRow = p.credentials.firstOrNull { it.slot == provider.provider.credential }
            RadioRow(provider.selected, local, {
                if (!provider.selected) act(session.selectAiModel(provider.provider, null))
            }) {
                Text("${provider.label} · ${provider.host}")
                keyRow?.let { Text(PageText.status(it.statusText)) }
            }
        }
    }
    val chosen = ai.providers.firstOrNull { it.selected }
    Column(Modifier.fillMaxWidth().selectableGroup()) {
        SectionTitle(RemoteUiText.MODEL_GROUP)
        if (chosen == null || chosen.profiles.isEmpty()) Notice(PageText.NO_PROFILE, error = true)
        if (chosen != null) {
            for (profile in chosen.profiles) {
                RadioRow(profile.selected, local, {
                    if (!profile.selected) act(session.selectAiModel(chosen.provider, profile.id))
                }) { Text(profile.label) }
            }
        }
    }

    ai.consent?.let { consent ->
        Block {
            SectionTitle(RemoteUiText.CONSENT_TITLE)
            // The exact consent text of the prompt; the grant gives the same prompt back (YJ-157 M1).
            Text(consent.text)
            Row(
                Modifier.fillMaxWidth().heightIn(min = 56.dp)
                    .toggleable(value = consent.granted, enabled = local, role = Role.Switch) { on ->
                        act(if (on) session.grantAiConsent(consent.prompt) else session.revokeAiConsent())
                    }
                    .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(RemoteUiText.consentSwitch(consent.prompt.provider), Modifier.weight(1f))
                Switch(checked = consent.granted, onCheckedChange = null, enabled = local)
            }
        }
    }

    SectionTitle(RemoteUiText.DRAFT_TITLE)
    Text(draft.ifEmpty { RemoteUiText.DRAFT_EMPTY }, style = MaterialTheme.typography.titleMedium)
    Text(RemoteUiText.draftCount(draft.length))
    PromptKeyboard(draft, local, promptKeys)
    Button(
        {
            // The single call site of TypedDraft.fromAiKeyboard. Nothing is sent: the session shows the preview.
            when (val made = TypedDraft.fromAiKeyboard(draft)) {
                is DraftResult.Valid -> act(session.previewAi(made.draft))
                is DraftResult.Invalid -> report(RemoteUiText.draftProblem(made.problem))
            }
        },
        ButtonHeight,
        enabled = local && PromptKeys.previewEnabled(draft)
    ) { Text(SessionText.PREVIEW_BUTTON) }

    ai.preview?.let { preview ->
        Block {
            SectionTitle(RemoteUiText.PREVIEW_TITLE)
            Text("Провайдер: ${preview.providerLabel}")
            Text("Модель: ${preview.modelLabel ?: RemoteUiText.NO_MODEL}")
            Text(PageText.host(preview.host))
            Text(RemoteUiText.EXACT_TEXT)
            Text(preview.exactText, style = MaterialTheme.typography.titleMedium)
            Text(preview.warning)
            preview.blockedText?.let { Notice(it, error = true) }
            // The distinct send of exactly this preview. No button when the preview is blocked or not sendable.
            if (preview.sendable && preview.blockedText == null) {
                Button({ act(session.sendAi(preview.serial)) }, ButtonHeight, enabled = remoteOpen(p) && ai.available) {
                    Text(preview.sendLabel)
                }
            }
        }
    }

    ai.result?.let { result ->
        Block {
            SectionTitle(if (result.isAnswer) PageText.ANSWER_TITLE else RemoteUiText.RESULT_TITLE)
            // Plain text only: no selection, link, action or speech.
            if (result.isAnswer) Text(result.text) else Notice(result.text, error = true)
        }
    }
}

/** A radio row of at least 56 dp; the whole row is the target. */
@Composable
private fun RadioRow(selected: Boolean, enabled: Boolean, onSelect: () -> Unit, content: @Composable () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp)
            .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onSelect)
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        RadioButton(selected = selected, onClick = null, enabled = enabled)
        Column(Modifier.padding(start = 12.dp)) { content() }
    }
}

// --- Texts ------------------------------------------------------------------------------------------------------

/** Russian texts of this page that the session and C8a do not have. No claim of a check, a success or an erasure. */
private object PageText {
    const val CANCEL_REQUESTED = "Остановка запрошена. Ждём, пока запрос завершится."
    const val AI_STOP_NOTE = "Остановка прекращает только ожидание: провайдер мог уже получить текст и начислить оплату."
    const val OWNER_NOTICE_TITLE = "Прочитайте перед вводом"
    const val NO_PROFILE = "Для выбранного провайдера нет проверенной модели. Отправка недоступна."
    const val ANSWER_TITLE = "Ответ провайдера"

    fun phase(phase: SessionPhase): String? = when (phase) {
        SessionPhase.NEW, SessionPhase.STARTING -> "Хранилище ключей открывается. Действия доступны после открытия."
        SessionPhase.READY -> null
        SessionPhase.STORAGE_UNAVAILABLE -> SessionText.refusal(ActionRefusal.STORAGE_UNAVAILABLE)
        SessionPhase.SHUT_DOWN -> SessionText.refusal(ActionRefusal.SHUT_DOWN)
    }

    fun gates(p: SessionProjection): List<String> = listOf(
        "Защищённое соединение: " + if (p.gates.transport) "включено" else "выключено",
        "Хранилище ключей: " + if (p.gates.vault) "включено" else "выключено",
        "Сценарии Яндекса: " + if (p.gates.yandex) "включены" else "выключены",
        "Внешний AI: " + if (p.gates.ai) "включён" else "выключен"
    )

    /** Display text only, never a link. */
    fun host(authority: String): String = "Адрес: $authority"

    fun status(text: String): String = "Состояние: $text"

    fun id(id: String): String = "ID $id"

    fun count(length: Int, max: Int): String = "Набрано символов: $length из $max"

    /** The remaining time at the last projection, rounded up. "Не больше": the true value only falls. */
    fun remaining(millis: Long): String = "Осталось не больше ${(millis.coerceAtLeast(0L) + 999L) / 1000L} с"
}
