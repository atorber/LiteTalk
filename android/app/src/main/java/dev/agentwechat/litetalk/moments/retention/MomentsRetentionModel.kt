package dev.agentwechat.litetalk.moments.retention

import dev.agentwechat.litetalk.moments.MomentComment
import dev.agentwechat.litetalk.moments.MomentCommentEmoji
import dev.agentwechat.litetalk.moments.MomentCommentImage
import dev.agentwechat.litetalk.moments.MomentMedia
import dev.agentwechat.litetalk.moments.MomentPost
import org.json.JSONArray
import org.json.JSONObject

/**
 * 一条本机保留的朋友圈记录（P02 本机留存，账号隔离）。
 *
 * [postJson] 是 [MomentPost] 的规范化投影（见 [MomentsRetentionCodec]，不是 Rust 原始回包）：
 * 只含展示用字段，不含媒体地址、下载密钥、认证信息或写入意图。
 * [version] 与 post 的内容版本（64 位小写 hex）一致；写入时用它确认同一份内容，
 * 读取时与 [postJson] 内的 version 交叉校验。[lastViewedAt] 是最近一次看到/刷新到该条目的
 * 本地时间（毫秒），也是 500 活跃窗口淘汰时的依据。[hidden] 只表示“已在本机删除/隐藏”，
 * 是纯本机标记，绝不触发云端删除。
 */
internal data class MomentsRetentionRecord(
    val account: String,
    val postId: String,
    val postJson: String,
    val version: String,
    val lastViewedAt: Long,
    val hidden: Boolean = false,
    val hiddenAt: Long = 0L,
) {
    val payloadBytes: Int get() = postJson.toByteArray(Charsets.UTF_8).size
}

/** [MomentsRetentionStore.saveFeed] 的结果。snapshot 已按隐藏标记过滤、按编号倒序，可直接摆回界面。 */
internal data class MomentsRetentionSaveResult(
    val snapshot: dev.agentwechat.litetalk.moments.MomentsSnapshot,
    /** 本次收下的新/更新投影片数量。 */
    val saved: Int,
    /** 因超过单条字节上限、内容非法或版本非法而未保存的数量。 */
    val skipped: Int,
    /** 因 500 活跃窗口或 24 MiB 总额上限而被淘汰的旧条目数量（含本次被新快照挤下的条目）。 */
    val evicted: Int,
)

/** 本机留存核验（纯本地校验与统计，不访问网络、不据此判断“服务端已删除”）。 */
internal data class MomentsRetentionVerification(
    val account: String,
    /** 该账号在表内的总行数。 */
    val total: Int,
    /** 能完整解码且 postId/version 一致的行数。 */
    val valid: Int,
    /** 解码失败、编号或版本不一致、重复编号的行数。 */
    val invalid: Int,
    /** 已标记为本机隐藏的行数。 */
    val hidden: Int,
    /** 超过 500 活跃窗口的多余行数；正常应恒为 0。 */
    val excess: Int,
    /** 该账号本机留存的 UTF-8 字节总数。 */
    val bytes: Long,
    /** 字节总数是否仍在该次核验给定的预算内（默认 24 MiB）。 */
    val withinBudget: Boolean = true,
    val oldestViewedAt: Long?,
    val newestViewedAt: Long?,
) {
    val active: Int get() = total - hidden
    val healthy: Boolean get() = invalid == 0 && excess == 0 && withinBudget
}

/**
 * 本机保留 JSON 的编解码器。
 *
 * 只序列化 [MomentPost] 的展示投影，字段名与 Kotlin 数据类一致。与 wire JSON 不同：
 * 这里保留了 username、原始 author、分享标题/副标题等所有展示字段，往返不丢字段。
 * 版本固定为 schema=1；带有该字段的其他值会被拒绝，避免误读未来格式。
 */
internal object MomentsRetentionCodec {
    const val SCHEMA = 1
    const val MAX_POST_BYTES = 1_048_576

