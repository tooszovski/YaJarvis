package local.yajarvis.kotlin.app.remoteui

import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import local.yajarvis.remote.RemoteHost
import local.yajarvis.remote.scenario.CatalogResult
import local.yajarvis.remote.scenario.ScenarioBinding
import local.yajarvis.remote.scenario.ScenarioOutcome
import local.yajarvis.remote.scenario.ScenarioRefusal
import local.yajarvis.remote.scenario.ScenarioSlot
import local.yajarvis.remote.scenario.ScenarioStatus
import local.yajarvis.remote.scenario.ScenarioText

/*
 * YJ-198 / C8a: the Yandex scenario page (architecture section 5, "Yandex scenarios").
 *
 * - "Загрузить сценарии" shows a notice first (one GET, what the answer holds, what stays in RAM, and the rights of
 *   the owner-provisioned token, YJ-207); only the separate confirm asks the adapter for the load.
 * - The owner binds an active catalog entry to slot one, two or three; unbind and clear are available.
 * - Run: a tap on a bound slot asks for a card with the name, the ID and "проверочный GET, затем не больше одного
 *   POST". "Запустить сценарий" is a distinct tap, valid for one card for 30 s and once (the adapter enforces both).
 * - Scenario names and IDs appear on this page only. There is no voice, transcript, panel or intent entry.
 * - Result texts come from ScenarioText of `:remote-contract`: an accepted launch says only that Yandex accepted.
 */

