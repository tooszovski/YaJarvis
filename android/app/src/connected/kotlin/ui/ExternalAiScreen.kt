package local.yajarvis.kotlin.app.remoteui

import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import local.yajarvis.remote.ai.AiOutcome
import local.yajarvis.remote.ai.AiText

/*
 * YJ-198 / C8a: the external AI page (architecture section 5, "External AI").
 *
 * - Provider and model are radio groups; the models are only the reviewed profiles of the adapter (empty in this
 *   build, so the page says that nothing is sendable).
 * - The consent block names the provider and the host of the consent prompt, what is sent, that the provider can
 *   store and charge, and the cost and retention text of the reviewed profile. The switch is off at each start and
 *   after each provider change (the adapter and the state writer enforce it).
 * - Draft from the embedded keyboard only → "Показать запрос" (exact text, provider, model, host) → the distinct
 *   "Отправить этот текст в …". An edit drops the preview. "Остановить ожидание" stops only the wait.
 * - The answer is plain Text: no link, no action, no speech output, no selection or copy.
 */

@Composable
internal fun ExternalAiPage(state: RemoteUiState, actions: RemoteActions) {
    val ai = state.ai
    val waiting = ai.phase is AiPhase.Waiting
    // Selection, consent and draft are local writes and edits: allowed while no operation runs.
    val editable = state.idle && !waiting
    Text(AiText.INPUT_NOTE)
    if (!state.gates.externalAi) Notice(RemoteUiText.AI_GATE_CLOSED)
    ai.notice?.let { notice ->
        Block {
            Notice(RemoteUiText.aiNotice(notice), error = true)
            TextButton({ actions.dispatch(AiAction.DismissNotice) }, ButtonHeight) { Text(RemoteUiText.UNDERSTOOD) }
        }
    }
    ProviderGroup(ai, editable, actions)
    ModelGroup(ai, editable, actions)
    ConsentBlock(ai, editable, actions)
    DraftBlock(ai, editable, actions)
    when (val phase = ai.phase) {
        AiPhase.Editing -> Unit
        is AiPhase.Preview -> PreviewBlock(phase, state.idle, state.idle && state.gates.externalAi, actions)
        is AiPhase.Waiting -> WaitingBlock(phase, actions)
        is AiPhase.Result -> ResultBlock(phase, state.idle, actions)
    }
}

@Composable
private fun ProviderGroup(ai: AiView, editable: Boolean, actions: RemoteActions) {
    Column(Modifier.fillMaxWidth().selectableGroup()) {
        SectionTitle(RemoteUiText.PROVIDER_GROUP)
        for (row in ai.providers) {
            val selected = row.provider == ai.selected
            Row(
                Modifier.fillMaxWidth().heightIn(min = 56.dp)
                    .selectable(selected = selected, enabled = editable, role = Role.RadioButton) {
                        actions.dispatch(AiAction.SelectProvider(row.provider))
                    }
                    .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                RadioButton(selected = selected, onClick = null, enabled = editable)
                Column(Modifier.padding(start = 12.dp)) {
                    Text(RemoteUiText.providerRow(row.provider))
                    Text(RemoteUiText.providerDetails(row))
                }
            }
        }
    }
}

@Composable
private fun ModelGroup(ai: AiView, editable: Boolean, actions: RemoteActions) {
    Column(Modifier.fillMaxWidth().selectableGroup()) {
        SectionTitle(RemoteUiText.MODEL_GROUP)
        if (ai.models.isEmpty()) Notice(RemoteUiText.noReviewedModel(ai.selected), error = true)
        for (model in ai.models) {
            val selected = model.profile.id == ai.selectedModelId
            Row(
                Modifier.fillMaxWidth().heightIn(min = 56.dp)
                    .selectable(selected = selected, enabled = editable, role = Role.RadioButton) {
                        actions.dispatch(AiAction.SelectModel(ai.selected, model.profile.id))
                    }
                    .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                RadioButton(selected = selected, onClick = null, enabled = editable)
                Text(model.profile.label, Modifier.padding(start = 12.dp))
            }
        }
    }
}

