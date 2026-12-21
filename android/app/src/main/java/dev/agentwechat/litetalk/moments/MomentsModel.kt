package dev.agentwechat.litetalk.moments

import org.json.JSONArray
import org.json.JSONObject
import dev.agentwechat.litetalk.i18n.tr

/**
 * 朋友圈动态的媒体条目：只含展示元数据，源地址与密钥只存在于 Rust 侧已认证快照。
 * [valid] 与 iOS MomentMedia.valid 相同：尺寸 1..32768、cacheKey 为 64 位小写 hex、index < 128、
 * 来源域名 ≤2 个且每项 ≤253 字节仅 [0-9A-Za-z._-]、不可用原因 ≤64。
 */
internal data class MomentMedia(
    val index: Int,
    val cacheKey: String?,
    val mediaType: Int?,
    val width: Int?,
    val height: Int?,
    val previewAvailable: Boolean,
    val originalAvailable: Boolean,
    val sourceHosts: List<String>,
    val unavailableReason: String?,
) {
    val valid: Boolean
        get() = isValidIndex(index, MAX_POST_MEDIA) && isValidShape(cacheKey, width, height, sourceHosts, unavailableReason)

    /** 该条目能否按 [preview] 请求下载：有效、有缓存键且对应规格可用。 */
    fun loadable(preview: Boolean): Boolean =
        valid && !cacheKey.isNullOrEmpty() && (if (preview) previewAvailable else originalAvailable)

    /** iOS：mediaType == 6 为视频动态。 */
    val isVideo: Boolean get() = mediaType == MEDIA_TYPE_VIDEO

    /** 宽高比（服务端未给出尺寸时按视频 16:9、图片 [fallback] 估算，与 iOS 一致）。 */
    fun aspectRatio(fallback: Float = 1f): Float {
        val w = width?.takeIf { it > 0 }
        val h = height?.takeIf { it > 0 }
        if (w != null && h != null) return w.toFloat() / h.toFloat()
        return if (isVideo) 16f / 9f else fallback
    }

    val sourceIssue: String get() = sourceIssue(sourceHosts, unavailableReason)

    companion object {
        const val MAX_POST_MEDIA = 128
        const val MAX_COMMENT_MEDIA = 16
        const val MAX_SOURCE_HOSTS = 2
        const val MAX_UNAVAILABLE_REASON = 64
        const val MEDIA_TYPE_VIDEO = 6

        internal fun isValidIndex(index: Int, max: Int): Boolean = index in 0 until max

        internal fun isValidDimension(value: Int?): Boolean = value == null || value in 1..32768

        internal fun isValidShape(cacheKey: String?, width: Int?, height: Int?, sourceHosts: List<String>, unavailableReason: String?): Boolean =
            isValidDimension(width) && isValidDimension(height) && validCacheKey(cacheKey) &&
                sourceHosts.size <= MAX_SOURCE_HOSTS && sourceHosts.all(::validHost) &&
                (unavailableReason?.length ?: 0) <= MAX_UNAVAILABLE_REASON

        internal fun validCacheKey(value: String?): Boolean =
            value == null || (value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' })

        internal fun validHost(host: String): Boolean =
            host.toByteArray(Charsets.UTF_8).size <= 253 &&
                host.all { it in '0'..'9' || it in 'a'..'z' || it in 'A'..'Z' || it == '-' || it == '.' || it == '_' }

        /** 宽松解析：畸形条目解析成 index=-1 的无效条目，而不是让整条动态解析失败。 */
        internal fun parse(value: JSONObject, max: Int): MomentMedia = MomentMedia(
            index = boundedIndex(value, max),
            cacheKey = value.optionalText("cache_key", 128).ifEmpty { null },
            mediaType = value.optionalInt("media_type"),
            width = value.optionalInt("width"),
            height = value.optionalInt("height"),
            previewAvailable = value.optBoolean("preview_available", false),
            originalAvailable = value.optBoolean("original_available", false),
            sourceHosts = value.optJSONArray("source_hosts")?.let { array ->
                require(array.length() <= 16) { tr("朋友圈媒体来源超过显示上限。") }
                List(array.length()) { array.optString(it) }
            }.orEmpty(),
            unavailableReason = value.optionalText("unavailable_reason", MAX_UNAVAILABLE_REASON).ifEmpty { null },
        )

        /** 来源不可用的诊断文案，与 iOS sourceIssue 一致。 */
        internal fun sourceIssue(sourceHosts: List<String>, unavailableReason: String?): String {
            if (sourceHosts.isNotEmpty()) return tr("[SRC] 域名/地址未获准：{0}", sourceHosts.joinToString(", "))
            return if (unavailableReason == "invalid_address") tr("[SRC] 媒体地址格式无效") else tr("[SRC] 未找到媒体链接")
        }

        internal fun parseCommentImage(value: JSONObject): MomentCommentImage = MomentCommentImage(
            boundedIndex(value, MAX_COMMENT_MEDIA),
            value.optionalText("cache_key", 128).ifEmpty { null },
            value.optionalInt("width"), value.optionalInt("height"),
            value.optBoolean("preview_available", false), value.optBoolean("original_available", false),
            value.optJSONArray("source_hosts")?.let { array -> List(array.length()) { array.optString(it) } }.orEmpty(),
            value.optionalText("unavailable_reason", MAX_UNAVAILABLE_REASON).ifEmpty { null },
        )

        internal fun parseCommentEmoji(value: JSONObject): MomentCommentEmoji = MomentCommentEmoji(
            boundedIndex(value, MAX_COMMENT_MEDIA),
            value.optionalText("md5", 128), value.optionalInt("width"), value.optionalInt("height"), value.optionalInt("size"),
            value.optionalText("desc", 512), value.optBoolean("available", false),
        )

        private fun boundedIndex(value: JSONObject, max: Int): Int =
            value.optInt("index", -1).takeIf { it >= 0 && it < max } ?: -1
    }
}

/** 评论附带的图片：只含展示元数据；无效条目只展示不可用原因，不参与下载。 */
internal data class MomentCommentImage(
    val index: Int,
    val cacheKey: String?,
    val width: Int?,
    val height: Int?,
    val previewAvailable: Boolean,
    val originalAvailable: Boolean,
    val sourceHosts: List<String>,
    val unavailableReason: String?,
) {
    val valid: Boolean
        get() = MomentMedia.isValidIndex(index, MomentMedia.MAX_COMMENT_MEDIA) &&
            MomentMedia.isValidShape(cacheKey, width, height, sourceHosts, unavailableReason)

    fun loadable(preview: Boolean): Boolean =
        valid && !cacheKey.isNullOrEmpty() && (if (preview) previewAvailable else originalAvailable)

    val aspectRatio: Float
        get() {
            val w = width?.takeIf { it > 0 }
            val h = height?.takeIf { it > 0 }
            return if (w != null && h != null) w.toFloat() / h.toFloat() else 1f
        }

    val sourceIssue: String get() = MomentMedia.sourceIssue(sourceHosts, unavailableReason)
}

/** 评论附带的表情：展示元数据；[available] 为 false 表示服务端未提供可用来源。 */
internal data class MomentCommentEmoji(
    val index: Int,
    val md5: String,
    val width: Int?,
    val height: Int?,
    val size: Int?,
    val desc: String,
    val available: Boolean,
) {
    val valid: Boolean
        get() = MomentMedia.isValidIndex(index, MomentMedia.MAX_COMMENT_MEDIA) && md5.toByteArray(Charsets.UTF_8).size <= 128 &&
            desc.toByteArray(Charsets.UTF_8).size <= 512 && MomentMedia.isValidDimension(width) && MomentMedia.isValidDimension(height)

    val label: String get() = desc.ifBlank { tr("表情") }
}

/* Display-only projection. Download credentials and mutation intents never enter this feature. */
internal data class MomentComment(
    val author: String,
    val username: String,
    val content: String,
    val createdAt: Long,
    val replyUsername: String,
    val images: List<MomentCommentImage> = emptyList(),
    val emojis: List<MomentCommentEmoji> = emptyList(),
    val imageCount: Int = images.size,
    val emojiDescriptions: List<String> = emojis.map { it.label },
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
    /** 动态媒体条目（服务端顺序，已按 index 去重）；空表示服务端未返回媒体元数据。 */
    val media: List<MomentMedia> = emptyList(),
    /** 服务端对媒体缺失/不可用的说明（≤256 字节）；没有则为空串。 */
    val mediaIssue: String = "",
) {
    /** 媒体元数据与 media_count 一一匹配且全部有效；否则 UI 显示「元数据未匹配」与 [mediaIssue]。 */
    val mediaMatched: Boolean get() = media.size == mediaCount && media.all { it.valid }

    /** 元数据未匹配时的说明，对应 iOS「N 项媒体的元数据未匹配」+ mediaIssue。 */
    val mediaNotice: String?
        get() = if (mediaMatched) null
        else tr("{0} 项媒体的元数据未匹配", mediaCount) + if (mediaIssue.isNotBlank()) " · " + mediaIssue else ""
}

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
        val images = comment.optJSONArray("images")?.objects(16)?.map(MomentMedia::parseCommentImage).orEmpty()
        val emojis = comment.optJSONArray("emojis")?.objects(16)?.map(MomentMedia::parseCommentEmoji).orEmpty()
        MomentComment(
            author = comment.text("nickname", 1024).ifBlank { username },
            username = username,
            content = comment.text("content", 16384),
            createdAt = comment.seconds("created_at"),
            replyUsername = comment.optionalText("reply_username", 256),
            images = images,
            emojis = emojis,
            id = comment.optionalInt("id"),
            id2 = comment.optionalText("id2", 32).takeIf(String::isNotEmpty),
            replyCommentId = comment.optionalInt("reply_comment_id"),
            replyCommentId2 = comment.optionalText("reply_comment_id2", 32).takeIf(String::isNotEmpty),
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
    require(count in 0..MomentMedia.MAX_POST_MEDIA)
    val media = value.optJSONArray("media")?.objects(MomentMedia.MAX_POST_MEDIA)?.map { MomentMedia.parse(it, MomentMedia.MAX_POST_MEDIA) }
        .orEmpty()
        // iOS 对重复 index 判整条无效；这里保留首个条目，mediaMatched 会因数量不符显示「元数据未匹配」。
        .distinctBy { it.index }
    val mediaIssue = value.optionalText("media_issue", 256)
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
        media,
        mediaIssue,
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
