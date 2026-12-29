package local.yajarvis.kotlin.app

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.os.Build
import android.os.SystemClock
import local.yajarvis.session.ProbeStage
import local.yajarvis.session.ProbeState

/**
 * The ongoing notification of the background probe and the wake test: the visible indicator, the countdown and
 * Stop. A run refuses to start, and stops, when the platform does not show this notification.
 */
internal object BackgroundMicNotification {
    const val ID = 4401
    private const val CHANNEL = "background-mic-probe"

    fun ensureChannel(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL) != null) return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "Проверка фонового микрофона", NotificationManager.IMPORTANCE_LOW)
        )
    }

    /** Notification permission (API 33+), app notifications and the channel are on. */
    fun allowed(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return false
        val manager = context.getSystemService(NotificationManager::class.java)
        if (!manager.areNotificationsEnabled()) return false
        val channel = manager.getNotificationChannel(CHANNEL) ?: return false
        return channel.importance != NotificationManager.IMPORTANCE_NONE
    }

    /** The notification is among the active notifications of this app. */
    fun posted(context: Context): Boolean = try {
        context.getSystemService(NotificationManager::class.java).activeNotifications.any { it.id == ID }
    } catch (_: RuntimeException) {
        false
    }

    fun build(context: Context, state: ProbeState): Notification {
        val capture = state.stage == ProbeStage.CAPTURE_STARTING || state.stage == ProbeStage.CAPTURE
        val wake = state.stage == ProbeStage.WAKE_STARTING || state.stage == ProbeStage.WAKE
        val text = when {
            // Truthful: the release was not confirmed, so the indicator stays until the process ends.
            state.stage == ProbeStage.UNRELEASED -> "Микрофон или распознаватель не освобождены. Приложение " +
                "закроется само через несколько секунд. «Стоп» закрывает его сразу."
            state.stage == ProbeStage.RELEASING -> "Освобождаю микрофон и распознаватель…"
            capture -> "Микрофон читается без сохранения и распознавания, до 30 с. «Стоп» завершает."
            // Truthful: the wake test uses the microphone and local recognition of one word. Nothing is kept or sent.
            wake -> "Локальная проверка слова «джарвис»: микрофон и офлайн-распознавание одного слова, до 30 с. " +
                "Звук и текст не сохраняются, сеть не используется. «Стоп» завершает."
            else -> "Пробный запуск. Микрофон закрыт. «Стоп» завершает."
        }
        val builder = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.launcher)
            .setContentTitle("Джарвис · фоновый микрофон")
            .setContentText(text)
            .setContentIntent(open(context))
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // Without it the platform may delay the notification of a new foreground service by up to 10 s.
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        val remaining = state.deadline - SystemClock.elapsedRealtime()
        if (state.stage != ProbeStage.RELEASING && remaining > 0) {
            // The countdown is shown in wall time; the probe enforces the monotonic deadline itself.
            builder.setWhen(System.currentTimeMillis() + remaining)
                .setShowWhen(true)
                .setUsesChronometer(true)
                .setChronometerCountDown(true)
        }
        if (state.stage != ProbeStage.RELEASING) {
            val stop = PendingIntent.getService(
                context, 0, BackgroundMicService.stopIntent(context, state.generation),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_CANCEL_CURRENT
            )
            builder.addAction(Notification.Action.Builder(null as Icon?, "Стоп", stop).build())
        }
        return builder.build()
    }

    /**
     * The tap on the notification returns to the Activity. Explicit and immutable, with no action, data or extra:
     * the Activity only shows the probe state. It starts no dry stage and no capture, and it is not a confirmation.
     */
    private fun open(context: Context): PendingIntent = PendingIntent.getActivity(
        context, OPEN_REQUEST,
        Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE
    )

    private const val OPEN_REQUEST = 1
}
