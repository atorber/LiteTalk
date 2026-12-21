package dev.agentwechat.litetalk.official

import dev.agentwechat.litetalk.i18n.tr

/**
 * 公众号中心的面板文案与显示映射。
 *
 * 全部中文文案集中在本文件（[dev.agentwechat.litetalk.official] 里其余 UI 文件只调这里的
 * 扩展函数），方便和 translations 文件逐一核对；纯逻辑文件不碰文案。
 */

/** hub 的四个页签（顺序即 [PySegmentedControl] 的下标）。 */
internal enum class OfficialHubMode { SERVICE, SUBSCRIPTION, FEED, SEARCH }

internal fun OfficialHubMode.title(): String = when (this) {
    OfficialHubMode.SERVICE -> tr("服务号")
    OfficialHubMode.SUBSCRIPTION -> tr("订阅号")
    OfficialHubMode.FEED -> tr("订阅号更新")
    OfficialHubMode.SEARCH -> tr("搜索关注")
}

/** 顶栏标题：服务号页签单独一个标题，其余合并。 */
internal fun hubNavigationTitle(mode: OfficialHubMode): String =
    if (mode == OfficialHubMode.SERVICE) tr("服务号") else tr("服务号与公众号")

internal fun OfficialArticleTab.title(): String = when (this) {
    OfficialArticleTab.ALL -> tr("全部")
    OfficialArticleTab.STICKER -> tr("贴图")
    OfficialArticleTab.ARTICLE -> tr("文章")
}

internal fun OfficialFollowNotice.title(): String = when (this) {
    OfficialFollowNotice.FOLLOWED -> tr("已关注")
    OfficialFollowNotice.UNFOLLOWED -> tr("已取消关注")
}

/** 阅读 / 点赞数的显示串。 */
internal fun OfficialCountLabel.text(): String = when (this) {
    is OfficialCountLabel.Plain -> value.toString()
    is OfficialCountLabel.Wan -> tr("{0}万", OfficialCounts.tenthsText(tenths))
    OfficialCountLabel.TenWanPlus -> tr("10万+")
}

/** 文章统计行：「阅读 1.2万  赞 30」；两项都为 0 时返回 null。 */
internal fun OfficialArticleStats.text(): String? = tr("阅读 {0}  赞 {1}", reads.text(), likes.text())

/** 文章统计行（直接给 readNum / likeNum）。 */
internal fun articleStatsText(readNum: Long, likeNum: Long): String? = OfficialStats.of(readNum, likeNum)?.text()

/** 推送时间：今天 / 昨天 / 星期三 / 6月15日 / 2023年12月31日。 */
internal fun OfficialDateLabel.text(): String? = when (this) {
    OfficialDateLabel.None -> null
    OfficialDateLabel.Today -> tr("今天")
    OfficialDateLabel.Yesterday -> tr("昨天")
    is OfficialDateLabel.Weekday -> name
    is OfficialDateLabel.MonthDay -> tr("{0}月{1}日", month, day)
    is OfficialDateLabel.FullDate -> tr("{0}年{1}月{2}日", year, month, day)
}

/** 文章发布时间（秒）→ 显示串。 */
internal fun articleDateText(seconds: Long): String? = OfficialDates.label(seconds).text()

/** 关注按钮：已关注 / 正在关注… / 关注。 */
internal fun followButtonText(state: OfficialFollowState): String = when {
    state.pending -> tr("正在处理…")
    state.subscribed -> tr("已关注")
    else -> tr("关注")
}

/** 朗读（biz_listen_article）请求结果的一句话提示；未发起时为 null。 */
internal fun OfficialListenState.noticeText(): String? = when (phase) {
    OfficialListenPhase.IDLE -> null
    OfficialListenPhase.REQUESTING -> tr("正在准备朗读音频…")
    OfficialListenPhase.READY -> tr("朗读音频已就绪，播放功能尚未接入。")
    OfficialListenPhase.FALLBACK_TTS -> tr("该文章需要回退到系统朗读，播放功能尚未接入。")
    OfficialListenPhase.FAILED -> tr("无法准备朗读音频：{0}", failure?.code.orEmpty())
}

/** 失败码 → 用户能看懂的一句话（保留原始错误码便于排查）。 */
internal fun officialFailureText(failure: OfficialFailure): String =
    when (failure.code) {
        "busy" -> tr("微信账号正忙，请稍后重试。")
        "invalid_state" -> tr("微信账号尚未就绪，请稍后重试。")
        "cancelled" -> tr("请求已取消。")
        "invalid_page" -> tr("请求参数不被支持。")
        else -> tr("操作失败：{0}", failure.code)
    }