@Composable
internal fun ScenarioPage(state: RemoteUiState, actions: RemoteActions) {
    val view = state.scenarios
    val ready = state.gates.scenarios && view.status is ScenarioStatus.Ready
    val open = state.idle && ready
    val bindings: List<ScenarioBinding> = (view.status as? ScenarioStatus.Ready)?.bindings.orEmpty()

    Text(RemoteUiText.host(RemoteHost.YANDEX_IOT))
    Notice(if (state.gates.scenarios) ScenarioText.status(view.status) else RemoteUiText.SCENARIOS_GATE_CLOSED)
    Text(ScenarioText.WARNING)
    Text(ScenarioText.ALLOWLIST_NOTE)
    view.notice?.let { notice ->
        Block {
            Notice(RemoteUiText.scenarioNotice(notice), error = true)
            TextButton({ actions.dispatch(ScenarioAction.DismissNotice) }, ButtonHeight) { Text(RemoteUiText.UNDERSTOOD) }
        }
    }
    view.outcome?.let { OutcomeBlock(it, actions) }
    view.launch?.let { LaunchCard(it, state.idle && ready, actions) }

    for (slot in ScenarioSlot.entries) {
        SlotRow(slot, bindings.firstOrNull { it.slot == slot }, open && view.launch == null, open, actions)
    }
    if (bindings.isNotEmpty()) {
        OutlinedButton({ actions.dispatch(ScenarioAction.ClearBindings) }, ButtonHeight, enabled = open) {
            Text(RemoteUiText.CLEAR_BINDINGS)
        }
    }
    CatalogSection(view.catalog, bindings, open, actions)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SlotRow(
    slot: ScenarioSlot,
    binding: ScenarioBinding?,
    launchOpen: Boolean,
    open: Boolean,
    actions: RemoteActions
) {
    Block {
        SectionTitle("«${slot.label}»")
        Text(binding?.name ?: RemoteUiText.NOT_BOUND)
        if (binding != null) {
            ActionRow {
                Button({ actions.dispatch(ScenarioAction.PreviewLaunch(slot)) }, ButtonHeight, enabled = launchOpen) {
                    Text(RemoteUiText.LAUNCH_ASK)
                }
                OutlinedButton({ actions.dispatch(ScenarioAction.Unbind(slot)) }, ButtonHeight, enabled = open) {
                    Text(RemoteUiText.UNBIND)
                }
            }
        }
    }
}

/** The distinct launch confirmation for one card. Name and ID come from the coordinator preview. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LaunchCard(card: LaunchCardView, open: Boolean, actions: RemoteActions) {
    val binding = card.preview.binding
    Block {
        SectionTitle(RemoteUiText.LAUNCH_TITLE)
        Text(binding.name, style = MaterialTheme.typography.titleLarge)
        Text("«${binding.slot.label}» · ID ${binding.id.value}")
        Text(RemoteUiText.LAUNCH_STEPS)
        Text(ScenarioText.WARNING)
        if (card.expired) {
            Notice(ScenarioText.refusal(ScenarioRefusal.EXPIRED), error = true)
            ActionRow {
                Button({ actions.dispatch(ScenarioAction.PreviewLaunch(binding.slot)) }, ButtonHeight, enabled = open) {
                    Text(RemoteUiText.LAUNCH_AGAIN)
                }
                OutlinedButton({ actions.dispatch(ScenarioAction.DismissLaunch) }, ButtonHeight) {
                    Text(RemoteUiText.CANCEL)
                }
            }
        } else {
            Text(RemoteUiText.LAUNCH_ONCE)
            ActionRow {
                Button(
                    { actions.dispatch(ScenarioAction.ConfirmLaunch(binding.slot, card.revision)) }, ButtonHeight,
                    enabled = open
                ) { Text(ScenarioText.CONFIRM_BUTTON) }
                OutlinedButton({ actions.dispatch(ScenarioAction.DismissLaunch) }, ButtonHeight) {
                    Text(RemoteUiText.CANCEL)
                }
            }
        }
    }
}

@Composable
private fun OutcomeBlock(outcome: ScenarioOutcome, actions: RemoteActions) {
    val failed = outcome !is ScenarioOutcome.Accepted
    Block {
        SectionTitle(RemoteUiText.LAUNCH_TITLE)
        Notice(ScenarioText.outcome(outcome), error = failed)
        TextButton({ actions.dispatch(ScenarioAction.DismissOutcome) }, ButtonHeight) { Text(RemoteUiText.UNDERSTOOD) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CatalogSection(catalog: CatalogView, bindings: List<ScenarioBinding>, open: Boolean, actions: RemoteActions) {
    when (catalog) {
        CatalogView.Absent -> LoadButton(open, actions)
        CatalogView.Notice -> Block {
            SectionTitle(ScenarioText.LOAD_BUTTON)
            Text(RemoteUiText.catalogNotice())
            // YJ-207: the token scope before the confirm. The three slots do not narrow the token rights.
            YandexScopeLines()
            ActionRow {
                Button({ actions.dispatch(ScenarioAction.ConfirmCatalogLoad) }, ButtonHeight, enabled = open) {
                    Text(RemoteUiText.CATALOG_CONFIRM)
                }
                OutlinedButton({ actions.dispatch(ScenarioAction.CancelCatalogNotice) }, ButtonHeight) {
                    Text(RemoteUiText.CANCEL)
                }
            }
        }
        CatalogView.Loading -> Notice(RemoteUiText.CATALOG_LOADING)
        is CatalogView.Done -> {
            Notice(ScenarioText.catalog(catalog.result), error = catalog.result !is CatalogResult.Loaded)
            val loaded = catalog.result as? CatalogResult.Loaded
            if (loaded != null) {
                if (loaded.catalog.skipped > 0) Text(RemoteUiText.skipped(loaded.catalog.skipped))
                loaded.catalog.entries.forEachIndexed { index, entry ->
                    Block {
                        Text(entry.name, style = MaterialTheme.typography.titleMedium)
                        val boundSlot = bindings.firstOrNull { it.id == entry.id }?.slot
                        if (boundSlot != null) Text(RemoteUiText.bound(boundSlot.label))
                        if (!entry.active) {
                            Text(RemoteUiText.ENTRY_INACTIVE)
                        } else {
                            ActionRow {
                                for (slot in ScenarioSlot.entries) {
                                    OutlinedButton(
                                        { actions.dispatch(ScenarioAction.Bind(slot, catalog.revision, index)) },
                                        ButtonHeight,
                                        enabled = open && boundSlot != slot
                                    ) { Text(RemoteUiText.bindButton(slot.label)) }
                                }
                            }
                        }
                    }
                }
            }
            LoadButton(open, actions)
        }
    }
}

@Composable
private fun LoadButton(open: Boolean, actions: RemoteActions) {
    Button({ actions.dispatch(ScenarioAction.ShowCatalogNotice) }, ButtonHeight, enabled = open) {
        Text(ScenarioText.LOAD_BUTTON)
    }
}
