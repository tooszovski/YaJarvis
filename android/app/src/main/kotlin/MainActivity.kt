package local.yajarvis.kotlin.app

import android.Manifest
import android.content.ClipData
import android.content.Context
import android.content.ClipboardManager
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Process
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import local.yajarvis.audio.androidAudio
import local.yajarvis.nativeintegration.NativeClarifier
import local.yajarvis.session.Clarifier
import local.yajarvis.session.CommandResult
import local.yajarvis.session.Event
import local.yajarvis.session.Operation
import local.yajarvis.session.Phase
import local.yajarvis.session.Session
import local.yajarvis.session.Stop
import local.yajarvis.session.State
import local.yajarvis.session.Result
import local.yajarvis.speech.SpeechRecognizer
import local.yajarvis.speech.vosk.VoskSpeech

/**
 * One recognizer for the process: after a failed native release it refuses all later work.
 * Read and written on the main thread only. Null after a creation failure: speech is unavailable.
 */
private var recognizer: SpeechRecognizer? = null
private var recognizerTried = false

private fun recognizer(context: Context): SpeechRecognizer? {
    if (!recognizerTried) {
        recognizerTried = true
        recognizer = try {
            VoskSpeech.recognizer(context)
        } catch (_: RuntimeException) {
            null
        }
    }
    return recognizer
}

class MainActivity : ComponentActivity() {
    private var state by mutableStateOf(State())
    private var granted by mutableStateOf(false)
    /** Typed input. Transient: never saved, logged or copied. */
    private var command by mutableStateOf("")
    private var resumed = false
    private val request = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        // Approval updates the status only. A new manual tap starts the capture.
        granted = allowed()
        dispatch(Event.Permission(granted))
    }

    private fun allowed() = checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
        PackageManager.PERMISSION_GRANTED

    private lateinit var session: Session

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        // The session reads the process-wide release gate, so a recreated Activity shows a retained failure.
        session = Session(
            audio = androidAudio(this, recognizer(this), NativeClarifier),
            foreground = { resumed && hasWindowFocus() },
            request = { request.launch(Manifest.permission.RECORD_AUDIO) },
            render = {
                state = it
                granted = allowed()
            }
        )
        setContent {
            // Only the screen choice is saved. Content is never saved.
            var audio by rememberSaveable { mutableStateOf(false) }
            BackHandler(enabled = audio || state.operation != null || state.releasing) {
                // Back stops a run. During a release it does nothing, so the release status stays on the screen.
                if (state.operation != null) interrupt(Stop.BACK) else if (!state.releasing) audio = false
            }
            if (!audio) {
                CommandScreen(state, command, granted, BuildConfig.VERSION_NAME, edit = ::edit, submit = ::submit,
                    speak = { dispatch(Event.Speech(allowed())) }, stop = { interrupt(Stop.USER) },
                    exit = ::closeProcess, probe = {
                        command = ""
                        dispatch(Event.Clear)
                        audio = true
                    })
                return@setContent
            }
            AudioScreen(state, granted, BuildConfig.VERSION_NAME, ::dispatch, ::closeProcess, { audio = false }) {
                getSystemService(ClipboardManager::class.java)
                    .setPrimaryClip(ClipData.newPlainText("YaJarvis", state.summary(BuildConfig.VERSION_NAME)))
                Toast.makeText(this, "Статус скопирован", Toast.LENGTH_SHORT).show()
            }
        }
    }

    /**
     * The only recovery after an unconfirmed release. The end of the process makes the platform
     * drop the recorder, the tone, the audio focus and the native speech state of this app,
     * and a new process starts with a clear gate.
     */
    private fun closeProcess() {
        finishAndRemoveTask()
        Process.killProcess(Process.myPid())
    }

    /** A new edit removes the shown answer. */
    private fun edit(text: String) {
        if (!state.idle) return
        if (state.answer != null || state.result != Result.READY) dispatch(Event.Clear)
        command = text
    }

    /** One typed request. The session refuses it while any operation runs or releases. Nothing waits in a queue. */
    private fun submit() {
        if (!state.idle) return
        val text = command
        command = ""
        dispatch(Event.Text(text))
    }

    private fun dispatch(event: Event): Unit = session.dispatch(event)

    /** Clears the visible input; the session drops the answer and cancels the run without blocking. */
    private fun interrupt(reason: Stop) {
        command = ""
        dispatch(Event.Interrupt(reason))
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        granted = allowed()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            granted = allowed()
            return
        }
        interrupt(Stop.WINDOW)
    }

    override fun onPause() {
        resumed = false
        interrupt(Stop.PAUSE)
        super.onPause()
    }

    override fun onStop() {
        interrupt(Stop.BACKGROUND)
        super.onStop()
    }

    override fun onDestroy() {
        session.close()
        super.onDestroy()
    }
}

