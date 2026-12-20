package dev.agentwechat.litetalk.payments

import dev.agentwechat.litetalk.pyui.PyIcons
import org.json.JSONObject

/**
 * 支付卡片的可点击入口：把消息 payload 的安全投影变成 [PaymentTarget]。
 * 撤回、系统通知与没有 paymentCard 的行一律返回 null。
 */
internal object PaymentCards {
    fun target(payload: String): PaymentTarget? {
        if (payload.isEmpty() || payload == "{}") return null
        val row = runCatching { JSONObject(payload) }.getOrNull() ?: return null
        if (row.optBoolean("recalled")) return null
        return PaymentTarget.parse(row)
    }

    /** 只有持包（protectedPacket）的卡片才可发起查询/拆红包；无包的历史消息只读展示。 */
    fun interactive(target: PaymentTarget): Boolean = target.packet != null && Payments.packetProblem(target.packet) == null

    val icon = PyIcons.payment
}

