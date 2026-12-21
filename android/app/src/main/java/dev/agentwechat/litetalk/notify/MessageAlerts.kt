package dev.agentwechat.litetalk.notify

import org.json.JSONObject
import dev.agentwechat.litetalk.i18n.tr

/** 一条消息的稳定键：消息 id 只在自己的会话里唯一。 */
internal data class AlertKey(val threadID: String, val id: String)

/** 不提醒的原因；线上写法与 iOS 的 MessageAlertSkip 相同。 */
internal enum class AlertSkip(val wire: String) {
    DISABLED("DISABLED"),
    BEFORE_FOREGROUND("OUTSIDE-WINDOW"),
    ALREADY_READ("READ"),
    MUTED("MUTED"),
    READING("VIEWING"),
    PENDING_MUTE("MUTE-PENDING"),
    UNAVAILABLE("UNAVAILABLE"),
}

internal sealed interface AlertDecision {
    data class Show(val key: AlertKey) : AlertDecision
    data class Skip(val reason: AlertSkip) : AlertDecision
}

/** 一条可参与提醒判断的入站消息。 */
internal data class AlertEntry(val key: AlertKey, val timestampMillis: Long)

/**
 * iOS MessageAlertPolicy 的逐行移植：只看已提交的行，自己不拥有会话、不取消息、不发通知。
 * 从新到旧检查，最新一条未读且未被屏蔽的入站消息决定结果。
 */
internal object MessageAlerts {

    /**
     * [entries] 顺序任意。[startMillis] 是本轮接收的开始时间：早于它 2 秒以前、且早于
     * [nowMillis] 120 秒以前的消息都不算「刚到」。
     */
    fun decide(
        entries: List<AlertEntry>,
        startMillis: Long,
        nowMillis: Long,
        unread: Set<AlertKey>,
        blocked: ((AlertKey) -> AlertSkip?)? = null,
    ): AlertDecision? {
        val notBefore = maxOf(startMillis - 2_000L, nowMillis - 120_000L)
        val notAfter = nowMillis + 10_000L
        var lastSkip: AlertSkip? = null
        var outsideWindow = false
        val ordered = entries.sortedWith(
            compareByDescending<AlertEntry> { it.timestampMillis }.thenByDescending { it.key.id },
        )
        for (entry in ordered) {
            if (entry.timestampMillis < notBefore || entry.timestampMillis > notAfter) {
                outsideWindow = true
                continue
            }
            if (entry.key !in unread) {
                if (lastSkip == null) lastSkip = AlertSkip.ALREADY_READ
                continue
            }
            val reason = blocked?.invoke(entry.key)
            if (reason == null) return AlertDecision.Show(entry.key)
            if (lastSkip == null) lastSkip = reason
        }
        val skip = lastSkip ?: if (outsideWindow) AlertSkip.BEFORE_FOREGROUND else null
        return skip?.let { AlertDecision.Skip(it) }
    }

    /**
     * sync 页里可以提醒的一行：本机发送、系统提示、拍一拍、通话记录与不计未读的行都不算。
     */
    fun candidate(row: JSONObject): AlertEntry? {
        if (row.optBoolean("outgoing", false)) return null
        if (row.has("systemNoticeType") || row.has("patNotice") || row.has("callHistory")) return null
        if (!row.optBoolean("countsAsUnread", true)) return null
        val thread = row.optString("threadID")
        val id = row.optString("id")
        if (thread.isEmpty() || id.isEmpty()) return null
        return AlertEntry(AlertKey(thread, id), row.optLong("timestamp") * 1000L)
    }

    /** 与 iOS deliverBackgroundMessageNotice 一致：会话有可用名称时写「发来一条新消息」。 */
    fun messageText(threadTitle: String?, threadID: String, appLabel: String): Pair<String, String> =
        if (!threadTitle.isNullOrBlank() && threadTitle != threadID) threadTitle to tr("发来一条新消息")
        else appLabel to tr("有一条新消息")
}
