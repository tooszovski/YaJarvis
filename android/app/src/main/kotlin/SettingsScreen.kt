package local.yajarvis.kotlin.app

import android.view.ViewGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import local.yajarvis.panel.PanelRefusal
import local.yajarvis.remote.RemoteBinding
import local.yajarvis.remote.scenario.ScenarioStatus
import local.yajarvis.settings.ChoiceKey
import local.yajarvis.settings.DisplayPreferences
import local.yajarvis.settings.FlagKey
import local.yajarvis.settings.LoadStatus
import local.yajarvis.settings.SettingKey
import local.yajarvis.settings.SettingValue
import local.yajarvis.settings.SettingsAvailability
import local.yajarvis.settings.SettingsSnapshot
import local.yajarvis.settings.UpdateResult

/*
 * The native settings screen and the frame of the local web panel (YJ-086).
 *
 * - Only the keys of [WIRED_SETTINGS] are shown; each has a consumer on the command screen ([CommandDisplay]).
 * - The screen holds no copy of a value: it renders the snapshot that the Activity read from the one repository.
 * - CORRUPT or UNREADABLE: a fixed error, the defaults, disabled controls and no panel entry. The file stays.
 * - A setting only changes the look of the screens. It starts and stops nothing.
 *
 * Device checklist (owner, YaOS Duo Max, API 30; no recordings, no screenshots, no raw logs):
 *  1. "Настройки" opens only from the idle command screen. During "Сказать"/"Спросить", a release, a failed
 *     release or an active background probe the button is disabled and a tap does nothing.
 *  2. Opening the settings ends a running local timer and a proposal ("экран команд был закрыт").
 *  3. "Размер текста": "Обычный" looks exactly as 0.4; "Крупный" (x1.25) and "Очень крупный" (x1.5) enlarge all
 *     text of every screen once (YJ-140): titles, descriptions, button labels, the keyboard, cards, the timer, the
 *     answer, the settings, the panel frame and the panel page. The settings screen itself rescales right after
 *     the tap. Text wraps and scrolls, nothing is cut, and touch targets keep their size. Check at system font size
 *     default and largest. "Ряд цифр" off hides the digit row; on shows it again.
 *  4. Values survive an app restart. Back, Home, the notification shade, screen off and rotation close the
 *     settings and the panel; the return shows the command screen, never the settings or the panel.
 *  5. Corrupt store (owner puts a bad file by adb as the app user, then restarts): the error text shows, the
 *     controls are disabled, the panel entry is absent, the command screen uses the defaults, and the file bytes
 *     stay unchanged.
 *  6. "Открыть веб-панель": the page loads, the countdown runs from 5:00, "Закрыть панель" and Back close it,
 *     and at 0:00 it closes by itself. A change on the page shows on the native screen after the close. While
 *     the panel is open, the native screen is hidden and writes nothing, so the page is the only writer then.
 *     "Обновить" reads the stored values again (for example after a lost reply) and sends no write.
 *  7. Without a working WebView the native screen stays and shows "Веб-панель недоступна …".
 *  8. "Размер текста" in the panel is a group of radio buttons (no HTML select, so no system popup window). A
 *     tap on an option saves it and the panel stays open. Record that no focus loss closes the panel here, and
 *     that the keyboard (Tab, arrows) moves between the options with a visible focus. Each option row is at
 *     least 48 px high and the whole row is the touch target. The note about diagnostic entries is absent while
 *     no diagnostic setting is on the page.
 *  9. No network: in airplane mode and with network on, the page behaves the same; no traffic of the app.
 * 10. The native note ("Сохранено." and the other notes) is in a fixed slot under the controls: a tap on an
 *     option never moves the options. TalkBack reads a new note without a focus change,
 *     reads the title and the group names as headings, and reads "Размер текста" with its radio group.
 * 11. The card "ЯДжарвис · удалённые функции" (YJ-094) is on the native screen only, never in the panel. It shows
 *     the offline note, each scenario slot as "недоступен" and each AI provider as unavailable in this build. It
 *     has no input field, no button and no link, asks for no key or permission, and the app makes no traffic.
 *     TalkBack reads its titles as headings.
 * 12. YJ-181, connected build only ("Джарвис · Сеть"): the settings show "Веб-панель недоступна в сборке с сетью…"
 *     and no panel button; every native control works as in the offline build. The offline build is unchanged.
 */

/**
 * The look of the app screens from the settings. Computed from the snapshot on each composition by the pure
 * [DisplayPreferences.of] of `:domain`, which has the tests for each wired key and each text size option. The text
 * scale applies to every screen through [YaJarvisTheme] (YJ-140); no screen scales a text style by itself.
 */
internal typealias CommandDisplay = DisplayPreferences

