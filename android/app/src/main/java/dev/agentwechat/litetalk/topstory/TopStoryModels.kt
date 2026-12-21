package dev.agentwechat.litetalk.topstory

/**
 * 「看一看」（TopStory）的数据模型（纯 Kotlin）。
 *
 * 字段名与 Rust `ecosystem_ext::TopStoryReply / TopStoryItem /`
 * `TopStoryCommentItem / FinderFeedSummary` 的 serde camelCase 输出一一对应。
 */

/** 看一看的四个频道；[op] 是 topstory_action 的 op 字面量。 */
internal enum class TopStoryFeedTab(val op: String, val key: String) {
    Friends("friends", "friends"),
    Recommend("recommend", "recommend"),
    BizRecommend("biz_recommend", "bizRecommend"),
    Video("video", "video"),
    ;

    companion object {
        fun fromKey(key: String): TopStoryFeedTab? = entries.firstOrNull { it.key == key }
    }
}

/** 「不看他」/「不让他看」隐私名单的 block_type 及 set_colike_block 的 add/remove action。 */
internal enum class TopStoryBlockKind(val wire: Int, val addAction: Int, val removeAction: Int) {
    Hide(1, 1, 2),
    Block(3, 3, 4),
}

internal data class TopStoryComment(
    val commentId: String,
    val nickname: String,
    val content: String,
    val avatarUrl: String? = null,
    val replyTo: String? = null,
    val likeCount: Int = 0,
    val isLiked: Boolean = false,
    val isMine: Boolean = false,
    val createTime: Long = 0L,
) {
    /** iOS TopStoryCommentPayload.id：commentId 为空时用时间-昵称-内容兜底。 */
    val id: String
        get() = if (commentId.isEmpty()) "$createTime-$nickname-$content" else commentId
}

internal data class TopStoryFinderFeed(
    val objectId: String,
    val nonceId: String,
    val username: String,
    val nickname: String,
    val description: String,
    val coverUrl: String? = null,
    val mediaUrl: String? = null,
    val likeCount: Int = 0,
    val commentCount: Int = 0,
    val decodeKey: String? = null,
    val durationSecs: Int = 0,
    val favCount: Int? = null,
    val favByMe: Boolean? = null,
    val likedByMe: Boolean? = null,
    val avatarUrl: String? = null,
) {
    val id: String get() = objectId + nonceId
}

internal data class TopStoryItem(
    val docId: String = "",
    val title: String = "",
    val summary: String = "",
    val url: String = "",
    val source: String = "",
    val sourceAvatar: String? = null,
    val thumbUrls: List<String> = emptyList(),
    val publishTime: String? = null,
    val wowCount: Int = 0,
    val commentCount: Int = 0,
    val isWow: Boolean = false,
    val friendNames: List<String> = emptyList(),
    val friendAvatars: List<String> = emptyList(),
    val friendComment: String? = null,
    val tagLabel: String? = null,
    val itemType: String = "",
    val objectBuffer: String? = null,
    val finderFeed: TopStoryFinderFeed? = null,
    val comments: List<TopStoryComment> = emptyList(),
) {
    /** iOS TopStoryItemPayload.id：docId 为空时用 url-title 兜底。 */
    val id: String get() = if (docId.isEmpty()) "$url-$title" else docId

    /** 请求里 doc_id 的取值：docId 为空时退回 url（与 iOS 的 docIdentifier 一致）。 */
    val docKey: String get() = docId.ifEmpty { url }

    val isVideo: Boolean get() = finderFeed != null || itemType == "video"

    /** 视频封面：finderFeed.coverUrl 优先，其次第一张缩略图。 */
    val coverUrl: String?
        get() = finderFeed?.coverUrl?.takeIf { it.isNotBlank() }
            ?: thumbUrls.firstOrNull { it.isNotBlank() }
}

/** topstory_action 回执内的 topStory 对象。 */
internal data class TopStoryReply(
    val items: List<TopStoryItem> = emptyList(),
    val nextOffset: Int = 0,
    val lastBufferBase64: String? = null,
    val hasMore: Boolean = false,
    val message: String? = null,
    val comments: List<TopStoryComment> = emptyList(),
    val blockUsernames: List<String> = emptyList(),
    val blockVersion: Long = 0L,
)

internal data class TopStoryFailure(val code: String, val message: String?) {
    /** 展示给用户的一句话：优先 Rust 的 message，其次本地错误码。 */
    val display: String get() = message?.trim()?.takeIf { it.isNotEmpty() } ?: code
}

internal sealed interface TopStoryOutcome<out T> {
    data class Success<T>(val value: T) : TopStoryOutcome<T>
    data class Failure(val failure: TopStoryFailure) : TopStoryOutcome<Nothing>
}

internal object TopStoryErrorCodes {
    const val MALFORMED = "malformed_reply"
    const val UNEXPECTED_KIND = "unexpected_kind"
    const val CALL_FAILED = "call_failed"
}
