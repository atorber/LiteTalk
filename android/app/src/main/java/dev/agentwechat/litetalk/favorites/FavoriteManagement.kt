package dev.agentwechat.litetalk.favorites

import dev.agentwechat.litetalk.chat.FavoriteTarget
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import dev.agentwechat.litetalk.i18n.tr

internal const val FAVORITE_U32_MAX = 0xffff_ffffL

/** Every cloud favorites envelope names its kind and our account; anything else is a failure. */
internal fun requireFavoriteReply(reply: JSONObject, kind: String, account: String) {
    check(reply.optString("kind") == kind) {
        tr("收藏请求失败：{0}", reply.optString("error").ifBlank { reply.optString("kind", "unknown") })
    }
    check(reply.getString("account") == account) { tr("收藏响应账号不一致") }
}

internal fun JSONObject.favoriteLong(name: String): Long {
    val raw = get(name)
    require(raw is Int || raw is Long) { tr("收藏字段 {0} 不是整数", name) }
    return (raw as Number).toLong()
}

internal fun validSha256(value: String): Boolean =
    value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' }

/** Cloud favorite writes are idempotent on a 32 hex digit operation, used at most once. */
internal fun validFavoriteOperation(operation: String): Boolean =
    operation.length == 32 && operation.all { it in '0'..'9' || it in 'a'..'f' }

internal fun newFavoriteOperation(): String = UUID.randomUUID().toString().replace("-", "")

/** One row of the cloud tag catalog ("cloudFavoriteCatalog.rows"). */
internal data class FavoriteCatalogRow(val id: Long, val name: String, val bound: Boolean)

/** Parsed "cloud_favorite_catalog" reply; its revision gates every catalog edit. */
internal class FavoriteCatalog(val revision: String, val item: FavoriteTarget?, val rows: List<FavoriteCatalogRow>) {
    fun find(id: Long): FavoriteCatalogRow? = rows.firstOrNull { it.id == id }

    companion object {
        fun parse(reply: JSONObject, account: String): FavoriteCatalog {
            requireFavoriteReply(reply, "cloud_favorite_catalog", account)
            val payload = reply.getJSONObject("cloudFavoriteCatalog")
            val revision = payload.getString("revision")
            require(validSha256(revision)) { tr("标签目录版本号无效") }
            val item = if (!payload.has("item") || payload.isNull("item")) null else {
                val source = payload.getJSONObject("item")
                val id = source.favoriteLong("id")
                val sequence = source.favoriteLong("sequence")
                require(id in 1..FAVORITE_U32_MAX && sequence in 1..FAVORITE_U32_MAX) { tr("标签目录条目无效") }
                FavoriteTarget(id, sequence)
            }
            val array = payload.getJSONArray("rows")
            require(array.length() <= 1000) { tr("标签目录超出限制") }
            val seen = HashSet<Long>()
            val rows = ArrayList<FavoriteCatalogRow>(array.length())
            for (index in 0 until array.length()) {
                val row = array.getJSONObject(index)
                val id = row.favoriteLong("id")
                val name = row.getString("name")
                require(id in 1..FAVORITE_U32_MAX && seen.add(id) && catalogNameProblem(name) == null) { tr("标签目录行无效") }
                rows.add(FavoriteCatalogRow(id, name, row.getBoolean("bound")))
            }
            return FavoriteCatalog(revision, item, rows)
        }
    }
}

/** Catalog tag names share the 80 byte limit of item tags. */
internal fun catalogNameProblem(name: String): String? = when {
    name.isBlank() -> tr("标签名不能为空")
    name.toByteArray().size > 80 -> tr("标签名最多 80 字节")
    name.trim() != name -> tr("标签名首尾不能有空白")
    name.any { it.isISOControl() || it == ',' || it == '，' } -> tr("标签名不能含逗号或控制字符")
    else -> null
}

/** Tag catalog requests; an edit always carries the revision it was read with. */
internal object FavoriteCatalogRequests {
    fun read(account: String, item: FavoriteTarget?): JSONObject {
        val request = JSONObject()
        if (item != null) request.put("item", JSONObject().put("id", item.id).put("sequence", item.sequence))
        return JSONObject().put("action", "cloud_favorite_catalog").put("account", account).put("request", request)
    }

    fun rename(account: String, operation: String, revision: String, id: Long, name: String): JSONObject =
        edit(account, operation, revision, JSONObject().put("kind", "rename").put("id", id).put("name", catalogName(name)))

