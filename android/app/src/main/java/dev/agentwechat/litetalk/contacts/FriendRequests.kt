package dev.agentwechat.litetalk.contacts

import dev.agentwechat.litetalk.chat.ChatRequests
import org.json.JSONArray
import org.json.JSONObject
import dev.agentwechat.litetalk.i18n.tr

/** 好友申请隐私选项；Rust friends::Privacy 的字段是 snake_case。 */
internal data class FriendPrivacy(
    val chatsOnly: Boolean = false,
    val hideMyPosts: Boolean = false,
    val hideTheirPosts: Boolean = false,
) {
    val isNone: Boolean get() = !chatsOnly && !hideMyPosts && !hideTheirPosts

    fun toJson(): JSONObject = JSONObject()
        .put("chats_only", chatsOnly)
        .put("hide_my_posts", hideMyPosts)
        .put("hide_their_posts", hideTheirPosts)
}

/** discover_friend 的一个候选（rich 搜索最多 16 个）。只有带 reference 的候选才能申请。 */
internal data class FriendDiscoveryCandidate(
    val peer: String,
    val reference: String?,
    val validForSeconds: Int,
    val nickname: String?,
    val alias: String?,
    val sex: Int,
    val region: String?,
    val signature: String?,
    val verifyInfo: String?,
    val popupInfoMsg: String?,
    val scene: Int,
    val isOpenIM: Boolean,
    val openIMAppId: String?,
) {
    val canRequest: Boolean get() = !reference.isNullOrBlank() && validForSeconds > 0

    /** 显示名：昵称，退回别名／账号。 */
    val displayName: String get() = nickname?.takeIf { it.isNotBlank() } ?: alias?.takeIf { it.isNotBlank() } ?: peer

    companion object {
        fun parse(value: JSONObject): FriendDiscoveryCandidate? {
            val peer = FriendRequests.text(value, "peer") ?: return null
            val reference = FriendRequests.text(value, "reference")
            return FriendDiscoveryCandidate(
                peer = peer,
                reference = reference,
                validForSeconds = value.optInt("validForSeconds"),
                nickname = FriendRequests.text(value, "nickname"),
                alias = FriendRequests.text(value, "alias"),
                sex = value.optInt("sex"),
                region = listOfNotNull(
                    FriendRequests.text(value, "province"),
                    FriendRequests.text(value, "city"),
                    FriendRequests.text(value, "country"),
                ).distinct().joinToString(" ").takeIf { it.isNotBlank() },
                signature = FriendRequests.text(value, "signature"),
                verifyInfo = FriendRequests.text(value, "verifyInfo"),
                popupInfoMsg = FriendRequests.text(value, "popupInfoMsg"),
                scene = value.optInt("scene"),
                isOpenIM = value.optBoolean("isOpenIM") || peer.endsWith("@openim"),
                openIMAppId = FriendRequests.text(value, "openIMAppId"),
            )
        }
    }
}

/** discover_friend 的回执；discovery 与 discovery.candidates 共享结构。 */
internal data class FriendDiscovery(val query: String, val candidates: List<FriendDiscoveryCandidate>)

/** 新朋友列表里的一条验证消息（friendRequests 同步页的投影，原样存在本机 SQLite）。 */
internal data class IncomingFriendRequest(val raw: JSONObject) {
    val peer: String get() = raw.optString("peer")
    val serverID: String get() = raw.optString("serverID")
    val timestamp: Long get() = raw.optLong("timestamp")
    val greeting: String get() = raw.optString("greeting")
    val incoming: Boolean get() = raw.optBoolean("incoming")
    val msgFromMe: Boolean get() = raw.optBoolean("msgFromMe")
    val eligible: Boolean get() = raw.optBoolean("eligible")
    val protectedPacket: String? get() = FriendRequests.text(raw, "protectedPacket")
    val opcode: Int get() = raw.optInt("opcode")
    val scene: Int get() = raw.optInt("scene")
    val nickname: String? get() = FriendRequests.text(raw, "nickname")
    val alias: String? get() = FriendRequests.text(raw, "alias")
    val sourceNickname: String? get() = FriendRequests.text(raw, "sourceNickname")
    val sourceUsername: String? get() = FriendRequests.text(raw, "sourceUsername")
    val chatroomUsername: String? get() = FriendRequests.text(raw, "chatroomUsername")
    val openIMAppId: String? get() = FriendRequests.text(raw, "openIMAppId")
    val corpName: String? get() = FriendRequests.text(raw, "corpName")
    val suspiciousWarning: String? get() = FriendRequests.text(raw, "suspiciousWarning")
    val verifyInfo: String? get() = FriendRequests.text(raw, "verifyInfo")

