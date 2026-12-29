package local.yajarvis.kotlin.app

import android.Manifest
import android.content.ClipData
import android.content.Context
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import java.time.ZonedDateTime
import local.yajarvis.audio.AudioRuntime
import local.yajarvis.audio.ReplyBankAudio
import local.yajarvis.audio.androidAudio
import local.yajarvis.audio.androidReplyAudio
import local.yajarvis.command.CommandCoordinator
import local.yajarvis.command.CommandView
import local.yajarvis.command.MonotonicClock
import local.yajarvis.command.WallClock
import local.yajarvis.nativeintegration.NativeClarifier
import local.yajarvis.panel.PanelGate
import local.yajarvis.session.BackgroundMicProbe
import local.yajarvis.session.Clarifier
import local.yajarvis.session.CommandResult
import local.yajarvis.session.Event
import local.yajarvis.session.ForegroundWake
import local.yajarvis.session.ForegroundWakeResult
import local.yajarvis.session.ForegroundWakeStage
import local.yajarvis.session.ForegroundWakeState
import local.yajarvis.session.ForegroundWakeStop
import local.yajarvis.session.LeaveEvidence
import local.yajarvis.session.Operation
import local.yajarvis.session.OwnerAttestation
import local.yajarvis.session.Phase
import local.yajarvis.session.ProbeResult
import local.yajarvis.session.ProbeStage
import local.yajarvis.session.ProbeState
import local.yajarvis.session.Session
import local.yajarvis.session.Stop
import local.yajarvis.session.State
import local.yajarvis.session.Result
import local.yajarvis.session.WakeGate
import local.yajarvis.settings.SettingKey
import local.yajarvis.settings.SettingValue
import local.yajarvis.settings.SettingsRepository
import local.yajarvis.settings.SettingsSnapshot
import local.yajarvis.settings.Writer
import local.yajarvis.speech.SpeechRecognizer
import local.yajarvis.speech.WakeRecognition
import local.yajarvis.speech.vosk.VoskSpeech
import local.yajarvis.speech.vosk.VoskWake
import local.yajarvis.voice.ReplyAudioBackend
import local.yajarvis.voice.VoiceBinding
import local.yajarvis.voice.VoiceLoop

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

/**
 * The process-wide wake port. [AudioRuntime.probe] calls it once, when it creates the probe. It opens nothing:
 * the model check and the native recognizer run only on the audio worker inside one wake test. Null after a
 * creation failure: the wake test is unavailable.
 */
