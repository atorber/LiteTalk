package dev.agentwechat.litetalk.favorites

import android.util.Base64
import org.json.JSONObject
import dev.agentwechat.litetalk.i18n.tr

/** Wire projections retain their complete JSON; unknown fields survive UI parsing. */
internal data class CloudFavorite(val raw: JSONObject) {
    val id = raw.uint("id", nonzero = true)
    val sequence = raw.uint("sequence")
    val type = raw.get("type").let {
        require(it is Int || it is Long) { tr("收藏类型无效") }
        (it as Number).toLong().also { value -> require(value in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) }.toInt()
    }
    val updated = raw.uint("updated")
    val deleted = raw.getBoolean("deleted")
    val title = raw.getString("title")
    val preview = raw.getString("preview")
    val tags: List<String>? = raw.optJSONArray("tags")?.let { array ->
        List(array.length()) { array.getString(it) }
    }
    val typeTitle: String get() = favoriteTypeTitle(type)
    val date: Long? get() = if (raw.optBoolean("creationIndexed")) {
        raw.optLong("createdAt").takeIf { it > 0 }
            ?: updated.takeIf { raw.optBoolean("dateFallsBackToUpdate") && it > 0 }
    } else null

    init {
        require(deleted || type > 0) { tr("收藏类型无效") }
        require(title.toByteArray().size <= 256 && preview.toByteArray().size <= 1024) { tr("收藏摘要超出限制") }
        require(tags == null || (raw.optBoolean("tagIndexed") && tags.size <= 12 &&
            tags.all { it.toByteArray().size <= 80 })) { tr("收藏标签无效") }
        require(!deleted || (title.isEmpty() && preview.isEmpty() && tags == null)) { tr("收藏删除标记无效") }
    }

    fun matches(query: String, selectedType: Int?, tag: String): Boolean {
        val sameType = selectedType == null || type == selectedType || (selectedType == 4 && type == 16)
        return !deleted && sameType && (tag.isBlank() || tags?.contains(tag.trim()) == true) &&
            (query.isBlank() || (listOf(title, preview, typeTitle) + tags.orEmpty())
                .any { it.contains(query.trim(), ignoreCase = true) })
    }
}

internal data class CloudFavoritesPage(val reply: JSONObject, val key: String, val more: Boolean, val changes: List<CloudFavorite>) {
    companion object {
        fun parse(reply: JSONObject, account: String): CloudFavoritesPage {
            reply.checkFavoriteReply("cloud_favorites_page", account)
            val page = reply.getJSONObject("cloudFavoritesPage")
            val key = page.getString("key")
            require(validFavoriteCursor(key)) { tr("云端返回了无效游标") }
            val changes = page.getJSONArray("changes")
            require(changes.length() <= 10_000) { tr("单页收藏数量超出限制") }
            return CloudFavoritesPage(reply, key, page.getBoolean("more"),
                List(changes.length()) { CloudFavorite(changes.getJSONObject(it)) })
        }
    }
}

/** Commit only parsed pages, preserving versioned tombstones to reject stale resurrection. */
internal class CloudFavoritesInventory(private val pageLimit: Int = 500) {
    var rows: Map<Long, CloudFavorite> = emptyMap(); private set
    var pages: List<JSONObject> = emptyList(); private set
    var cursor = ""; private set
    var more = true; private set
    var blocked = false; private set
    private val seen = mutableSetOf<String>()

    fun accept(page: CloudFavoritesPage, requestedCursor: String, reset: Boolean = false) {
        require(if (reset) requestedCursor.isEmpty() else !blocked && more && requestedCursor == cursor) {
            tr("收藏续页状态已变化")
        }
        rows = mergeFavoriteRows(if (reset) emptyMap() else rows, page.changes)
        if (reset) seen.clear()
        seen.add(requestedCursor)
        pages = (if (reset) emptyList() else pages) + page.reply
        cursor = page.key
        more = page.more
        blocked = more && (cursor.isEmpty() || cursor in seen || pages.size >= pageLimit)
    }

    /**
     * Merge a refreshed head page into the rows without touching the continuation state:
     * cursor, pages, more, blocked and seen stay exactly as they were, so the already loaded
     * tail remains reachable and the next append still starts from the old cursor.
     */
    fun overlay(changes: List<CloudFavorite>) {
        rows = mergeFavoriteRows(rows, changes)
    }
}

