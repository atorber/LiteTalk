package dev.agentwechat.litetalk.calls.video

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import dev.agentwechat.litetalk.i18n.tr

/**
 * 视频通话期间的前台服务：保持通话进程与音频/相机在前台，用户回到聊天或进入画中画时不被回收。
 * 只负责保活与通知，不拥有任何通话状态；session.close() 时停止。
 * 必须在 AndroidManifest 声明 foregroundServiceType="microphone|camera"。
 */
internal class CallVideoForegroundService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val title = intent?.getStringExtra(EXTRA_TITLE)?.takeIf { it.isNotBlank() } ?: tr("视频通话")
        ensureChannel()
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_call)
            .setContentTitle(title)
            .setContentText(tr("视频通话进行中"))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setShowWhen(false)
            .build()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification, foregroundType())
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (_: Exception) {
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    private fun foregroundType(): Int {
        var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            checkSelfPermission(android.Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        ) {
            type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        }
        return type
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(CHANNEL_ID, tr("视频通话"), NotificationManager.IMPORTANCE_LOW)
        channel.setShowBadge(false)
        channel.setSound(null, null)
        manager.createNotificationChannel(channel)
    }

    companion object {
        private const val CHANNEL_ID = "call_video"
        private const val NOTIFICATION_ID = 0x43414C4C
        private const val EXTRA_TITLE = "call_title"

        fun start(context: Context, title: String) {
            try {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, CallVideoForegroundService::class.java).putExtra(EXTRA_TITLE, title),
                )
            } catch (_: Exception) {
                // 没有通知权限或系统拒绝时不影响通话本身。
            }
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, CallVideoForegroundService::class.java))
            } catch (_: Exception) {
            }
        }
    }
}
