package local.yajarvis.kotlin.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import local.yajarvis.voice.ReplyEnd
import local.yajarvis.voice.VoicePhase
import local.yajarvis.voice.VoiceView

/*
 * YJ-164: the local voice reply controls of the command screen. Every decision comes from the reviewed domain
 * (`VoiceLoop`, `VoiceBinding`); this file keeps no state and builds no spoken text. What a reply says comes only
 * from the closed offline payloads of the loop, never from a string on this screen.
 *
 * Device checklist (owner, quiet room without children or other speech, no recordings, no screenshots, no raw logs):
 *  1. Opt-in: the switch "Отвечать голосом" is off after each launch, return from Home, the shade, a dialog,
 *     "Настройки" and the sound check. A permission grant starts nothing.
 *  2. Clock: switch on, "Сказать", say "который час". The time shows as text, then a local phrase plays. Compare it
 *     with the station clock. Switch the system TTS engine off or remove its Russian voice: the phrase still plays
 *     (bank PCM, not platform TTS).
 *  3. Timer: say "таймер на 10 секунд". The card waits for "Запустить"; the phrase says to confirm on the screen and
 *     starts nothing. The timer runs only after the tap, and the expiry stays silent.
 *  4. Stop: "Стоп" during a phrase ends the sound at once; no follow-up appears. Home, the shade, the volume panel and
 *     a screen off during a phrase end it too; nothing plays or listens after the return.
 *  5. Physical mute (microphone switch) and media volume 0: the text answer stays; no capture starts by itself.
 *  6. Follow-up: after a full phrase the screen counts down 30 s. No capture starts without "Спросить ещё". After the
 *     countdown the button is gone.
 *  7. While a phrase plays: the keyboard, the cards, "Настройки" and the sound check do nothing.
 *  8. Alice: call Alice before, during and after a phrase. Record whether the phrase stops (focus loss) and whether
 *     Alice works normally after it.
 *  9. Bank missing or broken: the answer stays as text and the screen says that the voice reply is not available.
 */

/** What the command screen shows of the voice loop, and its two taps. The Activity checks each tap again. */
internal class VoiceScreen(
    val view: VoiceView,
    /** The monotonic clock at the read of [view]. */
    val now: Long,
    /** False if the reply bank could not be created: no opt-in, text only. */
    val available: Boolean,
    val replies: (Boolean) -> Unit,
    val followUp: (Long) -> Unit
) {
    /** A capture or a reply of the loop is admitted or still releases, or the loop is blocked. */
    val held: Boolean
        get() = when (view.phase) {
            VoicePhase.IDLE, VoicePhase.FOLLOW_UP -> false
            VoicePhase.COMMAND, VoicePhase.SPEAKING, VoicePhase.STOPPING, VoicePhase.BLOCKED -> true
        }

    /** The Stop button replaces Speak while a reply plays. */
    val speaking: Boolean get() = view.phase == VoicePhase.SPEAKING
}

private const val VOICE_SCOPE = "Только после «Сказать» на этом экране: короткая фраза из встроенного офлайн-набора, " +
    "без системного TTS и без сети. Набранные команды не озвучиваются. Во время ответа микрофон закрыт; новая " +
    "запись — только по нажатию. Выключается при уходе с экрана."

private const val VOICE_UNAVAILABLE = "Голосовые ответы недоступны в этой сборке · ответ только текстом"

/** The one status line of the loop, or null. It never repeats the answer. */
private fun voiceStatus(voice: VoiceScreen): String? {
    val view = voice.view
    return when (view.phase) {
        VoicePhase.COMMAND -> null
        VoicePhase.SPEAKING -> "Отвечаю голосом · микрофон закрыт"
        VoicePhase.STOPPING -> "Останавливаю голосовой ответ…"
        VoicePhase.BLOCKED -> "Голосовой ответ не освобождён · новые запуски заблокированы"
        VoicePhase.FOLLOW_UP -> view.followUp?.let {
            val seconds = ((it.expiresAt - voice.now).coerceAtLeast(0) + 999) / 1000
            "Можно спросить ещё раз · $seconds с · запись только по нажатию"
        }
        VoicePhase.IDLE -> when (view.reply) {
            null -> null
            ReplyEnd.COMPLETED -> "Голосовой ответ завершён"
            ReplyEnd.STOPPED -> "Голосовой ответ прерван · ответ показан текстом"
            ReplyEnd.BUSY -> "Звук занят другой операцией · ответ показан текстом"
            ReplyEnd.FAILED -> "Голосовой ответ недоступен · ответ показан текстом"
        }
    }
}

/**
 * The opt-in switch, the status line and the follow-up control. [idle] is the admission hint of the screen (an idle
 * `Session` and no held voice loop); the Activity and the loop check each tap again.
 */
@Composable
internal fun VoiceReplyPanel(voice: VoiceScreen, idle: Boolean) {
    val view = voice.view
    Column(
        Modifier.widthIn(max = 740.dp).fillMaxWidth().padding(vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        if (voice.available) {
            // One toggle target for the whole row; TalkBack reads it as a switch with its label.
            Row(
                Modifier.fillMaxWidth().heightIn(min = 56.dp).toggleable(
                    value = view.replies,
                    enabled = view.replies || idle,
                    role = Role.Switch,
                    onValueChange = voice.replies
                ),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text("Отвечать голосом", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                Switch(checked = view.replies, onCheckedChange = null, enabled = view.replies || idle)
            }
            Text(VOICE_SCOPE)
        } else {
            Text(VOICE_UNAVAILABLE)
        }
        val status = voiceStatus(voice)
        if (status != null) {
            Text(status, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = MaterialTheme.colorScheme.primary)
        }
        val ticket = view.followUp
        if (view.phase == VoicePhase.FOLLOW_UP && ticket != null) {
            OutlinedButton({ voice.followUp(ticket.ticket) }, Modifier.heightIn(min = 56.dp), enabled = idle) {
                Text("Спросить ещё · до 3 с")
            }
        }
    }
}
