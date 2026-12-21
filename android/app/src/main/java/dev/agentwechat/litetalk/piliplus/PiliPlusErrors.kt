package dev.agentwechat.litetalk.piliplus

import dev.agentwechat.litetalk.i18n.tr

/**
 * 把 [PiliApiException] 渲染成面向用户的中文提示。
 *
 * 纯逻辑层只负责分类（[PiliErrorKind]），文案统一在这里用 `tr(...)` 生成，
 * 保证所有用户可见文案都进 i18n 词表。
 */
internal fun piliErrorMessage(error: Throwable): String = when (error) {
    is PiliApiException -> when (error.kind) {
        PiliErrorKind.InvalidUrl -> tr("无效的请求地址")
        PiliErrorKind.Network -> if (error.networkDetail.isEmpty()) {
            tr("网络请求失败")
        } else {
            tr("网络请求失败：{0}", error.networkDetail)
        }
        PiliErrorKind.Server -> when {
            error.code == -1 && error.serverMessage.isEmpty() -> tr("Cookie 中缺少 SESSDATA 或 bili_jct")
            error.serverMessage.isEmpty() -> tr("接口返回错误（{0}）", error.code)
            else -> tr("{0}（{1}）", error.serverMessage, error.code)
        }
        PiliErrorKind.DecodeFailed -> tr("响应数据解析失败")
        PiliErrorKind.LoginRequired -> tr("请先登录 Bilibili 账号后再执行此操作")
        PiliErrorKind.NoPlayableStream -> tr("暂未获取到可播放的音视频流")
        PiliErrorKind.MissingCookieFields -> tr("Cookie 中缺少 SESSDATA 或 bili_jct")
        PiliErrorKind.LoginExpired -> tr("登录已失效，请重新导入 Cookie 或扫码登录")
        PiliErrorKind.QrLoginFailed -> tr("扫码登录异常，请刷新二维码后重试")
    }
    else -> error.message?.takeIf { it.isNotBlank() } ?: tr("操作未完成，请稍后重试")
}

/** 计数展示：万 / 亿 由 `tr` 词条拼接，避免纯逻辑层依赖 i18n。 */
internal fun piliCountText(value: Long): String {
    val parts = PiliFormat.countParts(value)
    return when (parts.unit) {
        PiliCountUnit.Plain -> parts.number.toLong().toString()
        PiliCountUnit.Wan -> tr("{0}万", oneDecimal(parts.number))
        PiliCountUnit.Yi -> tr("{0}亿", oneDecimal(parts.number))
    }
}

/** 保留一位小数（与 iOS `String(format: "%.1f")` 一致，无千分位）。 */
private fun oneDecimal(value: Double): String = String.format(java.util.Locale.US, "%.1f", value)

/** 相对时间展示，文案由 `tr` 生成。 */
internal fun piliRelativeDateText(timestamp: Long, nowSeconds: Long = System.currentTimeMillis() / 1000): String {
    return when (val parts = PiliFormat.relativeDateParts(timestamp, nowSeconds)) {
        null -> ""
        is PiliFormat.RelativeDateParts.JustNow -> tr("刚刚")
        is PiliFormat.RelativeDateParts.MinutesAgo -> tr("{0}分钟前", parts.count)
        is PiliFormat.RelativeDateParts.HoursAgo -> tr("{0}小时前", parts.count)
        is PiliFormat.RelativeDateParts.DaysAgo -> tr("{0}天前", parts.count)
        is PiliFormat.RelativeDateParts.Absolute -> parts.text
    }
}

/**
 * 清晰度标签：`accept_description` 缺失时用 ASCII 兜底名映射成中文词条。
 * 已经是非 ASCII（服务端返回中文）时原样展示。
 */
internal fun piliQualityLabel(raw: String, qn: Int): String {
    if (raw.isNotEmpty() && raw.any { it.code > 0x7F }) return raw
    return when (qn) {
        120 -> tr("4K 超清")
        116 -> tr("1080P60")
        112 -> tr("1080P+")
        80 -> tr("1080P")
        64 -> tr("720P")
        32 -> tr("480P")
        16 -> tr("360P")
        else -> raw.ifEmpty { "${qn}P" }
    }
}

/** 排行榜分区名。 */
internal fun piliRankingName(partition: PiliRankingPartition): String = when (partition) {
    PiliRankingPartition.All -> tr("全站")
    PiliRankingPartition.Douga -> tr("动画")
    PiliRankingPartition.Music -> tr("音乐")
    PiliRankingPartition.Game -> tr("游戏")
    PiliRankingPartition.Knowledge -> tr("知识")
    PiliRankingPartition.Tech -> tr("科技")
    PiliRankingPartition.Life -> tr("生活")
    PiliRankingPartition.Food -> tr("美食")
    PiliRankingPartition.Kichiku -> tr("鬼畜")
    PiliRankingPartition.Cinephile -> tr("影视")
}

/** 首页信息流分类名。 */
internal fun piliFeedCategoryName(category: PiliFeedCategory): String = when (category) {
    PiliFeedCategory.Recommend -> tr("推荐")
    PiliFeedCategory.Popular -> tr("热门")
    PiliFeedCategory.Ranking -> tr("排行")
    PiliFeedCategory.Live -> tr("直播")
}

/** 弹幕模式名（列表展示用）。 */
internal fun piliDanmakuModeName(mode: PiliDanmakuMode): String = when (mode) {
    PiliDanmakuMode.Scroll -> tr("滚动")
    PiliDanmakuMode.Bottom -> tr("底部")
    PiliDanmakuMode.Top -> tr("顶部")
    PiliDanmakuMode.Advanced -> tr("高级")
}

/** 空昵称兜底。 */
internal fun piliDisplayName(raw: String): String = raw.ifBlank { tr("用户") }
