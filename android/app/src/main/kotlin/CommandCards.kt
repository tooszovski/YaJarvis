package local.yajarvis.kotlin.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import local.yajarvis.command.AssistantIntent
import local.yajarvis.command.CommandNotice
import local.yajarvis.command.CommandText
import local.yajarvis.command.CommandView
import local.yajarvis.command.TimerState

/*
 * Local command cards of the command screen. All texts and decisions come from the reviewed domain
 * (`CommandCoordinator`, `CommandText`); this file parses nothing and keeps no state of its own.
 *
 * Device checklist for this UI (owner, quiet room, no recordings, no screenshots, no raw logs):
 *  1. Typed "который час" → "Сейчас HH:MM · время устройства" matches the device clock and zone. No microphone
 *     permission is needed for typed text.
 *  2. Typed "таймер на 10 секунд" → one card "Локальный таймер · 10 секунд" with "Запустить" and "Не нужно".
 *     Nothing runs before "Запустить". The countdown on the card moves at least every 250 ms and ends with
 *     "Время таймера вышло." without sound, vibration or notification. The status line then changes from
 *     "Таймер запущен …" to the same expiry text.
 *  3. Double tap on "Запустить" starts one timer. "Не нужно" removes the card; nothing runs.
 *  4. No tap for 30 s → "Подтверждение устарело. Повторите команду."; the old button does nothing.
 *  5. A running timer: "сколько осталось" shows the live rest; "отмени таймер" needs its own confirmation;
 *     "Отменить таймер" on the timer card cancels at once. A second "таймер на …" says the timer already works;
 *     after that timer expires, the status line shows the expiry and no longer asks to cancel.
 *  6. A running timer ends with "экран команд был закрыт" at Home, Back, the notification shade, the permission
 *     dialog, rotation or other recreation, and "Проверить звук и микрофон". After the return no timer, card or
 *     notice is restored.
 *  7. While "Сказать" or "Спросить" runs or releases, the card buttons are disabled and taps do nothing.
 *  8. "поставь таймер" still shows the Rust clarification once. "включи свет" shows
 *     "Эта команда пока не поддерживается." and never the old "Уточнения нет" text.
 *  9. After "Аудио не освобождено" a running timer stops ("освобождение аудио не подтверждено") and no card
 *     button works; only "Закрыть приложение" helps.
 * 10. The voice path gives the same cards as typed text ("поставь таймер на пять минут").
 * 11. Microphone test, tone, TTS check and phrase, background probe and the "джарвис" check behave as in 0.4.
 */

/** Taps of the command cards. The Activity checks each tap again; the enabled state of a button is only a hint. */
internal class CommandActions(
    val confirm: (Long) -> Unit,
    val dismiss: (Long) -> Unit,
    val cancelTimer: () -> Unit
)

/** The permanent scope line of the command screen. */
internal val LOCAL_SCOPE = "Офлайн-команды: «который час», «таймер на 5 минут» (от 1 секунды до 10 минут), " +
    "«сколько осталось», «отмени таймер». Действие выполняется только после отдельного нажатия. " +
    "${CommandText.SCOPE} Таймер без звука, уведомления и истории. Другие команды не выполняются."

private const val TIMER_LIMITS = "Только на этом экране: без звука, вибрации и уведомления."

/**
 * The text of a notice. Timer notices read the live timer of [view], not the snapshot of the request, so the status
 * line never contradicts the timer card:
 * - a timer status always shows the live timer;
 * - "started" and "busy" keep their own text only while a timer runs. After the deadline, a clock fault or any
 *   other stop nothing runs, so they show the live timer state instead ("Время таймера вышло." after expiry), never
 *   a stale running timer or a request to cancel a timer that no longer exists.
 */
internal fun noticeText(notice: CommandNotice, view: CommandView): String = when (notice) {
    is CommandNotice.TimerStatus -> CommandText.timer(view.timer)
    is CommandNotice.TimerStarted, CommandNotice.TimerBusy ->
        if (view.timer.running) CommandText.notice(notice) else CommandText.timer(view.timer)
    else -> CommandText.notice(notice)
}

/**
 * The status line for a settled answer without a Rust clarification. The coordinator notice wins. Without a notice
 * nothing ran: a waiting proposal still needs its tap, and anything else (a dismissed card, an answer that came
 * while the screen was not active) is "not executed".
 */
internal fun unsupportedStatus(view: CommandView?): String {
    val notice = view?.notice
    return when {
        notice != null && view != null -> noticeText(notice, view)
        view?.proposal != null -> "Нужно подтверждение. Пока ничего не выполнено."
        else -> CommandText.notice(CommandNotice.NotExecuted)
    }
}

/**
 * The proposal card and the timer card. [admitted] only enables the buttons; each tap is checked again by the
 * Activity and by the coordinator.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CommandCards(view: CommandView, admitted: Boolean, actions: CommandActions) {
    val proposal = view.proposal
    if (proposal != null) {
        // Display only: the coordinator checks the expiry itself at the tap.
        val seconds = ((proposal.expiresAt - view.timer.now).coerceAtLeast(0) + 999) / 1000
        val token = proposal.token
        Card(Modifier.widthIn(max = 740.dp).fillMaxWidth().padding(vertical = 6.dp)) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(CommandText.title(proposal.action), style = MaterialTheme.typography.titleLarge)
                Text("Пока ничего не выполнено. Подтверждение действует $seconds с.")
                if (proposal.action is AssistantIntent.StartTimer) Text(CommandText.SCOPE)
                // Wraps when large text makes the two buttons wider than the card (YJ-140).
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button({ actions.confirm(token) }, Modifier.heightIn(min = 56.dp), enabled = admitted) {
                        Text(CommandText.button(proposal.action))
                    }
                    OutlinedButton({ actions.dismiss(token) }, Modifier.heightIn(min = 56.dp), enabled = admitted) {
                        Text("Не нужно")
                    }
                }
            }
        }
    }
    val timer = view.timer
    when (val state = timer.state) {
        TimerState.Idle -> Unit
        is TimerState.Running -> Card(Modifier.widthIn(max = 740.dp).fillMaxWidth().padding(vertical = 6.dp)) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Локальный таймер · ${CommandText.duration(state.seconds)}")
                // The rest comes from the monotonic deadline at this read, never from a separate countdown.
                Text(CommandText.timer(timer), style = MaterialTheme.typography.headlineMedium)
                view.timerEndsAt?.let { Text("Закончится около ${CommandText.time(it)} по часам устройства") }
                Text(CommandText.SCOPE)
                Text(TIMER_LIMITS)
                Button(actions.cancelTimer, Modifier.heightIn(min = 56.dp), enabled = admitted) {
                    Text(CommandText.CANCEL_TIMER)
                }
            }
        }
        is TimerState.Expired -> Card(Modifier.widthIn(max = 740.dp).fillMaxWidth().padding(vertical = 6.dp)) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "${CommandText.timer(timer)} · ${CommandText.duration(state.seconds)}",
                    color = MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.headlineMedium
                )
                Text(TIMER_LIMITS)
            }
        }
        // The final state stays as it is: a stop by leaving, a clock fault or a failed release is never a success.
        is TimerState.Cancelled -> Text(CommandText.timer(timer), Modifier.padding(vertical = 6.dp))
    }
}
