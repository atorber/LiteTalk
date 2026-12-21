package dev.agentwechat.litetalk.workspace

import android.content.Context
import java.util.UUID
import org.json.JSONObject
import dev.agentwechat.litetalk.i18n.tr

/** Terminal states of a logout, named exactly like the Rust `LogoutOutcome` wire names. */
internal enum class LogoutOutcome(val wire: String) {
    LOCAL_ONLY("local_only"),
    SUBMITTING("submitting"),
    CONFIRMED("confirmed"),
    REJECTED("rejected"),
    UNKNOWN("unknown"),
    NOT_SUBMITTED("not_submitted");

    companion object {
        fun fromWire(value: String?): LogoutOutcome? = entries.firstOrNull { it.wire == value }
    }
}

/**
 * Holds only terminal intent/receipts, never session credentials. On restart an
 * unresolved record blocks restoration and is never submitted again, so a crash
 * between "stop restoring this login" and "the server heard the logout" cannot
 * silently bring the account back.
 */
internal class AccountLogoutJournal(val account: String, private val disk: Store) {
    interface Store {
        /** Latest bytes, or null when no record exists. */
        fun load(): ByteArray?

        /** Persists [bytes]; null clears the record. */
        fun save(bytes: ByteArray?)
    }

    /** Structural equality: `settle`/`allowNewRecord` compare a reloaded record with the intent. */
    data class Record(
        val account: String,
        val operation: String,
        val outcome: LogoutOutcome,
        val credentialsCleared: Boolean,
    ) {
        /** User-facing status, identical to the iOS journal titles. */
        val title: String
            get() = when (outcome) {
                LogoutOutcome.LOCAL_ONLY -> tr("已在本机退出，未向微信发送退出请求。")
                LogoutOutcome.SUBMITTING, LogoutOutcome.UNKNOWN -> tr("已断开本机，服务器退出结果未确认。")
                LogoutOutcome.CONFIRMED -> tr("微信已确认退出。")
                LogoutOutcome.REJECTED -> tr("微信未接受退出请求。本机已断开。")
                LogoutOutcome.NOT_SUBMITTED -> tr("未向微信提交退出。本机已断开。")
            }

        /** True once the record is terminal; a `submitting` record means the app died mid-flight. */
        val settled: Boolean get() = outcome != LogoutOutcome.SUBMITTING

        fun toJSON(): JSONObject = JSONObject().put("account", account).put("operation", operation)
            .put("outcome", outcome.wire).put("credentialsCleared", credentialsCleared)

        companion object {
            fun fromJSON(json: JSONObject?, account: String): Record? {
                if (json == null || json.optString("account") != account) return null
                val operation = json.optString("operation", "")
                val outcome = LogoutOutcome.fromWire(json.optString("outcome")) ?: return null
                if (operation.length !in 1..64 || !operation.all { it.isLetterOrDigit() || it == '-' }) return null
                return Record(account, operation, outcome, json.optBoolean("credentialsCleared", false))
            }
        }
    }

    /** The `logout` object of a Rust reply; only a verified shape may settle a record. */
    class Receipt(
        val account: String,
        val operation: String,
        val outcome: LogoutOutcome,
        val credentialsCleared: Boolean,
        val serviceCode: Int?,
    ) {
        val verifiedShape: Boolean
            get() = when (outcome) {
                LogoutOutcome.CONFIRMED -> serviceCode == 0
                LogoutOutcome.REJECTED -> serviceCode?.let { it != 0 } == true
                LogoutOutcome.UNKNOWN, LogoutOutcome.NOT_SUBMITTED -> serviceCode == null
                LogoutOutcome.SUBMITTING, LogoutOutcome.LOCAL_ONLY -> false
            }

        companion object {
            fun fromJSON(json: JSONObject?): Receipt? {
                if (json == null) return null
                val outcome = LogoutOutcome.fromWire(json.optString("outcome")) ?: return null
                val serviceCode = if (json.has("serviceCode") && !json.isNull("serviceCode")) {
                    json.optInt("serviceCode", Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE }
                } else {
                    null
                }
                return Receipt(
                    json.optString("account", ""), json.optString("operation", ""), outcome,
                    json.optBoolean("credentialsCleared", false), serviceCode,
                )
            }
        }
    }

