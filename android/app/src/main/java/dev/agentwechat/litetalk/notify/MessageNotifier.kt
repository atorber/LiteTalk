package dev.agentwechat.litetalk.notify

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import dev.agentwechat.litetalk.MainActivity
import dev.agentwechat.litetalk.i18n.tr

/**
 * 通知渠道与投递。提不提醒由 [MessageAlerts] 与界面可见性决定，这里只负责系统能力、
 * 渠道与点击跳转；通知文案从不带消息正文。
 */
internal object MessageNotifier {
    const val CHANNEL_MESSAGES = "messages"
    const val CHANNEL_MOMENTS = "moments"
    const val CHANNEL_STATUS = "receive_status"
    /** 点击通知时带给 [MainActivity] 的会话 id。 */
    const val EXTRA_THREAD = "dev.agentwechat.litetalk.THREAD"
    private const val MOMENTS_NOTIFICATION = 7_001
    private const val FIRST_THREAD_NOTIFICATION = 10_000
    private const val MAX_TRACKED_THREADS = 512

    private val threadNotifications = HashMap<String, Int>()

    fun ensureChannels(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_MESSAGES, tr("新消息"), NotificationManager.IMPORTANCE_HIGH).apply {
                enableVibration(true)
                setSound(android.provider.Settings.System.DEFAULT_NOTIFICATION_URI, null)
            },
        )
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_MOMENTS, tr("朋友圈互动"), NotificationManager.IMPORTANCE_DEFAULT),
        )
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_STATUS, tr("后台收信状态"), NotificationManager.IMPORTANCE_LOW).apply {
                setShowBadge(false)
            },
        )
    }

    /** 系统与应用两层都已允许发通知。 */
    fun allowed(context: Context): Boolean =
        NotificationManagerCompat.from(context).areNotificationsEnabled() &&
            (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED)

    /** 每个会话一条通知，新消息覆盖旧的；返回是否已投递。 */
    fun notifyMessage(context: Context, threadID: String, title: String, body: String): Boolean {
        if (!allowed(context)) return false
        ensureChannels(context)
        val id = threadNotifications.getOrPut(threadID) {
            if (threadNotifications.size >= MAX_TRACKED_THREADS) return false
            FIRST_THREAD_NOTIFICATION + threadNotifications.size
        }
        val notification = build(context, CHANNEL_MESSAGES, title, body, NotificationCompat.PRIORITY_HIGH, threadID)
        return post(context, id, notification)
    }

    /** 朋友圈互动：同一时间只保留一条，新的替换旧的（与 iOS 的固定标识一致）。 */
    fun notifyMoments(context: Context, title: String, body: String): Boolean {
        if (!allowed(context)) return false
        ensureChannels(context)
        val notification = build(context, CHANNEL_MOMENTS, title, body, NotificationCompat.PRIORITY_DEFAULT, null)
        return post(context, MOMENTS_NOTIFICATION, notification)
    }

    fun cancelMessage(context: Context, threadID: String) {
        val id = threadNotifications.remove(threadID) ?: return
        NotificationManagerCompat.from(context).cancel(id)
    }

    /** 常驻的「正在接收」通知，供前台服务使用。 */
    fun statusNotification(context: Context, account: String, stopIntent: PendingIntent): Notification {
        ensureChannels(context)
        val open = openApp(context, null, 0)
        return NotificationCompat.Builder(context, CHANNEL_STATUS)
            .setSmallIcon(android.R.drawable.ic_dialog_email)
            .setContentTitle(tr("正在接收消息"))
            .setContentText(account + tr(" · 点按打开；停止后将不再后台收信"))
            .setContentIntent(open)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(0, tr("停止接收"), stopIntent)
            .build()
    }

    private fun build(
        context: Context,
        channel: String,
        title: String,
        body: String,
        priority: Int,
        threadID: String?,
    ): Notification = NotificationCompat.Builder(context, channel)
        .setSmallIcon(android.R.drawable.ic_dialog_email)
        .setContentTitle(title)
        .setContentText(body)
        .setContentIntent(openApp(context, threadID, if (threadID != null) 1 else 2))
        .setAutoCancel(true)
        .setPriority(priority)
        .setCategory(NotificationCompat.CATEGORY_MESSAGE)
        .setDefaults(NotificationCompat.DEFAULT_SOUND or NotificationCompat.DEFAULT_VIBRATE)
        .build()

    private fun openApp(context: Context, threadID: String?, request: Int): PendingIntent? =
        PendingIntent.getActivity(
            context,
            request,
            Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                threadID?.let { putExtra(EXTRA_THREAD, it) }
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    private fun post(context: Context, id: Int, notification: Notification): Boolean = try {
        NotificationManagerCompat.from(context).notify(id, notification)
        true
    } catch (_: SecurityException) {
        false
    }
}
