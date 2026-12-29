package local.yajarvis.kotlin.app

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import local.yajarvis.remote.RemoteBinding
import local.yajarvis.remote.RemoteHost
import local.yajarvis.remote.ai.AiBlock
import local.yajarvis.remote.ai.AiProvider
import local.yajarvis.remote.ai.AiText
import local.yajarvis.remote.ai.ModelRegistry
import local.yajarvis.remote.scenario.ScenarioSlot
import local.yajarvis.remote.scenario.ScenarioStatus
import local.yajarvis.remote.scenario.ScenarioText

/*
 * YJ-094: read-only capability card of the remote features (Yandex scenarios YJ-052, external AI YJ-057).
 * It shows typed statuses of :remote-contract only. It has no input field, no send or launch button, no URL action,
 * no permission request and no secret. It creates no coordinator, no transport and no credential store.
 * Scenario names are owner content and are never shown: a bound slot shows only "привязан".
 */

private const val OFFLINE_NOTE = "В этой сборке ЯДжарвис не подключает аккаунт Яндекса и ключи OpenAI, Gemini, Grok, " +
    "не отправляет запросы и не запускает сценарии. Ключи и токены здесь не вводятся."

private const val CONNECTED_PLAN = "Подключение появится только отдельной проверенной сборкой: разрешение на сеть, " +
    "защищённое хранилище ключей, проверенная модель для каждого провайдера, выбор не больше трёх сценариев из " +
    "каталога Яндекса и отдельное подтверждение каждого запроса."

/**
 * Full screen with Back. The defaults are the wiring of the default 0.5 build. A parent that holds coordinators passes
 * `scenario = scenarioCoordinator.status()` and the same [RemoteBinding] and [ModelRegistry] that its
 * [local.yajarvis.remote.ai.ExternalAiCoordinator] uses.
 */
@Composable
internal fun RemoteCapabilitiesScreen(
    onBack: () -> Unit,
    scenario: ScenarioStatus = ScenarioStatus.UnavailableInBuild,
    aiBinding: RemoteBinding = RemoteBinding.UnavailableInBuild,
    registry: ModelRegistry = ModelRegistry.REVIEWED
) {
    BackHandler(onBack = onBack)
    MaterialTheme(colorScheme = darkColorScheme(primary = Color(0xFF68E3C6))) {
        Surface(Modifier.fillMaxSize(), color = Color(0xFF102231)) {
            Column(
                Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                RemoteCapabilitiesCard(scenario, aiBinding, registry)
                OutlinedButton(onBack, Modifier.heightIn(min = 56.dp)) { Text("Назад") }
            }
        }
    }
}

/** The card alone, without theme, scroll or Back, for a settings screen. Read-only. */
@Composable
internal fun RemoteCapabilitiesCard(
    scenario: ScenarioStatus,
    aiBinding: RemoteBinding,
    registry: ModelRegistry = ModelRegistry.REVIEWED,
    modifier: Modifier = Modifier
) {
    val offline = scenario is ScenarioStatus.UnavailableInBuild && aiBinding !is RemoteBinding.Connected
    Column(modifier.widthIn(max = 740.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Title("ЯДжарвис · удалённые функции")
        if (offline) Text(OFFLINE_NOTE)

        Title("Сценарии умного дома Яндекса")
        Text(host(RemoteHost.YANDEX_IOT))
        Text(ScenarioText.status(scenario))
        for (slot in ScenarioSlot.entries) Text("«${slot.label}» · ${slotState(slot, scenario)}")

        Title("Внешний AI")
        for (provider in AiProvider.entries) {
            Text("${provider.label} · ${host(provider.host)}")
            Text(aiStatus(provider, aiBinding, registry), Modifier.padding(start = 12.dp))
        }

        if (offline) Text(CONNECTED_PLAN, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun Title(text: String) {
    Text(text, Modifier.semantics { heading() }, color = MaterialTheme.colorScheme.primary)
}

/** Display text only: the fixed host of the contract, not a link. */
private fun host(host: RemoteHost): String = "${host.scheme}://${host.authority}"

/** No scenario name: it is owner content. */
private fun slotState(slot: ScenarioSlot, status: ScenarioStatus): String = when (status) {
    is ScenarioStatus.Ready -> if (status.bindings.any { it.slot == slot }) "привязан" else "не привязан"
    ScenarioStatus.UnavailableInBuild, is ScenarioStatus.Blocked -> "недоступен"
}

/**
 * Capability level only, in the order of the coordinator: binding, then reviewed model. The key state, the enabled
 * flag and a provider rejection belong to the external AI screen; this card never claims that a send can succeed.
 */
private fun aiStatus(provider: AiProvider, binding: RemoteBinding, registry: ModelRegistry): String = when {
    binding !is RemoteBinding.Connected -> AiText.block(AiBlock.UNAVAILABLE_IN_BUILD)
    registry.forProvider(provider).isEmpty() -> AiText.block(AiBlock.MODEL_UNREVIEWED)
    else -> "Есть проверенная модель. Ключ и отправка проверяются только на экране «${AiText.TITLE}»"
}
