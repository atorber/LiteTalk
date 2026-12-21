package dev.agentwechat.litetalk.topstory

import org.json.JSONObject

/** 看一看隐私名单 / 好友选择里一行的展示文本。 */
internal data class TopStoryContactLabel(val displayName: String, val subtitle: String?)

private fun topStoryProfileText(profile: JSONObject?, key: String): String? =
    (profile?.opt(key) as? String)?.trim()?.takeIf { it.isNotEmpty() }

/**
 * 纯 Kotlin 的联系人行文案（对应 iOS ProfileCenter 的 displayName / subtitle 规则）：
 * - 备注优先，其次昵称 / displayName，再兜底 username；
 * - 备注与昵称不同时副标题显示「昵称：…」；
 * - 否则有非 wxid_ 的微信号（且不是用户名本身）时显示「微信号：…」。
 */
internal fun topStoryContactLabel(username: String, profile: JSONObject?): TopStoryContactLabel {
    val remark = topStoryProfileText(profile, "remark")
    val nickname = topStoryProfileText(profile, "nickname")
    val displayName = topStoryProfileText(profile, "displayName")
    val alias = topStoryProfileText(profile, "alias")
    val name = remark ?: nickname ?: displayName ?: username
    val subtitle = when {
        remark != null && nickname != null && nickname != remark -> TopStoryText.nicknameLine(nickname)
        alias != null && !alias.startsWith("wxid_") && alias != username -> TopStoryText.aliasLine(alias)
        else -> null
    }
    return TopStoryContactLabel(displayName = name, subtitle = subtitle)
}