internal fun wakeRecognition(context: Context): WakeRecognition? = try {
    VoskWake.recognition(context)
} catch (_: RuntimeException) {
    null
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

    /** The visible notification of the background probe needs this permission on API 33+. Approval starts nothing. */
    private val notifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    private fun notificationsGranted() = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
        checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private lateinit var session: Session

    /** The process-wide probe owner. This Activity only reads it and forwards explicit taps. */
    private lateinit var probe: BackgroundMicProbe
    private var probeState by mutableStateOf(ProbeState())
    private var probeWatch: AutoCloseable? = null

    /**
     * The process-wide foreground wake check (YJ-150). This Activity forwards one explicit tap and every lifecycle
     * stop; nothing here starts it by itself. It uses no service and no notification.
     */
    private lateinit var screenWake: ForegroundWake
    private var screenWakeState by mutableStateOf(ForegroundWakeState())
    private var screenWakeWatch: AutoCloseable? = null
    private var now by mutableStateOf(0L)
    private val ticker = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            probe.tick()
            now = SystemClock.elapsedRealtime()
            // The panel deadline is monotonic; the session also refuses each request after it by itself.
            panel?.let { if (it.expired(now)) closePanel(PanelEnd.EXPIRED) }
            ticker.postDelayed(this, 500)
        }
    }

    /** A tap counts only in a resumed Activity with window focus. */
    private fun visible() = resumed && hasWindowFocus()

    /** The platform called onUserLeaveHint after the last resume: a user gesture such as Home moves the task back. */
    private var leaveHint = false

    /**
     * The selected screen. An Activity field, so lifecycle callbacks and tap handlers read the same value as the
     * composition. Only this Boolean is saved (as before with rememberSaveable); no command content is saved.
     */
    private var audioScreen by mutableStateOf(false)

    /** The last window focus report. Set in [onWindowFocusChanged], so a focus loss is known at once. */
    private var focused = false
    private var destroyed = false

    /**
     * The offline local commands of this Activity instance. Created at construction, so before [session] and its
     * first render. Not saved: a recreated Activity starts with no timer, no proposal and no notice.
     * Main thread only: the render callback, the lifecycle callbacks and the tap handlers all run there.
     */
    private val commands = CommandCoordinator(
        WallClock { ZonedDateTime.now() },
        MonotonicClock { SystemClock.elapsedRealtime() }
    )

    /**
     * YJ-164: the foreground voice loop of this Activity instance, after [commands] and before [session]. The reply
     * opt-in lives only here, in memory: off at the start and after each departure from the command screen.
     */
    private val voiceLoop = VoiceLoop(commands, MonotonicClock { SystemClock.elapsedRealtime() })

    /** YJ-181 / C6: what this Activity gives to [remote]. Main thread only; see RemoteFeatures.kt. */
    private var remoteRevision by mutableIntStateOf(0)
    private val remoteHost = object : RemoteFeaturesHost {
        override val context: Context get() = this@MainActivity
        override fun remoteAdmitted(): Boolean = remoteEntryAdmitted()

        override fun remoteChanged() {
            if (destroyed) return
            remoteRevision++
            enforceSettings()
            syncCommands()
        }
    }

    /**
     * YJ-181 / C6: the remote features of this build, selected at compile time (src/offline or src/connected). Created
     * at construction, so before [session] and its first render. While it is busy, every local admission refuses.
     */
    private val remote: RemoteFeatures = remoteFeatures(remoteHost)

    /**
     * The binding of [voiceLoop] and its one reply runner on the process-wide audio worker and release gate. Created
     * in [onCreate] before [session], because the runner needs the main executor of this Activity.
     */
    private lateinit var voice: VoiceBinding

    /** False if the reply bank could not be created: no opt-in, answers stay text only. */
    private var voiceAvailable by mutableStateOf(false)

    /** The last read of the voice loop and the monotonic clock at that read. Compose shows only these. */
    private var voiceView by mutableStateOf(voiceLoop.view())
    private var voiceNow by mutableStateOf(0L)

    /** The coordinator called [CommandCoordinator.enter] and no [CommandCoordinator.leave] since then. */
    private var commandsEntered = false

    /** The last read of the coordinator. Compose shows only this; it never counts down a value of its own. */
    private var commandView by mutableStateOf<CommandView?>(null)

    /** Reads the coordinator again while a timer runs or a proposal waits. */
    private val commandFrame = Runnable { refreshCommands() }

    /** The process-wide settings owner (one private file). Native screen, panel and command screen use only it. */
    private lateinit var settingsRepository: SettingsRepository

    /** The last read of [settingsRepository]. Compose shows only this; it is read again after each write. */
    private var settingsView by mutableStateOf(SettingsSnapshot.defaults())

    /** The native settings screen is shown. Never saved: a recreated Activity shows the command screen. */
    private var settingsScreen by mutableStateOf(false)

    /** The fixed note of the settings screen (write result, panel end or refusal). Never saved. */
    private var settingsNotice by mutableStateOf<String?>(null)

    /** The open web panel session, or null. Never saved and never restored. */
    private var panel by mutableStateOf<LocalPanel?>(null)

    private val panelHost = object : PanelHost {
        override fun panelEnded(panel: LocalPanel, reason: PanelEnd) {
            if (panel === this@MainActivity.panel) closePanel(reason) else panel.close()
        }

        override fun panelReplied(panel: LocalPanel) {
            if (panel !== this@MainActivity.panel) return
            settingsView = settingsRepository.current()
        }

        override fun panelAdmitted(): Boolean = remote.webPanel && settingsAdmitted()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        audioScreen = savedInstanceState?.getBoolean(AUDIO_SCREEN, false) ?: false
        // One bounded private file read, once per process. CORRUPT or UNREADABLE give the defaults and no writes.
        settingsRepository = AppSettings.repository(this)
        settingsView = settingsRepository.current()
        // YJ-164: one reply runner for the one voice loop, on the shared audio worker and release gate. A bank that
        // cannot be created gives null: every reply then reports unavailable and the answer stays text only.
        val replyBackend: ReplyAudioBackend? = try {
            ReplyBankAudio.backend(this)
        } catch (_: RuntimeException) {
            null
        }
        voiceAvailable = replyBackend != null
        voice = VoiceBinding(
            voiceLoop, androidReplyAudio(this, replyBackend),
            // The only Speech dispatch: the binding calls it for an admitted tap of the loop only.
            speech = { dispatch(Event.Speech(true)) },
            // No permission: the existing launcher, as the Session request did. A new tap starts the capture.
            permission = { if (visible()) request.launch(Manifest.permission.RECORD_AUDIO) },
            interrupt = { if (::session.isInitialized) interrupt(it) },
            unreleased = { dispatch(Event.Unreleased) },
            changed = { refreshCommands() }
        )
        // The session reads the process-wide release gate, so a recreated Activity shows a retained failure.
        session = Session(
            audio = androidAudio(this, recognizer(this), NativeClarifier),
            foreground = { resumed && hasWindowFocus() },
            request = { request.launch(Manifest.permission.RECORD_AUDIO) },
            render = {
                state = it
                granted = allowed()
                // Every render, also the first one from the Session constructor, synchronously and in order.
                commands.observe(it)
                // YJ-164: the voice loop after the coordinator, in the same render. Its effect runs here, once.
                voice.observe(it)
                refreshCommands()
                // A run or a release ends the settings and the panel at once.
                enforceSettings()
            }
        )
        // Recreation reads the probe state only. Nothing starts from recreation, a permission result or a notification.
        probe = AudioRuntime.probe(this) { wakeRecognition(this) }
        probeWatch = probe.watch {
            probeState = it
            // An active probe is not the command screen.
            if (Looper.myLooper() == Looper.getMainLooper()) {
                enforceSettings()
                syncCommands()
            } else {
                ticker.post {
                    enforceSettings()
                    syncCommands()
                }
            }
        }
        // The same wake port as the probe. Recreation only reads the state; nothing starts here.
        screenWake = AudioRuntime.foregroundWake(this) { wakeRecognition(this) }
        screenWakeWatch = screenWake.watch {
            // The watchdog alarms change the state on their own thread.
            if (Looper.myLooper() == Looper.getMainLooper()) {
                screenWakeState = it
                enforceSettings()
            } else {
                ticker.post {
                    if (destroyed) return@post
                    screenWakeState = screenWake.state
                    enforceSettings()
                }
            }
        }
        setContent {
            BackHandler(enabled = audioScreen || state.operation != null || state.releasing || voice.held) {
                val voiceHeld = voice.held
                // Back on the command screen ends the local timer and the proposal, also when it only stops a run.
                if (!audioScreen) leaveCommands(Stop.BACK)
                // Back stops a run. During a release it does nothing, so the release status stays on the screen.
                if (state.operation != null || voiceHeld) interrupt(Stop.BACK) else if (!state.releasing && !voiceHeld) leaveAudio()
            }
            // Composed later, so it wins: Back stops an active background probe first. During its release it does
            // nothing. After an unconfirmed release it ends the process, as the watchdog would.
            BackHandler(enabled = probeState.active) { probe.stopActive(ProbeResult.BACK) }
            // YJ-150: Back stops an active foreground wake check and keeps its status on the screen. During its
            // release it waits; after an unconfirmed release it ends the process. The probe and this check never
            // run together (one gate), so the two handlers are never enabled at the same time.
            BackHandler(enabled = screenWakeState.active) { screenWake.stop(ForegroundWakeStop.BACK) }
            // Composed last, so it wins while the settings are shown: Back closes the panel, then the settings.
            BackHandler(enabled = settingsScreen) {
                if (panel != null) closePanel(PanelEnd.BACK) else closeSettings()
            }
            BackHandler(enabled = remote.busy) { remote.leave(RemoteLeave.BACK) }
            @Suppress("UNUSED_VARIABLE") val revision = remoteRevision
            // YJ-140: one read of the display settings for every screen, from the current snapshot. A native write,
            // a panel reply and a panel close assign settingsView, so the visible screen takes the new size at once.
            val display = CommandDisplay.of(settingsView)
            if (remote.busy) {
                remote.Content(display) { remote.leave(RemoteLeave.USER) }
                return@setContent
            }
            if (settingsScreen) {
                val open = panel
                if (open != null) {
                    PanelScreen(open, now, display) { closePanel(PanelEnd.USER) }
                } else {
                    SettingsScreen(settingsView, WIRED_SETTINGS, settingsRepository.loadStatus,
                        PanelGate.refusal(settingsRepository, WIRED_SETTINGS), remote.webPanel, settingsNotice,
                        BuildConfig.VERSION_NAME, write = ::writeSetting, openPanel = ::openPanel, close = ::closeSettings)
                }
                return@setContent
            }
            if (!audioScreen) {
                CommandScreen(state, command, granted, BuildConfig.VERSION_NAME, commandView,
                    CommandActions(::confirmCommand, ::dismissCommand, ::cancelCommandTimer),
                    VoiceScreen(voiceView, voiceNow, voiceAvailable, ::voiceReplies, ::followUp), edit = ::edit,
                    submit = ::submit, speak = ::speak, stop = ::stopCommand,
                    exit = ::closeProcess, probe = ::showAudio, settings = ::openSettings,
                    connected = { remote.enter() }, connectedAvailable = !remote.webPanel && !remote.blocked,
                    display = display)
                return@setContent
            }
            val actions = ProbeActions(::startDry, ::confirmProbe, ::startCapture, ::stopProbe, ::attestProbe, ::startWake)
            val wake = ScreenWakeView(screenWakeState, screenWake.available, ::startScreenWake, ::stopScreenWake)
            AudioScreen(state, granted, BuildConfig.VERSION_NAME, probeState, wake, now, actions, ::audioEvent, ::closeProcess,
                ::leaveAudio, display) {
                getSystemService(ClipboardManager::class.java)
                    .setPrimaryClip(ClipData.newPlainText("YaJarvis", state.summary(BuildConfig.VERSION_NAME)))
                Toast.makeText(this, "Статус скопирован", Toast.LENGTH_SHORT).show()
            }
        }
    }

    /** Navigation to the audio screen. It leaves the command screen: a local timer and a proposal end here. */
    private fun showAudio() {
        // YJ-164: not while a voice capture or reply of this screen runs or still releases. YJ-181: nor while remote is busy.
        if (settingsScreen || voice.held || remote.busy) return
        command = ""
        dispatch(Event.Clear)
        audioScreen = true
        syncCommands()
    }

    /** Leaving the audio screen revokes the idle owner checks and the wake admission: a return needs a new chain. */
    private fun leaveAudio() {
        // An active foreground wake check stops first and keeps its release status on this screen.
        if (screenWake.state.active) return screenWake.stop(ForegroundWakeStop.LEFT_SCREEN)
        probe.revokeIdleGate()
        audioScreen = false
        syncCommands()
    }

    /**
     * The command screen is selected, resumed and focused, and no background probe is active. YJ-181: a busy remote
     * operation is not the command screen, so the coordinator and the voice loop leave while it holds.
     */
    private fun commandScreenShown() =
        !destroyed && !audioScreen && !settingsScreen && resumed && focused && !probeState.active &&
            !screenWakeState.active && !remote.busy

    /**
     * The settings admission, checked on each open, each native write, each panel open and each panel reply:
     * a resumed and focused Activity, not the audio screen, an idle session (no run, no release, no failed
     * release) and no background probe, active or unreleased. YJ-164: no voice capture or reply that runs, still
     * releases or could not confirm its release; `Session` does not see a reply. YJ-181: no busy remote operation.
     */
    private fun settingsAdmitted() = !destroyed && visible() && focused && !audioScreen && state.idle &&
        !probeState.active && !probeState.blocked && !screenWakeState.active && !screenWakeState.blocked &&
        !voice.held && !remote.busy

    /**
     * YJ-181 / C6: the admission of one remote entry, checked by [remote] on each enter. Only from the entered, idle
     * command screen with the full settings admission, and never after an unconfirmed remote cleanup.
     */
    private fun remoteEntryAdmitted() =
        commandScreenShown() && commandsEntered && settingsAdmitted() && !remote.blocked

    /**
     * An explicit tap on "Настройки". The command screen leaves the coordinator first, so a local timer and a
     * proposal end by the existing lifecycle. Nothing runs while the settings are shown.
     * As in [showAudio], [Event.Clear] drops the shown answer of the session first (YJ-095): no answer text stays
     * while the settings are shown, and the return shows no old answer.
     */
    private fun openSettings() {
        if (settingsScreen || !commandScreenShown() || !settingsAdmitted()) return
        command = ""
        dispatch(Event.Clear)
        settingsNotice = null
        settingsView = settingsRepository.current()
        settingsScreen = true
        syncCommands()
    }

    /** Back, "Назад к командам", pause, stop, focus loss, destroy or a lost admission. Closes the panel first. */
    private fun closeSettings() {
        closePanel(PanelEnd.LIFECYCLE)
        if (!settingsScreen) return
        settingsScreen = false
        settingsNotice = null
        syncCommands()
    }

    /** Closes the settings when the admission no longer holds (a run, a release or a probe started). */
    private fun enforceSettings() {
        if (settingsScreen && !settingsAdmitted()) closeSettings()
    }

    /** One native write of one available key. Admission and the load status are checked on each call. */
    private fun writeSetting(key: SettingKey, value: SettingValue) {
        if (!settingsScreen || panel != null || !WIRED_SETTINGS.isAvailable(key)) return
        if (!settingsAdmitted()) return closeSettings()
        if (!settingsRepository.loadStatus.allowsWrites) return
        val result = settingsRepository.update(settingsRepository.current().revision, mapOf(key.id to value), Writer.NATIVE)
        settingsView = settingsRepository.current()
        settingsNotice = writeNotice(result)
    }

    /** An explicit tap on "Открыть веб-панель". Gate, asset preload and WebView policy run before any page load. */
    private fun openPanel() {
        if (!settingsScreen || panel != null) return
        if (!settingsAdmitted()) return closeSettings()
        // YJ-181 / C6: the connected build refuses the panel before any WebView exists (F10); native settings stay.
        if (!remote.webPanel) {
            settingsNotice = WEB_PANEL_NOT_IN_BUILD
            return
        }
        when (val result = LocalPanel.open(this, settingsRepository, WIRED_SETTINGS, panelHost)) {
            is PanelOpen.Refused -> settingsNotice = panelOpenNotice(result.failure)
            is PanelOpen.Opened -> {
                now = SystemClock.elapsedRealtime()
                settingsNotice = null
                panel = result.panel
                result.panel.start()
            }
        }
    }

    /** The only close path of the panel. Synchronous: admission, port, bridge and WebView end here. */
    private fun closePanel(reason: PanelEnd) {
        val open = panel ?: return
        panel = null
        open.close()
        settingsView = settingsRepository.current()
        settingsNotice = panelEndNotice(reason)
    }

    /** Calls enter or leave on each change of [commandScreenShown], then shows the new state. */
    private fun syncCommands() {
        if (destroyed) return
        val shown = commandScreenShown()
        if (shown && !commandsEntered) {
            commands.enter()
            voice.enter()
            commandsEntered = true
        } else if (!shown && commandsEntered) {
            // YJ-164: the voice loop leaves first, so its reply is cancelled before anything else can start.
            voice.leave(Stop.USER)
            commands.leave()
            commandsEntered = false
        }
        refreshCommands()
    }

    /**
     * An explicit leave (Back, pause, stop, focus loss) for [reason]. The voice loop leaves first: its reply opt-in
     * turns off, a voice capture stops with [reason], and its reply is cancelled. Enters again only if the screen
     * still counts as shown; the opt-in then stays off.
     */
    private fun leaveCommands(reason: Stop) {
        if (destroyed) return
        voice.leave(reason)
        commands.leave()
        commandsEntered = false
        syncCommands()
    }

    /**
     * One clock read of the coordinator and the voice loop. Repeats every [COMMAND_FRAME_MILLIS] only while a timer
     * runs, a proposal waits or a follow-up ticket counts down.
     */
    private fun refreshCommands() {
        ticker.removeCallbacks(commandFrame)
        val view = commands.view()
        commandView = view
        val loop = voice.view()
        voiceView = loop
        voiceNow = SystemClock.elapsedRealtime()
        if (!destroyed && (view.timer.running || view.proposal != null || loop.followUp != null)) {
            ticker.postDelayed(commandFrame, COMMAND_FRAME_MILLIS)
        }
    }

    /**
     * Every command tap checks again, independent of the enabled state of its button: the screen is shown and
     * entered, the window has focus, and the last Session state admits an action (no run, no release, no failed
     * release). The coordinator then checks the token, the expiry and its own admission. YJ-164: also no held voice
     * loop, independent of the action hold of the coordinator. YJ-181: no busy remote operation.
     */
    private fun commandAdmitted() = commandScreenShown() && commandsEntered && visible() && state.idle && !voice.held && !remote.busy

    private fun confirmCommand(token: Long) {
        if (destroyed) return
        if (commandAdmitted()) commands.confirm(token)
        refreshCommands()
    }

    private fun dismissCommand(token: Long) {
        if (destroyed) return
        if (commandAdmitted()) commands.dismiss(token)
        refreshCommands()
    }

    private fun cancelCommandTimer() {
        if (destroyed) return
        if (commandAdmitted()) commands.cancelTimer()
        refreshCommands()
    }

    /** Dry stage: the service and its notification, no microphone. Missing permissions are requested; a new tap is needed. */
    private fun startDry() {
        if (!state.idle || voice.held || remote.busy) return
        if (!allowed()) return request.launch(Manifest.permission.RECORD_AUDIO)
        if (!notificationsGranted()) return notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        val generation = probe.requestDry(visible(), allowed()) ?: return
        launchProbe(generation, BackgroundMicService.dryIntent(this, generation))
    }

    /** The user saw the notification and its Stop after Home. Consent stays in memory only, for one capture. */
    private fun confirmProbe() {
        probe.confirm(probeState.generation, visible())
    }

    /** A separate visible tap after the confirmation. The service opens the microphone only after its notification is posted. */
    private fun startCapture() {
        if (!state.idle || voice.held || remote.busy) return
        val generation = probe.requestCapture(visible(), allowed()) ?: return
        launchProbe(generation, BackgroundMicService.captureIntent(this, generation))
    }

    private fun stopProbe() = probe.stop(probeState.generation, ProbeResult.STOPPED)

    /** The owner checks for the capture that is on the screen. Each check was a separate tap; nothing is preselected. */
    private fun attestProbe(attestation: OwnerAttestation) {
        probe.attest(probeState.generation, attestation, visible())
    }

    /**
     * One wake test from a separate visible tap after the owner checks. Missing permissions are requested before
     * the gate is used; a new tap is needed. The gate is used once, also when the start then fails.
     */
    private fun startWake() {
        if (!state.idle || voice.held || remote.busy) return
        if (!allowed()) return request.launch(Manifest.permission.RECORD_AUDIO)
        if (!notificationsGranted()) return notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        val generation = probe.requestWake(visible(), allowed()) ?: return
        launchProbe(generation, BackgroundMicService.wakeIntent(this, generation))
    }

    /**
     * YJ-150: one foreground wake check from an explicit tap on the visible, focused audio screen. Not after a
     * permission result, a navigation, a launch, a recreation or a notification: only this handler calls
     * [ForegroundWake.start]. A missing RECORD_AUDIO is requested and a new tap is needed. No notification
     * permission and no service: the check runs only while this screen is shown.
     */
    private fun startScreenWake() {
        if (destroyed || !audioScreen || settingsScreen || !state.idle || probeState.active || voice.held || remote.busy) return
        if (!allowed()) return request.launch(Manifest.permission.RECORD_AUDIO)
        screenWake.start(visible() && focused, allowed())
    }

    /**
     * YJ-164: the taps of the audio screen. A start waits until a cancelled voice reply of the command screen reported
     * its release; `Session` does not see that reply. A stop always passes.
     */
    private fun audioEvent(event: Event) {
        if ((voice.held || remote.busy) && event !is Event.Interrupt) return
        dispatch(event)
    }

    private fun stopScreenWake() = screenWake.stop(ForegroundWakeStop.USER)

    private fun launchProbe(generation: Long, intent: Intent) {
        val started = try {
            startService(intent) != null
        } catch (_: RuntimeException) {
            false
        }
        if (!started) probe.stop(generation, ProbeResult.FOREGROUND_REFUSED)
    }

    /**
     * The only recovery after an unconfirmed release. The end of the process makes the platform
     * drop the recorder, the tone, the audio focus and the native speech state of this app,
     * and a new process starts with a clear gate.
     */
    private fun closeProcess() {
        // YJ-181: the remote features end first; nothing remote outlives the process close.
        remote.close()
        // YJ-164: the voice loop leaves with its effect performed (the reply cancel), then closes.
        voice.close()
        // A local timer ends with the process; close it first, so nothing shows it as running.
        commands.close()
        commandsEntered = false
        // A TTS or other run of this session gets its cancel before the process ends.
        session.close()
        probe.lockWake()
        screenWake.stop(ForegroundWakeStop.LEFT_SCREEN)
        finishAndRemoveTask()
        Process.killProcess(Process.myPid())
    }

    /** A new edit removes the shown answer. YJ-164: it also ends the voice interaction and its follow-up. */
    private fun edit(text: String) {
        if (!state.idle || settingsScreen || voice.held || remote.busy) return
        voice.edit()
        if (state.answer != null || state.result != Result.READY) dispatch(Event.Clear)
        command = text
    }

    /**
     * One typed request. The session refuses it while any operation runs or releases. Nothing waits in a queue.
     * YJ-164: refused while a voice reply plays or releases; a typed command is never spoken.
     */
    private fun submit() {
        if (!state.idle || settingsScreen || voice.held || remote.busy) return
        voice.edit()
        val text = command
        command = ""
        dispatch(Event.Text(text))
    }

    /**
     * One voice request from the command screen. Never while the settings or the panel are shown. YJ-164: the voice
     * loop admits the tap first; only an admitted tap dispatches `Event.Speech`. Without the permission the existing
     * launcher asks for it, and a new tap is needed.
     */
    private fun speak() {
        if (destroyed || settingsScreen || !commandScreenShown()) return
        voice.speak(allowed())
        refreshCommands()
    }

    /** YJ-164: one fresh tap on "Спросить ещё" with the shown follow-up ticket. Nothing starts without it. */
    private fun followUp(ticket: Long) {
        if (destroyed || settingsScreen || !commandScreenShown()) return
        voice.followUp(ticket, allowed())
        refreshCommands()
    }

    /** YJ-164: the visible reply opt-in. An opt-in needs the shown screen and the bank; a withdrawal always counts. */
    private fun voiceReplies(enabled: Boolean) {
        if (destroyed) return
        if (enabled && (!voiceAvailable || !commandScreenShown() || !commandsEntered)) return
        voice.replies(enabled)
        refreshCommands()
    }

    /**
     * Stop on the command screen: ends the voice interaction (capture or reply) and clears the transient content; a
     * running timer continues. A run that the loop does not own (typed text) stops through `Session` as before.
     */
    private fun stopCommand() {
        if (destroyed) return
        voice.stop()
        interrupt(Stop.USER)
        refreshCommands()
    }

    private fun dispatch(event: Event): Unit = session.dispatch(event)

    /** Clears the visible input; the session drops the answer and cancels the run without blocking. */
    private fun interrupt(reason: Stop) {
        command = ""
        dispatch(Event.Interrupt(reason))
    }

    override fun onStart() {
        super.onStart()
        leaveHint = false
        // Visible again: the background count of a running capture stops here.
        probe.returned(probe.state.generation)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        leaveHint = false
        granted = allowed()
        ticker.removeCallbacks(tick)
        ticker.post(tick)
        // Enters only after the window focus report too.
        syncCommands()
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        leaveHint = true
        remote.leave(RemoteLeave.BACKGROUND)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        focused = hasFocus
        if (hasFocus) {
            granted = allowed()
            syncCommands()
            return
        }
        // YJ-150: any other window (shade, dialog, volume UI) ends the foreground wake check and drops a detection.
        screenWake.stop(ForegroundWakeStop.LEFT_SCREEN)
        // YJ-181: any other window ends a remote operation, as it ends the settings.
        remote.leave(RemoteLeave.WINDOW)
        // Any other window ends the settings and the panel; nothing of them is restored on return.
        closeSettings()
        // Any other window (shade, permission dialog, system UI) leaves the command screen first. YJ-164: a voice
        // reply stops here too, and the reply opt-in turns off.
        leaveCommands(Stop.WINDOW)
        // A start that the service did not yet confirm ends: nothing opens after the owner lost the screen.
        probe.leaving()
        interrupt(Stop.WINDOW)
    }

    override fun onPause() {
        resumed = false
        // YJ-150: first, so no chunk after the pause reaches the recognizer.
        screenWake.stop(ForegroundWakeStop.LEFT_SCREEN)
        ticker.removeCallbacks(tick)
        remote.leave(RemoteLeave.PAUSE)
        closeSettings()
        leaveCommands(Stop.PAUSE)
        probe.leaving()
        interrupt(Stop.PAUSE)
        ticker.removeCallbacks(commandFrame)
        super.onPause()
    }

    /** Only the screen choice is saved, as before. Never the typed text, the timer, a proposal or a notice. */
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(AUDIO_SCREEN, audioScreen)
    }

    override fun onStop() {
        screenWake.stop(ForegroundWakeStop.LEFT_SCREEN)
        remote.leave(RemoteLeave.BACKGROUND)
        closeSettings()
        leaveCommands(Stop.BACKGROUND)
        probe.leaving()
        // Only a user gesture with the screen on counts as Home: not a recreation, a finish or a screen off.
        // During the dry stage it completes the first half of the handshake; during a capture it starts the
        // background count. It never stops the probe.
        val userExit = LeaveEvidence.userExit(
            userLeaveHint = leaveHint,
            changingConfigurations = isChangingConfigurations,
            finishing = isFinishing,
            interactive = getSystemService(PowerManager::class.java).isInteractive
        )
        probe.left(probe.state.generation, userExit)
        interrupt(Stop.BACKGROUND)
        super.onStop()
    }

    /** Scoped teardown: this Activity closes its own session and its own probe listener, never the process-wide probe. */
    override fun onDestroy() {
        // YJ-181: terminal for the remote features of this instance; a recreated Activity creates its own, not entered.
        remote.close()
        // The panel and its WebView end first; a recreated Activity starts without settings or panel.
        closeSettings()
        // YJ-164: the voice loop leaves with its effect performed (the reply cancel), then closes, before the
        // coordinator closes. A late reply report finds a closed binding and changes nothing.
        voice.close()
        ticker.removeCallbacks(tick)
        ticker.removeCallbacks(commandFrame)
        // Terminal for this instance, also for a recreation: the new instance has its own idle coordinator.
        commands.close()
        commandsEntered = false
        destroyed = true
        probeWatch?.close()
        probeWatch = null
        // A recreation or a finish ends the foreground wake check; the new instance starts nothing.
        screenWake.stop(ForegroundWakeStop.LEFT_SCREEN)
        screenWakeWatch?.close()
        screenWakeWatch = null
        // A finishing owner locks the wake gate; a recreation keeps it, but the owner checks on the screen start empty.
        if (isFinishing) probe.lockWake()
        session.close()
        super.onDestroy()
    }
}

