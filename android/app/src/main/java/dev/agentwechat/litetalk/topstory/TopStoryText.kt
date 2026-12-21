package dev.agentwechat.litetalk.topstory

import dev.agentwechat.litetalk.i18n.tr
import java.util.Locale

/**
 * 看一看里所有带参数的文案拼装（每个 tr 模板集中在这里，方便核对 en 译文）。
 */
internal object TopStoryText {
    fun tabTitle(tab: TopStoryFeedTab): String = when (tab) {
        TopStoryFeedTab.Friends -> tr("朋友")
        TopStoryFeedTab.Recommend -> tr("推荐")
        TopStoryFeedTab.BizRecommend -> tr("精选公众号")
        TopStoryFeedTab.Video -> tr("视频")
    }

    fun emptyTitle(tab: TopStoryFeedTab): String = when (tab) {
        TopStoryFeedTab.Friends -> tr("暂无朋友在看内容")
        TopStoryFeedTab.Recommend -> tr("暂无热点推荐")
        TopStoryFeedTab.BizRecommend -> tr("暂无精选公众号推荐")
        TopStoryFeedTab.Video -> tr("暂无推荐视频")
    }

    /** 卡片顶部的朋友在看社交提示。 */
    fun friendHeader(item: TopStoryItem): String {
        val names = item.friendNames.filter { it.isNotBlank() }
        return when {
            names.size > 1 -> tr("{0} 等 {1} 位朋友在看", names[0], names.size)
            names.isNotEmpty() -> tr("{0} 在看", names[0])
            else -> tr("朋友在看")
        }
    }

    fun quote(content: String): String = tr("“{0}”", content)

    fun wowLabel(item: TopStoryItem): String =
        if (item.wowCount > 0) tr("在看 {0}", item.wowCount) else tr("在看")

    fun commentLabel(item: TopStoryItem): String =
        if (item.commentCount > 0) item.commentCount.toString() else tr("评论")

    fun watchLaterLabel(isWatchLater: Boolean): String =
        if (isWatchLater) tr("已加稍后看") else tr("稍后看")

    fun replyToLabel(nickname: String): String = tr("回复 @{0}", nickname)

    fun nicknameLine(nickname: String): String = tr("昵称：{0}", nickname)

    fun aliasLine(alias: String): String = tr("微信号：{0}", alias)

    /** 视频时长：m:ss（与 iOS 的 durationLabel 一致）。 */
    fun durationLabel(seconds: Int): String {
        val safe = seconds.coerceAtLeast(0)
        return String.format(Locale.US, "%d:%02d", safe / 60, safe % 60)
    }
}
