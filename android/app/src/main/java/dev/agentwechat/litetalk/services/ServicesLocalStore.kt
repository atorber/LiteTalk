package dev.agentwechat.litetalk.services

import android.content.Context
import java.security.MessageDigest

/**
 * 服务面板的本机偏好：发票抬头离线缓存、服务通知拒收名单 / 已知账号、关怀一键通话常用联系人。
 * 文件按账号 SHA-256 分域，避免切换账号串数据。逻辑都在 [ServicesCodec] / 规则对象里，可宿主单测。
 */
internal class ServicesLocalStore(context: Context, account: String) {
    private val prefs = context.applicationContext
        .getSharedPreferences("litetalk_services", Context.MODE_PRIVATE)
    private val scope = accountScope(account)

    private fun key(name: String) = "$scope.$name"

    fun invoiceTitles(): List<InvoiceTitle> =
        ServicesCodec.invoiceTitlesFromJson(prefs.getString(key(KEY_INVOICE_TITLES), null))

    fun saveInvoiceTitles(items: List<InvoiceTitle>) {
        prefs.edit().putString(key(KEY_INVOICE_TITLES), ServicesCodec.invoiceTitlesToJson(items)).apply()
    }

    fun rejectedSenders(): Set<String> =
        ServicesCodec.decodeStringList(prefs.getString(key(KEY_REJECTED), null)).toSet()

    fun saveRejectedSenders(rejected: Set<String>) {
        prefs.edit().putString(key(KEY_REJECTED), ServicesCodec.encodeStringList(rejected.toList())).apply()
    }

    fun knownSenders(): List<KnownServiceSender> =
        ServicesCodec.knownSendersFromJson(prefs.getString(key(KEY_KNOWN_SENDERS), null))

    fun saveKnownSenders(items: List<KnownServiceSender>) {
        prefs.edit().putString(key(KEY_KNOWN_SENDERS), ServicesCodec.knownSendersToJson(items)).apply()
    }

    fun carePeers(): List<String> =
        ServicesCodec.decodeStringList(prefs.getString(key(KEY_CARE_PEERS), null))

    fun saveCarePeers(peers: List<String>) {
        prefs.edit().putString(key(KEY_CARE_PEERS), ServicesCodec.encodeStringList(peers)).apply()
    }

    private companion object {
        const val KEY_INVOICE_TITLES = "invoice_titles"
        const val KEY_REJECTED = "service_notice_rejected"
        const val KEY_KNOWN_SENDERS = "service_notice_known"
        const val KEY_CARE_PEERS = "care_quickcall_peers"

        fun accountScope(account: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(account.toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }.take(16)
        }
    }
}