    val displayName: String get() = nickname?.takeIf { it.isNotBlank() } ?: alias?.takeIf { it.isNotBlank() } ?: peer

    /** 与 iOS IncomingFriendEvent.isWeCom 一致。 */
    val isWeCom: Boolean get() = peer.endsWith("@openim") || !openIMAppId.isNullOrBlank()

    /** 与 iOS isVerifyRequestFromMe 一致：opcode 6 表示对方主动，5/1/2 表示我方主动。 */
    val isVerifyRequestFromMe: Boolean
        get() = when (opcode) {
            6 -> !isMessageSentByMe
            5, 1, 2 -> isMessageSentByMe
            else -> !incoming
        }

    /** 与 iOS 一致：msgFromMe 缺失时退回 incoming 取反；Rust 投影总是写这个字段。 */
    val isMessageSentByMe: Boolean
        get() = if (raw.has("msgFromMe") && !raw.isNull("msgFromMe")) raw.optBoolean("msgFromMe") else !incoming

    val effectiveIncoming: Boolean get() = !isVerifyRequestFromMe

    val actionable: Boolean get() = eligible && !protectedPacket.isNullOrBlank()

    /** 来源说明（iOS FriendRequests.swift sourceDescription 的中文文案）。 */
    val sourceDescription: String get() {
        val sceneText = when (scene) {
            3 -> tr("搜索微信号")
            6 -> tr("对方添加你为朋友")
            8, 14 -> tr("群聊") + (sourceNickname?.takeIf { it.isNotBlank() }?.let { "：$it" } ?: "")
            10, 11, 13 -> tr("手机通讯录")
            15 -> tr("搜索手机号")
            17 -> tr("名片分享") + (sourceNickname?.takeIf { it.isNotBlank() }?.let { "：$it" } ?: "")
            18 -> tr("附近的人")
            25 -> tr("漂流瓶")
            30 -> tr("扫一扫")
            else -> tr("其他来源")
        }
        return if (effectiveIncoming) tr("对方 · {0}", sceneText) else sceneText
    }

    companion object {
        fun parse(value: JSONObject): IncomingFriendRequest = IncomingFriendRequest(value)
    }
}

internal enum class FriendRequestOutcome(val wire: String, val blocks: Boolean, private val rawTitle: String) {
    SUBMITTING("submitting", true, "申请结果待确认"),
    ACCEPTED("accepted", true, "微信已接受申请，等待对方处理"),
    ADDED("added", true, "微信已确认添加，联系人资料以通讯录同步为准。"),
    REJECTED("rejected", false, "微信未接受申请"),
    DECLINED("declined", false, "已拒绝好友申请"),
    NOT_SUBMITTED("not_submitted", false, "申请未提交"),
    NEEDS_REVIEW("needs_review", true, "申请结果待确认"),
    ;

    val title: String get() = tr(rawTitle)

    companion object {
        fun fromWire(kind: String): FriendRequestOutcome? = when (kind) {
            "friend_request_accepted" -> ACCEPTED
            "friend_request_added", "added" -> ADDED
            "accepted" -> ACCEPTED
            "rejected" -> REJECTED
            "declined" -> DECLINED
            "not_submitted" -> NOT_SUBMITTED
            "needs_review" -> NEEDS_REVIEW
            else -> null
        }
    }
}

/** 一次好友/验证操作的回执；error 是 approval_required 等协议错误。 */
internal data class FriendRequestReply(
    val outcome: FriendRequestOutcome,
    val error: String? = null,
) {
    val approvalRequired: Boolean get() = error == "approval_required" || outcome == FriendRequestOutcome.NEEDS_REVIEW
}

internal object FriendRequests {
    const val MAX_QUERY_BYTES = 512
    const val MAX_GREETING_BYTES = 4096
    const val MAX_REPLY_BYTES = 1024
    const val MAX_MEMBERS = 40
    const val MAX_NAME_BYTES = 512

