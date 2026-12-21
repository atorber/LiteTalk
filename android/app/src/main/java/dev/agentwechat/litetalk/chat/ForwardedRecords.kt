package dev.agentwechat.litetalk.chat

import dev.agentwechat.litetalk.web.WebPolicy
import org.json.JSONArray
import org.json.JSONObject

/**
 * 合并转发记录里的一条条目：Rust `ForwardedItem`（`attachedForward.items`）的只读投影。
 * 键为 camelCase（path / depth / dataType / senderName / senderId / senderAvatarUrl / timestampText /
 * timestampEpoch / title / desc / fileExt / fileSize / linkUrl / hasMedia / hasThumb / nestedItems）；
 * iOS 风格的大写缩写键（senderID / senderAvatarURL / linkURL）同样接受。
 * 媒体、缩略图与完整展开仍待宿主接入，这里只做安全文本与网页入口。
 */
internal data class ForwardedRecordItem(
    val path: String,
    val depth: Int,
    val dataType: Int,
    val senderName: String,
    val timestampText: String,
    val title: String,
    val desc: String,
    val fileExt: String,
    val fileSize: Long?,
    val linkUrl: String?,
    val hasMedia: Boolean,
    val hasThumb: Boolean,
    val nested: List<ForwardedRecordItem>,
) {
    /** 条目正文：标题优先，其次描述，再退回数据类型。 */
    val headline: String get() = title.ifBlank { desc.ifBlank { dataType.toString() } }
}

/** 合并转发记录卡片：标题、摘要与已投影的条目列表。 */
internal data class ForwardedRecord(
    val title: String,
    val summary: String,
    val transcript: String,
    val truncated: Boolean,
    val needsExpansion: Boolean,
    val hasMedia: Boolean,
    val items: List<ForwardedRecordItem>,
) {
    /** 展平后的条目（含各层嵌套），用于计数与网页入口。 */
    val flattened: List<ForwardedRecordItem> get() = flatten(items)

    /** 通过校验、可在应用内打开的网页条目数。 */
    val linkCount: Int get() = flattened.count { it.linkUrl != null }

    private fun flatten(list: List<ForwardedRecordItem>): List<ForwardedRecordItem> =
        list.flatMap { listOf(it) + flatten(it.nested) }
}

internal object ForwardedRecords {
    /** 单条记录最多投影的条目数（含嵌套），超出部分直接忽略。 */
    const val MAX_ITEMS = 200

    /** 最多解析的嵌套层数。 */
    const val MAX_DEPTH = 4

    /** 从消息行的 JSON 载荷解析合并转发记录；撤回行、非 JSON 或没有 attachedForward 时返回 null。 */
    fun of(payload: String): ForwardedRecord? {
        val trimmed = payload.trim()
        if (trimmed.isEmpty() || !trimmed.startsWith("{")) return null
        val row = runCatching { JSONObject(trimmed) }.getOrNull() ?: return null
        if (row.optBoolean("recalled")) return null
        return of(row.optJSONObject("attachedForward"))
    }

    fun of(forward: JSONObject?): ForwardedRecord? {
        val record = forward ?: return null
        val budget = intArrayOf(MAX_ITEMS)
        return ForwardedRecord(
            title = record.textOf("title"),
            summary = record.textOf("summary"),
            transcript = record.textOf("transcript"),
            truncated = record.optBoolean("truncated"),
            needsExpansion = record.optBoolean("needsExpansion"),
            hasMedia = record.optBoolean("hasMedia"),
            items = items(record.optJSONArray("items"), 0, budget),
        )
    }

    private fun items(array: JSONArray?, depth: Int, budget: IntArray): List<ForwardedRecordItem> {
        if (array == null || depth >= MAX_DEPTH || budget[0] <= 0) return emptyList()
        val parsed = ArrayList<ForwardedRecordItem>(minOf(array.length(), budget[0]))
        for (index in 0 until array.length()) {
            if (budget[0] <= 0) break
            val entry = array.optJSONObject(index) ?: continue
            budget[0] -= 1
            parsed += ForwardedRecordItem(
                path = entry.textOf("path"),
                depth = entry.optInt("depth", depth),
                dataType = entry.optInt("dataType", 0),
                senderName = entry.textOf("senderName"),
                timestampText = entry.textOf("timestampText"),
                title = entry.textOf("title"),
                desc = entry.textOf("desc"),
                fileExt = entry.textOf("fileExt"),
                fileSize = (entry.opt("fileSize") as? Number)?.toLong()?.takeIf { it > 0 },
                linkUrl = entry.firstText("linkUrl", "linkURL")?.takeIf { WebPolicy.isHttpUrl(it) },
                hasMedia = entry.optBoolean("hasMedia"),
                hasThumb = entry.optBoolean("hasThumb"),
                nested = items(entry.optJSONArray("nestedItems"), depth + 1, budget),
            )
        }
        return parsed
    }

    private fun JSONObject.textOf(key: String): String = (opt(key) as? String)?.trim().orEmpty()

    private fun JSONObject.firstText(vararg keys: String): String? {
        for (key in keys) {
            (opt(key) as? String)?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        return null
    }
}
