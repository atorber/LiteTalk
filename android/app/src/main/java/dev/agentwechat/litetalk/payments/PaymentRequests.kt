package dev.agentwechat.litetalk.payments

import org.json.JSONArray
import org.json.JSONObject
import dev.agentwechat.litetalk.i18n.tr

/**
 * 支付卡片的安全投影（Rust 的 `message_projection::payment_card`）与三类支付 RPC 的
 * 请求构造/回执解析。
 *
 * 只有 Rust 投影出来的 `applicationMessage.paymentCard` 与 `paymentKey` 会被使用；
 * 本文件从不解析消息 XML、也不构造任何支付标识。
 */
internal object Payments {
    /** `rust/crates/protocol-bridge/src/pictures.rs` 的 MAX_PACKET。 */
    const val MAX_PACKET_BYTES = 24 * 1024

    private val KEY = Regex("[0-9a-f]{64}")

    fun validKey(value: String?): Boolean = value != null && KEY.matches(value)

    /** 标准 base64 的 `protectedPacket`，解码后 1..MAX_PACKET_BYTES。 */
    fun packetProblem(value: String?): String? {
        if (value.isNullOrEmpty()) return tr("这条消息没有随行原始报文，暂无法查询或操作。")
        val bytes = runCatching { android.util.Base64.decode(value, android.util.Base64.DEFAULT) }.getOrNull()
            ?: return tr("原始报文格式无效，暂无法查询或操作。")
        if (bytes.isEmpty() || bytes.size > MAX_PACKET_BYTES) return tr("原始报文长度超出可处理范围。")
        if (android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP) != value.trim()) {
            return tr("原始报文不是标准 base64，暂无法查询或操作。")
        }
        return null
    }
}

/** 一条支付消息可用于发起查询的字段；缺字段时界面只读展示已有摘要。 */
internal data class PaymentTarget(
    val messageID: String,
    val threadID: String,
    val kind: String,
    val key: String?,
    val role: String?,
    val amountText: String?,
    val title: String?,
    val subtitle: String?,
    val initialStatus: Int,
    val direction: String?,
    val payerCount: Int,
    val beginTime: Long?,
    val invalidTime: Long?,
    val packet: String?,
    val exclusiveReceiver: String?,
) {
    val isTransfer: Boolean get() = kind == "transfer"
    val isGroupAA: Boolean get() = kind == "groupAA"
    val isRedPacket: Boolean get() = kind == "redPacket"

    val outgoing: Boolean get() = direction == "sent"

    companion object {
        fun parse(payload: JSONObject): PaymentTarget? {
            val app = payload.optJSONObject("applicationMessage") ?: return null
            val card = app.optJSONObject("paymentCard") ?: return null
            val id = (payload.opt("id") as? String)?.takeIf { it.isNotEmpty() } ?: return null
            val thread = (payload.opt("threadID") as? String)?.takeIf { it.isNotEmpty() } ?: return null
            return PaymentTarget(
                messageID = id,
                threadID = thread,
                kind = card.string("kind") ?: "unknown",
                key = app.string("paymentKey")?.takeIf(Payments::validKey),
                role = app.string("paymentRole"),
                amountText = card.string("amountText"),
                title = card.string("title"),
                subtitle = card.string("subtitle"),
                initialStatus = card.number("initialStatus")?.toInt() ?: 0,
                direction = card.string("transferDirection"),
                payerCount = card.number("payerCount")?.toInt() ?: 0,
                beginTime = card.positive("beginTime"),
                invalidTime = card.positive("invalidTime"),
                packet = card.string("protectedPacket"),
                exclusiveReceiver = card.string("exclusiveReceiver"),
            )
        }
    }
}

/** 转账服务回执（`wechat-ext-payments` 的 `paymentReply`）。 */
internal class PaymentServiceReply(
    val retcode: Int?,
    val retmsg: String?,
    val transStatus: Int?,
    val paySubType: Int?,
    val statusDesc: String?,
    val fee: Long?,
    val payerName: String?,
    val receiverName: String?,
    val payTime: String?,
    val modifyTime: String?,
) {
    companion object {
        fun parse(value: JSONObject): PaymentServiceReply = PaymentServiceReply(
            retcode = value.flexInt("retcode"),
            retmsg = value.flexString("retmsg"),
            transStatus = value.flexInt("trans_status"),
            paySubType = value.flexInt("pay_sub_type"),
            statusDesc = value.flexString("status_desc"),
            fee = value.flexLong("fee"),
            payerName = value.flexString("payer_name"),
            receiverName = value.flexString("receiver_name"),
            payTime = value.flexString("pay_time"),
            modifyTime = value.flexString("modify_time"),
        )
    }
}

