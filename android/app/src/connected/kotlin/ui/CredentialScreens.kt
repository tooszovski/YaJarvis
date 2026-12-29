package local.yajarvis.kotlin.app.remoteui

import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import local.yajarvis.remote.CredentialNamespace

/*
 * YJ-198 / C8a: the credential list and the blind credential entry (architecture section 5, "Credential entry").
 *
 * - Each slot row: provider, fixed host as text, status, "Ввести" and "Удалить". Removal has an inline second step
 *   that names its effect.
 * - Entry: the embedded ASCII keyboard only. Each key is one [CredentialAction.Key]; the page shows the count of the
 *   runtime-owned buffer and nothing else, with no reveal. A replacement needs a second confirmation that names
 *   the effect (Yandex bindings cleared, the shown AI ask dropped). No request follows a save.
 * - YJ-207: the keys keep their accessible labels, so TalkBack can speak each typed character. The list and the entry
 *   page show [PrivateEntryWarning] before the keyboard (private setup, private audio output). The Yandex slot also
 *   shows the token scope ([YandexScopeLines]) before its entry.
 * - Both pages check the gates again: entry and removal stay disabled while TRANSPORT or VAULT is false (D6).
 */

@Composable
internal fun CredentialList(state: RemoteUiState, actions: RemoteActions) {
    val view = state.credentials
    Text(RemoteUiText.CREDENTIALS_NOTE)
    PrivateEntryWarning()
    if (!state.gates.credentials) Notice(RemoteUiText.lock(CredentialLock.GATES_CLOSED))
    view.notice?.let { CredentialNoticeBlock(it, actions) }
    val open = state.idle && state.gates.credentials
    for (row in view.rows) {
        // YJ-207: the Yandex token scope comes before the "Ввести" button of its row.
        if (row.slot.namespace == CredentialNamespace.SCENARIOS) Block { YandexScopeLines() }
        CredentialRow(row, open, actions)
    }
}

/**
 * YJ-207: the warning before credential entry. TalkBack can speak each key label, so the owner sets up privately
 * and keeps the audio private. Static text, not a live region: it is read once when the owner reaches it.
 */
@Composable
internal fun PrivateEntryWarning() {
    Block {
        SectionTitle(RemoteUiText.PRIVATE_ENTRY_TITLE)
        Text(RemoteUiText.PRIVATE_ENTRY)
    }
}