internal data class CloudFavoriteDetail(val reply: JSONObject, val record: JSONObject) {
    val id = record.uint("id", nonzero = true)
    val deleted = record.getBoolean("deleted")
    val title = record.getString("title")
    val body = record.getString("body")

    companion object {
        fun parse(reply: JSONObject, account: String, id: Long): CloudFavoriteDetail {
            reply.checkFavoriteReply("cloud_favorite_detail", account)
            val detail = CloudFavoriteDetail(reply, reply.getJSONObject("cloudFavoriteDetail"))
            require(detail.id == id) { tr("详情编号与请求不一致") }
            detail.record.uint("sequence")
            require(detail.title.toByteArray().size <= 256 && detail.body.toByteArray().size <= 8192) {
                tr("收藏详情超出限制")
            }
            val tags = detail.record.optJSONArray("tags")
            require(tags == null || (tags.length() <= 12 &&
                (0 until tags.length()).all { tags.getString(it).toByteArray().size <= 80 })) { tr("收藏详情标签无效") }
            val rich = detail.record.getJSONObject("rich")
            require(rich.optString("link").toByteArray().size <= 8192) { tr("收藏链接超出限制") }
            require(!detail.deleted || (detail.title.isEmpty() && detail.body.isEmpty() && tags == null &&
                !detail.record.getBoolean("editableText") && !detail.record.getBoolean("editableLink") &&
                rich.isNull("link") && detail.record.isNull("verifiedFavoriteSaveOperation"))) { tr("收藏详情删除标记无效") }
            return detail
        }
    }
}

internal fun validFavoriteCursor(cursor: String): Boolean = try {
    cursor.length <= 10_924 && Base64.encodeToString(Base64.decode(cursor, Base64.NO_WRAP), Base64.NO_WRAP) == cursor
} catch (_: IllegalArgumentException) { false }

/** 标签输入校验：中文或英文逗号分隔，最多 12 个，每个 1–80 字节，不允许重复。 */
internal fun validFavoriteTagList(raw: String): List<String> {
    val tags = raw.split('，', ',').map { it.trim() }.filter { it.isNotEmpty() }
    require(tags.size <= 12) { tr("标签最多 12 个") }
    require(tags.all { it.toByteArray().size in 1..80 }) { tr("每个标签 1–80 字节") }
    require(tags.none { tag -> tag.any { it.isISOControl() } }) { tr("标签不能包含控制字符") }
    require(tags.distinct().size == tags.size) { tr("标签不能重复") }
    return tags
}

internal fun validFavoriteTags(raw: String): Boolean = try {
    validFavoriteTagList(raw)
    true
} catch (_: IllegalArgumentException) { false }

private fun JSONObject.uint(name: String, nonzero: Boolean = false): Long {
    val raw = get(name)
    require(raw is Int || raw is Long) { tr("收藏字段 {0} 不是整数", name) }
    val value = (raw as Number).toLong()
    require(value in (if (nonzero) 1L else 0L)..0xffff_ffffL) { tr("收藏字段 {0} 无效", name) }
    return value
}

private fun JSONObject.checkFavoriteReply(kind: String, account: String) {
    check(optString("kind") == kind) {
        tr("收藏读取失败：{0}", optString("error").ifBlank { optString("kind", "unknown") })
    }
    check(getString("account") == account) { tr("收藏响应账号不一致") }
}

internal fun favoriteTypeTitle(type: Int): String = when (type) {
    1 -> tr("文字"); 2 -> tr("图片"); 3 -> tr("语音"); 4, 16 -> tr("视频"); 5 -> tr("链接")
    6 -> tr("位置"); 7 -> tr("音乐"); 8 -> tr("文件"); 9 -> tr("图书"); 10, 11 -> tr("商品")
    13 -> tr("联系人"); 14 -> tr("聊天记录"); 15 -> tr("电视"); 17 -> tr("名片"); 18 -> tr("笔记")
    19 -> tr("小程序"); 20 -> tr("视频号"); 21 -> tr("音乐视频"); 24 -> tr("轻应用")
    32, 33 -> tr("听一听"); else -> tr("其他 ({0})", type)
}
