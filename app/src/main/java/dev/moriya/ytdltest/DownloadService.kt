package dev.moriya.ytdltest

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder

/** Foreground service that keeps downloads alive while the app is in
 * the background (v0.1.8, Yosuke's request). Without it, Android stops
 * the process when the user switches apps and in-flight downloads die
 * -- observed twice on device (v0.1.2 and the v0.1.6 parallel batch);
 * correct platform behaviour, but the point of this app is background
 * downloading, so the downloads now run under this service.
 *
 * The service owns no download state: DownloadManager (same process)
 * does the work; this class is the keep-alive shell plus the
 * notification. It starts when the first download becomes active and
 * stops itself when nothing is queued or running. Type is dataSync
 * (targetSdk 35 requires a declared type). */
class DownloadService : Service() {

    private val listener: (String?) -> Unit = { refresh() }

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID, "ダウンロード", NotificationManager.IMPORTANCE_LOW
                )
            )
        }
        DownloadManager.addListener(listener)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // startForegroundService() obliges us to call startForeground
        // promptly even if we are about to stop again.
        startForeground(NOTIF_ID, buildNotification())
        if (!DownloadManager.hasActive()) stopSelf()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        DownloadManager.removeListener(listener)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun refresh() {
        if (!DownloadManager.hasActive()) {
            stopSelf()
            return
        }
        getSystemService(NotificationManager::class.java)
            .notify(NOTIF_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val (running, queued) = DownloadManager.activeCounts()
        val pct = DownloadManager.aggregatePercent()
        val text = buildString {
            append("実行中 ${running} 本")
            if (queued > 0) append(" ・ 待機 ${queued} 本")
            if (pct != null) append(" ・ ${"%.0f".format(pct)}%")
        }
        val openApp = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val b = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("YT-DL Test：ダウンロード中")
            .setContentText(text)
            .setContentIntent(openApp)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
        if (pct != null) b.setProgress(100, pct.toInt(), false)
        return b.build()
    }

    companion object {
        private const val CHANNEL_ID = "downloads"
        private const val NOTIF_ID = 1
    }
}
