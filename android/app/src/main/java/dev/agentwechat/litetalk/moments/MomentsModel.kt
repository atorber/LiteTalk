package dev.agentwechat.litetalk.moments

import org.json.JSONArray
import org.json.JSONObject
import dev.agentwechat.litetalk.i18n.tr

/** Display-only projection. Download credentials and mutation intents never enter this feature. */
internal data class MomentComment(
    val author: String,
    val username: String,
    val content: String,
    val createdAt: Long,
    val replyUsername: String,
    val imageCount: Int,
    val emojiDescriptions: List<String>,
    /** Signed server comment id; null for legacy comments and for the wide-only form. */
    val id: Int?,
    /** Wide comment id (decimal u64 string) used when the signed id is absent. */
    val id2: String?,
    val replyCommentId: Int?,
    val replyCommentId2: String?,
)

internal data class MomentPost(
    val id: String,
    val publisher: String,
    val author: String,
    val createdAt: Long,
    val content: String,
    val location: String,
    val mediaCount: Int,
    val shareTitle: String,
    val shareSource: String,
    val likeCount: Long?,
    val commentCount: Long?,
    val likes: List<String>,
    val comments: List<MomentComment>,
    val deleted: Boolean,
    /** Content hash the write intents must echo; changing it invalidates every pending intent. */
    val version: String,
    /** null means the service has not reported this account's like state for the post. */
    val liked: Boolean?,
    /** 分享卡片可打开的地址：文章地址严格校验，否则退回通用 http(s)；null 表示不可打开。 */
    val shareUrl: String? = null,
    /** 分享卡片副标题（iOS LinkCard.summary）。 */
    val shareSubtitle: String = "",
)

internal data class MomentsSnapshot(val posts: List<MomentPost>, val more: Boolean, val limited: Boolean) {
    companion object {
        fun parse(value: JSONObject, account: String): MomentsSnapshot {
            require(value.getString("account") == account) { tr("朋友圈响应账号不匹配。") }
            val posts = value.getJSONArray("posts").objects(500).map(::parseMoment)
            require(posts.map { it.id }.distinct().size == posts.size) { tr("朋友圈列表包含重复动态。") }
            return MomentsSnapshot(posts, value.getBoolean("canLoadMore"), value.getBoolean("limited"))
        }
    }
}

internal fun parseMoment(value: JSONObject): MomentPost {
    val id = value.getString("id")
    require(id.toULongOrNull()?.let { it != 0uL && it.toString() == id } == true) { tr("朋友圈编号无效。") }
    val publisher = value.text("publisher", 256)
    require(publisher.isNotEmpty()) { tr("朋友圈作者缺失。") }
    val author = value.text("nickname", 1024).ifBlank { publisher }
    val version = value.getString("version")
    require(version.length == 64 && version.all { it in '0'..'9' || it in 'a'..'f' }) { tr("朋友圈版本无效。") }
    val likes = value.getJSONArray("likes").objects(4096).map { person ->
        val username = person.text("username", 256)
        require(username.isNotEmpty())
        person.text("nickname", 1024).ifBlank { username }
    }
    val comments = value.getJSONArray("comments").objects(4096).map { comment ->
        val username = comment.text("username", 256)
        require(username.isNotEmpty())
        val images = comment.optJSONArray("images")
        val emojis = comment.optJSONArray("emojis")
        require((images?.length() ?: 0) <= 16 && (emojis?.length() ?: 0) <= 16)
        MomentComment(
            comment.text("nickname", 1024).ifBlank { username }, username,
            comment.text("content", 16384), comment.seconds("created_at"),
            comment.optionalText("reply_username", 256), images?.length() ?: 0,
            emojis?.objects(16)?.map { it.optionalText("desc", 512).ifBlank { tr("表情") } } ?: emptyList(),
            comment.optionalInt("id"), comment.optionalText("id2", 32).takeIf(String::isNotEmpty),
            comment.optionalInt("reply_comment_id"),
            comment.optionalText("reply_comment_id2", 32).takeIf(String::isNotEmpty),
        )
    }
    require(likes.size + comments.size <= 4096)
    val location = value.optJSONObject("location")?.let {
        listOf(it.optionalText("city", 128), it.optionalText("poi_name", 256))
            .filter(String::isNotBlank).distinct().joinToString(" · ")
    }.orEmpty()
    val share = value.optJSONObject("share")
    val shareKind = share?.optionalText("kind", 64).orEmpty()
    val shareTitle = share?.let { it.optionalText("title", 4096).ifBlank { MomentShareLink.fallbackTitle(shareKind) } }.orEmpty()
    val shareSource = share?.let { MomentShareLink.sourceLabel(shareKind, it.optionalText("source", 1024)) }.orEmpty()
    val shareUrl = share?.let { MomentShareLink.openable(it.optionalText("public_url", 8192), it.optionalText("web_url", 8192)) }
    val shareSubtitle = share?.optionalText("subtitle", 1024).orEmpty()
    val count = value.getInt("media_count")
    require(count in 0..128)
    return MomentPost(
        id, publisher, author, value.seconds("created_at"), value.text("content", 65536), location, count,
        shareTitle,
        shareSource,
        value.count("like_count"), value.count("comment_count"), likes, comments,
        value.optBoolean("remote_deleted", false) || value.optBoolean("delete_accepted", false),
        version,
        if (value.has("liked") && !value.isNull("liked")) value.getBoolean("liked") else null,
        shareUrl,
        shareSubtitle,
    )
}

/** Feed success deliberately has no top-level account; the nested snapshot owns it. */
internal fun checkMomentsReply(reply: JSONObject, account: String, kind: String) {
    if (reply.has("account")) require(reply.getString("account") == account) { tr("朋友圈响应账号不匹配。") }
    val error = reply.optJSONObject("momentsReadError")
    if (error != null) {
        val message = when (error.optString("reason")) {
            "service_rejected" -> tr("朋友圈服务拒绝读取（编号 {0}），可稍后刷新。", error.opt("code"))
            "post_deleted" -> tr("该朋友圈已被服务端删除。")
            "invalid_page" -> tr("分页游标失效，请刷新列表。")
            else -> tr("朋友圈读取失败，请稍后刷新。")
        }
        throw IllegalStateException(message)
    }
    require(reply.optString("kind") == kind) {
        when (reply.optString("error")) {
            "cancelled" -> tr("当前读取会话已结束，请返回后重试。")
            "invalid_page" -> tr("分页游标失效，请刷新列表。")
            "approval_required", "invalid_state" -> tr("当前账号会话不可用，请重新连接。")
            else -> tr("未取得有效的朋友圈响应，请重试。")
        }
    }
}

private fun JSONArray.objects(max: Int): List<JSONObject> {
    require(length() <= max) { tr("朋友圈响应超过显示上限。") }
    return List(length()) { getJSONObject(it) }
}

private fun JSONObject.text(key: String, maxBytes: Int): String = getString(key).also {
    require(it.toByteArray(Charsets.UTF_8).size <= maxBytes) { tr("朋友圈字段长度无效。") }
}

private fun JSONObject.optionalText(key: String, maxBytes: Int): String =
    if (!has(key) || isNull(key)) "" else text(key, maxBytes)

private fun JSONObject.seconds(key: String): Long = getLong(key).also { require(it in 0..4294967295L) }
private fun JSONObject.optionalInt(key: String): Int? =
    if (!has(key) || isNull(key)) null else getInt(key)
private fun JSONObject.count(key: String): Long? =
    if (!has(key) || isNull(key)) null else getLong(key).also { require(it in 0..4294967295L) }
