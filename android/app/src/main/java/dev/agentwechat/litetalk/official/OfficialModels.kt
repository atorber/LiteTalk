package dev.agentwechat.litetalk.official

/**
 * 公众号 / 服务号中心的纯数据模型。
 *
 * 本文件与同包下的请求、解析、分页、状态文件都不 import android.* / androidx.*，
 * 只依赖 Kotlin 标准库与 org.json，宿主单测可以直接在 JVM 上运行。
 */

/** 公众号业务类型（对齐 Rust `directory::contact_view` 的 businessKind）。 */
enum class OfficialAccountKind { SERVICE, SUBSCRIPTION, OTHER }

/** 一篇公众号文章（对齐 Rust `BizArticleItem`）。 */
data class OfficialArticle(
    val title: String,
    val digest: String,
    val contentUrl: String,
    val coverUrl: String? = null,
    val coverUrlSquare: String? = null,
    val author: String? = null,
    val createTime: Long = 0L,
    val groupId: Long = 0L,
    val itemIndex: Int = 0,
    val itemShowType: Int = 0,
    val readNum: Long = 0L,
    val likeNum: Long = 0L,
) {
    /** iOS 把 itemShowType == 8 归到「贴图」页签。 */
    val isSticker: Boolean get() = itemShowType == STICKER_ITEM_SHOW_TYPE

    /** 列表缩略图：优先方形封面，其次普通封面。 */
    val thumbnailUrl: String?
        get() = coverUrlSquare?.takeIf { it.isNotBlank() } ?: coverUrl?.takeIf { it.isNotBlank() }

    companion object {
        const val STICKER_ITEM_SHOW_TYPE = 8
    }
}

/** 公众号菜单按钮（对齐 Rust `BizMenuButton`）。仅解析，菜单点击动作尚未移植。 */
data class OfficialMenuButton(
    val id: Long,
    val name: String,
    val key: String,
    val value: String,
    val buttonType: Int = 0,
    val actType: Int = 0,
    val showIconType: Int = 0,
    val nativeUrl: String? = null,
    val subButtons: List<OfficialMenuButton> = emptyList(),
)

/** 公众号资料（对齐 Rust `BizProfileReply`）。 */
data class OfficialProfile(
    val username: String,
    val nickname: String? = null,
    val brandIconUrl: String? = null,
    val serviceType: Int = 0,
    val originalArticleCount: Long = 0L,
    val friendSubscribeCount: Long = 0L,
    val originalContentStr: String? = null,
    val friendSubscribeStr: String? = null,
    val signature: String? = null,
    val verifyInfo: String? = null,
    val isVerified: Boolean = false,
    val region: String? = null,
    val isSubscribed: Boolean = false,
    val articles: List<OfficialArticle> = emptyList(),
    val menuButtons: List<OfficialMenuButton> = emptyList(),
    val nextOffsetBase64: String? = null,
    val hasMore: Boolean = false,
) {
    /** 展示名：昵称优先，缺失时退回账号标识。 */
    val displayTitle: String get() = nickname?.takeIf { it.isNotBlank() } ?: username

    /** serviceType == 1 即服务号（对齐 Rust `contact_view` 的 businessKind 判定）。 */
    val isServiceAccount: Boolean get() = serviceType == SERVICE_TYPE

    companion object {
        const val SERVICE_TYPE = 1
    }
}

/** 一条搜索结果（对齐 iOS `GlobalSearchResultPayload` 的常用字段）。 */
data class OfficialSearchItem(
    /** 稳定去重键，构造方式与 iOS `GlobalSearchResultPayload.id` 一致。 */
    val id: String,
    val title: String,
    val summary: String,
    val url: String,
    val source: String,
    val category: String,
    val bizUsername: String? = null,
    val iconUrl: String? = null,
    val itemType: String? = null,
    val weappUsername: String? = null,
    val weappPath: String? = null,
    val publishTime: String? = null,
    val verifiedInfo: String? = null,
)