    fun delete(account: String, operation: String, revision: String, id: Long): JSONObject =
        edit(account, operation, revision, JSONObject().put("kind", "delete").put("id", id))

    fun bind(account: String, operation: String, revision: String, id: Long): JSONObject =
        edit(account, operation, revision, JSONObject().put("kind", "bind").put("id", id))

    fun unbind(account: String, operation: String, revision: String, id: Long): JSONObject =
        edit(account, operation, revision, JSONObject().put("kind", "unbind").put("id", id))

    fun create(account: String, operation: String, revision: String, name: String): JSONObject =
        edit(account, operation, revision, JSONObject().put("kind", "create").put("name", catalogName(name)))

    private fun edit(account: String, operation: String, revision: String, change: JSONObject): JSONObject {
        require(validFavoriteOperation(operation) && validSha256(revision)) { tr("标签目录编辑参数无效") }
        val request = JSONObject().put("edit", JSONObject().put("operation", operation).put("revision", revision).put("change", change))
        return JSONObject().put("action", "cloud_favorite_catalog").put("account", account).put("request", request)
    }

    /** A new or renamed tag must satisfy the same rule the reply parser applies. */
    private fun catalogName(name: String): String {
        require(catalogNameProblem(name) == null) { catalogNameProblem(name)!! }
        return name
    }
}

internal data class BatchDeleteResult(val id: Long, val deleted: Boolean)
internal data class BatchTagResult(val id: Long, val status: String)

/** "cloudFavoriteWrite" envelope shared by every cloud favorite write, including batch results. */
internal class FavoriteWriteReceipt private constructor(
    val outcome: String,
    val id: Long?,
    val deleteResults: List<BatchDeleteResult>,
    val tagResults: List<BatchTagResult>,
    val inlineSaveIssue: String?,
    val saveRejectionCode: String?,
    val noteSaveIssue: String?,
) {
    val accepted: Boolean get() = outcome == "accepted"
    val notSubmitted: Boolean get() = outcome == "not_submitted"

    companion object {
        val OUTCOMES = listOf("accepted", "rejected", "not_submitted", "needs_review")

        fun parse(reply: JSONObject, account: String): FavoriteWriteReceipt {
            requireFavoriteReply(reply, "cloud_favorite_write", account)
            val result = reply.getJSONObject("cloudFavoriteWrite")
            val outcome = result.getString("outcome")
            require(outcome in OUTCOMES) { tr("收藏写入结果无效") }
            val id = if (!result.has("id") || result.isNull("id")) null else result.favoriteLong("id")
                .also { require(it in 1..FAVORITE_U32_MAX) { tr("收藏写入编号无效") } }
            require(id == null || outcome == "accepted" || outcome == "needs_review") { tr("收藏写入回执编号无效") }
            val deletes = result.optJSONArray("deleteResults")
            val tags = result.optJSONArray("tagResults")
            require(deletes == null || tags == null) { tr("收藏写入回执同时含删除与标签结果") }
            val issue = result.optStringOrNull("inlineSaveIssue")
            val code = result.optStringOrNull("saveRejectionCode")
            val noteIssue = result.optStringOrNull("noteSaveIssue")
            require(deletes == null && tags == null || issue == null && code == null) { tr("批量写入回执含内联保存结果") }
            return FavoriteWriteReceipt(
                outcome, id,
                deletes?.let { parseBatch(it, "deleted", { value -> value is Boolean }) { id, value -> BatchDeleteResult(id, value as Boolean) } } ?: emptyList(),
                tags?.let { parseBatch(it, "status", { value -> value is String && (value as String).length in 1..32 }) { id, value -> BatchTagResult(id, value as String) } } ?: emptyList(),
                issue, code, noteIssue,
            )
        }

        private fun <T> parseBatch(array: JSONArray, field: String, valid: (Any?) -> Boolean, build: (Long, Any) -> T): List<T> {
            require(array.length() in 1..20) { tr("批量结果数量无效") }
            val seen = HashSet<Long>()
            return List(array.length()) { index ->
                val row = array.getJSONObject(index)
                val id = row.favoriteLong("id")
                val value = row.get(field)
                require(id in 1..FAVORITE_U32_MAX && seen.add(id) && valid(value)) { tr("批量结果行无效") }
                build(id, value)
            }
        }
    }
}

internal fun JSONObject.optStringOrNull(name: String): String? = if (!has(name) || isNull(name)) null else getString(name)