    fun text(value: JSONObject, key: String): String? {
        val raw = value.opt(key) as? String ?: return null
        return raw.takeIf { it.isNotBlank() }
    }

    fun validQuery(value: String): Boolean {
        val bytes = value.toByteArray()
        if (bytes.size !in 1..MAX_QUERY_BYTES) return false
        val body = value.removePrefix("+")
        return body.isNotEmpty() && body.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '_' || it == '-' }
    }

    private val FORBIDDEN_CHARS: Set<Char> =
        setOf('\u061c', '\u200e', '\u200f') + ('\u202a'..'\u202e') + ('\u2066'..'\u2069')

    /** 与 Rust safe_text / iOS forbidden 一致：控制字符与双向控制符都不能进入验证消息或回复。 */
    fun forbiddenChar(value: Char): Boolean = value.isISOControl() || value in FORBIDDEN_CHARS

    fun greetingProblem(value: String): String? {
        if (value.toByteArray().size > MAX_GREETING_BYTES) return tr("验证消息最多 {0} 字节", MAX_GREETING_BYTES)
        if (value.any(::forbiddenChar)) return tr("验证消息不能包含控制字符")
        return null
    }

    /** Rust 先剔除控制字符再 trim；含控制字符的回复会被悄悄改写，因此这里直接拒绝。 */
    fun replyProblem(value: String): String? {
        if (value.any(::forbiddenChar)) return tr("回复不能包含控制字符")
        val trimmed = value.trim()
        if (trimmed.isEmpty()) return tr("回复内容不能为空")
        if (trimmed.toByteArray().size > MAX_REPLY_BYTES) return tr("回复最多 {0} 字节", MAX_REPLY_BYTES)
        return null
    }

    fun discover(query: String): JSONObject = JSONObject()
        .put("action", "discover_friend")
        .put("query", query)

    fun sendFriendRequest(
        account: String,
        peer: String,
        reference: String,
        operation: String,
        greeting: String,
        privacy: FriendPrivacy? = null,
    ): JSONObject {
        val intent = JSONObject()
            .put("account", account)
            .put("peer", peer)
            .put("reference", reference)
            .put("operation", operation)
            .put("greeting", greeting)
        if (privacy != null && !privacy.isNone) intent.put("privacy", privacy.toJson())
        return JSONObject().put("action", "send_friend_request").put("intent", intent)
    }

    fun acceptIncoming(
        account: String,
        peer: String,
        serverID: String,
        operation: String,
        packet: String,
        privacy: FriendPrivacy? = null,
    ): JSONObject {
        val intent = JSONObject()
            .put("account", account)
            .put("peer", peer)
            .put("server_id", serverID)
            .put("operation", operation)
            .put("packet", packet)
        if (privacy != null && !privacy.isNone) intent.put("privacy", privacy.toJson())
        return JSONObject().put("action", "accept_incoming_friend").put("intent", intent)
    }

    fun rejectIncoming(
        account: String,
        peer: String,
        serverID: String,
        operation: String,
        packet: String,
    ): JSONObject = JSONObject()
        .put("action", "reject_incoming_friend")
        .put(
            "intent",
            JSONObject()
                .put("account", account)
                .put("peer", peer)
                .put("server_id", serverID)
                .put("operation", operation)
                .put("packet", packet),
        )

    fun replyIncoming(
        account: String,
        peer: String,
        serverID: String,
        operation: String,
        packet: String,
        replyText: String,
    ): JSONObject = JSONObject()
        .put("action", "reply_incoming_friend")
        .put(
            "intent",
            JSONObject()
                .put("account", account)
                .put("peer", peer)
                .put("server_id", serverID)
                .put("operation", operation)
                .put("packet", packet)
                .put("reply_text", replyText),
        )

    /** 建群：members 已按 iOS 约定升序；name 为空就不写。 */
    fun createChatroom(account: String, operation: String, members: List<String>, name: String? = null): JSONObject {
        val intent = JSONObject()
            .put("account", account)
            .put("operation", operation)
            .put("members", JSONArray(members))
        if (name != null) intent.put("name", name)
        return JSONObject().put("action", "create_chatroom").put("intent", intent)
    }

    fun newOperation(): String = ChatRequests.newOperation()

    fun parseDiscovery(reply: JSONObject): FriendDiscovery? {
        if (reply.optString("kind") != "discovery") return null
        val value = reply.optJSONObject("discovery") ?: return null
        val primary = FriendDiscoveryCandidate.parse(value) ?: return null
        val array = value.optJSONArray("candidates")
        val candidates = if (array != null) {
            buildList {
                for (index in 0 until array.length()) {
                    array.optJSONObject(index)?.let(FriendDiscoveryCandidate::parse)?.let { add(it) }
                }
            }.ifEmpty { listOf(primary) }
        } else listOf(primary)
        return FriendDiscovery(value.optString("query"), candidates)
    }

    /** 好友申请相关写请求的回执：kind 直接是 outcome kind，或 error=approval_required。 */
    fun parseOutcome(reply: JSONObject): FriendRequestReply? {
        val kind = reply.optString("kind")
        if (kind == "error") {
            val error = reply.optString("error")
            if (error == "approval_required") return FriendRequestReply(FriendRequestOutcome.NEEDS_REVIEW, error)
            return null
        }
        val outcome = FriendRequestOutcome.fromWire(kind) ?: return null
        return FriendRequestReply(outcome)
    }

    fun errorText(reply: JSONObject): String {
        val kind = reply.optString("kind")
        val error = reply.optString("error")
        return when {
            kind == "error" && error == "approval_required" -> tr("需要重新验证身份；结果待确认。")
            kind == "error" && error.isNotBlank() -> tr("请求未完成：{0}", error)
            else -> tr("服务端返回了无法识别的结果。")
        }
    }
}

