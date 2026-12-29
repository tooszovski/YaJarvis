package local.yajarvis.kotlin.app

import android.os.Handler
import android.os.Looper
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import local.yajarvis.connected.session.AudioActivity
import local.yajarvis.connected.session.ConnectedSession
import local.yajarvis.connected.session.SessionListener
import local.yajarvis.kotlin.app.remoteui.ConnectedSessionPage
import local.yajarvis.settings.DisplayPreferences
import android.os.SystemClock
import local.yajarvis.connected.session.SessionPhase
import local.yajarvis.connected.session.SessionProjection
import local.yajarvis.connected.session.SessionScreen

internal fun remoteFeatures(host: RemoteFeaturesHost): RemoteFeatures = ConnectedRemoteFeatures(host).also { currentRemote = it }

private var processRemoteBlocked = false
private var currentRemote: ConnectedRemoteFeatures? = null
private var processOwner: ConnectedRemoteFeatures? = null

private class ConnectedRemoteFeatures(private val host: RemoteFeaturesHost) : RemoteFeatures {
    private val main = Handler(Looper.getMainLooper())
    private var composition: ConnectedComposition? = null
    private var starting = false
    private var entered = false
    private var cleaning = false
    private var cleanupDeadline = 0L
    private var cleanupGeneration = 0L
    private var cleanupTimer: Runnable? = null
    private var closed = false
    private var sequence = 0L
    private var tickScheduled = false
    override val busy: Boolean get() = processOwner != null
    override val blocked: Boolean get() = processRemoteBlocked
    override val webPanel: Boolean get() = false

    private val tick = object : Runnable {
        override fun run() {
            tickScheduled = false
            composition?.session?.tick()
            update()
        }
    }

    override fun enter(): RemoteEntry {
        if (closed) return RemoteEntry.CLOSED
        if (blocked) return RemoteEntry.BLOCKED
        if (busy || (processOwner != null && processOwner !== this) || !host.remoteAdmitted()) return RemoteEntry.NOT_ADMITTED
        processOwner = this
        entered = true
        val existing = composition
        if (existing != null) {
            existing.session.enter(SessionScreen.CREDENTIALS)
            update()
        } else {
            starting = true
            val id = ++sequence
            host.remoteChanged()
            ConnectedComposition.create(host.context, AudioActivity { false }) { result ->
                main.post {
                    if (id != sequence || closed || !entered) {
                        if (result == null) finishDiscard(true) else discard(result)
                    } else if (result == null) {
                        starting = false
                        entered = false
                        if (processOwner === this) processOwner = null
                        host.remoteChanged()
                    } else {
                        composition = result
                        starting = false
                        result.session.setListener(SessionListener { main.post { update() } })
                        result.session.start()
                        result.session.enter(SessionScreen.CREDENTIALS)
                        update()
                    }
                }
            }
        }
        return RemoteEntry.ENTERED
    }

    override fun leave(reason: RemoteLeave) {
        if ((!starting && !entered && !cleaning) || cleaning) return
        entered = false
        sequence++
        cleaning = true
        val old = composition
        composition = null
        main.removeCallbacks(tick)
        tickScheduled = false
        val generation = ++cleanupGeneration
        cleanupDeadline = SystemClock.elapsedRealtime() + 2000L
        val timer = Runnable { finishDiscard(false, generation) }
        cleanupTimer = timer
        main.postDelayed(timer, 2000L)
        if (old != null) discard(old)
        host.remoteChanged()
    }

    override fun close() {
        if (closed) return
        leave(RemoteLeave.USER)
        closed = true
        if (currentRemote === this) currentRemote = null
    }

    private fun discard(old: ConnectedComposition) {
        val generation = cleanupGeneration
        try {
            old.closeAfterCleanup { ok -> main.post { finishDiscard(ok, generation) } }
        } catch (_: Exception) {
            finishDiscard(false, generation)
        }
    }

    private fun finishDiscard(ok: Boolean, generation: Long = cleanupGeneration) {
        if (!cleaning || generation != cleanupGeneration) return
        cleanupTimer?.let { main.removeCallbacks(it) }
        cleanupTimer = null
        val success = ok && SystemClock.elapsedRealtime() < cleanupDeadline
        if (!success) processRemoteBlocked = true
        starting = false
        cleaning = false
        if (processOwner === this) processOwner = null
        host.remoteChanged()
        if (currentRemote !== this) currentRemote?.host?.remoteChanged()
    }

    private fun update() {
        val session = composition?.session ?: return
        val view = session.projection()
        starting = view.phase == SessionPhase.STARTING || view.phase == SessionPhase.NEW
        if (view.remoteClosed) processRemoteBlocked = true
        if (!entered) cleaning = view.remoteBusy && !view.remoteClosed
        val needsTick = view.entry != null || view.scenarios.card != null ||
            (view.operation?.cancelRequested == true && !view.remoteClosed)
        if (needsTick && !tickScheduled) {
            tickScheduled = true
            main.postDelayed(tick, 500)
        } else if (!needsTick && tickScheduled) {
            main.removeCallbacks(tick)
            tickScheduled = false
        }
        host.remoteChanged()
    }

    @Composable override fun Content(display: DisplayPreferences, onLeave: () -> Unit) {
        val session = composition?.session
        if (session == null || starting || cleaning) {
            YaJarvisTheme(display) {
                Column { Text("Подготовка или завершение подключённых функций…", style = MaterialTheme.typography.bodyLarge); Button(onLeave) { Text("Назад") } }
            }
            return
        }
        ConnectedSessionPage(session, session.projection(), display, onLeave)
    }
}
