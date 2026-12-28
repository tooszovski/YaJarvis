package local.yajarvis.kotlin.app

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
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
import local.yajarvis.session.ClarifyGate
import local.yajarvis.session.Clarifier
import local.yajarvis.session.CommandResult
import local.yajarvis.session.Event
import local.yajarvis.session.Operation
import local.yajarvis.session.Session
import local.yajarvis.session.Stop
import local.yajarvis.session.State
import local.yajarvis.session.Result
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * One gate for the process: an Activity that the system recreates cannot start a second request
 * while the request of the old Activity still runs. The worker thread loads the core and runs the call.
 */
private val clarifications = ClarifyGate(
    NativeClarifier,
    Executors.newSingleThreadExecutor { task -> Thread(task, "yajarvis-clarifier").apply { isDaemon = true } },
    Handler(Looper.getMainLooper()).let { main -> Executor { main.post(it) } }
)

class MainActivity : ComponentActivity() {
    private var state by mutableStateOf(State())
    private var granted by mutableStateOf(false)
    private var command by mutableStateOf("")
    private var answer by mutableStateOf<CommandResult?>(null)
    private var asking by mutableStateOf(false)
    private var busy by mutableStateOf(false)
    private var resumed = false
    private lateinit var watch: AutoCloseable
    private val request = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        granted = allowed()
        dispatch(Event.Permission(granted))
    }

    private fun allowed() = checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
        PackageManager.PERMISSION_GRANTED

    private lateinit var session: Session

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        watch = clarifications.watch(::sync)
        sync()
        // The session reads the process-wide release gate, so a recreated Activity shows a retained failure.
        session = Session(
            audio = androidAudio(this),
            foreground = { resumed && hasWindowFocus() },
            request = { request.launch(Manifest.permission.RECORD_AUDIO) },
            render = {
                state = it
                granted = allowed()
            }
        )
        setContent {
            // A retained release failure opens the audio screen, so the user sees the block and the close button.
            var audio by rememberSaveable { mutableStateOf(state.blocked) }
            BackHandler(enabled = audio) {
                // During a release Back does nothing, so the release status stays on the screen.
                if (state.operation != null) interrupt(Stop.BACK) else if (!state.releasing) audio = false
            }
            if (!audio) {
                CommandScreen(command, answer, asking, busy, edit = {
                    forget()
                    command = it
                }, submit = ::ask, probe = {
                    forget()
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
     * drop the recorder, the tone and the audio focus of this app, and a new process starts with a clear gate.
     */
    private fun closeProcess() {
        finishAndRemoveTask()
        Process.killProcess(Process.myPid())
    }

    /** The gate rejects the text while any request is outstanding, also a stale one. Nothing waits in a queue. */
    private fun ask() {
        if (clarifications.ask(command)) command = ""
    }

    /** Clears the input and the answer and makes the outstanding clarification stale. */
    private fun forget() {
        command = ""
        clarifications.forget()
    }

    private fun sync() {
        answer = clarifications.answer
        asking = clarifications.asking
        busy = clarifications.busy
    }

    private fun dispatch(event: Event): Unit = session.dispatch(event)

    private fun interrupt(reason: Stop) {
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
        forget()
        interrupt(Stop.WINDOW)
    }

    override fun onPause() {
        forget()
        resumed = false
        interrupt(Stop.PAUSE)
        super.onPause()
    }

    override fun onStop() {
        interrupt(Stop.BACKGROUND)
        super.onStop()
    }

    override fun onDestroy() {
        watch.close()
        session.close()
        super.onDestroy()
    }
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
        null -> if (state.releasing) "Освобождаю аудио…" else when (state.result) {
            Result.READY -> if (granted) "Готов к проверке" else "Нужен доступ к микрофону"
            Result.DENIED -> "Нет доступа к микрофону"
            Result.STOPPED -> "Остановлено"
            Result.SIGNAL -> "Есть сигнал"
            Result.ZERO_PCM -> "Только нули · проверь mute"
            Result.NO_DATA -> "Нет данных от микрофона"
            Result.NO_FOCUS -> "Нет аудиофокуса"
            Result.TONE_END -> "Тон завершён"
            Result.ERROR -> "Аудио недоступно"
            Result.RELEASE_FAILED -> "Аудио не освобождено"
        }
    }
    MaterialTheme(colorScheme = darkColorScheme(primary = Color(0xFF68E3C6), background = Color(0xFF102231))) {
        Surface(Modifier.fillMaxSize()) {
            Column(
                Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterVertically)
            ) {
                Text("Ярвис   /   Аудио 0.2", color = MaterialTheme.colorScheme.primary)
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
                    Text("Микрофон, тон или аудиофокус могли остаться занятыми. Новые проверки заблокированы до закрытия приложения.")
                    Button(exit, Modifier.heightIn(min = 56.dp)) { Text("Закрыть приложение") }
                }
                TextButton(copy, enabled = state.operation == null && !state.releasing) { Text("Скопировать статус · ${state.summary(version)}") }
                Text("Без сохранения звука. Распознавание речи не подключено.")
                if (state.operation == null && !state.releasing) TextButton(commands) { Text("К командам") }
            }
        }
    }
}