private class ProbeActions(
    val dry: () -> Unit,
    val confirm: () -> Unit,
    val capture: () -> Unit,
    val stop: () -> Unit,
    val attest: (OwnerAttestation) -> Unit,
    val wake: () -> Unit
)

/** YJ-150: what the audio screen shows of the foreground wake check, and its two taps. */
private class ScreenWakeView(
    val state: ForegroundWakeState,
    val available: Boolean,
    val start: () -> Unit,
    val stop: () -> Unit
)

/** The saved-state key of the screen choice. The only saved value. */
private const val AUDIO_SCREEN = "audioScreen"

/** The read period of the coordinator while a timer runs or a proposal waits. The domain contract allows at most 250 ms. */
private const val COMMAND_FRAME_MILLIS = 250L

/** The result line. Only [ProbeState.backgroundEvidence] speaks about the background. */
private fun probeOutcome(state: ProbeState): String = when (state.result) {
    ProbeResult.COMPLETED -> if (state.backgroundEvidence) {
        "Кадры с сигналом шли до конца срока, в том числе не меньше 5 с после Home"
    } else {
        "Кадры с сигналом шли до конца срока · фон не подтверждён: нужно не меньше 5 с после Home и 64 000 сэмплов"
    }
    else -> probeOutcome(state.result)
}

