package dev.starlight.music

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.Looper
import android.os.PowerManager

/**
 * Keeps lyric searches and word timing going while the app is closed or the screen is off. The work itself
 * lives in Repo.work; this only holds the process awake and shows progress, with Pause and Cancel buttons.
 */
class WorkService : Service() {
    private val repo get() = (application as App).repo
    private val main = Handler(Looper.getMainLooper())
    private var awake: PowerManager.WakeLock? = null
    private var shown = ""
    private var lastStart = 0
    private val tick = object : Runnable {
        override fun run() {
            if (!wanted(repo)) return finish()
            val text = text()
            if (text != shown) { shown = text; getSystemService(NotificationManager::class.java).notify(ID, notification(text)) }
            main.postDelayed(this, 1000)
        }
    }

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStart = startId
        // Android insists on this within seconds of every start, even if there turns out to be nothing left to do.
        startForeground(ID, notification(text()), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        when (intent?.action) {
            PAUSE -> repo.work.pause()
            CANCEL -> repo.work.stop()
        }
        if (awake == null) awake = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "starlight:work").apply { acquire(6 * 60 * 60 * 1000L) }
        main.removeCallbacks(tick)
        main.post(tick)
        return START_NOT_STICKY
    }

    /** Android 15+ allows 6 hours of this a day. Keep the queue for next time. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        repo.work.pause()
        finish()
    }

    private fun finish() {
        main.removeCallbacks(tick)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(lastStart) // no effect if a newer start is on its way; that one takes over
    }

    override fun onDestroy() {
        main.removeCallbacks(tick)
        awake?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    private fun text() = repo.workSummary ?: "Finishing…"

    private fun notification(text: String): Notification {
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel("work", "Lyrics and word timing", NotificationManager.IMPORTANCE_LOW))
        fun action(label: String, action: String) = Notification.Action.Builder(
            null, label, PendingIntent.getService(this, 0, Intent(this, WorkService::class.java).setAction(action), PendingIntent.FLAG_IMMUTABLE),
        ).build()
        return Notification.Builder(this, "work")
            .setSmallIcon(R.drawable.ic_star)
            .setContentTitle("Starlight")
            .setContentText(text)
            .setContentIntent(PendingIntent.getActivity(this, 1, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(action("Pause", PAUSE))
            .addAction(action("Cancel", CANCEL))
            .build()
    }

    companion object {
        private const val ID = 2
        private const val PAUSE = "pause"
        private const val CANCEL = "cancel"

        // Songs timed because they are playing don't count: playback already keeps the app alive.
        private fun wanted(repo: Repo) = !repo.work.paused && repo.work.items.any { it.active && !it.auto }

        fun startIfNeeded(ctx: Context, repo: Repo) {
            if (!wanted(repo)) return
            // Refused when the app is already in the background; the work then runs for as long as the app is kept alive.
            runCatching { ctx.startForegroundService(Intent(ctx, WorkService::class.java)) }
                .onFailure { android.util.Log.w("Starlight", "Could not start background work", it) }
        }
    }
}