internal object FavoriteWrites {
    const val MAX_BATCH_DELETE = 10
    const val MAX_BATCH_TAGS = 20
    const val MAX_TAGS_PER_ITEM = 12
    const val MAX_TAG_BYTES = 80
    const val MAX_TITLE_BYTES = 256
    const val MAX_ADDRESS_BYTES = 8192

    /** null when the pair is acceptable for save_link / edit_link; otherwise a user-facing reason. */
    fun linkProblem(title: String, address: String): String? {
        val trimmedTitle = title.trim()
        val trimmedAddress = address.trim()
        if (trimmedTitle.isEmpty()) return tr("标题不能为空")
        if (trimmedTitle.toByteArray().size > MAX_TITLE_BYTES) return tr("标题最多 256 字节")
        if (trimmedTitle.any { it.isISOControl() }) return tr("标题不能含控制字符")
        if (trimmedAddress.isEmpty()) return tr("网址不能为空")
        if (trimmedAddress.toByteArray().size > MAX_ADDRESS_BYTES) return tr("网址最多 8192 字节")
        if (trimmedAddress.any { it.isISOControl() || it.isWhitespace() }) return tr("网址不能含空白或控制字符")
        if (!trimmedAddress.contains("://")) return tr("网址需带协议头，如 https://")
        return null
    }

    fun newLink(account: String, operation: String, title: String, address: String): JSONObject = write(
        account,
        JSONObject().put("kind", "save_link").put("operation", operation)
            .put("title", title.trim()).put("address", address.trim()),
    )

    fun editLink(account: String, operation: String, id: Long, sequence: Long, title: String, address: String): JSONObject = write(
        account,
        JSONObject().put("kind", "edit_link").put("operation", operation).put("id", id).put("sequence", sequence)
            .put("title", title.trim()).put("address", address.trim()),
    )

    /** Targets are validated after sorting: Rust requires strictly increasing ids, 2..limit items. */
    fun batchProblem(targets: List<FavoriteTarget>, limit: Int): String? {
        if (targets.size < 2) return tr("至少选择 2 条收藏")
        if (targets.size > limit) return tr("一次最多操作 {0} 条收藏", limit)
        var previous = 0L
        for (target in targets.sortedBy { it.id }) {
            if (target.id !in 1..FAVORITE_U32_MAX || target.sequence !in 1..FAVORITE_U32_MAX) return tr("所选收藏编号无效")
            if (target.id <= previous) return tr("所选收藏必须按编号严格递增")
            previous = target.id
        }
        return null
    }

    fun deleteBatch(account: String, operation: String, targets: List<FavoriteTarget>): JSONObject = write(
        account,
        JSONObject().put("kind", "delete_batch").put("operation", operation).put("targets", targetsJson(targets, MAX_BATCH_DELETE)),
    )

    /** One shared tag list is appended to every target; Rust rejects comma or control characters. */
    fun tagsProblem(tags: List<String>): String? {
        if (tags.isEmpty() || tags.size > MAX_TAGS_PER_ITEM) return tr("每条追加 1–12 个标签")
        tags.forEach { tag ->
            if (tag.isEmpty() || tag.toByteArray().size > MAX_TAG_BYTES) return tr("每个标签 1–80 字节")
            if (tag.trim() != tag || tag.any { it.isISOControl() || it == ',' || it == '，' }) return tr("标签首尾不能有空白，也不能含逗号或控制字符")
        }
        if (tags.distinct().size != tags.size) return tr("标签不能重复")
        return null
    }

    fun addTagsBatch(account: String, operation: String, targets: List<FavoriteTarget>, tags: List<String>): JSONObject {
        require(tagsProblem(tags) == null) { tr("批量标签无效") }
        return write(
            account,
            JSONObject().put("kind", "add_tags_batch").put("operation", operation)
                .put("tags", JSONArray(tags)).put("targets", targetsJson(targets, MAX_BATCH_TAGS)),
        )
    }

    private fun targetsJson(targets: List<FavoriteTarget>, limit: Int): JSONArray {
        val sorted = targets.sortedBy { it.id }
        require(batchProblem(sorted, limit) == null) { tr("批量目标无效") }
        return JSONArray().apply { sorted.forEach { put(JSONObject().put("id", it.id).put("sequence", it.sequence)) } }
    }

    private fun write(account: String, command: JSONObject): JSONObject =
        JSONObject().put("action", "cloud_favorite_write").put("account", account).put("command", command)