/** The status line of a finished run. Never contains PCM. */
private fun outcome(result: Result, granted: Boolean): String = when (result) {
    Result.READY -> if (granted) "Готов" else "Нужен доступ к микрофону"
    Result.DENIED -> "Нет доступа к микрофону"
    Result.STOPPED -> "Остановлено"
    Result.SIGNAL -> "Есть сигнал"
    Result.ZERO_PCM -> "Только нули · проверь mute"
    Result.NO_DATA -> "Нет данных от микрофона"
    Result.NO_FOCUS -> "Нет аудиофокуса"
    Result.TONE_END -> "Тон завершён"
    Result.ERROR -> "Аудио недоступно"
    Result.RELEASE_FAILED -> "Аудио не освобождено"
    Result.ANSWER -> "Ответ ядра"
    Result.NO_SPEECH -> "Речь не распознана. Набери команду."
    Result.SPEECH_UNAVAILABLE -> "Распознавание недоступно. Набери команду."
    Result.INVALID_INPUT -> "Ввод отклонён: пустой, длиннее ${Clarifier.LIMIT} знаков или с битым символом"
    Result.BUSY -> "Предыдущая операция ещё освобождается. Повтори позже."
}

private fun phase(phase: Phase?): String = when (phase) {
    null -> "Запускаю…"
    Phase.PREPARING -> "Готовлю модель…"
    Phase.CAPTURING -> "Слушаю · до 3 с…"
    Phase.DECODING -> "Распознаю офлайн…"
    Phase.CLARIFYING -> "Спрашиваю ядро…"
    Phase.RELEASING -> "Освобождаю аудио…"
}

private fun answer(result: CommandResult): String = when (result) {
    is CommandResult.Reply -> result.text
    CommandResult.Unsupported -> "Уточнения нет. Команда не выполнена."
    CommandResult.Malformed -> "Ввод отклонён: пустой, длиннее ${Clarifier.LIMIT} знаков или с битым символом"
    CommandResult.Unavailable -> "Ядро не загружено: нет библиотеки для этого ABI или ошибка загрузки"
    CommandResult.Error -> "Не удалось получить уточнение. Попробуй ещё раз."
    is CommandResult.Failed -> "Ошибка вызова ядра · код ${result.code}"
}

@Composable
private fun AudioScreen(
    state: State,
    granted: Boolean,
    version: String,
    send: (Event) -> Unit,
    exit: () -> Unit,
    commands: () -> Unit,
    copy: () -> Unit
) {
    val idle = state.idle
    val caption = when (state.operation) {
        Operation.MIC -> "Проверяю микрофон…"
        Operation.TONE -> "Воспроизвожу тон…"
        Operation.SPEECH, Operation.TEXT -> phase(state.phase)
        null -> if (state.releasing) "Освобождаю аудио…"
            else if (state.result == Result.READY && granted) "Готов к проверке"
            else outcome(state.result, granted)
    }
    MaterialTheme(colorScheme = darkColorScheme(primary = Color(0xFF68E3C6), background = Color(0xFF102231))) {
        Surface(Modifier.fillMaxSize()) {
            Column(
                Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterVertically)
            ) {
                Text("Ярвис   /   Аудио $version", color = MaterialTheme.colorScheme.primary)
                Text(caption, style = MaterialTheme.typography.headlineMedium)
                if (idle) {
                    Button({ send(Event.Mic(granted)) }, Modifier.heightIn(min = 56.dp)) {
                        Text(if (granted) "Проверить микрофон · 3 с" else "Разрешить микрофон")
                    }
                    OutlinedButton({ send(Event.Tone) }) { Text("Проиграть тон") }
                } else if (state.operation != null) {
                    Button({ send(Event.Interrupt(Stop.USER)) }, Modifier.heightIn(min = 56.dp)) {
                        Text("Стоп")
                    }
                } else if (state.blocked && !state.releasing) {
                    Text(BLOCKED)
                    Button(exit, Modifier.heightIn(min = 56.dp)) { Text("Закрыть приложение") }
                }
                TextButton(copy, enabled = state.operation == null && !state.releasing) { Text("Скопировать статус · ${state.summary(version)}") }
                Text("Без сохранения звука. Проверка без распознавания.")
                if (state.operation == null && !state.releasing) TextButton(commands) { Text("К командам") }
            }
        }
    }
}