private fun probeOutcome(result: ProbeResult): String = when (result) {
    ProbeResult.READY -> "Готов"
    ProbeResult.COMPLETED -> "Кадры с сигналом шли до конца срока"
    ProbeResult.STOPPED -> "Остановлено"
    ProbeResult.BACK -> "Остановлено кнопкой Back"
    ProbeResult.TASK_REMOVED -> "Задача закрыта"
    ProbeResult.SCREEN_OFF -> "Экран выключен"
    ProbeResult.DEADLINE -> "Время пробного запуска вышло"
    ProbeResult.EXPIRED -> "Время запуска или подтверждения вышло"
    ProbeResult.LEFT_EARLY -> "Экран покинут до показа уведомления · микрофон не открывался"
    ProbeResult.MIC_PERMISSION -> "Нет доступа к микрофону"
    ProbeResult.NOTIFICATION -> "Уведомление скрыто или запрещено"
    ProbeResult.NOT_VISIBLE -> "Уведомление не показано · микрофон не открывался"
    ProbeResult.FOREGROUND_REFUSED -> "Система не разрешила службу микрофона"
    ProbeResult.MUTED -> "Система сообщает mute микрофона"
    ProbeResult.SILENCED -> "Система заглушила запись приложения"
    ProbeResult.ROUTE_CHANGED -> "Сменилось устройство ввода"
    ProbeResult.ZERO_PCM_UNKNOWN -> "Только нули · причина неизвестна"
    ProbeResult.NO_FRAMES -> "Нет кадров"
    ProbeResult.OVERRUN -> "Запись не завершилась сама к сроку · это не успех"
    ProbeResult.BUSY -> "Идёт другая операция. Повтори позже."
    ProbeResult.ERROR -> "Ошибка аудио"
    ProbeResult.RELEASE_FAILED -> "Микрофон не освобождён"
    ProbeResult.WAKE_DETECTED -> "Обнаружено «джарвис». Проверка завершена · микрофон и распознаватель освобождены"
    ProbeResult.WAKE_TIMEOUT -> "«Джарвис» не обнаружен за 30 с · проверка завершена"
    ProbeResult.WAKE_UNAVAILABLE -> "Проверка слова недоступна · модель, распознаватель или его ответ не прошли проверку"
    ProbeResult.UNKNOWN_STATE -> "Состояние записи неизвестно · проверка остановлена"
}

