package dev.agentwechat.litetalk.notify

import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.PowerManager
import android.os.IBinder
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * 后台收信的前台服务。它不持有协议会话，只让进程保持前台服务状态并显示常驻通知；
 * 真正的同步循环仍由工作区的 InboxController 持有，并在 [running] 为 true 时保持运行。
 * 由界面在可见时启动（系统只允许从前台启动前台服务）。停止入口：常驻通知上的「停止接收」。
 */
internal class ReceiveService : Service() {
    companion object {
        const val ACTION_STOP = "dev.agentwechat.litetalk.STOP_RECEIVE"
        const val EXTRA_ACCOUNT = "account"
        private const val STATUS_NOTIFICATION = 7_000
        private const val WAKE_TAG = "LiteTalk:receive"

        /** 服务是否在运行；工作区据此决定离开界面后是否继续同步。 */
        var running by mutableStateOf(false)
            private set

        /** 用户在常驻通知上点了「停止接收」：回到界面之前不再自动重启服务。 */
        var stoppedByUser by mutableStateOf(false)
            private set

        /** 已请求启动、服务还没接手；避免重复排入启动命令。 */
        private var pending = false

        fun resumeStopped() {
            stoppedByUser = false
        }

        fun start(context: Context, account: String) {
            if (running || pending) return
            pending = true
            try {
                context.startForegroundService(
                    Intent(context, ReceiveService::class.java).putExtra(EXTRA_ACCOUNT, account),
                )
            } catch (_: Exception) {
                pending = false
                // 系统拒绝（例如界面已不在可启动窗口内）：保持普通前后台行为。
            }
        }

        fun stop(context: Context) {
            if (!running) return
            context.stopService(Intent(context, ReceiveService::class.java))
        }
    }

    /**
     * 每次启动都先补上常驻通知（系统要求 startForegroundService 之后 5 秒内调用 startForeground，
     * 即使这一条就是「停止接收」），再处理停止动作。
     */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val account = intent?.getStringExtra(EXTRA_ACCOUNT).orEmpty()
        val stop = PendingIntent.getService(
            this,
            0,
            Intent(this, ReceiveService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = MessageNotifier.statusNotification(this, account, stop)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(STATUS_NOTIFICATION, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(STATUS_NOTIFICATION, notification)
        }
        // 熄屏后轮询线程仍要能被调度：前台服务只保证进程优先级，不保证 CPU 不睡。
        if (wakeLock?.isHeld != true) {
            wakeLock = getSystemService(PowerManager::class.java)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_TAG)
                ?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
        }
        pending = false
        running = true
        if (intent?.action == ACTION_STOP) {
            stoppedByUser = true
            stopSelf()
        }
        // 进程被回收后不自动重启：会话已随界面控制器消失，重启只会留下空壳。
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        running = false
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        super.onDestroy()
    }

    override fun onTimeout(startId: Int) {
        // Android 15+ 的前台服务超时：按「停止接收」处理。
        stopSelf()
    }

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null
}
