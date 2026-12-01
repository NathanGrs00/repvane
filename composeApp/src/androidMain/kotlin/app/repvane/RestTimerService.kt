package app.repvane

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import ui.RestNotifier

/**
 * Foreground service that shows the rest countdown on the lock screen / notification shade
 * (the time left as the notification title, updated every second, plus a progress bar) and,
 * when rest is over, vibrates and posts a "Rest done" notification with sound. Skips the alert
 * if the app is open (the app shows its own green glow and vibrates).
 */
class RestTimerService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null
    private val finish = Runnable { onRestDone() }
    private val tick = object : Runnable {
        override fun run() {
            val remaining = endAt - System.currentTimeMillis()
            if (remaining <= 0) return
            getSystemService(NotificationManager::class.java).notify(COUNTDOWN_ID, countdownNotification())
            // Next update just after the next whole second, so the display never skips a second.
            handler.postDelayed(this, (remaining % 1000).let { if (it == 0L) 1000L else it } + 5)
        }
    }
    private var title = "Rest"
    private var endAt = 0L
    private var totalMillis = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            stop()
            return START_NOT_STICKY
        }
        endAt = intent?.getLongExtra(EXTRA_END_AT, 0L) ?: 0L
        title = intent?.getStringExtra(EXTRA_TITLE) ?: "Rest"
        val remaining = endAt - System.currentTimeMillis()
        totalMillis = (intent?.getLongExtra(EXTRA_TOTAL, 0L) ?: 0L).takeIf { it >= remaining } ?: remaining
        createChannels(this)
        // A service started with startForegroundService() must always call startForeground().
        val notification = countdownNotification()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(COUNTDOWN_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(COUNTDOWN_ID, notification)
        }
        getSystemService(NotificationManager::class.java).cancel(DONE_ID)
        if (remaining <= 0) {
            stop()
            return START_NOT_STICKY
        }

        // Keep the CPU awake just long enough to fire the alert while the screen is off.
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Repvane:rest")
            .apply { acquire(remaining + 10_000) }
        handler.removeCallbacks(finish)
        handler.postDelayed(finish, remaining)
        handler.removeCallbacks(tick)
        handler.post(tick)
        return START_NOT_STICKY
    }

    /** "Rest · 0:42 left" as the title (large, visible collapsed and on the lock screen) plus a progress bar. */
    private fun countdownNotification(): Notification {
        val remaining = (endAt - System.currentTimeMillis()).coerceAtLeast(0)
        val left = formatSeconds((remaining + 999) / 1000)
        val total = totalMillis.coerceAtLeast(1)
        val elapsedPercent = (((total - remaining).coerceIn(0, total)) * 100 / total).toInt()
        return Notification.Builder(this, CHANNEL_COUNTDOWN)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Rest · $left left")
            .setContentText(if (title.isNotBlank()) "$title · next set at 0:00" else "Next set at 0:00")
            .setProgress(100, elapsedPercent, false)
            .setShowWhen(false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_STOPWATCH)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setContentIntent(openAppIntent(this))
            .apply {
                // Show right away instead of after Android's up-to-10-second delay for foreground services.
                if (Build.VERSION.SDK_INT >= 31) setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            }
            .build()
    }

    private fun onRestDone() {
        if (!WorkoutApplication.isInForeground) {
            vibrate()
            val done = Notification.Builder(this, CHANNEL_DONE)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("Rest done, go!")
                .setContentText(title)
                .setCategory(Notification.CATEGORY_ALARM)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setAutoCancel(true)
                .setTimeoutAfter(5 * 60_000L)
                .setContentIntent(openAppIntent(this))
                .build()
            getSystemService(NotificationManager::class.java).notify(DONE_ID, done)
        }
        stop()
    }

    private fun vibrate() {
        val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= 31) {
            getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
        vibrator?.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 300, 150, 300, 150, 300), -1))
    }

    private fun stop() {
        handler.removeCallbacks(finish)
        handler.removeCallbacks(tick)
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        handler.removeCallbacks(finish)
        handler.removeCallbacks(tick)
        wakeLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    companion object {
        // v2: default importance (silent) so the countdown is shown on the lock screen and in the
        // collapsed shade; the old low-importance channel is deleted.
        private const val CHANNEL_COUNTDOWN = "rest_countdown_v2"
        private const val OLD_CHANNEL_COUNTDOWN = "rest_countdown"
        private const val CHANNEL_DONE = "rest_done_v1"
        private const val COUNTDOWN_ID = 1
        private const val DONE_ID = 2
        private const val EXTRA_END_AT = "end_at"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_TOTAL = "total"
        private const val ACTION_CANCEL = "cancel"

        fun createChannels(context: Context) {
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.deleteNotificationChannel(OLD_CHANNEL_COUNTDOWN)
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_COUNTDOWN, "Rest countdown", NotificationManager.IMPORTANCE_DEFAULT).apply {
                    description = "Shows the time left between sets"
                    setShowBadge(false)
                    setSound(null, null)
                    enableVibration(false)
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                }
            )
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_DONE, "Rest done", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "Alerts you when rest between sets is over"
                    // Vibration is done by the service, so it also works if notifications are blocked.
                    enableVibration(false)
                    setSound(
                        RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION),
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_NOTIFICATION_EVENT)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build(),
                    )
                }
            )
        }

        /** 42 -> "0:42", 95 -> "1:35" */
        private fun formatSeconds(seconds: Long): String = "${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}"

        private fun openAppIntent(context: Context): PendingIntent = PendingIntent.getActivity(
            context, 0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        /** [RestNotifier] that drives this service. */
        fun notifier(context: Context): RestNotifier = object : RestNotifier {
            private val app = context.applicationContext
            private var current: Long? = null

            override fun start(endAt: Long, title: String, totalMillis: Long) {
                if (current == endAt || endAt <= System.currentTimeMillis()) return
                current = endAt
                val intent = Intent(app, RestTimerService::class.java)
                    .putExtra(EXTRA_END_AT, endAt)
                    .putExtra(EXTRA_TITLE, title)
                    .putExtra(EXTRA_TOTAL, totalMillis)
                // Only called while the app is open, which allows starting a foreground service.
                runCatching { app.startForegroundService(intent) }
            }

            override fun cancel() {
                if (current == null) return
                current = null
                runCatching { app.startService(Intent(app, RestTimerService::class.java).setAction(ACTION_CANCEL)) }
            }
        }
    }
}