private const val BLOCKED = "Микрофон, тон, аудиофокус или распознавание могли остаться занятыми. " +
    "Новые операции, в том числе ввод текста, заблокированы до закрытия приложения."

@Composable
private fun CommandScreen(
    state: State,
    input: String,
    granted: Boolean,
    version: String,
    edit: (String) -> Unit,
    submit: () -> Unit,
    speak: () -> Unit,
    stop: () -> Unit,
    exit: () -> Unit,
    probe: () -> Unit
) {
    val idle = state.idle
    val running = state.operation != null
    val shown = state.answer
    MaterialTheme(colorScheme = darkColorScheme(primary = Color(0xFF68E3C6))) {
        Surface(Modifier.fillMaxSize(), color = Color(0xFF102231)) {
            Column(
                Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(12.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text("Ярвис  /  $version   ·   Уточнения без выполнения", color = MaterialTheme.colorScheme.primary)
                if (shown != null && !running) Text("«${shown.text}»", Modifier.padding(top = 10.dp))
                Text(
                    when {
                        running -> phase(state.phase)
                        state.releasing -> "Освобождаю аудио…"
                        shown != null -> answer(shown.result)
                        state.blocked -> outcome(Result.RELEASE_FAILED, granted)
                        state.result != Result.READY -> outcome(state.result, granted)
                        else -> input.ifEmpty { "Скажи или набери «поставь таймер» или «включи»" }
                    },
                    Modifier.padding(vertical = 10.dp),
                    style = MaterialTheme.typography.titleLarge
                )
                if (state.blocked && !state.releasing) {
                    Text(BLOCKED)
                    Button(exit, Modifier.heightIn(min = 56.dp)) { Text("Закрыть приложение") }
                }
                if (running) {
                    Button(stop, Modifier.heightIn(min = 56.dp)) { Text("Стоп") }
                } else {
                    Button(speak, Modifier.heightIn(min = 56.dp), enabled = idle) {
                        Text(if (granted) "Сказать · до 3 с" else "Разрешить микрофон")
                    }
                }
                if (idle && input.isNotEmpty()) Text(input, Modifier.padding(vertical = 6.dp))
                for (row in listOf("йцукенгшщзхъ", "фывапролджэ", "ячсмитьбюё", "1234567890")) {
                    Row(Modifier.widthIn(max = 740.dp).fillMaxWidth()) {
                        for (key in row) {
                            TextButton(
                                { edit(input + key) }, Modifier.weight(1f),
                                enabled = idle && input.length < Clarifier.LIMIT,
                                contentPadding = PaddingValues(0.dp)
                            ) { Text(key.toString(), style = MaterialTheme.typography.titleLarge) }
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton({ edit("") }, enabled = idle) { Text("Сброс") }
                    OutlinedButton({ edit(input + " ") }, enabled = idle && input.isNotEmpty() &&
                        !input.endsWith(' ') && input.length < Clarifier.LIMIT) { Text("Пробел") }
                    TextButton({ edit(input.dropLast(1)) }, enabled = idle && input.isNotEmpty()) { Text("Стереть") }
                    Button(submit, enabled = idle && input.isNotBlank()) { Text("Спросить") }
                }
                Text("Речь распознаётся офлайн только по нажатию. Звук и текст не сохраняются.")
                // During a run or a release the navigation stays disabled, so the status stays visible.
                TextButton(probe, enabled = !running && !state.releasing) { Text("Проверить звук и микрофон · без распознавания") }
            }
        }
    }
}