/** 红包领取记录（`redPacketReply.records[]`）。 */
internal class RedPacketClaim(
    val username: String?,
    val id: String?,
    val name: String?,
    val time: String?,
    val amount: Long?,
    val gameTips: String?,
)

internal data class RedPacketPage(val offset: Int, val beforeTimestamp: String)

/** 红包回执（`redPacketReply`），字段全部可选，按 `outcome` 解释。 */
internal data class RedPacketReply(
    val outcome: String,
    val sender: String?,
    val senderID: String?,
    val wishing: String?,
    val status: String?,
    val extraMessage: String?,
    val receiveStatus: Int?,
    val hbStatus: Int?,
    val showDetail: Boolean,
    val canViewDetail: Boolean,
    val isSender: Boolean,
    val headTitle: String?,
    val changeWording: String?,
    val amount: Long?,
    val received: Int?,
    val total: Int?,
    val receivedAmount: Long?,
    val totalAmount: Long?,
    val records: List<RedPacketClaim>,
    val page: RedPacketPage?,
) {
    companion object {
        private val OUTCOMES = setOf(
            "available", "unavailable", "opened", "settled", "detail", "refused",
            "realName", "intercepted", "phone", "notSubmitted", "unknown",
        )

        fun parse(value: JSONObject): RedPacketReply {
            val outcome = value.string("outcome")
            require(outcome != null && outcome in OUTCOMES) { tr("红包回执缺少可识别的结果。") }
            val records = (0 until (value.optJSONArray("records")?.length() ?: 0)).mapNotNull { index ->
                value.optJSONArray("records")?.optJSONObject(index)?.let { row ->
                    RedPacketClaim(
                        username = row.string("username"),
                        id = row.string("id"),
                        name = row.string("name"),
                        time = row.string("time"),
                        amount = row.number("amount")?.toLong(),
                        gameTips = row.string("gameTips"),
                    )
                }
            }
            val page = value.optJSONObject("page")?.let {
                val offset = it.number("offset")?.toInt() ?: return@let null
                val before = it.string("beforeTimestamp") ?: return@let null
                if (offset <= 0 || before.isEmpty()) null else RedPacketPage(offset, before)
            }
            return RedPacketReply(
                outcome = outcome,
                sender = value.string("sender"),
                senderID = value.string("senderID"),
                wishing = value.string("wishing"),
                status = value.string("status"),
                extraMessage = value.string("extraMessage"),
                receiveStatus = value.number("receiveStatus")?.toInt(),
                hbStatus = value.number("hbStatus")?.toInt(),
                showDetail = value.optBoolean("showDetail"),
                canViewDetail = value.optBoolean("canViewDetail"),
                isSender = value.optBoolean("isSender"),
                headTitle = value.string("headTitle"),
                changeWording = value.string("changeWording"),
                amount = value.number("amount")?.toLong(),
                received = value.number("received")?.toInt(),
                total = value.number("total")?.toInt(),
                receivedAmount = value.number("receivedAmount")?.toLong(),
                totalAmount = value.number("totalAmount")?.toLong(),
                records = records,
                page = page,
            )
        }
    }
}

internal class GroupAaPayer(
    val payerUsername: String,
    val totalPayAmount: Long,
    val refundAmount: Long,
    val payState: Int,
    val payReason: String,
    val solitaireContent: String,
)