@Composable
private fun ConsentBlock(ai: AiView, editable: Boolean, actions: RemoteActions) {
    val consent = ai.consent
    val model = ai.models.firstOrNull { it.profile.id == ai.selectedModelId }
    Block {
        SectionTitle(RemoteUiText.CONSENT_TITLE)
        Text(RemoteUiText.consent(consent.provider))
        Text(RemoteUiText.cost(model?.costNote))
        Text(RemoteUiText.retention(model?.retentionNote))
        Row(
            Modifier.fillMaxWidth().heightIn(min = 56.dp)
                .toggleable(value = consent.enabled, enabled = editable, role = Role.Switch) { on ->
                    actions.dispatch(
                        if (on) AiAction.GrantConsent(consent.provider, consent.revision) else AiAction.RevokeConsent
                    )
                }
                .padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(RemoteUiText.consentSwitch(consent.provider), Modifier.weight(1f))
            Switch(checked = consent.enabled, onCheckedChange = null, enabled = editable)
        }
        Text(RemoteUiText.CONSENT_RESET)
    }
}

@Composable
private fun DraftBlock(ai: AiView, editable: Boolean, actions: RemoteActions) {
    SectionTitle(RemoteUiText.DRAFT_TITLE)
    Text(ai.draft.ifEmpty { RemoteUiText.DRAFT_EMPTY }, style = MaterialTheme.typography.titleMedium)
    Text(RemoteUiText.draftCount(ai.draft.length))
    PromptKeyboard(ai.draft, editable, actions)
    Button(
        { actions.dispatch(AiAction.ShowPreview) }, ButtonHeight,
        enabled = editable && ai.phase == AiPhase.Editing && PromptKeys.previewEnabled(ai.draft)
    ) { Text(RemoteUiText.SHOW_PREVIEW) }
}

/** The exact text, provider, model and host before the distinct send tap. A blocked preview has no send button. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PreviewBlock(phase: AiPhase.Preview, idle: Boolean, sendOpen: Boolean, actions: RemoteActions) {
    val preview = phase.preview
    val blocked = preview.blocked
    Block {
        SectionTitle(RemoteUiText.PREVIEW_TITLE)
        Text("Провайдер: ${preview.provider.label}")
        Text("Модель: ${preview.model?.label ?: RemoteUiText.NO_MODEL}")
        Text("Адрес: ${RemoteUiText.host(preview.provider.host)}")
        Text(RemoteUiText.EXACT_TEXT)
        Text(preview.text, style = MaterialTheme.typography.titleMedium)
        Text(AiText.warning(preview))
        if (blocked != null) Notice(AiText.block(blocked), error = true)
        ActionRow {
            if (blocked == null) {
                Button({ actions.dispatch(AiAction.Send(phase.revision)) }, ButtonHeight, enabled = sendOpen) {
                    Text(AiText.sendButton(preview.provider))
                }
            }
            OutlinedButton({ actions.dispatch(AiAction.EditAgain) }, ButtonHeight, enabled = idle) {
                Text(RemoteUiText.EDIT_AGAIN)
            }
        }
    }
}

/** The stop button stays enabled while the send runs: it is the one action that the work state does not lock. */
@Composable
private fun WaitingBlock(phase: AiPhase.Waiting, actions: RemoteActions) {
    Block {
        Notice(RemoteUiText.waiting(phase.provider))
        Button({ actions.dispatch(AiAction.StopWaiting) }, ButtonHeight) { Text(AiText.STOP_BUTTON) }
    }
}

/** Plain text only. [AiOutcome.Text] can come only from a coordinator decode (internal constructor). */
@Composable
private fun ResultBlock(phase: AiPhase.Result, open: Boolean, actions: RemoteActions) {
    val answer = phase.outcome is AiOutcome.Text
    Block {
        SectionTitle(if (answer) RemoteUiText.answerTitle(phase.provider) else RemoteUiText.RESULT_TITLE)
        if (answer) {
            Text(AiText.outcome(phase.outcome))
        } else {
            Notice(AiText.outcome(phase.outcome), error = true)
        }
        TextButton({ actions.dispatch(AiAction.DismissResult) }, ButtonHeight, enabled = open) {
            Text(RemoteUiText.NEW_ASK)
        }
    }
}
