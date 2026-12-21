package dev.agentwechat.litetalk.stickers

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import dev.agentwechat.litetalk.i18n.tr

internal interface StickerJournalStore {
    fun read(): String?
    fun write(value: String)
}

/** 台账落盘：按账号分文件，write 用 commit()，失败由调用方按「未能保存」处理。 */
internal class PreferencesStickerJournal(context: Context, account: String) : StickerJournalStore {
    private val preferences = context.getSharedPreferences(
        "sticker-library-" + sha256(account),
        Context.MODE_PRIVATE,
    )

    override fun read(): String? = preferences.getString("journal", null)

    override fun write(value: String) {
        preferences.edit().putString("journal", value).commit()
    }

    private fun sha256(value: String): String {
        val hash = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        val out = StringBuilder(hash.size * 2)
        for (byte in hash) {
            val digit = byte.toInt() and 0xFF
            out.append(Character.forDigit(digit shr 4, 16))
            out.append(Character.forDigit(digit and 0x0F, 16))
        }
        return out.toString()
    }
}

/**
 * 表情库写操作台账：同一对象（key）同时只允许一条未决操作，operation 全局只发一次。
 *
 * 语义对齐 iOS StickerLibraryJournal：needs_review 保留并记入 reviewed；accepted 只有在
 * 回执确实兑现了这次编辑（[StickerEdit.verified]）时才销账；not_submitted / rejected 直接
 * 销账（这类回执保证没有远端副作用）；[reconcile] 用一次读取结果核销所有已兑现记录。
 */
internal class StickerLibraryJournal(
    private val account: String,
    private val store: StickerJournalStore,
) {
    data class Record(val operation: String, val edit: StickerEdit)

    private val records = LinkedHashMap<String, Record>()
    private val reviewed = LinkedHashMap<String, StickerEdit>()

    var error: String? = null
        private set

    fun load() {
        records.clear()
        reviewed.clear()
        error = null
        val raw = store.read() ?: return
        val json = runCatching { JSONObject(raw) }.getOrNull() ?: return reject()
        if (json.optString("account") != account) return reject()
        val recordArray = json.optJSONArray("records") ?: JSONArray()
        val reviewedArray = json.optJSONArray("reviewed") ?: JSONArray()
        if (recordArray.length() > MAX_RECORDS || reviewedArray.length() > MAX_REVIEWED) return reject()
        val operations = HashSet<String>()
        for (index in 0 until recordArray.length()) {
            val row = recordArray.optJSONObject(index) ?: return reject()
            val operation = row.optString("operation")
            if (!StickerLibrary.validOperation(operation) || !operations.add(operation)) return reject()
            val edit = row.optJSONObject("edit")?.let { StickerEdit.fromJson(it) } ?: return reject()
            if (records.containsKey(edit.key)) return reject()
            records[edit.key] = Record(operation, edit)
        }
        for (index in 0 until reviewedArray.length()) {
            val row = reviewedArray.optJSONObject(index) ?: return reject()
            val operation = row.optString("operation")
            if (!StickerLibrary.validOperation(operation) || reviewed.containsKey(operation)) return reject()
            val edit = row.optJSONObject("edit")?.let { StickerEdit.fromJson(it) } ?: return reject()
            if (edit is StickerEdit.Pack) return reject()
            val record = records[edit.key] ?: return reject()
            if (record.operation != operation || record.edit != edit) return reject()
            reviewed[operation] = edit
        }
    }

    fun hasPending(edit: StickerEdit): Boolean = records.containsKey(edit.key)

    fun pending(edit: StickerEdit): Record? = records[edit.key]

    fun pendingCount(): Int = records.size

    /** 登记一次写操作；返回 null 表示不允许发起（非法、已有未决、已满或落盘失败）。 */
    fun begin(edit: StickerEdit): String? {
        if (!edit.isValid()) return null
        if (records.containsKey(edit.key)) return null
        if (records.size >= MAX_RECORDS) {
            error = tr("未决的表情操作过多，请先刷新列表。")
            return null
        }
        val operation = StickerLibrary.newOperation()
        if (!StickerLibrary.validOperation(operation) || reviewed.containsKey(operation)) return null
        if (records.values.any { it.operation == operation }) return null
        records[edit.key] = Record(operation, edit)
        if (!persist()) {
            records.remove(edit.key)
            return null
        }
        return operation
    }

    /** 结算一次写操作；outcome 必须是 mutation 的四个取值之一。 */
    fun finish(operation: String, outcome: String, result: StickerLibraryResult?): Boolean {
        val record = records.values.firstOrNull { it.operation == operation } ?: return false
        when (outcome) {
            "needs_review" -> {
                if (record.edit !is StickerEdit.Pack && reviewed.size < MAX_REVIEWED) {
                    reviewed[operation] = record.edit
                }
            }
            "accepted" -> {
                if (result != null && record.edit.verified(result)) {
                    records.remove(record.edit.key)
                    reviewed.remove(operation)
                }
            }
            "not_submitted", "rejected" -> {
                records.remove(record.edit.key)
                reviewed.remove(operation)
            }
            else -> return false
        }
        return persist()
    }

    /** 用一次读取结果核销所有已兑现的记录。 */
    fun reconcile(result: StickerLibraryResult) {
        val settled = records.values.filter { it.edit.verified(result) }
        if (settled.isEmpty()) return
        settled.forEach {
            records.remove(it.edit.key)
            reviewed.remove(it.operation)
        }
        persist()
    }

    private fun reject() {
        records.clear()
        reviewed.clear()
        error = tr("本机表情操作记录不可用，已忽略。")
    }

    private fun persist(): Boolean {
        val recordArray = JSONArray()
        records.values.forEach { record ->
            recordArray.put(JSONObject().put("operation", record.operation).put("edit", record.edit.toJson()))
        }
        val reviewedArray = JSONArray()
        reviewed.forEach { (operation, edit) ->
            reviewedArray.put(JSONObject().put("operation", operation).put("edit", edit.toJson()))
        }
        val text = JSONObject()
            .put("account", account)
            .put("records", recordArray)
            .put("reviewed", reviewedArray)
            .toString()
        if (text.toByteArray(Charsets.UTF_8).size > MAX_JOURNAL_BYTES) {
            error = tr("本机表情操作记录过大，已停止写入。")
            return false
        }
        return runCatching {
            store.write(text)
            true
        }.getOrDefault(false)
    }

    companion object {
        const val MAX_RECORDS = 128
        const val MAX_REVIEWED = 512
        const val MAX_JOURNAL_BYTES = 256 * 1024
    }
}