    class Unreadable : Exception("Invalid logout record")

    fun load(): Record? {
        val bytes = disk.load() ?: return null
        if (bytes.isEmpty() || bytes.size > 4_096) throw Unreadable()
        val saved = runCatching { JSONObject(String(bytes, Charsets.UTF_8)) }.getOrNull() ?: throw Unreadable()
        if (saved.optInt("version", 0) != 1 || saved.optString("account") != account) throw Unreadable()
        val record = if (saved.isNull("record")) null else saved.optJSONObject("record")
        // A cleared journal keeps its version/account envelope without a record: no sign-out.
        if (record == null) return null
        val parsed = Record.fromJSON(record, account) ?: throw Unreadable()
        return parsed
    }

    /**
     * Local-only sign-out. A prior record is kept as is so the earlier outcome
     * stays visible; [retained] false means the saved login was already forgotten here.
     */
    fun signOutLocally(retained: Boolean): Record {
        load()?.let { return it }
        val record = Record(account, UUID.randomUUID().toString(), LogoutOutcome.LOCAL_ONLY, !retained)
        save(record)
        return record
    }

    /** Commits the intent before anything is sent: a restart after this cannot resume the login. */
    fun begin(operation: UUID = UUID.randomUUID()): Record {
        load()
        val record = Record(account, operation.toString(), LogoutOutcome.SUBMITTING, false)
        save(record)
        return record
    }

    /** Settles [intent] with a verified [receipt] from the same operation, else records `unknown`. */
    fun settle(intent: Record, receipt: Receipt?): Record? {
        val current = load() ?: return null
        if (current != intent || intent.outcome != LogoutOutcome.SUBMITTING) return null
        val settled = if (receipt != null && receipt.verifiedShape && receipt.operation == intent.operation && receipt.account == account) {
            Record(account, intent.operation, receipt.outcome, receipt.credentialsCleared)
        } else {
            Record(account, intent.operation, LogoutOutcome.UNKNOWN, intent.credentialsCleared)
        }
        save(settled)
        return settled
    }

    /** Drops [expected] only when it is still the stored record; the login was re-approved. */
    fun allowNewRecord(after: Record): Boolean {
        if (load() != after) return false
        save(null)
        return true
    }

    /** Clears whatever is stored, used after `accept_discovered` confirmed this account again. */
    fun clearAfterReapproval() {
        disk.save(null)
    }

    private fun save(record: Record?) {
        val stored = JSONObject().put("version", 1).put("account", account)
        if (record != null) stored.put("record", record.toJSON())
        disk.save(stored.toString().toByteArray(Charsets.UTF_8))
    }

    companion object {
        private const val FILE = "logout_journal"
        private const val PREFIX = "account."

        fun open(context: Context, account: String): AccountLogoutJournal {
            val preferences = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            val key = PREFIX + account.lowercase()
            return AccountLogoutJournal(account, object : Store {
                override fun load(): ByteArray? = preferences.getString(key, null)?.toByteArray(Charsets.UTF_8)

                override fun save(bytes: ByteArray?) {
                    val editor = preferences.edit()
                    if (bytes == null) editor.remove(key) else editor.putString(key, String(bytes, Charsets.UTF_8))
                    check(editor.commit())
                }
            })
        }

        /** An in-memory store for tests and for one-off parsing. */
        fun memory(account: String, initial: ByteArray? = null): AccountLogoutJournal {
            var stored = initial
            return AccountLogoutJournal(account, object : Store {
                override fun load(): ByteArray? = stored

                override fun save(bytes: ByteArray?) {
                    stored = bytes
                }
            })
        }

        /** Normalises an operation id to the lowercase form the Rust receipt echoes. */
        fun normalizeOperation(operation: String): String = operation.lowercase()

        /** Decodes a Rust `logout` reply into a receipt; null for any other reply kind. */
        fun receiptOf(reply: JSONObject): Receipt? {
            if (reply.optString("kind") != "logout") return null
            return Receipt.fromJSON(reply.optJSONObject("logout"))
        }

    }
}
