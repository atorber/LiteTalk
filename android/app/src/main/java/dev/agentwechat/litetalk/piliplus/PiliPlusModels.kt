package dev.agentwechat.litetalk.piliplus

/**
 * PiliPlus（B 站）首批移植的数据模型。
 *
 * 与 iOS `PiliPlusModels.swift` 的字段一一对应。本文件是纯数据层：不 import android.* / androidx.*，
 * 因此可以直接在宿主单测里构造与断言。
 *
 * 说明：凡是 iOS 侧用中文字面量兜底的字段（例如缺省昵称「用户」），这里一律留空字符串，
 * 由界面层用 `tr(...)` 兜底，避免把面向用户的文案写进纯逻辑层。
 */

/** 登录凭据，对应 iOS `PiliCredentials`（首批只用到 Cookie 相关字段）。 */
internal data class PiliCredentials(
    val sessdata: String = "",
    val biliJct: String = "",
    val dedeUserID: String = "",
    val buvid3: String = "",
    val buvid4: String = "",
) {
    /** 与 iOS 一致：SESSDATA 与 bili_jct 同时非空才算已登录。 */
    val isLoggedIn: Boolean get() = sessdata.isNotEmpty() && biliJct.isNotEmpty()

    /** 按 Cookie 名覆盖单个字段；未知名字忽略（对应 iOS `switch c.name`）。 */
    fun withCookie(name: String, value: String): PiliCredentials = when (name) {
        "SESSDATA" -> copy(sessdata = value)
        "bili_jct" -> copy(biliJct = value)
        "DedeUserID" -> copy(dedeUserID = value)
        "buvid3" -> copy(buvid3 = value)
        "buvid4" -> copy(buvid4 = value)
        else -> this
    }

    /** 仅在该字段为空时写入（对应扫码登录后回跳 URL 的补齐规则）。 */
    fun fillCookieIfEmpty(name: String, value: String): PiliCredentials = when (name) {
        "SESSDATA" -> if (sessdata.isEmpty()) copy(sessdata = value) else this
        "bili_jct" -> if (biliJct.isEmpty()) copy(biliJct = value) else this
        "DedeUserID" -> if (dedeUserID.isEmpty()) copy(dedeUserID = value) else this
        else -> this
    }
}

/** 已登录账号快照，对应 iOS `PiliAccountSession`。 */
internal data class PiliAccountSession(
    val mid: Long,
    val uname: String,
    val face: String,
    val level: Int,
    val vipStatus: Int,
    val coinCount: Double,
    val isLogin: Boolean,
)

/** 扫码登录会话：二维码内容是一个登录链接，`qrcodeKey` 用于轮询。 */
internal data class PiliQrLoginSession(val url: String, val qrcodeKey: String)

/** 扫码轮询状态，对应 iOS `QRLoginPollState`。 */
internal sealed interface PiliQrPollState {
    /** 二维码已生成、等待扫码（86101）。 */
    object WaitingScan : PiliQrPollState

    /** 已扫码、等待手机端确认（86090）。 */
    object ScannedNeedConfirm : PiliQrPollState

    /** 二维码已过期（86038）。 */
    object Expired : PiliQrPollState

    /** 登录成功并已拉取到账号信息（0）。 */
    data class Succeeded(val session: PiliAccountSession) : PiliQrPollState
}

/** 视频分 P，对应 iOS `PiliVideoPage`。 */
internal data class PiliVideoPage(
    val cid: Long,
    val page: Int,
    val part: String,
    val duration: Int,
)

/** 视频条目，对应 iOS `PiliVideoItem`。 */
internal data class PiliVideoItem(
    val aid: Long,
    val bvid: String,
    val cid: Long,
    val title: String,
    val desc: String,
    val coverURL: String,
    val authorName: String,
    val authorMid: Long,
    val authorFace: String,
    val durationSeconds: Int,
    val viewCount: Long,
    val danmakuCount: Long,
    val likeCount: Long,
    val coinCount: Long = 0,
    val favCount: Long = 0,
    val shareCount: Long = 0,
    val pubDate: Long = 0,
    val tname: String = "",
    val rcmdReason: String = "",
    val pages: List<PiliVideoPage> = emptyList(),
) {
    /** 稳定标识：优先 bvid，否则 `av<aid>`。 */
    val id: String get() = if (bvid.isNotEmpty()) bvid else "av$aid"
}

/** 视频详情，对应 iOS `PiliVideoDetail`（不含点赞/投币/收藏等写操作状态）。 */
internal data class PiliVideoDetail(
    val video: PiliVideoItem,
    val followerCount: Long,
    val following: Boolean,
    val tags: List<String>,
    val related: List<PiliVideoItem>,
    val argueMsg: String,
)

/** 可选清晰度，对应 iOS `PiliQualityOption`。 */
internal data class PiliQualityOption(val qn: Int, val label: String)

/** 播放流，对应 iOS `PiliPlayStream`（本批只处理 durl 直链，不做 HLS）。 */
internal data class PiliPlayStream(
    val url: String,
    val quality: Int,
    val qualityLabel: String,
    val availableQualities: List<PiliQualityOption>,
    val headers: Map<String, String>,
)

/** 弹幕模式，对应 iOS `PiliDanmakuItem.Mode`。 */
internal enum class PiliDanmakuMode(val rawValue: Int) {
    Scroll(1),
    Bottom(4),
    Top(5),
    Advanced(7),
    ;

