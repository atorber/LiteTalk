package dev.agentwechat.litetalk.calls

import org.json.JSONObject
import java.util.UUID
import dev.agentwechat.litetalk.i18n.tr

internal enum class CallPhase(val wire: String) {
    CONNECTING("connecting"),
    RINGING("ringing"),
    READY("ready"),
    ENDING("ending"),
    ENDED("ended"),
    NOT_SUBMITTED("not_submitted"),
    PEER_BUSY("peer_busy"),
    PEER_DECLINED("peer_declined"),
    DECLINED("declined"),
    NO_ANSWER("no_answer"),
    RELAY_UNAVAILABLE("relay_unavailable"),
    UNCONFIRMED("unconfirmed"),
    ;

    /** Rust call_voice::Phase::terminal()：这些阶段不会再迁移。 */
    val terminal: Boolean
        get() = this in TERMINAL

    val title: String
        get() = when (this) {
            CONNECTING -> tr("正在连接语音…")
            RINGING -> tr("等待对方接听…")
            READY -> tr("语音已连接")
            ENDING -> tr("正在结束…")
            ENDED -> tr("通话已结束。")
            NOT_SUBMITTED -> tr("未向微信提交本次通话请求。")
            RELAY_UNAVAILABLE -> tr("语音连接失败，通话已结束。")
            PEER_BUSY -> tr("对方正忙。")
            PEER_DECLINED -> tr("对方已拒接。")
            DECLINED -> tr("已拒接。")
            NO_ANSWER -> tr("对方未接听。")
            UNCONFIRMED -> tr("通话结果未确认，不会自动重试。")
        }

    /** journal outcome：settled / unconfirmed / not_submitted 三态。 */
    val journalOutcome: String
        get() = when (this) {
            NOT_SUBMITTED -> "not_submitted"
            UNCONFIRMED -> "unconfirmed"
            else -> "settled"
        }

    companion object {
        private val TERMINAL =
            setOf(ENDED, NOT_SUBMITTED, RELAY_UNAVAILABLE, UNCONFIRMED, PEER_BUSY, PEER_DECLINED, DECLINED, NO_ANSWER)
        private val BY_WIRE = entries.associateBy(CallPhase::wire)

        fun of(wire: String): CallPhase? = BY_WIRE[wire]
    }
}

/** 结束回执（Rust 只发 cancel/exit/reject；end/requested 是本地合成值，只写 journal）。 */
internal data class CallTerminalReceipt(val action: String, val evidence: String) {
    val valid: Boolean
        get() = action != "end" || evidence == "requested"

    val title: String?
        get() = when (action to evidence) {
            "cancel" to "confirmed" -> tr("微信已确认取消呼叫。")
            "exit" to "confirmed" -> tr("微信已确认退出通话。")
            "reject" to "confirmed" -> tr("微信已确认拒接。")
            "cancel" to "not_submitted" -> tr("未向微信提交取消呼叫。")
            "exit" to "not_submitted" -> tr("未向微信提交退出通话。")
            "reject" to "not_submitted" -> tr("未向微信提交拒接。")
            "cancel" to "unconfirmed" -> tr("取消呼叫的结果未确认，不会自动重试。")
            "exit" to "unconfirmed" -> tr("退出通话的结果未确认，不会自动重试。")
            "reject" to "unconfirmed" -> tr("拒接结果未确认，不会自动重试。")
            else -> null
        }

    fun json(): JSONObject = JSONObject().put("action", action).put("evidence", evidence)

    companion object {
        /** 用户主动挂断时本地记录的合成回执，绝不来自网络。 */
        val END_REQUESTED = CallTerminalReceipt("end", "requested")

        private val ACTIONS = setOf("cancel", "exit", "reject")
        private val EVIDENCES = setOf("not_submitted", "unconfirmed", "confirmed")

        fun parse(value: JSONObject): CallTerminalReceipt? {
            val action = value.optString("action")
            val evidence = value.optString("evidence")
            if (action !in ACTIONS || evidence !in EVIDENCES) return null
            return CallTerminalReceipt(action, evidence)
        }
    }
}

/** decline_call 的回执（CallDeclineReceipt）。 */
internal data class CallDeclineReceipt(val account: String, val id: String, val caller: String, val outcome: String) {
    val title: String
        get() = when (outcome) {
            "declined" -> tr("微信已确认拒接。")
            "ended" -> tr("这通邀请已结束。")
            "not_submitted" -> tr("未向微信提交拒接。")
            "unconfirmed" -> tr("拒接结果未确认，不会自动重试。")
            else -> tr("拒接结果未确认，不会自动重试。")
        }

    val journalOutcome: String
        get() = when (outcome) {
            "not_submitted" -> "not_submitted"
            "unconfirmed" -> "unconfirmed"
            else -> "settled"
        }
}

/** voice_call 回执（初始 / 轮询共用同一形状）。 */
internal data class VoiceCallReceipt(
    val id: String,
    val phase: CallPhase,
    val diagnostic: String?,
    val invitationSummary: JSONObject?,
    val inviteResult: JSONObject?,
    val roster: JSONObject?,
    val terminalReceipt: CallTerminalReceipt?,
    val peerOutcome: CallPhase?,
)

internal object CallRequests {
    /** Rust valid_call_id：64 位小写十六进制。 */
    fun validCallId(id: String): Boolean =
        id.length == 64 && id.length == id.count { it == '0' || it in '1'..'9' || it in 'a'..'f' }