@Composable
private fun CommandScreen(
    input: String,
    result: CommandResult?,
    asking: Boolean,
    busy: Boolean,
    edit: (String) -> Unit,
    submit: () -> Unit,
    probe: () -> Unit
) {
    MaterialTheme(colorScheme = darkColorScheme(primary = Color(0xFF68E3C6))) {
        Surface(Modifier.fillMaxSize(), color = Color(0xFF102231)) {
            Column(
                Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(12.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text("Ярвис  /  0.2   ·   Уточнения без выполнения", color = MaterialTheme.colorScheme.primary)
                Text(
                    if (asking) "Спрашиваю ядро…" else when (result) {
                        is CommandResult.Reply -> result.text
                        CommandResult.Unsupported -> "Уточнения нет. Команда не выполнена."
                        CommandResult.Malformed -> "Ввод отклонён: пустой, длиннее ${Clarifier.LIMIT} знаков или с битым символом"
                        CommandResult.Unavailable -> "Ядро не загружено: нет библиотеки для этого ABI или ошибка загрузки"
                        CommandResult.Error -> "Не удалось получить уточнение. Попробуй ещё раз."
                        is CommandResult.Failed -> "Ошибка вызова ядра · код ${result.code}"
                        null -> input.ifEmpty { "Набери «поставь таймер» или «включи»" }
                    },
                    Modifier.padding(vertical = 10.dp),
                    style = MaterialTheme.typography.titleLarge
                )
                for (row in listOf("йцукенгшщзхъ", "фывапролджэ", "ячсмитьбюё", "1234567890")) {
                    Row(Modifier.widthIn(max = 740.dp).fillMaxWidth()) {
                        for (key in row) {
                            TextButton(
                                { edit(input + key) }, Modifier.weight(1f),
                                enabled = input.length < Clarifier.LIMIT,
                                contentPadding = PaddingValues(0.dp)
                            ) { Text(key.toString(), style = MaterialTheme.typography.titleLarge) }
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton({ edit("") }) { Text("Сброс") }
                    OutlinedButton({ edit(input + " ") }, enabled = input.isNotEmpty() &&
                        !input.endsWith(' ') && input.length < Clarifier.LIMIT) { Text("Пробел") }
                    TextButton({ edit(input.dropLast(1)) }, enabled = input.isNotEmpty()) { Text("Стереть") }
                    Button(submit, enabled = !busy && input.isNotBlank()) { Text("Спросить") }
                }
                TextButton(probe) { Text("Проверить звук и микрофон · без распознавания") }
            }
        }
    }
}
