package local.yajarvis.kotlin.app

import android.view.ViewGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import local.yajarvis.panel.PanelRefusal
import local.yajarvis.settings.ChoiceKey
import local.yajarvis.settings.FlagKey
import local.yajarvis.settings.LoadStatus
import local.yajarvis.settings.SettingKey
import local.yajarvis.settings.SettingValue
import local.yajarvis.settings.SettingsAvailability
import local.yajarvis.settings.SettingsRegistry
import local.yajarvis.settings.SettingsSnapshot
import local.yajarvis.settings.UpdateResult

/*
 * The native settings screen and the frame of the local web panel (YJ-086).
 *
 * - Only the keys of [WIRED_SETTINGS] are shown; each has a consumer on the command screen ([CommandDisplay]).
 * - The screen holds no copy of a value: it renders the snapshot that the Activity read from the one repository.
 * - CORRUPT or UNREADABLE: a fixed error, the defaults, disabled controls and no panel entry. The file stays.
 * - A setting only changes the look of the command screen. It starts and stops nothing.
 *
 * Device checklist (owner, YaOS Duo Max, API 30; no recordings, no screenshots, no raw logs):
 *  1. "Настройки" opens only from the idle command screen. During "Сказать"/"Спросить", a release, a failed
 *     release or an active background probe the button is disabled and a tap does nothing.
 *  2. Opening the settings ends a running local timer and a proposal ("экран команд был закрыт").
 *  3. "Размер текста": "Обычный" looks exactly as 0.4; "Крупный" and "Очень крупный" enlarge the status, the
 *     answer and the typed text. "Ряд цифр" off hides the digit row; on shows it again.
 *  4. Values survive an app restart. Back, Home, the notification shade, screen off and rotation close the
 *     settings and the panel; the return shows the command screen, never the settings or the panel.
 *  5. Corrupt store (owner puts a bad file by adb as the app user, then restarts): the error text shows, the
 *     controls are disabled, the panel entry is absent, the command screen uses the defaults, and the file bytes
 *     stay unchanged.
 *  6. "Открыть веб-панель": the page loads, the countdown runs from 5:00, "Закрыть панель" and Back close it,
 *     and at 0:00 it closes by itself. A change on the page shows on the native screen after the close, and the
 *     page shows a native change after "Обновить".
 *  7. Without a working WebView the native screen stays and shows "Веб-панель недоступна …".
 *  8. "Размер текста" in the panel is a group of radio buttons (no HTML select, so no system popup window). A
 *     tap on an option saves it and the panel stays open. Record that no focus loss closes the panel here, and
 *     that the keyboard (Tab, arrows) moves between the options with a visible focus.
 *  9. No network: in airplane mode and with network on, the page behaves the same; no traffic of the app.
 */

/** The look of the command screen from the settings. Computed from the snapshot on each composition. */
internal class CommandDisplay(val textScale: Float, val digitsRow: Boolean) {
    companion object {
        fun of(snapshot: SettingsSnapshot) = CommandDisplay(
            textScale(snapshot.choice(SettingsRegistry.TEXT_SCALE)),
            snapshot.flag(SettingsRegistry.DIGITS_ROW)
        )
    }
}

/** "normal" is exactly 1: the 0.4 size. */
internal fun textScale(optionId: String): Float = when (optionId) {
    "large" -> 1.25f
    "huge" -> 1.5f
    else -> 1f
}

/** Scales the font size and the line height. Factor 1 returns the same style object. */
internal fun TextStyle.scaled(factor: Float): TextStyle = if (factor == 1f) this else copy(
    fontSize = if (fontSize.isSp) fontSize * factor else fontSize,
    lineHeight = if (lineHeight.isSp) lineHeight * factor else lineHeight
)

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
    PanelOpenFailure.STORE_CORRUPT, PanelOpenFailure.STORE_UNREADABLE -> "Веб-панель закрыта: файл настроек не читается."
    PanelOpenFailure.NO_AVAILABLE_KEY -> "Веб-панель закрыта: нет доступных настроек."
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
    PanelRefusal.STORE_CORRUPT, PanelRefusal.STORE_UNREADABLE -> "Веб-панель закрыта: файл настроек не читается."
    PanelRefusal.NO_AVAILABLE_KEY -> "Веб-панель закрыта: нет доступных настроек."
    PanelRefusal.ASSETS_UNAVAILABLE -> "Веб-панель недоступна: файлы страницы не загрузились. Настройки работают здесь."
}

private const val SETTINGS_SCOPE = "Настройки меняют только вид экрана команд. Они ничего не запускают и не " +
    "останавливают. Хранятся в файле приложения на этом устройстве."

private const val PANEL_INFO = "Та же страница настроек в окне приложения. Работает только на этом экране и без " +
    "сети: у приложения нет разрешения на сеть, с других устройств панель недоступна. Закрывается через 5 минут, " +
    "кнопкой, по Back и при уходе с экрана."

@Composable
private fun SettingsTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = darkColorScheme(primary = Color(0xFF68E3C6))) {
        Surface(Modifier.fillMaxSize(), color = Color(0xFF102231)) { content() }
    }
}

/**
 * The native settings. [write] and [openPanel] are checked again by the Activity; the enabled state of a control
 * is only a hint.
 */
@Composable
internal fun SettingsScreen(
    snapshot: SettingsSnapshot,
    available: SettingsAvailability,
    loadStatus: LoadStatus,
    panelRefusal: PanelRefusal?,
    notice: String?,
    version: String,
    write: (SettingKey, SettingValue) -> Unit,
    openPanel: () -> Unit,
    close: () -> Unit
) {
    val writable = loadStatus.allowsWrites
    SettingsTheme {
        Column(
            Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text("Джарвис  /  $version   ·   Настройки", color = MaterialTheme.colorScheme.primary)
            storeError(loadStatus)?.let { Text(it, Modifier.widthIn(max = 740.dp), color = MaterialTheme.colorScheme.error) }
            if (notice != null) Text(notice, Modifier.widthIn(max = 740.dp), style = MaterialTheme.typography.titleMedium)
            var group: Any? = null
            for (key in available.keys) {
                if (key.group != group) {
                    group = key.group
                    Text(key.group.label, Modifier.widthIn(max = 740.dp).fillMaxWidth().padding(top = 8.dp),
                        color = MaterialTheme.colorScheme.primary)
                }
                when (key) {
                    is FlagKey -> FlagRow(key, snapshot.flag(key), writable) { write(key, SettingValue.Flag(it)) }
                    is ChoiceKey -> ChoiceRows(key, snapshot.choice(key), writable) { write(key, SettingValue.Choice(it)) }
                }
            }
            Text(SETTINGS_SCOPE, Modifier.widthIn(max = 740.dp).padding(vertical = 6.dp))
            if (panelRefusal == null) {
                Text(PANEL_INFO, Modifier.widthIn(max = 740.dp))
                OutlinedButton(openPanel, Modifier.heightIn(min = 56.dp)) { Text("Открыть веб-панель на этом экране · 5 мин") }
            } else {
                Text(refusalText(panelRefusal), Modifier.widthIn(max = 740.dp))
            }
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
    Text(key.label, Modifier.widthIn(max = 740.dp).fillMaxWidth().padding(horizontal = 8.dp))
    Column(Modifier.widthIn(max = 740.dp).fillMaxWidth().selectableGroup()) {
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
internal fun PanelScreen(panel: LocalPanel, now: Long, close: () -> Unit) {
    val left = panel.secondsLeft(now)
    SettingsTheme {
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
