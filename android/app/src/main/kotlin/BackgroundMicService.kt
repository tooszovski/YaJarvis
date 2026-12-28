package local.yajarvis.kotlin.app

import android.Manifest
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import local.yajarvis.audio.AudioRuntime
import local.yajarvis.session.BackgroundMicProbe
import local.yajarvis.session.ProbeConditions
import local.yajarvis.session.ProbeKind
import local.yajarvis.session.ProbeResult
import local.yajarvis.session.ProbeStage
import local.yajarvis.session.ProbeState

/**
 * The only service of the app: an unexported microphone foreground service for the timed background probe and
 * the bounded wake test. It never starts a run by itself. It claims the one-shot ticket of a visible tap, promotes
 * itself to the foreground, confirms that its notification is posted, and only then lets the worker open the
 * recognizer and the microphone. START_NOT_STICKY: the platform never restarts it. All calls run on the main thread.
 */
class BackgroundMicService : Service() {
    private lateinit var probe: BackgroundMicProbe
    private var watch: AutoCloseable? = null
    private val handler = Handler(Looper.getMainLooper())
    /** The generation that this instance serves, or 0. */
    private var generation = 0L
    private var shown: ProbeStage? = null
    private var lastStart = 0

    private val tick = object : Runnable {
        override fun run() {
            val serving = generation
            if (serving == 0L) return
            probe.check(serving, conditions())
            if (generation == serving) handler.postDelayed(this, TICK_MILLIS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        probe = AudioRuntime.probe(this) { wakeRecognition(this) }
        watch = probe.watch(::render)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStart = startId
        val requested = intent?.getLongExtra(EXTRA_GENERATION, 0L) ?: 0L
        when (intent?.action) {
            // A stale Stop carries an old generation; the probe ignores it.
            ACTION_STOP -> probe.stop(requested, ProbeResult.STOPPED)
            ACTION_DRY -> begin(ProbeKind.DRY, requested)
            ACTION_CAPTURE -> begin(ProbeKind.CAPTURE, requested)
            ACTION_WAKE -> begin(ProbeKind.WAKE, requested)
        }
        if (generation == 0L) stopSelf(startId)
        return START_NOT_STICKY
    }

    private fun begin(kind: ProbeKind, requested: Long) {
        if (generation != 0L || !probe.claim(kind, requested)) return
        generation = requested
        BackgroundMicNotification.ensureChannel(this)
        if (!BackgroundMicNotification.allowed(this) || !foregroundPermitted()) {
            probe.shown(requested, posted = false)
            return
        }
        try {
            // Promotion before any recognizer or microphone open. The worker starts only after shown(posted = true).
            startForeground(
                BackgroundMicNotification.ID, BackgroundMicNotification.build(this, probe.state),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } catch (_: RuntimeException) {
            probe.stop(requested, ProbeResult.FOREGROUND_REFUSED)
            return
        }
        if (generation != requested) return
        shown = probe.state.stage
        handler.postDelayed(tick, TICK_MILLIS)
        awaitPosted(requested, POSTED_ATTEMPTS)
    }

    /** The notification may appear a moment after startForeground. Without it the probe ends as NOT_VISIBLE. */
    private fun awaitPosted(requested: Long, attempts: Int) {
        handler.postDelayed({
            if (generation == requested) {
                val posted = BackgroundMicNotification.allowed(this) && BackgroundMicNotification.posted(this)
                if (posted || attempts <= 1) probe.shown(requested, posted) else awaitPosted(requested, attempts - 1)
            }
        }, POSTED_POLL_MILLIS)
    }

    private fun foregroundPermitted(): Boolean {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return false
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE ||
            checkSelfPermission(Manifest.permission.FOREGROUND_SERVICE_MICROPHONE) == PackageManager.PERMISSION_GRANTED
    }

    private fun conditions() = ProbeConditions(
        screenOn = getSystemService(PowerManager::class.java).isInteractive,
        micPermitted = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED,
        notificationsAllowed = BackgroundMicNotification.allowed(this),
        indicatorPosted = BackgroundMicNotification.posted(this)
    )

    /**
     * Leaves the foreground only when the probe leaves the serviced stages. After an unconfirmed release the probe
     * stays in [ProbeStage.UNRELEASED], which is serviced: the notification with Stop stays until the process ends.
     */
    private fun render(state: ProbeState) {
        if (generation == 0L) return
        if (state.generation != generation || !state.serviced) return finish()
        if (state.stage != shown && shown != null) {
            shown = state.stage
            getSystemService(NotificationManager::class.java)
                .notify(BackgroundMicNotification.ID, BackgroundMicNotification.build(this, state))
        }
    }

    /** Leaves the foreground and removes the notification. The release, if any, already ended with confirmation. */
    private fun finish() {
        handler.removeCallbacksAndMessages(null)
        generation = 0L
        shown = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(lastStart)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        probe.stopActive(ProbeResult.TASK_REMOVED)
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        val serving = generation
        handler.removeCallbacksAndMessages(null)
        watch?.close()
        watch = null
        generation = 0L
        // After an unconfirmed release this stop ends the process: no hidden recorder stays without the service.
        if (serving != 0L) probe.stop(serving, ProbeResult.ERROR)
        super.onDestroy()
    }

    companion object {
        private const val ACTION_DRY = "local.yajarvis.kotlin.app.probe.DRY"
        private const val ACTION_CAPTURE = "local.yajarvis.kotlin.app.probe.CAPTURE"
        private const val ACTION_WAKE = "local.yajarvis.kotlin.app.probe.WAKE"
        private const val ACTION_STOP = "local.yajarvis.kotlin.app.probe.STOP"
        private const val EXTRA_GENERATION = "generation"
        private const val TICK_MILLIS = 500L
        private const val POSTED_POLL_MILLIS = 100L
        private const val POSTED_ATTEMPTS = 10

        fun dryIntent(context: Context, generation: Long) = intent(context, ACTION_DRY, generation)

        fun captureIntent(context: Context, generation: Long) = intent(context, ACTION_CAPTURE, generation)

        fun wakeIntent(context: Context, generation: Long) = intent(context, ACTION_WAKE, generation)

        fun stopIntent(context: Context, generation: Long) = intent(context, ACTION_STOP, generation)

        /** The data URI makes each generation a distinct PendingIntent. */
        private fun intent(context: Context, action: String, generation: Long) =
            Intent(context, BackgroundMicService::class.java)
                .setAction(action)
                .setData(Uri.fromParts("yajarvis-probe", generation.toString(), null))
                .putExtra(EXTRA_GENERATION, generation)
    }
}