/** 群收款详情（`mobileFeature.groupAaDetail`）。 */
internal class GroupAaDetail(
    val retcode: Int,
    val retmsg: String,
    val billNo: String,
    val title: String,
    val aaType: Int,
    val launcherUsername: String,
    val launcherRealName: String,
    val planAmount: Long,
    val planNum: Int,
    val paidAmount: Long,
    val paidNum: Int,
    val state: Int,
    val overtimeDays: Int,
    val isLauncher: Int,
    val role: Int,
    val roleState: Int,
    val roleTotalAmount: Long,
    val roleFinishAmount: Long,
    val roleRefundAmount: Long,
    val outTradeNo: String,
    val payers: List<GroupAaPayer>,
    val paymentKey: String?,
) {
    companion object {
        fun parse(value: JSONObject): GroupAaDetail {
            val payers = (0 until (value.optJSONArray("payers")?.length() ?: 0)).mapNotNull { index ->
                value.optJSONArray("payers")?.optJSONObject(index)?.let { row ->
                    GroupAaPayer(
                        payerUsername = row.string("payerUsername") ?: "",
                        totalPayAmount = row.number("totalPayAmount")?.toLong() ?: 0L,
                        refundAmount = row.number("refundAmount")?.toLong() ?: 0L,
                        payState = row.number("payState")?.toInt() ?: 0,
                        payReason = row.string("payReason") ?: "",
                        solitaireContent = row.string("solitaireContent") ?: "",
                    )
                }
            }
            return GroupAaDetail(
                retcode = value.number("retcode")?.toInt() ?: 0,
                retmsg = value.string("retmsg") ?: "",
                billNo = value.string("billNo") ?: "",
                title = value.string("title") ?: "",
                aaType = value.number("aaType")?.toInt() ?: 0,
                launcherUsername = value.string("launcherUsername") ?: "",
                launcherRealName = value.string("launcherRealName") ?: "",
                planAmount = value.number("planAmount")?.toLong() ?: 0L,
                planNum = value.number("planNum")?.toInt() ?: 0,
                paidAmount = value.number("paidAmount")?.toLong() ?: 0L,
                paidNum = value.number("paidNum")?.toInt() ?: 0,
                state = value.number("state")?.toInt() ?: 0,
                overtimeDays = value.number("overtimeDays")?.toInt() ?: 0,
                isLauncher = value.number("isLauncher")?.toInt() ?: 0,
                role = value.number("role")?.toInt() ?: 0,
                roleState = value.number("roleState")?.toInt() ?: 0,
                roleTotalAmount = value.number("roleTotalAmount")?.toLong() ?: 0L,
                roleFinishAmount = value.number("roleFinishAmount")?.toLong() ?: 0L,
                roleRefundAmount = value.number("roleRefundAmount")?.toLong() ?: 0L,
                outTradeNo = value.string("outTradeNo") ?: "",
                payers = payers,
                paymentKey = value.string("paymentKey")?.takeIf(Payments::validKey),
            )
        }
    }
}

internal object PaymentRequests {
    fun redPacketCheck(peer: String, messageID: String, packet: String, paymentKey: String?): JSONObject =
        redPacket(peer, messageID, packet, paymentKey, JSONObject().put("kind", "check"))

    fun redPacketOpen(peer: String, messageID: String, packet: String, paymentKey: String?): JSONObject =
        redPacket(peer, messageID, packet, paymentKey, JSONObject().put("kind", "open"))

    fun redPacketDetail(
        peer: String,
        messageID: String,
        packet: String,
        paymentKey: String?,
        page: RedPacketPage?,
    ): JSONObject {
        val command = JSONObject().put("kind", "detail")
        if (page != null) {
            command.put("page", JSONObject().put("offset", page.offset).put("beforeTimestamp", page.beforeTimestamp))
        }
        return redPacket(peer, messageID, packet, paymentKey, command)
    }

    private fun redPacket(
        peer: String,
        messageID: String,
        packet: String,
        paymentKey: String?,
        command: JSONObject,
    ): JSONObject = JSONObject()
        .put("action", "red_packet")
        .put("peer", peer)
        .put("message_id", messageID)
        .put("packet", packet)
        .put("payment_key", paymentKey ?: JSONObject.NULL)
        .put("command", command)

    fun transferQuery(peer: String, messageID: String, packet: String, signingKey: String?): JSONObject {
        val request = transfer("transfer_query", peer, messageID, packet)
        if (!signingKey.isNullOrEmpty()) request.put("signing_key", signingKey)
        return request
    }

    fun transferAction(
        peer: String,
        messageID: String,
        packet: String,
        op: String,
        signingKey: String?,
    ): JSONObject {
        require(op == "confirm" || op == "refuse") { "unknown transfer op" }
        val request = transfer("transfer_action", peer, messageID, packet).put("op", op)
        if (!signingKey.isNullOrEmpty()) request.put("signing_key", signingKey)
        return request
    }

    private fun transfer(action: String, peer: String, messageID: String, packet: String): JSONObject =
        JSONObject()
            .put("action", action)
            .put("peer", peer)
            .put("message_id", messageID)
            .put("packet", packet)

    /** 群收款详情走 mobile_feature，Rust 内部完成取号与查询。 */
    fun groupAaDetail(peer: String, messageID: String, packet: String): JSONObject = JSONObject()
        .put("action", "mobile_feature")
        .put("feature", "group_aa_detail")
        .put(
            "params",
            JSONObject()
                .put("peer", peer)
                .put("msg_id", messageID)
                .put("packet_base64", packet),
        )
}

/** 三类支付回执的统一读取：错误码、支付标识与各自回执体。 */
internal sealed interface PaymentReply {
    data class ServiceError(val reason: String) : PaymentReply
    data class SigningKeyInvalid(val reason: String) : PaymentReply
    data class RedPacket(val key: String?, val reply: RedPacketReply) : PaymentReply
    data class Transfer(val key: String?, val reply: PaymentServiceReply) : PaymentReply
    data class GroupAa(val detail: GroupAaDetail) : PaymentReply
}