    fun encode(post: MomentPost): String {
        val json = JSONObject()
        json.put("schema", SCHEMA)
        json.put("id", post.id)
        json.put("publisher", post.publisher)
        json.put("author", post.author)
        json.put("createdAt", post.createdAt)
        json.put("content", post.content)
        json.put("location", post.location)
        json.put("mediaCount", post.mediaCount)
        json.put("shareTitle", post.shareTitle)
        json.put("shareSource", post.shareSource)
        json.put("likeCount", post.likeCount ?: JSONObject.NULL)
        json.put("commentCount", post.commentCount ?: JSONObject.NULL)
        json.put("likes", JSONArray().also { array -> post.likes.forEach(array::put) })
        json.put("comments", JSONArray().also { array -> post.comments.forEach { array.put(encodeComment(it)) } })
        json.put("deleted", post.deleted)
        json.put("version", post.version)
        json.put("liked", post.liked ?: JSONObject.NULL)
        json.put("shareUrl", post.shareUrl ?: JSONObject.NULL)
        json.put("shareSubtitle", post.shareSubtitle)
        json.put("media", JSONArray().also { array -> post.media.forEach { array.put(encodeMedia(it)) } })
        json.put("mediaIssue", post.mediaIssue)
        return json.toString()
    }

    /** 解码并做最小完整性校验；坏行一律抛出 [IllegalArgumentException]，由调用方计入 invalid。 */
    fun decode(raw: String): MomentPost {
        require(raw.toByteArray(Charsets.UTF_8).size <= MAX_POST_BYTES) { "retained moment is too large" }
        return try {
            val json = JSONObject(raw)
            require(json.optInt("schema", 0) == SCHEMA) { "unsupported retained moment schema" }
            val id = json.getString("id")
            require(canonicalId(id)) { "invalid retained moment id" }
            val version = json.getString("version")
            require(validVersion(version)) { "invalid retained moment version" }
            val likes = json.getJSONArray("likes").let { array -> List(array.length()) { array.getString(it) } }
            val comments = json.getJSONArray("comments").let { array -> List(array.length()) { decodeComment(array.getJSONObject(it)) } }
            val media = json.getJSONArray("media").let { array -> List(array.length()) { decodeMedia(array.getJSONObject(it)) } }
            MomentPost(
                id = id,
                publisher = json.getString("publisher"),
                author = json.getString("author"),
                createdAt = json.getLong("createdAt"),
                content = json.getString("content"),
                location = json.getString("location"),
                mediaCount = json.getInt("mediaCount"),
                shareTitle = json.getString("shareTitle"),
                shareSource = json.getString("shareSource"),
                likeCount = json.nullableLong("likeCount"),
                commentCount = json.nullableLong("commentCount"),
                likes = likes,
                comments = comments,
                deleted = json.getBoolean("deleted"),
                version = version,
                liked = json.nullableBoolean("liked"),
                shareUrl = json.nullableString("shareUrl"),
                shareSubtitle = json.getString("shareSubtitle"),
                media = media,
                mediaIssue = json.getString("mediaIssue"),
            )
        } catch (error: IllegalArgumentException) {
            throw error
        } catch (error: Exception) {
            throw IllegalArgumentException("invalid retained moment json", error)
        }
    }

    fun canonicalId(value: String): Boolean =
        value.toULongOrNull()?.let { it != 0uL && it.toString() == value } == true

    fun validVersion(value: String): Boolean =
        value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' }

    private fun encodeComment(comment: MomentComment): JSONObject = JSONObject().also { json ->
        json.put("author", comment.author)
        json.put("username", comment.username)
        json.put("content", comment.content)
        json.put("createdAt", comment.createdAt)
        json.put("replyUsername", comment.replyUsername)
        json.put("images", JSONArray().also { array -> comment.images.forEach { array.put(encodeImage(it)) } })
        json.put("emojis", JSONArray().also { array -> comment.emojis.forEach { array.put(encodeEmoji(it)) } })
        json.put("imageCount", comment.imageCount)
        json.put("emojiDescriptions", JSONArray().also { array -> comment.emojiDescriptions.forEach(array::put) })
        json.put("id", comment.id ?: JSONObject.NULL)
        json.put("id2", comment.id2 ?: JSONObject.NULL)
        json.put("replyCommentId", comment.replyCommentId ?: JSONObject.NULL)
        json.put("replyCommentId2", comment.replyCommentId2 ?: JSONObject.NULL)
    }

    private fun decodeComment(json: JSONObject): MomentComment {
        val images = json.optJSONArray("images")?.let { array -> List(array.length()) { decodeImage(array.getJSONObject(it)) } }.orEmpty()
        val emojis = json.optJSONArray("emojis")?.let { array -> List(array.length()) { decodeEmoji(array.getJSONObject(it)) } }.orEmpty()
        val descriptions = json.optJSONArray("emojiDescriptions")?.let { array -> List(array.length()) { array.getString(it) } }
            ?: emojis.map { it.label }
        return MomentComment(
            author = json.getString("author"),
            username = json.getString("username"),
            content = json.getString("content"),
            createdAt = json.getLong("createdAt"),
            replyUsername = json.optString("replyUsername", ""),
            images = images,
            emojis = emojis,
            imageCount = json.optInt("imageCount", images.size),
            emojiDescriptions = descriptions,
            id = json.nullableInt("id"),
            id2 = json.nullableString("id2"),
            replyCommentId = json.nullableInt("replyCommentId"),
            replyCommentId2 = json.nullableString("replyCommentId2"),
        )
    }