private const val PROBE_INFO = "Диагностика: получает ли приложение звук микрофона, когда оно свёрнуто. " +
    "Сначала пробный запуск без записи: появится уведомление с отсчётом и кнопкой «Стоп». " +
    "Нажми Home, найди уведомление, вернись и подтверди. Затем отдельное нажатие читает микрофон до 30 с. " +
    "Звук не сохраняется и не распознаётся, остаются только счётчики. Если уведомление не видно, проверка завершается. " +
    "Выключение экрана, Back, «Стоп», закрытие задачи, отзыв разрешения, mute и смена устройства ввода тоже завершают её."

private const val CAPTURE_INFO = "Следующее нажатие откроет микрофон до 30 с. Пока идёт проверка, приложение читает " +
    "микрофон без сохранения, и уведомление со «Стоп» остаётся видимым. Если уведомление пропадёт или погаснет экран, " +
    "проверка завершится."

private const val WAKE_LOCKED = "Проверка слова «джарвис» закрыта. Она открывается только в этом процессе после " +
    "пробного запуска с подтверждением после Home, записи с подтверждённым фоном (не меньше 5 с и 64 000 сэмплов после " +
    "Home, микрофон освобождён) и отдельных подтверждений владельца. Это не фоновый режим и не голосовой ассистент."