/** The fixed text of a native write result, or null when nothing needs a note. */
internal fun writeNotice(result: UpdateResult): String? = when (result) {
    is UpdateResult.Applied -> if (result.changed.isEmpty()) null else "Сохранено."
    is UpdateResult.Stale -> "Настройки изменились в веб-панели. Показаны текущие значения, повторите изменение."
    is UpdateResult.Rejected -> "Значение отклонено. Ничего не изменено."
    is UpdateResult.StoreFailed -> "Не удалось сохранить. Ничего не изменено."
}

internal fun panelEndNotice(reason: PanelEnd): String = when (reason) {
    PanelEnd.USER, PanelEnd.BACK, PanelEnd.LIFECYCLE -> "Веб-панель закрыта."
    PanelEnd.EXPIRED -> "Веб-панель закрыта: 5 минут прошли."
    PanelEnd.RENDERER_GONE -> "Веб-панель закрыта: процесс WebView завершился."
    PanelEnd.NAVIGATION -> "Веб-панель закрыта: страница попыталась открыть другой адрес."
    PanelEnd.LOAD_FAILED -> "Веб-панель закрыта: страница не загрузилась."
}

internal fun panelOpenNotice(failure: PanelOpenFailure): String = when (failure) {
    PanelOpenFailure.STORE_CORRUPT, PanelOpenFailure.STORE_UNREADABLE -> "Веб-панель недоступна: файл настроек не читается."
    PanelOpenFailure.NO_AVAILABLE_KEY -> "Веб-панель недоступна: нет доступных настроек."
    PanelOpenFailure.ASSETS -> "Веб-панель недоступна: файлы страницы не загрузились. Настройки работают здесь."
    PanelOpenFailure.WEBVIEW_MISSING ->
        "Веб-панель недоступна: на устройстве нет рабочего системного WebView. Настройки работают здесь."
    PanelOpenFailure.WEBVIEW_POLICY ->
        "Веб-панель недоступна: WebView не принял защитные настройки (запрет сети). Настройки работают здесь."
}

private fun storeError(status: LoadStatus): String? = when (status) {
    LoadStatus.STORED, LoadStatus.MISSING -> null
    LoadStatus.CORRUPT -> "Файл настроек повреждён или записан другой версией. Показаны значения по умолчанию, " +
        "изменения отключены. Файл не изменён и не удалён."
    LoadStatus.UNREADABLE -> "Файл настроек не читается. Показаны значения по умолчанию, изменения отключены. " +
        "Файл не изменён и не удалён."
}

/** Exhaustive: a new core refusal is a compile error here. The text matches [panelOpenNotice] for each case. */
private fun refusalText(refusal: PanelRefusal): String = when (refusal) {
    PanelRefusal.STORE_CORRUPT, PanelRefusal.STORE_UNREADABLE -> "Веб-панель недоступна: файл настроек не читается."
    PanelRefusal.NO_AVAILABLE_KEY -> "Веб-панель недоступна: нет доступных настроек."
    PanelRefusal.ASSETS_UNAVAILABLE -> "Веб-панель недоступна: файлы страницы не загрузились. Настройки работают здесь."
}

private const val SETTINGS_SCOPE = "Настройки меняют только вид экранов приложения. Они ничего не запускают и не " +
    "останавливают. Хранятся в файле приложения на этом устройстве."

private const val PANEL_INFO = "Та же страница настроек в окне приложения. Работает только на этом экране и без " +
    "сети: у приложения нет разрешения на сеть, с других устройств панель недоступна. Закрывается через 5 минут, " +
    "кнопкой, по Back и при уходе с экрана."

/**
 * YJ-181 / C6: the fixed refusal of the web panel in the connected build (architecture F10). That build has the
 * INTERNET permission, so the WebView network block has no second barrier; the native settings stay.
 */
internal const val WEB_PANEL_NOT_IN_BUILD = "Веб-панель недоступна в сборке с сетью. Настройки работают здесь."

/**
 * The native settings. [write] and [openPanel] are checked again by the Activity; the enabled state of a control
 * is only a hint. [webPanel] is false in the connected build: no panel entry is shown, only its fixed refusal.
 */
