package dev.agentwechat.litetalk.notifications

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import dev.agentwechat.litetalk.MainActivity
import dev.agentwechat.litetalk.settings.AppPreferences

/**
 * Android 本地通知中心（Batch 3）：
 * - 管理 3 个 NotificationChannel：新消息、音视频通话、后台保活同步；
 * - 遵守锁屏隐藏预览、免打扰会话抑制、当前活跃会话抑制规则；
 * - 不将任何凭据或敏感令牌写入通知或日志。
 */
internal object NotificationCenter {
    const val CHANNEL_MESSAGES = "litetalk_messages"
    const val CHANNEL_CALLS = "litetalk_calls"
    const val CHANNEL_SYNC = "litetalk_sync"
    const val SYNC_NOTIFICATION_ID = 1001
    private const val TEST_NOTIFICATION_ID = 1099

    fun ensureChannels(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return

        val msgChannel = NotificationChannel(
            CHANNEL_MESSAGES,
            "新消息通知",
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = "收到好友或群聊新消息时提醒"
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        }

        val callChannel = NotificationChannel(
            CHANNEL_CALLS,
            "语音与视频通话",
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = "来电与通话状态通知"
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        }

        val syncChannel = NotificationChannel(
            CHANNEL_SYNC,
            "后台长连接保活",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "开启后台接收消息时保持系统前台同步状态"
            setShowBadge(false)
        }

        manager.createNotificationChannel(msgChannel)
        manager.createNotificationChannel(callChannel)
        manager.createNotificationChannel(syncChannel)
    }

    fun hasPostPermission(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

    fun postMessageNotification(
        context: Context,
        threadId: String,
        senderTitle: String,
        preview: String,
        isMuted: Boolean,
        isActiveThread: Boolean,
    ) {
        if (isMuted || isActiveThread) return
        val prefs = AppPreferences(context)
        if (!prefs.notificationsEnabled()) return
        if (!hasPostPermission(context)) return
        ensureChannels(context)

        val hidePreview = prefs.notificationsHidePreview()
        val displayTitle = if (hidePreview) "LiteTalk" else senderTitle.ifBlank { "新消息" }
        val displayText = if (hidePreview) "你收到了一条新消息" else preview.ifBlank { "[新消息]" }

        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("litetalk_open_thread", threadId)
        }
        val pi = PendingIntent.getActivity(
            context,
            threadId.hashCode(),
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val notification = NotificationCompat.Builder(context, CHANNEL_MESSAGES)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(displayTitle)
            .setContentText(displayText)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(
                if (hidePreview) NotificationCompat.VISIBILITY_SECRET else NotificationCompat.VISIBILITY_PRIVATE,
            )
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()

        runCatching {
            NotificationManagerCompat.from(context).notify(threadId.hashCode() and 0x7fff_ffff, notification)
        }
    }

    fun postIncomingCallNotification(
        context: Context,
        callId: String,
        callerName: String,
        isVideo: Boolean,
    ) {
        val prefs = AppPreferences(context)
        if (!prefs.notificationsEnabled()) return
        if (!hasPostPermission(context)) return
        ensureChannels(context)

        val hidePreview = prefs.notificationsHidePreview()
        val callLabel = if (isVideo) "视频通话" else "语音通话"
        val displayTitle = if (hidePreview) "LiteTalk 来电" else callerName.ifBlank { "好友来电" }
        val displayText = if (hidePreview) "你有一个新来电" else "邀请你进行$callLabel"

        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("litetalk_call_id", callId)
        }
        val pi = PendingIntent.getActivity(
            context,
            callNotificationId(callId),
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val notification = NotificationCompat.Builder(context, CHANNEL_CALLS)
            .setSmallIcon(android.R.drawable.stat_sys_phone_call)
            .setContentTitle(displayTitle)
            .setContentText(displayText)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(
                if (hidePreview) NotificationCompat.VISIBILITY_SECRET else NotificationCompat.VISIBILITY_PRIVATE,
            )
            .setOngoing(true)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()

        runCatching {
            NotificationManagerCompat.from(context).notify(callNotificationId(callId), notification)
        }
    }

    fun cancelCallNotification(context: Context, callId: String) {
        runCatching {
            NotificationManagerCompat.from(context).cancel(callNotificationId(callId))
        }
    }

    private fun callNotificationId(callId: String): Int =
        0x4000_0000 or (callId.hashCode() and 0x3fff_ffff)

    fun sendTestNotification(context: Context): Boolean {
        if (!hasPostPermission(context)) return false
        ensureChannels(context)
        val notification = NotificationCompat.Builder(context, CHANNEL_MESSAGES)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle("LiteTalk 通知测试")
            .setContentText("本地消息提醒通道已就绪。")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .build()
        return runCatching {
            NotificationManagerCompat.from(context).notify(TEST_NOTIFICATION_ID, notification)
            true
        }.getOrDefault(false)
    }

    fun buildSyncForegroundNotification(context: Context, statusText: String): Notification {
        ensureChannels(context)
        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            context,
            SYNC_NOTIFICATION_ID,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(context, CHANNEL_SYNC)
            .setSmallIcon(android.R.drawable.stat_notify_sync_noanim)
            .setContentTitle("LiteTalk 后台消息同步")
            .setContentText(statusText)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(pi)
            .build()
    }
}
