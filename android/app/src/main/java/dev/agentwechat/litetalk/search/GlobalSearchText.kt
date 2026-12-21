package dev.agentwechat.litetalk.search

import dev.agentwechat.litetalk.i18n.tr

/*
 * 「搜一搜」的全部中文文案映射。所有面向用户的字符串都走 tr 字面量，
 * 英文译文登记在 /tmp/litetalk_i18n/search.json（由 lead 合并进 english.json）。
 */

/** 频道标题（对齐 iOS WeChatSearchVertical.title）。 */
internal fun SearchVertical.title(): String = when (this) {
    SearchVertical.ALL -> tr("综合")
    SearchVertical.MOMENTS -> tr("朋友圈")
    SearchVertical.ARTICLES -> tr("文章")
    SearchVertical.OFFICIAL_ACCOUNTS -> tr("公众号")
    SearchVertical.SERVICE_ACCOUNTS -> tr("服务号")
    SearchVertical.WEAPP -> tr("小程序")
    SearchVertical.CHANNELS -> tr("视频号")
    SearchVertical.MUSIC -> tr("音乐")
    SearchVertical.AUDIO -> tr("听一听")
    SearchVertical.STICKER -> tr("表情")
    SearchVertical.WX_INDEX -> tr("微信指数")
    SearchVertical.SERVICE -> tr("服务")
    SearchVertical.WIKI -> tr("百科")
    SearchVertical.QA -> tr("问答")
    SearchVertical.NEWS -> tr("资讯")
    SearchVertical.SHOP -> tr("商品")
    SearchVertical.NOVEL -> tr("读书")
    SearchVertical.WEB -> tr("网页")
}

/** 搜索框占位文案（对齐 iOS placeholder）。 */
internal fun SearchVertical.placeholder(): String = when (this) {
    SearchVertical.ALL -> tr("搜索文章、公众号、小程序、视频号…")
    SearchVertical.MOMENTS -> tr("搜索朋友圈")
    SearchVertical.ARTICLES -> tr("搜索文章")
    SearchVertical.OFFICIAL_ACCOUNTS -> tr("搜索公众号")
    SearchVertical.SERVICE_ACCOUNTS -> tr("搜索服务号")
    SearchVertical.WEAPP -> tr("搜索小程序")
    SearchVertical.CHANNELS -> tr("搜索视频号")
    SearchVertical.MUSIC -> tr("搜索音乐、歌手")
    SearchVertical.AUDIO -> tr("搜索音频、播客")
    SearchVertical.STICKER -> tr("搜索表情")
    SearchVertical.WX_INDEX -> tr("搜索关键词热度趋势（微信指数）")
    SearchVertical.SERVICE -> tr("搜索服务")
    SearchVertical.WIKI -> tr("搜索百科")
    SearchVertical.QA -> tr("搜索问答")
    SearchVertical.NEWS -> tr("搜索热点资讯")
    SearchVertical.SHOP -> tr("搜索商品")
    SearchVertical.NOVEL -> tr("搜索读书、小说")
    SearchVertical.WEB -> tr("搜索网页")
}

/** 结果角标文案（对齐 iOS typeBadge）。 */
internal fun SearchBadge.label(): String = when (this) {
    SearchBadge.SERVICE_ACCOUNT -> tr("服务号")
    SearchBadge.OFFICIAL_ACCOUNT -> tr("公众号")
    SearchBadge.MINI_PROGRAM -> tr("小程序")
    SearchBadge.CHANNEL -> tr("视频号")
    SearchBadge.WIKI -> tr("百科")
    SearchBadge.QA -> tr("问答")
    SearchBadge.NEWS -> tr("资讯")
    SearchBadge.SHOP -> tr("商品")
    SearchBadge.NOVEL -> tr("读书")
    SearchBadge.SERVICE -> tr("服务")
    SearchBadge.MOMENTS -> tr("朋友圈")
    SearchBadge.WX_INDEX -> tr("微信指数")
    SearchBadge.MUSIC -> tr("音乐")
    SearchBadge.ARTICLE -> tr("文章")
    SearchBadge.WEB -> tr("网页")
}

/** 朋友圈筛选的时间范围文案。 */
internal fun MomentTimeScope.title(): String = when (this) {
    MomentTimeScope.ALL -> tr("全部时间")
    MomentTimeScope.WEEK -> tr("近一周")
    MomentTimeScope.MONTH -> tr("近一月")
    MomentTimeScope.HALF_YEAR -> tr("近半年")
}

/**
 * 宿主错误码到用户文案。busy/invalid_state/cancelled 等码来自 session_ffi 的统一错误分支，
 * 本地解析失败用 empty_reply/unexpected_reply/missing_web_search 表达。
 */
internal fun searchFailureText(code: String, detail: String?): String = when (code) {
    "busy" -> tr("微信连接正忙，请稍后重试。")
    "invalid_state" -> tr("当前状态无法搜索，请稍后重试。")
    "invalid_request" -> tr("搜索请求无效。")
    "cancelled" -> tr("搜索已取消。")
    "empty_reply", "unexpected_reply", "missing_web_search" -> tr("搜索响应无法识别。")
    "unreachable" -> tr("搜索请求失败，请检查连接后重试。")
    else -> detail?.takeIf { it.isNotBlank() } ?: tr("搜索失败（{0}）。", code)
}
