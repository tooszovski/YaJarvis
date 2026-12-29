package local.yajarvis.kotlin.app.remoteui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.FlowRowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import local.yajarvis.kotlin.app.YaJarvisTheme
import local.yajarvis.remote.ai.AiText
import local.yajarvis.settings.DisplayPreferences

/*
 * YJ-198 / C8a: the root of the native connected screens (architecture section 5).
 *
 * - Shown by MainActivity in its secure window while `RemoteFeatures.busy` holds (C7 wiring, not in this change).
 *   No other window: no system input method, no clipboard, no saved state, no effect that starts work.
 * - One theme with the owner text scale ([YaJarvisTheme], YJ-140): white text, mint accent, every sp scaled once.
 * - One vertical scroll per page. Its state is a plain `remember`, so the position never enters a Bundle.
 * - Every control is a Material button, radio row or switch row with at least 48 dp height, every section title is
 *   a heading, and each changing status line is a polite live region for TalkBack.
 */

/** The connected screens. [state] comes from the adapter; [actions] goes back to it. Stateless apart from layout. */
@Composable
internal fun RemoteScreen(state: RemoteUiState, display: DisplayPreferences, actions: RemoteActions) {
    BackHandler { actions.dispatch(RemoteAction.Back) }
    YaJarvisTheme(display) {
        val scroll = remember(state.page) { ScrollState(0) }
        Column(
            Modifier.safeDrawingPadding().verticalScroll(scroll).padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Column(Modifier.widthIn(max = 740.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                PageTitle(RemoteUiText.pageTitle(state.page))
                StatusLine(state)
                when (state.page) {
                    RemotePage.OVERVIEW -> Overview(state, actions)
                    RemotePage.CREDENTIALS -> CredentialList(state, actions)
                    RemotePage.CREDENTIAL_ENTRY -> state.credentials.entry?.let { CredentialEntry(state, it, actions) }
                    RemotePage.SCENARIOS -> ScenarioPage(state, actions)
                    RemotePage.EXTERNAL_AI -> ExternalAiPage(state, actions)
                }
                OutlinedButton({ actions.dispatch(RemoteAction.Back) }, Modifier.heightIn(min = 56.dp)) {
                    Text(RemoteUiText.BACK)
                }
            }
        }
    }
}

@Composable
private fun Overview(state: RemoteUiState, actions: RemoteActions) {
    Text(RemoteUiText.OVERVIEW_NOTE)
    Block {
        SectionTitle(RemoteUiText.GATES_TITLE)
        for (line in RemoteUiText.gates(state.gates)) Text(line)
        Text(RemoteUiText.GATES_NOTE)
    }
    val open = !state.blocked
    for ((page, label) in listOf(
        RemotePage.CREDENTIALS to RemoteUiText.CREDENTIALS_TITLE,
        RemotePage.SCENARIOS to RemoteUiText.SCENARIOS_TITLE,
        RemotePage.EXTERNAL_AI to AiText.TITLE
    )) {
        Button({ actions.dispatch(RemoteAction.Open(page)) }, Modifier.fillMaxWidth().heightIn(min = 56.dp), enabled = open) {
            Text(label)
        }
    }
}

/** Blocked remote or a running operation. Empty when idle, so the layout does not jump on each tap. */
@Composable
private fun StatusLine(state: RemoteUiState) {
    val text = when {
        state.blocked -> RemoteUiText.BLOCKED
        state.work != null -> RemoteUiText.work(state.work)
        else -> null
    }
    if (text != null) Notice(text, error = state.blocked)
}

@Composable
internal fun PageTitle(text: String) {
    Text(
        text,
        Modifier.semantics { heading() },
        color = MaterialTheme.colorScheme.primary,
        style = MaterialTheme.typography.headlineSmall
    )
}

@Composable
internal fun SectionTitle(text: String) {
    Text(
        text,
        Modifier.semantics { heading() },
        color = MaterialTheme.colorScheme.primary,
        style = MaterialTheme.typography.titleMedium
    )
}

/** A raised card in the Activity window. White text on the card blue of the theme. */
@Composable
internal fun Block(content: @Composable ColumnScope.() -> Unit) {
    Surface(
        Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceVariant,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
    }
}

/** A status or result line that TalkBack reads when it changes. */
@Composable
internal fun Notice(text: String, error: Boolean = false) {
    Text(
        text,
        Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
        color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onBackground,
        style = MaterialTheme.typography.titleMedium
    )
}

/** A row of buttons that wraps to more lines when large text makes them wider than the screen (YJ-140). */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ActionRow(content: @Composable FlowRowScope.() -> Unit) {
    FlowRow(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        content = content
    )
}

/** The minimum height of a button of these screens. */
internal val ButtonHeight = Modifier.heightIn(min = 56.dp)
