package dev.agentwechat.litetalk.notifications

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 用户主动开启的后台保活前台服务（Android `dataSync` 前台服务）：
 * - 仅在用户在「设置 -> 通知与后台」中明确开启时启动；
 * - 周期性触发被动推送心跳回调（桥接 `xm_session_take_push_events` / `enter_passive_push_ex`）；
 * - 退出账号或关闭开关时立即停止，不残留后台进程。
 */
internal class LiteTalkSyncService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var heartbeatJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        val notification = NotificationCenter.buildSyncForegroundNotification(
            this,
            "正在保持微信消息接收通道在线",
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NotificationCenter.SYNC_NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            startForeground(NotificationCenter.SYNC_NOTIFICATION_ID, notification)
        }
        startHeartbeat()
        return START_STICKY
    }

    private fun startHeartbeat() {
        heartbeatJob?.cancel()
        heartbeatJob = serviceScope.launch {
            while (isActive) {
                runCatching { onPassivePushTick?.invoke() }
                delay(15_000L)
            }
        }
    }

    override fun onDestroy() {
        heartbeatJob?.cancel()
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val ACTION_STOP = "dev.agentwechat.litetalk.action.STOP_SYNC_SERVICE"

        @Volatile
        var onPassivePushTick: (() -> Unit)? = null

        fun start(context: Context) {
            val intent = Intent(context, LiteTalkSyncService::class.java)
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }
        }

        fun stop(context: Context) {
            runCatching {
                context.stopService(Intent(context, LiteTalkSyncService::class.java))
            }
        }
    }
}