private const val ATTEST_INFO = "Фон подтверждён для этой записи. Отметь каждую проверку отдельно, только если сам её видел:"

private const val WAKE_INFO = "Одно нажатие — одна проверка до 30 с вместе с подготовкой модели. Распознаётся офлайн " +
    "только слово «джарвис»: без распечатки, без команд, без звука в ответ, без сети. После обнаружения или срока " +
    "микрофон и распознаватель освобождаются, повтор сам не запускается. Точность не измерена."

@Composable
private fun ProbePanel(probe: ProbeState, now: Long, idle: Boolean, actions: ProbeActions) {
    val seconds = ((probe.deadline - now).coerceAtLeast(0) + 999) / 1000
    Text("Фоновый микрофон · диагностика", color = MaterialTheme.colorScheme.primary)
    when (probe.stage) {
        ProbeStage.IDLE -> {
            Text(PROBE_INFO)
            if (probe.result != ProbeResult.READY) Text(probeOutcome(probe))
            val c = probe.counters
            if (c.chunks > 0 || c.emptyReads > 0) {
                Text("Фрагментов ${c.chunks} · сэмплов ${c.samples} · пустых чтений ${c.emptyReads}")
                Text(
                    if (probe.backgrounded) "После Home: сэмплов ${c.backgroundSamples} за ${c.backgroundMillis / 1000} с"
                    else "Ухода с экрана кнопкой Home во время записи не было"
                )
                Text(if (probe.released) "Микрофон освобождён" else "Освобождение микрофона не подтверждено")
            }
            WakeGatePanel(probe, now, idle, actions)
            OutlinedButton(actions.dry, Modifier.heightIn(min = 56.dp), enabled = idle && !probe.blocked) {
                Text("Пробный запуск · без записи")
            }
        }
        ProbeStage.DRY_STARTING, ProbeStage.CAPTURE_STARTING, ProbeStage.WAKE_STARTING -> {
            Text("Показываю уведомление…")
            Button(actions.stop, Modifier.heightIn(min = 56.dp)) { Text("Стоп") }
        }
        ProbeStage.DRY -> {
            Text(
                if (probe.left) "Видно ли уведомление «Джарвис · фоновый микрофон» с отсчётом и кнопкой «Стоп», " +
                    "а индикатор микрофона не горит? · $seconds с"
                else "Микрофон закрыт. Нажми Home, найди уведомление «Джарвис · фоновый микрофон» с кнопкой «Стоп», " +
                    "проверь, что индикатор микрофона не горит, и вернись · $seconds с"
            )
            if (probe.left) {
                Button(actions.confirm, Modifier.heightIn(min = 56.dp)) {
                    Text("Вижу уведомление и «Стоп», индикатор не горит")
                }
            }
            OutlinedButton(actions.stop) { Text("Стоп") }
        }
        ProbeStage.CONFIRMED -> {
            Text("$CAPTURE_INFO Подтверждение действует $seconds с.")
            Button(actions.capture, Modifier.heightIn(min = 56.dp), enabled = idle) { Text("Читать микрофон · до 30 с") }
            OutlinedButton(actions.stop) { Text("Отмена") }
        }
        ProbeStage.CAPTURE -> {
            Text(
                "Читаю микрофон без сохранения · осталось $seconds с. Нажми Home: ответ о фоне засчитывается только " +
                    "после не меньше 5 с и 64 000 сэмплов вне экрана."
            )
            Button(actions.stop, Modifier.heightIn(min = 56.dp)) { Text("Стоп") }
        }
        ProbeStage.WAKE -> {
            Text("Локальная проверка слова «джарвис» · осталось $seconds с. Скажи «джарвис» один раз.")
            Button(actions.stop, Modifier.heightIn(min = 56.dp)) { Text("Стоп") }
        }
        ProbeStage.RELEASING -> Text("Освобождаю микрофон и распознаватель…")
        ProbeStage.UNRELEASED -> {
            // No result of the run is shown: only the release error.
            Text(UNRELEASED_INFO)
            Button(actions.stop, Modifier.heightIn(min = 56.dp)) { Text("Стоп · закрыть приложение") }
        }
    }
}

private const val UNRELEASED_INFO = "Микрофон или распознаватель не освобождены. Результат проверки не засчитан, " +
    "новые запуски заблокированы. Приложение закроется само через несколько секунд; «Стоп» закрывает его сразу."

/**
 * The wake evidence gate while the probe is idle. The owner checks are transient UI state: they start false,
 * each needs its own tap, and a new capture or a recreated Activity starts them empty again.
 */
@Composable
private fun WakeGatePanel(probe: ProbeState, now: Long, idle: Boolean, actions: ProbeActions) {
    val seconds = ((probe.gateDeadline - now).coerceAtLeast(0) + 999) / 1000
    when (probe.wake) {
        WakeGate.LOCKED, WakeGate.DRY_VERIFIED -> Text(WAKE_LOCKED)
        WakeGate.CAPTURE_VERIFIED -> {
            var indicator by remember(probe.generation) { mutableStateOf(false) }
            var mute by remember(probe.generation) { mutableStateOf(false) }
            var alice by remember(probe.generation) { mutableStateOf(false) }
            Text("$ATTEST_INFO · $seconds с")
            Check(indicator, { indicator = it }, "Во время записи индикатор микрофона горел и погас после её конца")
            Check(mute, { mute = it }, "Отдельной пробой проверил аппаратный mute: запись остановилась и после " +
                "снятия mute сама не возобновилась")
            Check(alice, { alice = it }, "Алиса работала во время пробы и после освобождения микрофона")
            val attestation = OwnerAttestation(indicator, mute, alice)
            Button({ actions.attest(attestation) }, Modifier.heightIn(min = 56.dp), enabled = idle && attestation.complete) {
                Text("Подтверждаю для этой записи")
            }
        }
        WakeGate.OWNER_VERIFIED -> {
            Text("$WAKE_INFO Допуск одноразовый, действует $seconds с.")
            Button(actions.wake, Modifier.heightIn(min = 56.dp), enabled = idle) { Text("Проверить «джарвис» · до 30 с") }
        }
    }
}

private const val SCREEN_WAKE_INFO = "Проверка слова «джарвис» только на этом экране, по одному нажатию, до 30 с " +
    "вместе с проверкой модели. Распознаётся офлайн только одно слово: без записи, без распечатки, без команд, без " +
    "звука в ответ, без сети, без уведомления и без фоновой работы. Это не постоянное прослушивание: после " +
    "обнаружения или срока проверка заканчивается и сама не повторяется. Точность не измерена."

private const val SCREEN_WAKE_STOPS = "Остановят проверку: «Стоп», Back, уход с экрана (Home, шторка, диалог, " +
    "выключение экрана), mute, отзыв доступа к микрофону, смена устройства ввода и неизвестное состояние записи."

private const val SCREEN_WAKE_UNRELEASED = "Микрофон или распознаватель не освобождены. Результат не засчитан, " +
    "новые запуски заблокированы. Приложение закроется само через несколько секунд; «Стоп» закрывает его сразу."

