package dev.agentwechat.litetalk.chat

/**
 * 1:1 会话「正在输入…」指示的节流与生命周期控制。
 *
 * 语义对齐网页端 `packages/client-ui/src/use-typing-indicator.ts`：
 * - 输入框内容变化时发一次 typing，[TYPING_REFRESH_INTERVAL_MS] 内不重复发；
 * - 最后一次输入 [TYPING_IDLE_STOP_MS] 后自动发 stop；
 * - 文本清空、消息发出、切换会话/账号、离开页面时停止（切换会话先停旧会话）；
 * - 仅个人号 1:1 会话可用（群聊、公众号、内置号不支持，见 [isTypingSupportedThread]）。
 *
 * 纯 Kotlin、无 Compose 依赖：时钟与定时器通过构造参数注入，便于在 instrumented
 * 测试里做确定性验证。发送是 best-effort：[send] 抛出的任何异常都被吞掉，
 * 绝不阻塞发消息。真正的派发由宿主（`InboxController`）完成。
 */
internal const val TYPING_REFRESH_INTERVAL_MS = 5_000L

/** 最后一次输入之后，超过这个时长仍未再输入就发 stop。 */
internal const val TYPING_IDLE_STOP_MS = 6_000L

/** 取消一个已排定的定时任务；任务已执行或不存在时静默返回。 */
internal fun interface Cancellable {
    fun cancel()
}

/**
 * 是否为支持「正在输入」的 1:1 个人会话。
 *
 * 与 Rust `session_ffi.rs` 里 `send_typing` 的判定逐条一致：
 * - `wechat_protocol::ordinary_identity`：非空、不超过 256 字节、不含控制字符与空白；
 * - 不等于自己；不含 `@`（群聊 / 企业微信 / 客服号）；不以 `gh_` 开头（公众号）；
 * - 不是内置号（`wechat_ext_compat::peer_identity::is_builtin_peer`，见 [BUILTIN_PEERS]）。
 */
internal fun isTypingSupportedThread(threadId: String?, ownAccount: String?): Boolean {
    if (threadId.isNullOrEmpty()) return false
    if (threadId.toByteArray(Charsets.UTF_8).size > MAX_TYPING_THREAD_ID_BYTES) return false
    if (threadId.any { it.isWhitespace() || it.isISOControl() }) return false
    if (ownAccount != null && threadId == ownAccount) return false
    if (threadId.contains('@')) return false
    if (threadId.startsWith("gh_")) return false
    return threadId !in BUILTIN_PEERS
}

private const val MAX_TYPING_THREAD_ID_BYTES = 256

/** `peer_identity.rs:4` `is_builtin_peer` 的完整清单（含会触发 `@` / `gh_` 规则的条目，保留以免两处漂移）。 */
private val BUILTIN_PEERS = setOf(
    "filehelper", "weixin", "weibo", "fmessage", "floatbottle", "medianote", "qmessage",
    "tmessage", "masssendapp", "newsapp", "blogapp", "qqmail", "qqsync", "lbsapp",
    "shakeapp", "brandsessionholder", "brandservicesessionholder",
    "appbrandcustomerservicemsg", "service_officialaccounts", "notifymessage",
    "notification_messages", "@placeholder_foldgroup", "@opencustomerservicemsg",
    "wa_app_kefu_message", "wxzhifu", "gh_22b87fa7cb3c", "gh_43f2581f6fd6",
    "gh_3dfda90e39d6", "gh_25d9ac85a4bc", "gh_579db1f2cf89",
)

/** 已发出 typing 且尚未发 stop 的目标。 */
private data class TypingTarget(val account: String, val threadID: String)

/**
 * 「正在输入」状态机。
 *
 * @param send 宿主注入的发送入口：`send(thread, active)`，`active = true` 发 typing、
 *   `false` 发 stop。实现里的异常在这里被吞掉。
 * @param now 时钟（毫秒），默认 [System.currentTimeMillis]。
 * @param schedule 定时器：`schedule(delayMs, task)` 返回 [Cancellable]；宿主可注入
 *   Handler / 协程，测试注入假时钟。
 */
