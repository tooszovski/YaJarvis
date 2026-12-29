package local.yajarvis.kotlin.app

import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import local.yajarvis.connected.transport.HandshakeDiagnostic
import local.yajarvis.credential.vault.platform.LocalReadiness
import local.yajarvis.remote.CancelSignal
import local.yajarvis.remote.RemoteHost
import local.yajarvis.settings.DisplayPreferences

internal fun remoteFeatures(host: RemoteFeaturesHost): RemoteFeatures = ConnectedRemoteFeatures(host).also { currentRemote = it }

private var processRemoteBlocked = false
private var currentRemote: ConnectedRemoteFeatures? = null
private var processOwner: ConnectedRemoteFeatures? by mutableStateOf(null)

private class ConnectedRemoteFeatures(private val host: RemoteFeaturesHost) : RemoteFeatures {
    private val main = Handler(Looper.getMainLooper())
    private var entered = false
    private var closed = false
    private var sequence = 0L
    private var signal: CancelSignal? = null
    private var deadline: Runnable? = null
    private var cleanupDeadlineMillis = 0L
    private var local by mutableStateOf("Не проверено")
    private var statuses by mutableStateOf(RemoteHost.entries.associateWith { "Не проверено" })
    private var running by mutableStateOf(false)
    override val busy: Boolean get() = processOwner != null
    override val blocked: Boolean get() = processRemoteBlocked
    override val webPanel: Boolean get() = false

    override fun enter(): RemoteEntry {
        if (closed) return RemoteEntry.CLOSED
        if (blocked) return RemoteEntry.BLOCKED
        if (busy || !host.remoteAdmitted()) return RemoteEntry.NOT_ADMITTED
        processOwner = this
        entered = true
        host.remoteChanged()
        return RemoteEntry.ENTERED
    }

    private fun start(target: RemoteHost?) {
        if (!entered || running || blocked || processOwner !== this) return
        val id = ++sequence
        val cancel = CancelSignal()
        signal = cancel
        running = true
        if (target == null) local = "Выполняется" else statuses = statuses + (target to "Выполняется")
        cleanupDeadlineMillis = ConnectedClock.nowMillis() + 17000L
        val timer = Runnable {
            if (signal === cancel) {
                cancel.cancel()
                signal = null
                sequence++
                running = false
                processRemoteBlocked = true
                local = "BLOCKED: завершение не подтверждено"
                statuses = emptyMap()
                entered = false
                if (processOwner === this) processOwner = null
                host.remoteChanged()
                currentRemote?.host?.remoteChanged()
            }
        }
        deadline = timer
        main.postDelayed(timer, 17000L)
        val context = host.context.applicationContext
        Thread {
            var result = "CLEANUP_FAILED"
            try {
                result = if (target == null) LocalReadiness.run(context, ConnectedClock, cancel, 15000L).name
                else HandshakeDiagnostic(ConnectedClock, connectionHostnameCheck()).run(target, cancel, 15000L).name
            } finally {
                val completed = result
                main.post {
                    if (signal === cancel) {
                        if (ConnectedClock.nowMillis() >= cleanupDeadlineMillis) {
                            deadline?.run()
                            return@post
                        }
                        deadline?.let { main.removeCallbacks(it) }
                        deadline = null
                        signal = null
                        running = false
                        if (completed == "CLEANUP_FAILED" || completed == "LOCKED_OUT" || completed == "TIMEOUT") processRemoteBlocked = true
                        if (entered && id == sequence && !cancel.cancelled) {
                            if (target == null) local = completed else statuses = statuses + (target to completed)
                        }
                        if (!entered && processOwner === this) processOwner = null
                        host.remoteChanged()
                        currentRemote?.host?.remoteChanged()
                    }
                }
            }
        }.start()
    }

    private fun stop() {
        sequence++
        val active = signal
        if (active != null && !active.cancelled) {
            val now = ConnectedClock.nowMillis()
            if (now >= cleanupDeadlineMillis) {
                deadline?.run()
                return
            }
            active.cancel()
            cleanupDeadlineMillis = minOf(cleanupDeadlineMillis, now + 2000L)
            deadline?.let {
                main.removeCallbacks(it)
                val remaining = cleanupDeadlineMillis - ConnectedClock.nowMillis()
                if (remaining <= 0L) it.run() else main.postDelayed(it, remaining)
            }
        }
        local = "Не проверено"
        statuses = RemoteHost.entries.associateWith { "Не проверено" }
    }

    override fun leave(reason: RemoteLeave) {
        if (!entered) return
        entered = false
        stop()
        if (signal == null && processOwner === this) processOwner = null
        host.remoteChanged()
    }

    override fun close() {
        if (closed) return
        leave(RemoteLeave.USER)
        closed = true
        if (currentRemote === this) currentRemote = null
    }

    @Composable override fun Content(display: DisplayPreferences, onLeave: () -> Unit) {
        val waitingForCleanup = processOwner != null && processOwner !== this
        BackHandler { if (!waitingForCleanup) onLeave() }
        YaJarvisTheme(display) {
            Column(Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Проверка устройства и подключений", style = MaterialTheme.typography.headlineSmall)
                Text("Устройство: ${Build.MANUFACTURER} ${Build.MODEL} · Android API ${Build.VERSION.SDK_INT}")
                Text("Проверка использует только тестовые данные. Сетевые проверки выполняют только TLS handshake без HTTP и учётных данных.")
                if (waitingForCleanup) Text("Ожидание завершения очистки предыдущей операции")
                if (!waitingForCleanup) Text("Локальная проверка: $local")
                Button(onClick = { start(null) }, enabled = !waitingForCleanup && !running && !blocked) { Text("Проверить устройство") }
                for (target in RemoteHost.entries) {
                    if (!waitingForCleanup) Text("${target.authority}: ${statuses[target] ?: "Не проверено"}")
                    Button(onClick = { start(target) }, enabled = !waitingForCleanup && !running && !blocked) { Text("Проверить ${target.authority}") }
                }
                Text("DEVICE_PENDING: независимые проверки устройства и release gates ещё не завершены. Ввод ключей, AI и сценарии недоступны.")
                Button(onClick = {}, enabled = false) { Text("Включить подключения") }
                if (running) OutlinedButton(onClick = { stop() }) { Text("Остановить") }
                OutlinedButton(onClick = onLeave, enabled = !waitingForCleanup) { Text("Назад") }
            }
        }
    }
}