    private fun encodeImage(image: MomentCommentImage): JSONObject = JSONObject().also { json ->
        json.put("index", image.index)
        json.put("cacheKey", image.cacheKey ?: JSONObject.NULL)
        json.put("width", image.width ?: JSONObject.NULL)
        json.put("height", image.height ?: JSONObject.NULL)
        json.put("previewAvailable", image.previewAvailable)
        json.put("originalAvailable", image.originalAvailable)
        json.put("sourceHosts", JSONArray().also { array -> image.sourceHosts.forEach(array::put) })
        json.put("unavailableReason", image.unavailableReason ?: JSONObject.NULL)
    }

    private fun decodeImage(json: JSONObject): MomentCommentImage = MomentCommentImage(
        index = json.getInt("index"),
        cacheKey = json.nullableString("cacheKey"),
        width = json.nullableInt("width"),
        height = json.nullableInt("height"),
        previewAvailable = json.getBoolean("previewAvailable"),
        originalAvailable = json.getBoolean("originalAvailable"),
        sourceHosts = stringList(json.optJSONArray("sourceHosts")),
        unavailableReason = json.nullableString("unavailableReason"),
    )

    private fun encodeEmoji(emoji: MomentCommentEmoji): JSONObject = JSONObject().also { json ->
        json.put("index", emoji.index)
        json.put("md5", emoji.md5)
        json.put("width", emoji.width ?: JSONObject.NULL)
        json.put("height", emoji.height ?: JSONObject.NULL)
        json.put("size", emoji.size ?: JSONObject.NULL)
        json.put("desc", emoji.desc)
        json.put("available", emoji.available)
    }

    private fun decodeEmoji(json: JSONObject): MomentCommentEmoji = MomentCommentEmoji(
        index = json.getInt("index"),
        md5 = json.getString("md5"),
        width = json.nullableInt("width"),
        height = json.nullableInt("height"),
        size = json.nullableInt("size"),
        desc = json.getString("desc"),
        available = json.getBoolean("available"),
    )

    private fun encodeMedia(media: MomentMedia): JSONObject = JSONObject().also { json ->
        json.put("index", media.index)
        json.put("cacheKey", media.cacheKey ?: JSONObject.NULL)
        json.put("mediaType", media.mediaType ?: JSONObject.NULL)
        json.put("width", media.width ?: JSONObject.NULL)
        json.put("height", media.height ?: JSONObject.NULL)
        json.put("previewAvailable", media.previewAvailable)
        json.put("originalAvailable", media.originalAvailable)
        json.put("sourceHosts", JSONArray().also { array -> media.sourceHosts.forEach(array::put) })
        json.put("unavailableReason", media.unavailableReason ?: JSONObject.NULL)
    }

    private fun decodeMedia(json: JSONObject): MomentMedia = MomentMedia(
        index = json.getInt("index"),
        cacheKey = json.nullableString("cacheKey"),
        mediaType = json.nullableInt("mediaType"),
        width = json.nullableInt("width"),
        height = json.nullableInt("height"),
        previewAvailable = json.getBoolean("previewAvailable"),
        originalAvailable = json.getBoolean("originalAvailable"),
        sourceHosts = stringList(json.optJSONArray("sourceHosts")),
        unavailableReason = json.nullableString("unavailableReason"),
    )

    private fun stringList(array: JSONArray?): List<String> =
        if (array == null) emptyList() else List(array.length()) { array.getString(it) }

    private fun JSONObject.nullableString(name: String): String? =
        if (!has(name) || isNull(name)) null else getString(name)

    private fun JSONObject.nullableInt(name: String): Int? =
        if (!has(name) || isNull(name)) null else getInt(name)

    private fun JSONObject.nullableLong(name: String): Long? =
        if (!has(name) || isNull(name)) null else getLong(name)

    private fun JSONObject.nullableBoolean(name: String): Boolean? =
        if (!has(name) || isNull(name)) null else getBoolean(name)
}
