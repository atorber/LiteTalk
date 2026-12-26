package dev.agentwechat.litetalk.piliplus

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * Foreground keepalive service (`dataSync`) protecting active PiliPlus offline
 * Range downloads from background suspension while showing live status-bar progress.
 */
internal class PiliDownloadService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureChannel()
        val action = intent?.action ?: ACTION_PROGRESS
        val title = intent?.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { "PiliPlus 离线缓存" }
        val percent = intent?.getIntExtra(EXTRA_PERCENT, 0)?.coerceIn(0, 100) ?: 0
        val detail = intent?.getStringExtra(EXTRA_DETAIL).orEmpty()

        when (action) {
            ACTION_STOP -> {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_COMPLETE -> {
                stopForeground(STOP_FOREGROUND_REMOVE)
                val nm = getSystemService(NotificationManager::class.java)
                val doneNote = NotificationCompat.Builder(this, CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setContentTitle("离线缓存完成")
                    .setContentText(title)
                    .setAutoCancel(true)
                    .setPriority(NotificationCompat.PRIORITY_LOW)
                    .build()
                runCatching { nm?.notify(DONE_NOTIFICATION_ID, doneNote) }
                stopSelf()
                return START_NOT_STICKY
            }
            else -> {
                val notification = buildOngoingNotification(title, percent, detail)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(
                        ONGOING_NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
                    )
                } else {
                    startForeground(ONGOING_NOTIFICATION_ID, notification)
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun buildOngoingNotification(title: String, percent: Int, detail: String): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("正在离线缓存：$title")
            .setContentText(detail.ifBlank { "已完成 $percent%（后台保活中）" })
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, percent, percent <= 0)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "PiliPlus 离线缓存进度",
                    NotificationManager.IMPORTANCE_LOW,
                ),
            )
        }
    }

    companion object {
        private const val CHANNEL_ID = "pili_offline_downloads"
        private const val ONGOING_NOTIFICATION_ID = 4201
        private const val DONE_NOTIFICATION_ID = 4202

        private const val ACTION_PROGRESS = "dev.agentwechat.litetalk.pili.DOWNLOAD_PROGRESS"
        private const val ACTION_COMPLETE = "dev.agentwechat.litetalk.pili.DOWNLOAD_COMPLETE"
        private const val ACTION_STOP = "dev.agentwechat.litetalk.pili.DOWNLOAD_STOP"

        private const val EXTRA_TITLE = "title"
        private const val EXTRA_PERCENT = "percent"
        private const val EXTRA_DETAIL = "detail"

        fun reportProgress(context: Context, title: String, percent: Int, detail: String = "") {
            runCatching {
                val intent = Intent(context.applicationContext, PiliDownloadService::class.java).apply {
                    action = ACTION_PROGRESS
                    putExtra(EXTRA_TITLE, title)
                    putExtra(EXTRA_PERCENT, percent)
                    putExtra(EXTRA_DETAIL, detail)
                }
                ContextCompat.startForegroundService(context.applicationContext, intent)
            }
        }

        fun reportCompleted(context: Context, title: String) {
            runCatching {
                val intent = Intent(context.applicationContext, PiliDownloadService::class.java).apply {
                    action = ACTION_COMPLETE
                    putExtra(EXTRA_TITLE, title)
                }
                context.applicationContext.startService(intent)
            }
        }

        fun stop(context: Context) {
            runCatching {
                val intent = Intent(context.applicationContext, PiliDownloadService::class.java).apply {
                    action = ACTION_STOP
                }
                context.applicationContext.startService(intent)
            }
        }
    }
}
