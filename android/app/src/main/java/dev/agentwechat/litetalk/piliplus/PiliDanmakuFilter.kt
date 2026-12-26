package dev.agentwechat.litetalk.piliplus

/**
 * 弹幕过滤（纯逻辑层，对应 iOS `PiliSettingsSnapshot` 中的本地弹幕屏蔽规则）。
 *
 * 规则：
 * - 关键词屏蔽：文本包含任一屏蔽词（不区分大小写）即屏蔽；
 * - 类型屏蔽：按弹幕模式屏蔽滚动 / 顶部 / 底部 / 高级；
 * - 游客屏蔽：屏蔽 `userHash` 为空的弹幕（未登录发送）。
 */

/** 弹幕过滤规则，持久化为「换行分隔关键词 + 布尔开关」。 */
internal data class PiliDanmakuFilterRules(
    val blockedKeywords: List<String> = emptyList(),
    val blockScroll: Boolean = false,
    val blockTop: Boolean = false,
    val blockBottom: Boolean = false,
    val blockAdvanced: Boolean = false,
    val blockGuest: Boolean = false,
) {
    /** 文本是否命中任一屏蔽词（去空白、忽略大小写）。 */
    fun matchesKeyword(text: String): Boolean {
        val haystack = text.lowercase()
        return blockedKeywords.any { keyword ->
            keyword.isNotBlank() && haystack.contains(keyword.trim().lowercase())
        }
    }

    /** 指定模式是否被类型屏蔽。 */
    fun blocksMode(mode: PiliDanmakuMode): Boolean = when (mode) {
        PiliDanmakuMode.Scroll -> blockScroll
        PiliDanmakuMode.Top -> blockTop
        PiliDanmakuMode.Bottom -> blockBottom
        PiliDanmakuMode.Advanced -> blockAdvanced
    }

    /** 该弹幕是否应展示。 */
    fun shouldShow(text: String, mode: PiliDanmakuMode, userHash: String): Boolean {
        if (matchesKeyword(text)) return false
        if (blocksMode(mode)) return false
        if (blockGuest && userHash.isBlank()) return false
        return true
    }
}

internal object PiliDanmakuFilter {
    /** 直播弹幕在屏幕上的实际动画窗口（毫秒）：由弹幕速度（3–10 秒）决定，而非固定 6.5 秒。 */
    fun animationWindowMs(danmakuSpeedSeconds: Float): Long =
        (danmakuSpeedSeconds.coerceAtLeast(0.1f) * 1000f).toLong()

    /** 对结构化弹幕条目应用规则（新子系统 Canvas 覆盖层使用）。 */
    fun shouldShow(item: PiliDanmakuItem, rules: PiliDanmakuFilterRules): Boolean =
        rules.shouldShow(item.text, item.mode, item.userHash)

    /** 仅按关键词过滤文本（旧子系统 `BiliDanmakuItem` 没有模式字段时使用）。 */
    fun keywordBlocked(text: String, rules: PiliDanmakuFilterRules): Boolean =
        rules.matchesKeyword(text)
}
