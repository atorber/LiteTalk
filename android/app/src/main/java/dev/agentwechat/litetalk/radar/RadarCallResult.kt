package dev.agentwechat.litetalk.radar

import dev.agentwechat.litetalk.i18n.tr
import org.json.JSONObject

/** 雷达加朋友与群聊目录共用的回执结果：成功值或失败短码。 */
internal sealed interface RadarCallResult<out T> {
    data class Ok<T>(val value: T) : RadarCallResult<T>
    data class Failure(val code: String) : RadarCallResult<Nothing>
}

/** 普通 action 的回执以 kind=error + error 短码表示失败；会话层错误同样落在这里。 */
internal fun radarReplyFailure(reply: JSONObject): RadarCallResult.Failure? {
    if (reply.optString("kind") != "error") return null
    val code = reply.optString("error").trim()
    return RadarCallResult.Failure(code.ifEmpty { "unknown_error" })
}

/** 把协议错误短码转为用户可读文案；未知短码原样附在后面，便于排查。 */
internal object RadarErrorText {
    fun message(code: String?): String {
        val raw = code?.trim().orEmpty()
        if (raw.isEmpty()) return tr("操作没有完成，请稍后重试。")
        return when (raw) {
            "cancelled", "invalid_state", "terminal", "disconnected" ->
                tr("连接已变化或已断开，请返回后重新连接。")
            "busy", "transport_unavailable" ->
                tr("服务暂时繁忙，请稍后重试。")
            "not_approved", "approval_required" ->
                tr("当前连接未获准执行此操作。")
            "invalid_page", "malformed_reply", "unexpected_kind", "invalid_request" ->
                tr("回执内容无法识别，请稍后重试。")
            else -> tr("操作没有完成：{0}", raw)
        }
    }
}