internal class TypingIndicatorController(
    private val send: (thread: String, active: Boolean) -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
    private val schedule: (Long, () -> Unit) -> Cancellable = ::defaultSchedule,
) {
    private var account: String = ""
    private var threadId: String? = null
    private var ownAccount: String? = null
    private var enabled: Boolean = false

    private var activeTarget: TypingTarget? = null
    private var lastSentAt = 0L
    private var idleTask: Cancellable? = null

    /** 会话、账号或可用性变化时调用。已有 typing 目标不再合法（会话/账号变了、被禁用、会话不受支持）就先停止它。 */
    fun updateContext(account: String, threadId: String?, ownAccount: String?, enabled: Boolean) {
        val previous = activeTarget
        this.account = account
        this.threadId = threadId
        this.ownAccount = ownAccount
        this.enabled = enabled
        if (previous == null) return
        val stillValid = enabled &&
            previous.account == account &&
            previous.threadID == threadId &&
            isTypingSupportedThread(threadId, ownAccount)
        if (!stillValid) stop()
    }

    /**
     * 输入框内容变化：空白文本 → stop；会话不可用 → stop 并返回；
     * 否则重置空闲停止定时器，并在节流窗口外（或目标变了）发送 typing。
     * 目标变化时先给旧目标发 stop，再给新目标发 typing。
     */
    fun onDraftInput(text: String) {
        val targetAccount = account
        val targetThread = threadId
        if (!enabled || targetAccount.isBlank() || !isTypingSupportedThread(targetThread, ownAccount)) {
            if (activeTarget != null) stop()
            return
        }
        if (text.isBlank()) {
            stop()
            return
        }
        armIdleTimer()
        val at = now()
        val current = activeTarget
        val sameTarget = current != null && current.account == targetAccount && current.threadID == targetThread
        if (!sameTarget || at - lastSentAt >= TYPING_REFRESH_INTERVAL_MS) {
            if (current != null && !sameTarget) sendBestEffort(current.threadID, active = false)
            activeTarget = TypingTarget(targetAccount, targetThread!!)
            lastSentAt = at
            sendBestEffort(targetThread!!, active = true)
        }
    }

    /**
     * 消息发出后停止指示。[sentText] 为 true（发出的是文本）时不再发 stop 帧，
     * 由服务端按消息推断；为 false（例如发出的是媒体/语音）时补发 stop。
     */
    fun onMessageSent(sentText: Boolean) {
        clearIdleTimer()
        val target = activeTarget
        activeTarget = null
        lastSentAt = 0L
        if (target != null && !sentText) sendBestEffort(target.threadID, active = false)
    }

    /** 停止当前目标的指示（离开页面、输入框关闭等）。 */
    fun stop() {
        clearIdleTimer()
        val target = activeTarget
        activeTarget = null
        lastSentAt = 0L
        if (target != null) sendBestEffort(target.threadID, active = false)
    }

    /** 释放定时器并停止；之后 [onDraftInput] 仍可重新开始（与网页端 dispose = stop 一致）。 */
    fun dispose() = stop()

    private fun armIdleTimer() {
        clearIdleTimer()
        idleTask = schedule(TYPING_IDLE_STOP_MS) {
            idleTask = null
            stop()
        }
    }

    private fun clearIdleTimer() {
        idleTask?.cancel()
        idleTask = null
    }

    private fun sendBestEffort(thread: String, active: Boolean) {
        try {
            send(thread, active)
        } catch (_: Exception) {
            // best-effort：指示失败绝不影响发消息。
        }
    }
}

/** 默认定时器：守护线程 [java.util.Timer]，不依赖 Android Looper。 */
private fun defaultSchedule(delayMs: Long, task: () -> Unit): Cancellable {
    val timer = java.util.Timer("typing-indicator", true)
    timer.schedule(object : java.util.TimerTask() {
        override fun run() = task()
    }, delayMs)
    return Cancellable { timer.cancel() }
}