    /** 两个 UUID 拼成 64 位十六进制（与 iOS VoiceDialSelection.operationID 同效）。 */
    fun newCallId(): String =
        UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", "")

    fun dial(account: String, id: String, peer: String, confirmedPeer: String, createdAt: Long, video: Boolean): JSONObject =
        JSONObject()
            .put("action", "dial_voice_call")
            .put("account", account)
            .put("id", id)
            .put("peer", peer)
            .put("confirmed_peer", confirmedPeer)
            .put("created_at", createdAt)
            .put("video", video)

    fun answer(account: String, id: String, caller: String, video: Boolean): JSONObject =
        JSONObject()
            .put("action", "answer_call")
            .put("account", account)
            .put("id", id)
            .put("caller", caller)
            .put("video", video)

    fun decline(account: String, id: String, caller: String, video: Boolean): JSONObject =
        JSONObject()
            .put("action", "decline_call")
            .put("account", account)
            .put("id", id)
            .put("caller", caller)
            .put("video", video)

    fun state(id: String): JSONObject = JSONObject().put("action", "voice_call_state").put("id", id)

    fun end(id: String): JSONObject = JSONObject().put("action", "end_voice_call").put("id", id)

    fun joinConference(account: String, id: String, group: String, caller: String, video: Boolean): JSONObject =
        JSONObject()
            .put("action", "join_conference")
            .put("account", account)
            .put("id", id)
            .put("group", group)
            .put("caller", caller)
            .put("video", video)

    fun createConference(
        account: String,
        id: String,
        group: String,
        invitees: List<String>,
        createdAt: Long,
        video: Boolean,
    ): JSONObject =
        JSONObject()
            .put("action", "create_conference")
            .put("account", account)
            .put("id", id)
            .put("group", group)
            .put("invitees", org.json.JSONArray(invitees))
            .put("created_at", createdAt)
            .put("video", video)

    fun inviteMembers(
        account: String,
        id: String,
        callId: String,
        group: String,
        invitees: List<String>,
        createdAt: Long,
    ): JSONObject =
        JSONObject()
            .put("action", "invite_conference_members")
            .put("account", account)
            .put("id", id)
            .put("call_id", callId)
            .put("group", group)
            .put("invitees", org.json.JSONArray(invitees))
            .put("created_at", createdAt)

    fun voiceCall(reply: JSONObject?): VoiceCallReceipt? {
        if (reply == null) return null
        if (reply.optString("kind") != "voice_call") return null
        val body = reply.optJSONObject("voiceCall") ?: return null
        val id = body.optString("id")
        val phase = CallPhase.of(body.optString("phase")) ?: return null
        val diagnostic = body.optString("diagnostic").ifEmpty { null }
        val summary = body.optJSONObject("invitationSummary")
        val inviteResult = body.optJSONObject("inviteResult")
        val roster = body.optJSONObject("roster")
        val terminal = body.optJSONObject("terminalReceipt")?.let(CallTerminalReceipt::parse)
        val peerOutcome = body.optString("peerOutcome").ifEmpty { null }?.let(CallPhase::of)
        return VoiceCallReceipt(id, phase, diagnostic, summary, inviteResult, roster, terminal, peerOutcome)
    }

    fun declineReceipt(reply: JSONObject?): CallDeclineReceipt? {
        if (reply == null) return null
        if (reply.optString("kind") != "decline_call") return null
        val body = reply.optJSONObject("callDecline") ?: return null
        val account = body.optString("account")
        val id = body.optString("id")
        val caller = body.optString("caller")
        val outcome = body.optString("outcome")
        if (account.isEmpty() || id.isEmpty() || caller.isEmpty()) return null
        if (outcome !in setOf("declined", "ended", "not_submitted", "unconfirmed")) return null
        return CallDeclineReceipt(account, id, caller, outcome)
    }

    /** 错误回执的 error 字符串（busy / invalid_state 等）；非 error 回执返回 null。 */
    fun errorKind(reply: JSONObject?): String? =
        if (reply != null && reply.optString("kind") == "error") reply.optString("error").ifEmpty { null } else null

    /** invitationSummary（群邀请统计）→ 展示文案。 */
    fun invitationSummaryText(summary: JSONObject?): String? {
        if (summary == null) return null
        if (summary.optBoolean("verificationRequired")) return tr("微信要求验证，本机不会自动重试。")
        val submitted = summary.optInt("submitted", 0)
        val rejected = summary.optInt("rejected", 0)
        val unknown = summary.optInt("unknown", 0)
        val parts = buildList {
            add(tr("已受理 {0}", submitted))
            if (rejected > 0) add(tr("未受理 {0}", rejected))
            if (unknown > 0) add(tr("未确认 {0}", unknown))
        }
        return parts.joinToString(" · ")
    }

    /** inviteResult（单次邀请回执）→ 展示文案。 */
    fun inviteResultText(result: JSONObject?): String? {
        if (result == null) return null
        return when (result.optString("status")) {
            "reported" -> invitationSummaryText(result.optJSONObject("summary"))?.let { tr("邀请结果：{0}", it) }
            "not_submitted" -> tr("邀请未提交，群成员或通话状态已变化。")
            "unconfirmed" -> tr("邀请结果未确认，本次通话不会再次发送邀请。")
            else -> null
        }
    }
}