@Composable
internal fun SettingsScreen(
    snapshot: SettingsSnapshot,
    available: SettingsAvailability,
    loadStatus: LoadStatus,
    panelRefusal: PanelRefusal?,
    webPanel: Boolean,
    notice: String?,
    version: String,
    write: (SettingKey, SettingValue) -> Unit,
    openPanel: () -> Unit,
    close: () -> Unit
) {
    val writable = loadStatus.allowsWrites
    // The size comes from the same snapshot as the shown values, so a native write rescales this screen at once.
    YaJarvisTheme(DisplayPreferences.of(snapshot)) {
        // The note slot holds two lines of its style at the current text scale, so it still never grows (B3).
        val noteSlot = with(LocalDensity.current) { (MaterialTheme.typography.titleMedium.lineHeight * 2).toDp() }
        Column(
            Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                "Джарвис  /  $version   ·   Настройки",
                Modifier.semantics { heading() },
                color = MaterialTheme.colorScheme.primary
            )
            storeError(loadStatus)?.let { Text(it, Modifier.widthIn(max = 740.dp), color = MaterialTheme.colorScheme.error) }
            var group: Any? = null
            for (key in available.keys) {
                if (key.group != group) {
                    group = key.group
                    Text(key.group.label, Modifier.widthIn(max = 740.dp).fillMaxWidth().padding(top = 8.dp).semantics { heading() },
                        color = MaterialTheme.colorScheme.primary)
                }
                when (key) {
                    is FlagKey -> FlagRow(key, snapshot.flag(key), writable) { write(key, SettingValue.Flag(it)) }
                    is ChoiceKey -> ChoiceRows(key, snapshot.choice(key), writable) { write(key, SettingValue.Choice(it)) }
                }
            }
            // Reserve a minimum slot for notices below the settings controls. Wrapped notices may grow
            // at larger font scales without moving or clipping the controls above.
            Text(
                notice ?: "",
                Modifier.widthIn(max = 740.dp).fillMaxWidth().heightIn(min = maxOf(56.dp, noteSlot))
                    .semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.titleMedium
            )
            Text(SETTINGS_SCOPE, Modifier.widthIn(max = 740.dp).padding(vertical = 6.dp))
            if (!webPanel) {
                Text(WEB_PANEL_NOT_IN_BUILD, Modifier.widthIn(max = 740.dp))
            } else if (panelRefusal == null) {
                Text(PANEL_INFO, Modifier.widthIn(max = 740.dp))
                OutlinedButton(openPanel, Modifier.heightIn(min = 56.dp)) { Text("Открыть веб-панель на этом экране · 5 мин") }
            } else {
                Text(refusalText(panelRefusal), Modifier.widthIn(max = 740.dp))
            }
            // YJ-094: read-only status of the remote features, with the fixed values of the default 0.5 build. No
            // coordinator, transport, credential, input or send exists here; a connected build is a separate review.
            RemoteCapabilitiesCard(
                scenario = ScenarioStatus.UnavailableInBuild,
                aiBinding = RemoteBinding.UnavailableInBuild,
                modifier = Modifier.padding(top = 8.dp)
            )
            Button(close, Modifier.heightIn(min = 56.dp)) { Text("Назад к командам") }
        }
    }
}

@Composable
private fun FlagRow(key: FlagKey, on: Boolean, enabled: Boolean, change: (Boolean) -> Unit) {
    Row(
        Modifier.widthIn(max = 740.dp).fillMaxWidth().heightIn(min = 56.dp)
            .toggleable(value = on, enabled = enabled, role = Role.Switch, onValueChange = change)
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(key.label, Modifier.weight(1f))
        Switch(checked = on, onCheckedChange = null, enabled = enabled)
    }
}

@Composable
private fun ChoiceRows(key: ChoiceKey, selected: String, enabled: Boolean, choose: (String) -> Unit) {
    // The label is inside the selectable group, so TalkBack reads it with the group (YJ-096 N4).
    Column(Modifier.widthIn(max = 740.dp).fillMaxWidth().selectableGroup()) {
        Text(key.label, Modifier.fillMaxWidth().padding(horizontal = 8.dp))
        for (option in key.options) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 56.dp)
                    .selectable(selected = option.id == selected, enabled = enabled, role = Role.RadioButton) { choose(option.id) }
                    .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                RadioButton(selected = option.id == selected, onClick = null, enabled = enabled)
                Text(option.label, Modifier.padding(start = 12.dp))
            }
        }
    }
}

/**
 * The frame of the web panel: a visible countdown and "Закрыть панель" above the WebView at all times. The
 * countdown reads [now] from the Activity ticker; the session closes itself at its deadline.
 */
@Composable
internal fun PanelScreen(panel: LocalPanel, now: Long, display: CommandDisplay, close: () -> Unit) {
    val left = panel.secondsLeft(now)
    // The frame text follows the same scale; the page inside sets its own size from the accepted state (panel.js).
    YaJarvisTheme(display) {
        Column(Modifier.safeDrawingPadding().padding(8.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    "Веб-панель · осталось ${left / 60}:${(left % 60).toString().padStart(2, '0')}",
                    Modifier.weight(1f),
                    color = MaterialTheme.colorScheme.primary
                )
                Button(close, Modifier.heightIn(min = 56.dp)) { Text("Закрыть панель") }
            }
            Text("Только на этом экране, без сети. Back тоже закрывает панель.", Modifier.padding(vertical = 4.dp))
            key(panel) {
                AndroidView(
                    factory = {
                        (panel.view.parent as? ViewGroup)?.removeView(panel.view)
                        panel.view
                    },
                    modifier = Modifier.fillMaxWidth().weight(1f)
                )
            }
        }
    }
}