/** 搜索回执（对齐 iOS `WebSearchPayload`）。 */
data class OfficialWebSearch(
    val items: List<OfficialSearchItem> = emptyList(),
    val suggestions: List<String> = emptyList(),
    val relatedQueries: List<String> = emptyList(),
    val nextOffset: Int? = null,
    val hasMore: Boolean = false,
    val sessionBufferBase64: String? = null,
)

/** 关注 / 取消关注回执。isSubscribed 为 null 表示回执缺字段，状态按请求值落地（对齐 iOS）。 */
data class OfficialFollowResult(
    val username: String,
    val isSubscribed: Boolean?,
)

/** 文章朗读回执（对齐 iOS `BizListenArticlePayload`）。 */
data class OfficialListenArticle(
    val ok: Boolean,
    val fallbackTts: Boolean,
    val listenId: String? = null,
    val audioUrl: String? = null,
    val title: String? = null,
    val summary: String? = null,
) {
    /** iOS 只在 ok && !fallbackTts && audioUrl 为 http(s) 时才认为拿到了可播放音频。 */
    val playable: Boolean get() = ok && !fallbackTts && OfficialLinks.openableUrl(audioUrl) != null
}

/** 通讯录目录的一页（对齐 Rust `directory` 回执）。 */
data class OfficialDirectoryPage(
    val contacts: Int,
    val rooms: Int,
    val more: Boolean,
    val identities: List<String>,
)

/** 通讯录里的联系人资料行（对齐 Rust `directory::contact_view` 的相关字段）。 */
data class OfficialContactProfile(
    val id: String,
    val displayName: String = "",
    val remark: String? = null,
    val nickname: String? = null,
    val businessKind: String? = null,
    val avatarDigest: String? = null,
) {
    /** 展示名：备注 > 昵称 > displayName > 账号标识。 */
    val title: String
        get() = remark?.takeIf { it.isNotBlank() }
            ?: nickname?.takeIf { it.isNotBlank() }
            ?: displayName.takeIf { it.isNotBlank() }
            ?: id
}

/** 订阅列表里的一行账号。 */
data class OfficialAccount(
    val id: String,
    val title: String,
    val kind: OfficialAccountKind,
    /** 未读数由宿主从本机会话存储提供，纯 Rust 请求拿不到。 */
    val unreadCount: Int = 0,
)

/** 服务号 / 订阅号两组账号。 */
data class OfficialAccountLists(
    val service: List<OfficialAccount>,
    val subscription: List<OfficialAccount>,
)

/** 订阅号更新流里的一篇文章（账号 + 文章）。 */
data class OfficialFeedArticle(
    val account: String,
    val accountTitle: String,
    val brandIconUrl: String?,
    val article: OfficialArticle,
) {
    /** iOS 的去重键：contentUrl 为空时退回「账号 + 标题」。 */
    val key: String get() = article.contentUrl.takeIf { it.isNotBlank() } ?: "$account\u0000${article.title}"
}

/** 一次请求的失败原因：code 为 Rust 回执的 error 码或本地约定的常量，message 为宿主抛出的可读文本。 */
data class OfficialFailure(
    val code: String,
    val message: String? = null,
)

/** 请求结果：成功带值，失败带 [OfficialFailure]。 */
sealed interface OfficialOutcome<out T> {
    data class Success<T>(val value: T) : OfficialOutcome<T>
    data class Failure(val failure: OfficialFailure) : OfficialOutcome<Nothing>

    companion object {
        const val CODE_MALFORMED = "malformed"
        const val CODE_UNEXPECTED_KIND = "unexpected_kind"
        const val CODE_UNKNOWN = "unknown"
        const val CODE_CALL_FAILED = "call_failed"
        const val CODE_LISTEN_UNAVAILABLE = "listen_unavailable"
    }
}

/** 失败时的原因；成功时为 null。 */
val OfficialOutcome<*>.failureOrNull: OfficialFailure?
    get() = (this as? OfficialOutcome.Failure)?.failure