/** The caption of the audio screen while a foreground wake check runs. */
private fun screenWakeCaption(stage: ForegroundWakeStage): String = when (stage) {
    ForegroundWakeStage.IDLE -> "Готов"
    ForegroundWakeStage.PREPARING -> "Слово «джарвис» · Подготовка проверки…"
    ForegroundWakeStage.LISTENING -> "Слово «джарвис» · слушаю…"
    ForegroundWakeStage.RELEASING -> "Освобождаю микрофон и распознаватель…"
    ForegroundWakeStage.UNRELEASED -> "Микрофон не освобождён"
}

/** The result line. Only [ForegroundWakeResult.DETECTED] says that the word was heard. */
private fun screenWakeOutcome(result: ForegroundWakeResult): String = when (result) {
    ForegroundWakeResult.READY -> "Готов"
    ForegroundWakeResult.DETECTED -> "Обнаружено «джарвис» · проверка завершена, микрофон и распознаватель освобождены"
    ForegroundWakeResult.NOT_DETECTED -> "«Джарвис» не обнаружен за 30 с · проверка завершена"
    ForegroundWakeResult.STOPPED -> "Остановлено"
    ForegroundWakeResult.BACK -> "Остановлено кнопкой Back"
    ForegroundWakeResult.LEFT_SCREEN -> "Экран покинут · проверка остановлена, результат не засчитан"
    ForegroundWakeResult.MIC_PERMISSION -> "Нет доступа к микрофону"
    ForegroundWakeResult.MUTED -> "Система сообщает mute микрофона"
    ForegroundWakeResult.SILENCED -> "Система заглушила запись приложения"
    ForegroundWakeResult.ROUTE_CHANGED -> "Сменилось устройство ввода"
    ForegroundWakeResult.SCREEN_OFF -> "Экран выключен"
    ForegroundWakeResult.UNKNOWN_STATE -> "Состояние записи неизвестно · проверка остановлена"
    ForegroundWakeResult.ZERO_PCM -> "Только нули · причина неизвестна"
    ForegroundWakeResult.NO_FRAMES -> "Нет кадров"
    ForegroundWakeResult.OVERRUN -> "Проверка не завершилась сама к сроку · это не успех"
    ForegroundWakeResult.BUSY -> "Идёт другая операция. Повтори позже."
    ForegroundWakeResult.UNAVAILABLE -> "Проверка слова недоступна · модель, распознаватель или его ответ не прошли проверку"
    ForegroundWakeResult.ERROR -> "Ошибка аудио"
    ForegroundWakeResult.RELEASE_FAILED -> "Микрофон не освобождён"
}

/** The idle part: the explanation, the last result and the one start button. */
@Composable
private fun ScreenWakeIdle(wake: ScreenWakeView, granted: Boolean, enabled: Boolean) {
    Text("Слово «джарвис» · только на экране", color = MaterialTheme.colorScheme.primary)
    Text(SCREEN_WAKE_INFO, Modifier.widthIn(max = 740.dp))
    if (wake.state.result != ForegroundWakeResult.READY) Text(screenWakeOutcome(wake.state.result))
    if (!wake.available) {
        Text(screenWakeOutcome(ForegroundWakeResult.UNAVAILABLE))
        return
    }
    // A hint only: the Activity checks the visible screen, the focus, the idle state and the permission on the tap.
    Button(wake.start, Modifier.heightIn(min = 56.dp), enabled = enabled && !wake.state.blocked) {
        Text(if (granted) "Проверить «джарвис» на экране · до 30 с" else "Разрешить микрофон")
    }
}

/** The whole screen body while a check runs: the active status and Stop, nothing else to tap. */
@Composable
private fun ScreenWakeActive(wake: ScreenWakeView, now: Long) {
    val state = wake.state
    val seconds = ((state.deadline - now).coerceAtLeast(0) + 999) / 1000
    when (state.stage) {
        ForegroundWakeStage.PREPARING ->
            Text("Подготовка проверки · осталось $seconds с. Скажи слово после надписи «слушаю».")
        ForegroundWakeStage.LISTENING -> Text("Слушаю · скажи «джарвис» один раз · осталось $seconds с")
        ForegroundWakeStage.RELEASING -> Text("Останавливаю · результат не засчитан")
        ForegroundWakeStage.UNRELEASED -> Text(SCREEN_WAKE_UNRELEASED)
        ForegroundWakeStage.IDLE -> Unit
    }
    when (state.stage) {
        ForegroundWakeStage.UNRELEASED ->
            Button(wake.stop, Modifier.heightIn(min = 56.dp)) { Text("Стоп · закрыть приложение") }
        // The stop is already in progress; the button stays visible, so the owner sees that it was taken.
        ForegroundWakeStage.RELEASING ->
            Button({}, Modifier.heightIn(min = 56.dp), enabled = false) { Text("Стоп · останавливаю") }
        else -> Button(wake.stop, Modifier.heightIn(min = 56.dp)) { Text("Стоп") }
    }
    Text(SCREEN_WAKE_STOPS, Modifier.widthIn(max = 740.dp))
}