internal object PaymentReplies {
    fun redPacket(reply: JSONObject, expectedKey: String?): PaymentReply {
        error(reply)?.let { return it }
        val key = reply.string("paymentKey")
        val body = reply.optJSONObject("redPacketReply")
        if (reply.string("kind") != "payment_reply" || body == null) return PaymentReply.ServiceError("invalid_reply")
        if (expectedKey != null && key != null && key != expectedKey) return PaymentReply.ServiceError("invalid_reply")
        return PaymentReply.RedPacket(key, RedPacketReply.parse(body))
    }

    fun transfer(reply: JSONObject, expectedKey: String?): PaymentReply {
        error(reply)?.let { return it }
        val key = reply.string("paymentKey")
        val body = reply.optJSONObject("paymentReply")
        if (reply.string("kind") != "payment_reply" || body == null) return PaymentReply.ServiceError("invalid_reply")
        if (expectedKey != null && key != expectedKey) return PaymentReply.ServiceError("invalid_reply")
        return PaymentReply.Transfer(key, PaymentServiceReply.parse(body))
    }

    fun groupAa(reply: JSONObject): PaymentReply {
        val error = reply.string("error")
        if (error != null) return PaymentReply.ServiceError(error)
        if (reply.string("kind") != "mobileFeature") return PaymentReply.ServiceError("invalid_reply")
        val body = reply.optJSONObject("mobileFeature")?.optJSONObject("groupAaDetail")
            ?: return PaymentReply.ServiceError("invalid_reply")
        return PaymentReply.GroupAa(GroupAaDetail.parse(body))
    }

    private fun error(reply: JSONObject): PaymentReply? {
        val reason = reply.string("error") ?: return null
        return if (reason == "signing_key_not_configured" || reason == "invalid_signing_key") {
            PaymentReply.SigningKeyInvalid(reason)
        } else {
            PaymentReply.ServiceError(reason)
        }
    }
}

internal fun redPacketOutcomeLabel(outcome: String): String = when (outcome) {
    "available" -> tr("等待领取")
    "unavailable" -> tr("当前不可领取")
    "opened" -> tr("已领取")
    "settled" -> tr("已领取（已结算）")
    "detail" -> tr("领取明细")
    "refused" -> tr("服务端拒绝了红包请求。")
    "realName" -> tr("请在微信中完成实名认证。")
    "intercepted" -> tr("红包领取受限，请在微信中核实。")
    "phone" -> tr("请在手机微信中继续处理。")
    "notSubmitted" -> tr("未能核验红包，未提交领取请求。")
    "unknown" -> tr("领取结果待核实，请刷新状态，不要重复领取。")
    else -> tr("状态未知")
}

/** 转账状态文案（iOS PaymentPanels.transferStatusText）。 */
internal fun transferStatusLabel(status: Int?, outgoing: Boolean): String? = when (status) {
    2000 -> if (outgoing) tr("待对方收款") else tr("待你确认收款")
    2001 -> if (outgoing) tr("对方已收款") else tr("已收款")
    2002 -> tr("已退还")
    2003 -> tr("已过期")
    2004 -> tr("已收款（延迟到账）")
    2005 -> tr("已关闭")
    else -> null
}

internal fun groupAaStateLabel(state: Int): String = when (state) {
    2 -> tr("已收齐")
    3 -> tr("已停止收款")
    4 -> tr("已过期")
    else -> tr("收款中")
}

/** 金额按分显示成两位小数；支付金额一律以整数分传递。 */
internal fun centsLabel(cents: Long): String = String.format(java.util.Locale.ROOT, "%.2f", cents / 100.0)

internal fun JSONObject.string(key: String): String? = (opt(key) as? String)?.trim()?.takeIf { it.isNotEmpty() }

internal fun JSONObject.number(key: String): Number? = opt(key) as? Number

internal fun JSONObject.positive(key: String): Long? = number(key)?.toLong()?.takeIf { it > 0 }

/** 支付回执里的数字既可能是 JSON 数字也可能是字符串（CGI 风格）。 */
internal fun JSONObject.flexInt(key: String): Int? = flexLong(key)?.toInt()

internal fun JSONObject.flexLong(key: String): Long? {
    val value = opt(key)
    return when (value) {
        is Number -> value.toLong()
        is String -> value.trim().toLongOrNull()
        else -> null
    }
}

internal fun JSONObject.flexString(key: String): String? {
    val value = opt(key)
    return when (value) {
        is String -> value.trim().takeIf { it.isNotEmpty() }
        is Number -> value.toString()
        else -> null
    }
}