    companion object {
        /** 未知模式按滚动弹幕处理（与 iOS `?? .scroll` 一致）。 */
        fun fromRaw(raw: Int): PiliDanmakuMode = entries.firstOrNull { it.rawValue == raw } ?: Scroll
    }
}

/** 单条弹幕，对应 iOS `PiliDanmakuItem`。 */
internal data class PiliDanmakuItem(
    val id: String,
    val timeSeconds: Double,
    val mode: PiliDanmakuMode,
    val fontSize: Double,
    val colorRGB: Long,
    val text: String,
    val rawDmid: Long,
    val userHash: String,
    val pool: Int,
)

/** 评论配图，对应 iOS `PiliReplyPicture`。 */
internal data class PiliReplyPicture(val imgSrc: String, val imgWidth: Int, val imgHeight: Int)

/** 评论条目，对应 iOS `PiliReplyItem`。 */
internal data class PiliReplyItem(
    val rpid: Long,
    val oid: Long,
    val uname: String,
    val mid: Long,
    val avatar: String,
    val message: String,
    val likeCount: Long,
    val liked: Boolean,
    val ctime: Long,
    val location: String,
    val subReplyCount: Int,
    val subReplies: List<PiliReplyItem>,
    val pictures: List<PiliReplyPicture>,
    val isGoods: Boolean,
    val upLiked: Boolean,
    val memberLevel: Int,
    val medalName: String,
    val medalLevel: Int,
    val emoteMap: Map<String, String>,
)

/** 热搜词条，对应 iOS `PiliSearchHotItem`。 */
internal data class PiliSearchHotItem(val keyword: String, val showName: String, val iconURL: String)

/** 用户搜索结果，对应 iOS `PiliSearchUserItem`。 */
internal data class PiliSearchUserItem(
    val mid: Long,
    val uname: String,
    val sign: String,
    val avatar: String,
    val fans: Long,
    val videos: Long,
    val isFollowed: Boolean,
)

/** 番剧 / PGC 搜索结果，对应 iOS `PiliBangumiItem`（搜索页精简版）。 */
internal data class PiliBangumiItem(
    val seasonId: Long,
    val title: String,
    val coverURL: String,
    val badge: String,
    val newEpDesc: String,
    val score: String,
    val viewCount: Long,
    val firstAid: Long,
    val firstBvid: String,
    val firstCid: Long,
)

/** 专栏搜索结果，对应 iOS `PiliArticleListItem`（搜索页精简版）。 */
internal data class PiliArticleItem(
    val cvId: Long,
    val title: String,
    val summary: String,
    val coverURL: String,
    val authorName: String,
    val viewCount: Long,
    val likeCount: Long,
)

/** 「综合」搜索的混合结果，对应 iOS `PiliSearchAllResult`。 */
internal data class PiliSearchAllResult(
    val videos: List<PiliVideoItem> = emptyList(),
    val users: List<PiliSearchUserItem> = emptyList(),
    val bangumi: List<PiliBangumiItem> = emptyList(),
    val liveRooms: List<PiliLiveRoomItem> = emptyList(),
)

/** 直播间条目，对应 iOS `PiliLiveRoomItem`。 */
internal data class PiliLiveRoomItem(
    val roomid: Long,
    val uid: Long,
    val title: String,
    val uname: String,
    val face: String,
    val coverURL: String,
    val areaName: String,
    val parentAreaName: String,
    val online: Long,
)

/** 排行榜分区，对应 iOS `PiliRankingPartition`（rid 取值与 iOS 一致）。 */
internal enum class PiliRankingPartition(val rid: Int) {
    All(0),
    Douga(1),
    Music(3),
    Game(4),
    Knowledge(36),
    Tech(188),
    Life(160),
    Food(211),
    Kichiku(119),
    Cinephile(181),
}

/** 首页信息流分类（本批实现推荐 / 热门 / 排行 / 直播；番剧属未实现范围）。 */
internal enum class PiliFeedCategory { Recommend, Popular, Ranking, Live }

/** 搜索结果页签：综合 / 视频 / UP 主 / 直播 / 番剧 / 专栏。 */
internal enum class PiliSearchTab(val searchType: String) {
    All("all"),
    Video("video"),
    BiliUser("bili_user"),
    Live("live_room"),
    Bangumi("media_bangumi"),
    Article("article"),
}

/**
 * 接口错误类型，对应 iOS `PiliAPIError`。
 *
 * 纯逻辑层只带「类型 + 参数」，面向用户的文案由界面层用 `tr(...)` 生成，
 * 这样纯逻辑层不需要依赖 i18n / Compose。
 */
internal enum class PiliErrorKind {
    /** 无效的请求地址。 */
    InvalidUrl,

    /** 网络请求失败。 */
    Network,

    /** 接口返回非 0 code。 */
    Server,

    /** 响应数据解析失败。 */
    DecodeFailed,

    /** 需要先登录。 */
    LoginRequired,

    /** 未获取到可播放的音视频流。 */
    NoPlayableStream,

    /** 粘贴的 Cookie 缺少 SESSDATA 或 bili_jct。 */
    MissingCookieFields,

    /** 登录态已失效。 */
    LoginExpired,

    /** 扫码登录异常。 */
    QrLoginFailed,
}

/** 接口异常：界面层按 [kind] 与参数渲染文案。 */
internal class PiliApiException(
    val kind: PiliErrorKind,
    val code: Int = 0,
    val serverMessage: String = "",
    val networkDetail: String = "",
) : Exception("${kind.name}(code=$code, server=$serverMessage, network=$networkDetail)")
