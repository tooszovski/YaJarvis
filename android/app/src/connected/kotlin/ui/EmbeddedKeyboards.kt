package local.yajarvis.kotlin.app.remoteui

import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp

/*
 * YJ-198 / C8a: the two embedded keyboards. They replace the system input method on the connected screens: no
 * text input component, no input connection, no clipboard. A key is a Material button with the label of a public
 * alphabet character; a tap sends one typed action and nothing else. The only local state is the letter case or the
 * layout choice, a plain `remember` that holds no typed character.
 *
 * YJ-207: the key labels stay accessible on purpose, so the keyboard works with TalkBack. A screen reader can then
 * speak each typed character; the count-only page does not prevent that. CredentialScreens.kt shows
 * PrivateEntryWarning before this keyboard. Do not hide or clear the key semantics to "fix" this.
 */

/**
 * The credential keyboard. Each key sends [CredentialAction.Key] to the runtime buffer. [count] only disables the
 * keys at [CredentialKeys.MAX_CHARS]; the keyboard never sees a typed character again.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CredentialKeyboard(count: Int, enabled: Boolean, actions: RemoteActions) {
    var upper by remember { mutableStateOf(false) }
    val keys = enabled && CredentialKeys.keyEnabled(count)
    val press: (Char) -> Unit = { actions.dispatch(CredentialAction.Key(it)) }
    KeyRow(CredentialKeys.DIGITS, keys, press)
    for (row in CredentialKeys.LETTER_ROWS) KeyRow(if (upper) row.uppercase() else row, keys, press)
    KeyRow(CredentialKeys.SYMBOLS, keys, press)
    ActionRow {
        OutlinedButton(
            { upper = !upper },
            ButtonHeight.semantics { stateDescription = if (upper) "заглавные" else "строчные" },
            enabled = enabled
        ) { Text(RemoteUiText.upperCase(upper)) }
    }
}

/**
 * The AI prompt keyboard. Each key sends [AiAction.Key] to the visible draft of the adapter, bounded by
 * [PromptKeys.MAX_UNITS]. It is a separate keyboard with a separate action type: it never reaches a credential.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PromptKeyboard(draft: String, enabled: Boolean, actions: RemoteActions) {
    var latin by remember { mutableStateOf(false) }
    val keys = enabled && PromptKeys.keyEnabled(draft)
    val press: (Char) -> Unit = { actions.dispatch(AiAction.Key(it)) }
    KeyRow(PromptKeys.DIGITS, keys, press)
    for (row in if (latin) PromptKeys.LATIN_ROWS else PromptKeys.CYRILLIC_ROWS) KeyRow(row, keys, press)
    KeyRow(PromptKeys.PUNCTUATION, keys, press)
    ActionRow {
        OutlinedButton({ latin = !latin }, ButtonHeight, enabled = enabled) { Text(RemoteUiText.layout(latin)) }
        OutlinedButton(
            { actions.dispatch(AiAction.Space) }, ButtonHeight, enabled = enabled && PromptKeys.spaceEnabled(draft)
        ) { Text(RemoteUiText.SPACE) }
        TextButton(
            { actions.dispatch(AiAction.Backspace) }, ButtonHeight, enabled = enabled && draft.isNotEmpty()
        ) { Text(RemoteUiText.BACKSPACE) }
        TextButton(
            { actions.dispatch(AiAction.ClearDraft) }, ButtonHeight, enabled = enabled && draft.isNotEmpty()
        ) { Text(RemoteUiText.CLEAR) }
    }
}

/** One row of equal keys, as the local command keyboard of MainActivity. */
@Composable
private fun KeyRow(keys: String, enabled: Boolean, press: (Char) -> Unit) {
    Row(Modifier.fillMaxWidth()) {
        for (key in keys) {
            TextButton(
                { press(key) },
                Modifier.weight(1f).heightIn(min = 48.dp),
                enabled = enabled,
                contentPadding = PaddingValues(0.dp)
            ) { Text(key.toString(), style = MaterialTheme.typography.titleLarge) }
        }
    }
}
