package dev.agentwechat.litetalk.wallet

/**
 * 卡包与微信运动（iOS CardAndWeRunPanel）的数据模型。
 * 字段与 rust/crates/protocol-bridge/src/mobile_features.rs 的 mobile_feature 回执一致（camelCase）。
 */

/** 微信运动排行榜中的一位好友（WeRunRankEntry）。 */
internal data class WeRunRankEntry(
    val username: String = "",
    val nickname: String = "",
    val steps: Int = 0,
    val rank: Int = 0,
    val likeCount: Int = 0,
    val likedByMe: Boolean = false,
) {
    /** 昵称为空时回退到微信号。 */
    val displayName: String get() = nickname.ifBlank { username }
}

/** werun_rank 回执里的 rankMeta（WeRunRankReply 的非 entries 部分）。 */
internal data class WeRunRankMeta(
    val rankId: String? = null,
    val championCoverUrl: String? = null,
    val championMotto: String? = null,
    val donationUrl: String? = null,
    val myCoverUrl: String? = null,
) {
    /** 点赞请求里 rank_id 的空值回退（iOS: rankMeta?.rankId ?? ""）。 */
    val safeRankId: String get() = rankId.orEmpty()
}

/** werun_rank 的完整回执：排行榜与元信息。 */
internal data class WeRunRankBoard(
    val entries: List<WeRunRankEntry> = emptyList(),
    val meta: WeRunRankMeta? = null,
)

/** 微信运动主页上的一个跳转按钮（WeRunActionButton）。 */
internal data class WeRunActionButton(
    val title: String = "",
    val url: String = "",
    val iconUrl: String? = null,
)

/** 近期某天的步数（WeRunStepDay）。 */
internal data class WeRunStepDay(
    val timestamp: Long = 0L,
    val steps: Int = 0,
)

/** 给某天点赞的好友（WeRunLikeUser）。 */
internal data class WeRunLikeUser(
    val username: String = "",
    val timestamp: Long = 0L,
)

/** 微信运动好友主页资料（WeRunUserProfile）。 */
internal data class WeRunUserProfile(
    val username: String = "",
    val coverUrl: String? = null,
    val motto: String? = null,
    val todaySteps: Int = 0,
    val rank: Int = 0,
    val likeCount: Int = 0,
    val isLiked: Boolean = false,
    val isLikedCover: Boolean = false,
    val isFollower: Boolean = false,
    val donationUrl: String? = null,
    val buttons: List<WeRunActionButton> = emptyList(),
    val follows: List<String> = emptyList(),
    val recentSteps: List<WeRunStepDay> = emptyList(),
    val likeList: List<WeRunLikeUser> = emptyList(),
)

/** 微信运动历史里的一天（WeRunHistoryDay）。 */
internal data class WeRunHistoryDay(
    val timestamp: Long = 0L,
    val steps: Int = 0,
    val rankDesc: String = "",
    val likeCount: Int = 0,
    val sportGoal: Int = 0,
    val isLike: Boolean = false,
    val likeList: List<WeRunLikeUser> = emptyList(),
)

/** 步数趋势里的一天（WeRunStepItem）。 */
internal data class WeRunStepItem(
    val timestamp: Long = 0L,
    val step: Int = 0,
)

/** werun_ext_action 的统一回执（WeRunExtReply）。 */
internal data class WeRunExt(
    val history: List<WeRunHistoryDay> = emptyList(),
    val followers: List<String> = emptyList(),
    val ok: Boolean = false,
    val stepItems: List<WeRunStepItem> = emptyList(),
)

/** 卡包中的一张卡券（CardPackEntry，只读）。 */
internal data class CardPackEntry(
    val cardId: String = "",
    val title: String = "",
    val subtitle: String = "",
    val brandName: String = "",
    val cardType: String = "",
) {
    /** 品牌 + 副标题，两者都为空时不显示。 */
    val brandLine: String
        get() = listOf(brandName, subtitle).filter { it.isNotBlank() }.joinToString(" · ")
}

/** 进入好友微信运动主页所需的初始数据（iOS 的 WeRunHomeNavTarget 的 Android 版）。 */
internal data class WeRunHomeTarget(
    val username: String,
    val displayName: String = "",
    val initialSteps: Int = 0,
    val initialRank: Int = 0,
    val initialLikeCount: Int = 0,
    val initialIsLiked: Boolean = false,
    val initialCoverUrl: String? = null,
    val rankId: String? = null,
    val initialDonationUrl: String? = null,
) {
    val resolvedName: String get() = displayName.ifBlank { username }
}