    fun outcomeLabel(receipt: FavoriteWriteReceipt): String = when (receipt.outcome) {
        "accepted" -> tr("云端已确认本次操作。")
        "rejected" -> tr("微信明确拒绝了本次操作，请刷新后核对。")
        "not_submitted" -> tr("已知尚未提交（内容未变化、版本过期或参数无效），请刷新后核对。")
        else -> tr("结果待核对：请在微信检查，禁止重发此操作.")
    }
}

/** "cloud_favorite_tag_index": which tags a page of favorites carries, for rows that were not indexed. */
internal object FavoriteTagIndex {
    const val MAX_TARGETS = 20

    fun request(account: String, targets: List<FavoriteTarget>): JSONObject {
        require(targets.size in 1..MAX_TARGETS) { tr("标签索引一次 1–20 条") }
        require(targets.all { it.id in 1..FAVORITE_U32_MAX && it.sequence in 1..FAVORITE_U32_MAX }) { tr("标签索引目标无效") }
        return JSONObject().put("action", "cloud_favorite_tag_index").put("account", account)
            .put("targets", JSONArray().apply { targets.forEach { put(JSONObject().put("id", it.id).put("sequence", it.sequence)) } })
    }

    /** id to tags; null tags means the row was not inspected at that sequence. */
    fun parse(reply: JSONObject, account: String): Map<Long, List<String>?> {
        requireFavoriteReply(reply, "cloud_favorite_tag_index", account)
        val entries = reply.getJSONObject("cloudFavoriteTagIndex").getJSONArray("entries")
        require(entries.length() <= MAX_TARGETS) { tr("标签索引回执超出限制") }
        val result = HashMap<Long, List<String>?>()
        for (index in 0 until entries.length()) {
            val entry = entries.getJSONObject(index)
            val id = entry.favoriteLong("id")
            val tags = entry.optJSONArray("tags")?.let { array ->
                require(array.length() <= 12) { tr("标签索引标签数量无效") }
                List(array.length()) { array.getString(it) }.also { list -> require(list.all { it.toByteArray().size <= 80 }) { tr("标签索引标签无效") } }
            }
            require(id in 1..FAVORITE_U32_MAX && !result.containsKey(id)) { tr("标签索引条目无效") }
            result[id] = tags
        }
        return result
    }
}

/** One media entry of "rich.assets" in a favorite detail. */
internal data class FavoriteAsset(
    val index: Int,
    val kind: String,
    val title: String,
    val format: String,
    val bytes: Long,
    val thumbnail: Boolean,
    val anchor: String?,
) {
    /** Body entries are the note document itself and are edited, not exported. */
    val exportable: Boolean get() = kind == "image" || kind == "video" || kind == "file"
    val extension: String get() = format.lowercase().ifBlank { "bin" }

    /** SAF suggestion; cleaned exactly like the cache name the reader writes. */
    val suggestedName: String
        get() = (title.trim().replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]"), "_").take(120).trim().trim('.'))
            .ifBlank { "favorite-asset-$index" } + "." + extension

    val mime: String
        get() = when (extension) {
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "mp4" -> "video/mp4"
            "pdf" -> "application/pdf"
            else -> "application/octet-stream"
        }

    companion object {
        /** null or a detail without an asset list means the favorite carries no attachments. */
        fun parse(rich: JSONObject?): List<FavoriteAsset> {
            if (rich == null) return emptyList()
            val array = rich.optJSONArray("assets") ?: return emptyList()
            require(array.length() <= 256) { tr("收藏附件数量超出限制") }
            return List(array.length()) { position ->
                val item = array.getJSONObject(position)
                val index = item.favoriteLong("index")
                val anchor = item.optStringOrNull("anchor")
                require(index in 0..255 && anchor?.let(::validSha256) != false) { tr("收藏附件无效") }
                FavoriteAsset(
                    index.toInt(), item.getString("kind"), item.optString("title"), item.optString("format"),
                    item.favoriteLong("size").coerceAtLeast(0), item.optBoolean("thumbnail"), anchor,
                )
            }
        }

        /** "xm_session_fetch_favorite_into" control: exact (id, sequence, revision) plus the asset slot. */
        fun fetchControl(account: String, generation: Long, record: JSONObject, asset: FavoriteAsset): JSONObject {
            val selection = JSONObject()
                .put("id", record.favoriteLong("id")).put("sequence", record.favoriteLong("sequence"))
                .put("revision", record.getJSONObject("rich").getString("revision"))
                .put("index", asset.index).put("thumbnail", asset.thumbnail)
            return JSONObject().put("generation", generation).put("account", account).put("selection", selection)
        }
    }
}