@Composable
private fun Check(checked: Boolean, change: (Boolean) -> Unit, label: String) {
    Row(Modifier.widthIn(max = 740.dp), verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked, change)
        Text(label)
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
    // TTS: declared capability and engine reports only. Any doubt is shown as a failure, never as a success.
    Result.TTS_INIT_FAILED -> "TTS недоступен: движок не найден, не создан или не инициализировался"
    Result.TTS_NO_VOICE -> "Нет заявленного установленного русского голоса без сети · фраза не произносилась"
    Result.TTS_ELIGIBLE -> "Движок заявляет русский голос без сети · это не доказательство офлайн-синтеза"
    Result.TTS_COMPLETED -> "Движок сообщил о конце тестовой фразы · это не доказывает, что звук был слышен"
    Result.TTS_TIMEOUT -> "TTS не ответил вовремя · результат не подтверждён"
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
    // The command screen shows the coordinator notice for this result (unsupportedStatus); this is the fallback.
    CommandResult.Unsupported -> "Команда не выполнена."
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
    probe: ProbeState,
    wake: ScreenWakeView,
    now: Long,
    actions: ProbeActions,
    send: (Event) -> Unit,
    exit: () -> Unit,
    commands: () -> Unit,
    display: CommandDisplay,
    copy: () -> Unit
) {
    val context = LocalContext.current
    var visibleTtsServices by remember { mutableStateOf<Int?>(null) }
    val idle = state.idle
    val waking = wake.state.active
    val caption = if (waking) screenWakeCaption(wake.state.stage) else when (state.operation) {
        Operation.MIC -> "Проверяю микрофон…"
        Operation.TONE -> "Воспроизвожу тон…"
        Operation.SPEECH, Operation.TEXT -> phase(state.phase)
        Operation.TTS_CHECK -> "Проверяю голоса TTS · без звука…"
        Operation.TTS_PLAY -> "Произношу тестовую фразу…"
        null -> if (probe.stage == ProbeStage.UNRELEASED) probeOutcome(ProbeResult.RELEASE_FAILED)
            else if (probe.active) "Идёт проверка фонового микрофона"
            else if (state.releasing) "Освобождаю аудио…"
            else if (state.result == Result.READY && granted) "Готов к проверке"
            else outcome(state.result, granted)
    }
    YaJarvisTheme(display) {
        run {
            Column(
                Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterVertically)
            ) {
                Text("Джарвис   /   Аудио $version", color = MaterialTheme.colorScheme.primary)
                Text(caption, style = MaterialTheme.typography.headlineMedium)
                // YJ-150: while the foreground wake check runs, the screen shows only its status and Stop.
                if (waking) {
                    ScreenWakeActive(wake, now)
                } else {
                    // The background probe owns the shared gate while it is active; MIC and TONE would only get BUSY.
                    if (idle && !probe.active) {
                        Button({ send(Event.Mic(granted)) }, Modifier.heightIn(min = 56.dp)) {
                            Text(if (granted) "Проверить микрофон · 3 с" else "Разрешить микрофон")
                        }
                        OutlinedButton({ send(Event.Tone) }) { Text("Проиграть тон") }
                        // Two explicit taps: the silent capability check, then the fixed phrase only after an eligible check.
                        // No microphone permission is requested for TTS; nothing plays by itself.
                        OutlinedButton({ send(Event.TtsCheck) }) { Text("Проверить TTS · без звука") }
                        OutlinedButton({
                            @Suppress("DEPRECATION")
                            visibleTtsServices = context.packageManager.queryIntentServices(
                                Intent("android.intent.action.TTS_SERVICE"), 0
                            ).size
                        }) { Text("Показать число доступных TTS-служб") }
                        visibleTtsServices?.let {
                            Text("Видимых TTS-служб: $it · наличие службы не подтверждает работу голоса")
                        }
                        OutlinedButton({ send(Event.TtsPlay) }, enabled = state.ttsEligible) {
                            Text("Произнести тестовую фразу")
                        }
                        // A separate action of this screen; it does not use or open the background wake gate below.
                        ScreenWakeIdle(wake, granted, enabled = idle && !probe.active)
                    } else if (state.operation != null) {
                        Button({ send(Event.Interrupt(Stop.USER)) }, Modifier.heightIn(min = 56.dp)) {
                            Text("Стоп")
                        }
                    } else if (state.blocked) {
                        // Also during an inherited release that never ends: closing the process is the only recovery.
                        Text(BLOCKED)
                        Button(exit, Modifier.heightIn(min = 56.dp)) { Text("Закрыть приложение") }
                    }
                    val report = state.tts
                    if (report != null && state.operation == null && !state.releasing) Text("TTS · ${report.summary()}")
                    TextButton(copy, enabled = state.operation == null && !state.releasing) { Text("Скопировать статус · ${state.summary(version)}") }
                    Text("Без сохранения звука. Проверка микрофона без распознавания.")
                    if (state.operation == null && (!state.releasing || probe.active)) {
                        ProbePanel(probe, now, idle = idle, actions = actions)
                    }
                    if (state.operation == null && !state.releasing && !probe.active) TextButton(commands) { Text("К командам") }
                }
            }
        }
    }
}

private const val BLOCKED = "Микрофон, тон, аудиофокус или распознавание могли остаться занятыми. " +
    "Новые операции, в том числе ввод текста, заблокированы до закрытия приложения."

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CommandScreen(
    state: State,
    input: String,
    granted: Boolean,
    version: String,
    local: CommandView?,
    actions: CommandActions,
    voice: VoiceScreen,
    edit: (String) -> Unit,
    submit: () -> Unit,
    speak: () -> Unit,
    stop: () -> Unit,
    exit: () -> Unit,
    probe: () -> Unit,
    settings: () -> Unit,
    connected: () -> Unit,
    connectedAvailable: Boolean,
    display: CommandDisplay
) {
    // YJ-164: `Session` does not see a voice reply, so a held voice loop also disables every action of this screen.
    val idle = state.idle && !voice.held
    val running = state.operation != null
    val shown = state.answer
    val notice = local?.notice
    // A hint for the buttons only; each tap is checked again by the Activity and the coordinator.
    val admitted = local != null && local.active && idle
    // YJ-140: the theme scales all text of this screen once; no style here is scaled again.
    YaJarvisTheme(display) {
        run {
            Column(
                Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(12.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text("Джарвис  /  $version   ·   Офлайн: уточнения и локальный таймер", color = MaterialTheme.colorScheme.primary)
                if (shown != null && !running) {
                    Text("«${shown.text}»", Modifier.padding(top = 10.dp))
                }
                Text(
                    when {
                        running -> phase(state.phase)
                        state.releasing -> "Освобождаю аудио…"
                        // A Rust clarification is shown once, here; CommandView.clarification is not shown again.
                        // Without a clarification the coordinator outcome replaces the old "no clarification" text.
                        shown != null -> if (shown.result == CommandResult.Unsupported) unsupportedStatus(local)
                            else answer(shown.result)
                        state.blocked -> outcome(Result.RELEASE_FAILED, granted)
                        // A notice without an answer: the direct tap on the timer card.
                        notice != null && local != null -> noticeText(notice, local)
                        state.result != Result.READY -> outcome(state.result, granted)
                        // Without the digits row the owner cannot type "5"; the parser also takes the word form.
                        else -> input.ifEmpty {
                            if (display.digitsRow) "Скажи или набери «который час» или «таймер на 5 минут»"
                            else "Скажи или набери «который час» или «таймер на пять минут»"
                        }
                    },
                    Modifier.padding(vertical = 10.dp),
                    style = MaterialTheme.typography.titleLarge
                )
                if (state.blocked) {
                    Text(BLOCKED)
                    Button(exit, Modifier.heightIn(min = 56.dp)) { Text("Закрыть приложение") }
                }
                if (local != null) CommandCards(local, admitted, actions)
                // YJ-164: Stop also ends a voice reply that plays.
                if (running || voice.speaking) {
                    Button(stop, Modifier.heightIn(min = 56.dp)) { Text("Стоп") }
                } else {
                    Button(speak, Modifier.heightIn(min = 56.dp), enabled = idle) {
                        Text(if (granted) "Сказать · до 3 с" else "Разрешить микрофон")
                    }
                }
                VoiceReplyPanel(voice, idle)
                if (idle && input.isNotEmpty()) {
                    Text(input, Modifier.padding(vertical = 6.dp))
                }
                val rows = listOf("йцукенгшщзхъ", "фывапролджэ", "ячсмитьбюё") +
                    if (display.digitsRow) listOf("1234567890") else emptyList()
                for (row in rows) {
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
                // Wraps to a second line when large text makes the four buttons wider than the screen (YJ-140).
                FlowRow(
                    Modifier.widthIn(max = 740.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    TextButton({ edit("") }, enabled = idle) { Text("Сброс") }
                    OutlinedButton({ edit(input + " ") }, enabled = idle && input.isNotEmpty() &&
                        !input.endsWith(' ') && input.length < Clarifier.LIMIT) { Text("Пробел") }
                    TextButton({ edit(input.dropLast(1)) }, enabled = idle && input.isNotEmpty()) { Text("Стереть") }
                    Button(submit, enabled = idle && input.isNotBlank()) { Text("Спросить") }
                }
                Text(LOCAL_SCOPE, Modifier.widthIn(max = 740.dp).padding(vertical = 6.dp))
                Text("Речь распознаётся офлайн только по нажатию. Звук и текст не сохраняются.")
                // During a run or a release the navigation stays disabled, so the status stays visible.
                TextButton(probe, enabled = !running && !state.releasing && !voice.held) {
                    Text("Проверить звук и микрофон · без распознавания")
                }
                // A hint only: the Activity checks the full admission on the tap.
                TextButton(settings, enabled = idle) { Text("Настройки") }
                if (connectedAvailable) TextButton(connected, enabled = admitted) { Text("Подключённые функции") }
            }
        }
    }
}