/** YJ-207: the rights of the owner-provisioned Yandex token, before the token entry and the catalog confirm. */
@Composable
internal fun YandexScopeLines() {
    SectionTitle(RemoteUiText.YANDEX_SCOPE_TITLE)
    Text(RemoteUiText.YANDEX_SCOPE)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CredentialRow(row: CredentialRowView, open: Boolean, actions: RemoteActions) {
    Block {
        SectionTitle(RemoteUiText.slotTitle(row.slot))
        Text(RemoteUiText.hostOf(row.slot))
        Text("Состояние: " + RemoteUiText.credentialStatus(row.status))
        row.lock?.let { Text(RemoteUiText.lock(it), color = MaterialTheme.colorScheme.error) }
        if (row.confirmRemove) {
            Text(RemoteUiText.removeConsequence(row.slot), Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            ActionRow {
                Button(
                    { actions.dispatch(CredentialAction.ConfirmRemove(row.slot)) }, ButtonHeight,
                    enabled = open && row.removeAllowed
                ) { Text(RemoteUiText.CONFIRM_REMOVE) }
                OutlinedButton({ actions.dispatch(CredentialAction.CancelRemove) }, ButtonHeight) {
                    Text(RemoteUiText.CANCEL)
                }
            }
        } else {
            ActionRow {
                Button(
                    { actions.dispatch(CredentialAction.BeginEntry(row.slot)) }, ButtonHeight,
                    enabled = open && row.entryAllowed
                ) { Text(RemoteUiText.ENTER) }
                OutlinedButton(
                    { actions.dispatch(CredentialAction.AskRemove(row.slot)) }, ButtonHeight,
                    enabled = open && row.removeAllowed
                ) { Text(RemoteUiText.REMOVE) }
            }
        }
    }
}

@Composable
private fun CredentialNoticeBlock(notice: CredentialNotice, actions: RemoteActions) {
    val failed = when (notice.result) {
        CredentialResult.SAVED, CredentialResult.REMOVED, CredentialResult.CANCELLED,
        CredentialResult.ERASED_IDLE, CredentialResult.ERASED_INTERRUPTED -> false
        CredentialResult.REFUSED_STORAGE, CredentialResult.REFUSED_FLOOR, CredentialResult.REFUSED_BUSY,
        CredentialResult.REFUSED_CLOSED, CredentialResult.COMMIT_FAILED -> true
    }
    Block {
        Text(RemoteUiText.slotTitle(notice.slot))
        Notice(RemoteUiText.credentialResult(notice.result), error = failed)
        if (notice.alreadySending) Notice(RemoteUiText.ALREADY_SENDING, error = true)
        TextButton({ actions.dispatch(CredentialAction.DismissNotice) }, ButtonHeight) { Text(RemoteUiText.UNDERSTOOD) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CredentialEntry(state: RemoteUiState, entry: CredentialEntryView, actions: RemoteActions) {
    val open = state.idle && state.gates.credentials
    SectionTitle(RemoteUiText.slotTitle(entry.slot))
    Text(RemoteUiText.hostOf(entry.slot))
    // YJ-207: the privacy warning and, for the Yandex slot, the token scope come before the keyboard.
    PrivateEntryWarning()
    if (entry.slot.namespace == CredentialNamespace.SCENARIOS) Block { YandexScopeLines() }
    Text(RemoteUiText.ENTRY_RULES)
    if (entry.replacing) Text(RemoteUiText.ENTRY_REPLACING)
    if (!state.gates.credentials) Notice(RemoteUiText.lock(CredentialLock.GATES_CLOSED))
    state.credentials.notice?.let { CredentialNoticeBlock(it, actions) }
    // The page shows the count only: the characters stay in the runtime buffer and are never drawn. This does not stop
    // a screen reader from speaking each key label at the tap (PrivateEntryWarning says so).
    Notice(RemoteUiText.count(entry.count))
    if (entry.confirmReplace) {
        Block {
            SectionTitle(RemoteUiText.CONFIRM_REPLACE_TITLE)
            Text(RemoteUiText.replaceConsequence(entry.slot))
            ActionRow {
                Button(
                    { actions.dispatch(CredentialAction.ConfirmReplace) }, ButtonHeight,
                    enabled = open && CredentialKeys.saveEnabled(entry.count)
                ) { Text(RemoteUiText.CONFIRM_REPLACE) }
                OutlinedButton({ actions.dispatch(CredentialAction.ReturnToEntry) }, ButtonHeight, enabled = open) {
                    Text(RemoteUiText.RETURN_TO_ENTRY)
                }
            }
        }
    } else {
        CredentialKeyboard(entry.count, open, actions)
        ActionRow {
            TextButton(
                { actions.dispatch(CredentialAction.Backspace) }, ButtonHeight, enabled = open && entry.count > 0
            ) { Text(RemoteUiText.BACKSPACE) }
            TextButton(
                { actions.dispatch(CredentialAction.Clear) }, ButtonHeight, enabled = open && entry.count > 0
            ) { Text(RemoteUiText.CLEAR) }
            Button(
                { actions.dispatch(CredentialAction.Save) }, ButtonHeight,
                enabled = open && CredentialKeys.saveEnabled(entry.count)
            ) { Text(RemoteUiText.SAVE) }
        }
    }
    OutlinedButton({ actions.dispatch(CredentialAction.CancelEntry) }, ButtonHeight) { Text(RemoteUiText.CANCEL) }
}