/** 群创建回执（group_creation.groupCreation）。 */
internal data class GroupCreationResult(
    val operation: String,
    val status: String,
    val approvalRequired: Boolean,
    val roomID: String? = null,
    val name: String? = null,
    val reportedMembers: Int? = null,
) {
    val created: Boolean get() = status == "created"
    val rejected: Boolean get() = status == "rejected"
    val needsReview: Boolean get() = status == "needs_review"
    val notSubmitted: Boolean get() = status == "not_submitted"
}

internal object GroupCreation {
    fun parse(reply: JSONObject): GroupCreationResult? {
        if (reply.optString("kind") != "group_creation") return null
        val value = reply.optJSONObject("groupCreation") ?: return null
        val status = value.optString("status")
        if (status !in setOf("created", "rejected", "needs_review", "not_submitted")) return null
        return GroupCreationResult(
            operation = value.optString("operation"),
            status = status,
            approvalRequired = value.optBoolean("approvalRequired"),
            roomID = FriendRequests.text(value, "roomID"),
            name = FriendRequests.text(value, "name"),
            reportedMembers = if (value.has("reportedMembers")) value.optInt("reportedMembers") else null,
        )
    }

    fun validRoom(value: String?): Boolean {
        if (value.isNullOrBlank()) return false
        if (value.length !in 1..256) return false
        if (!value.endsWith("@chatroom")) return false
        val prefix = value.removeSuffix("@chatroom")
        return prefix.isNotEmpty() && !prefix.contains('@') && !value.any { it.isISOControl() }
    }

    fun nameProblem(value: String): String? {
        if (value.toByteArray().size > FriendRequests.MAX_NAME_BYTES) return tr("群聊名称最多 512 字节")
        if (value.trim() != value) return tr("群聊名称首尾不能有空白")
        if (value.isEmpty()) return tr("群聊名称不能为空")
        if (value.any { it.isISOControl() || it in GROUP_FORBIDDEN_CHARS }) return tr("群聊名称不能包含控制字符")
        return null
    }

    /** 与 Rust group_creation::valid_display 一致：双向控制符同样不能进群名。 */
    private val GROUP_FORBIDDEN_CHARS: Set<Char> = (('\u202a'..'\u202e') + ('\u2066'..'\u2069')).toSet()

    fun statusLabel(result: GroupCreationResult): String = when {
        result.created -> tr("群聊已创建") + (result.roomID?.let { "：$it" } ?: "")
        result.rejected -> tr("建群未被接受")
        // Rust 在需要重新验证身份时会同时给出 not_submitted 与 approvalRequired。
        result.approvalRequired -> tr("建群需要重新验证身份；结果待确认")
        result.notSubmitted -> tr("建群未提交")
        else -> tr("建群结果待确认，请核对后再试")
    }
}
