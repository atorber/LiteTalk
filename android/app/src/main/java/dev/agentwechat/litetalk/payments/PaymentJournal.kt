package dev.agentwechat.litetalk.payments

import android.content.Context
import java.security.MessageDigest

/**
 * 红包「只拆一次」的本地台账，对应 iOS `RedPacketOpenJournal`。
 *
 * 键是 64 位小写十六进制的支付指纹；存在即表示这次拆红包已经交给服务端过。
 * 台账缺失的回执一律显示「结果待核实」，重新查询到 available 也不会解锁重拆。
 */
internal class PaymentJournal(context: Context, account: String) {
    private val prefs = context.getSharedPreferences(
        "payment-claims.v1." + digest(account).take(16),
        Context.MODE_PRIVATE,
    )

    /** 指纹不可用时按「仍待核实」处理，宁可不拆也不重复拆。 */
    fun pending(key: String): Boolean {
        if (!Payments.validKey(key)) return true
        return prefs.contains(key)
    }

    /** 返回 false 表示这次红包已经提交过，不能再次发起领取。 */
    fun reserve(key: String): Boolean {
        if (!Payments.validKey(key)) return false
        if (prefs.contains(key)) return false
        return prefs.edit().putBoolean(key, true).commit()
    }

    fun resolve(key: String) {
        if (!Payments.validKey(key)) return
        if (prefs.contains(key)) prefs.edit().remove(key).commit()
    }

    private fun digest(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}

