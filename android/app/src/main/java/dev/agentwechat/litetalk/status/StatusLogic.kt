package dev.agentwechat.litetalk.status

import dev.agentwechat.litetalk.i18n.tr
import java.util.Calendar
import java.util.TimeZone

/** 状态图标的矢量图形类别：对应 iOS SF Symbol 的 Android 版本（见 TextStatusPanel）。 */
internal enum class TextStatusGlyph {
    HEADPHONES,
    MUSIC_NOTE,
    MOON,
    CUP,
    BRIEFCASE,
    GAME_CONTROLLER,
    BOOK,
    SMILE,
    SPARKLES,
}

internal data class TextStatusGlyphStyle(
    val glyph: TextStatusGlyph,
    val red: Float,
    val green: Float,
    val blue: Float,
)

internal data class TextStatusBackgroundPreset(
    val id: String,
    val name: String,
    val red: Float,
    val green: Float,
    val blue: Float,
)

internal data class TextStatusTopicSection(
    val group: String,
    val label: String,
    val items: List<TextStatusIcon>,
)

internal data class TextStatusHistoryEntry(
    val day: Int,
    val record: TextStatusRecord,
)

internal data class TextStatusMonthBucket(
    val year: Int,
    val month: Int,
    val topLabel: String,
    val entries: List<TextStatusHistoryEntry>,
)

internal data class TextStatusYearBucket(
    val year: Int,
    val months: List<TextStatusMonthBucket>,
)

/** iOS symbolAndColor 的色板用 0..1 浮点记录。 */
internal data class TextStatusColor(val red: Float, val green: Float, val blue: Float)

internal const val STATUS_ACTIVE_SECONDS: Long = 86_400L
internal const val DEFAULT_BACKGROUND_ID = "text_state_default_image_2"
internal const val STATUS_TEXT_MAX_LENGTH = 140

/** iOS TextStatusPanel.fallbackIcons 的 12 个兜底图标。 */
internal fun fallbackTextStatusIcons(): List<TextStatusIcon> = listOf(
    TextStatusIcon("1010", tr("美滋滋"), tr("心情")),
    TextStatusIcon("1011", tr("裂开"), tr("心情")),
    TextStatusIcon("1012", tr("发呆"), tr("心情")),
    TextStatusIcon("1013", tr("数羊"), tr("日常")),
    TextStatusIcon("1021", tr("搬砖中"), tr("工作")),
    TextStatusIcon("1032", tr("喝咖啡"), tr("活动")),
    TextStatusIcon("1045", tr("摸鱼"), tr("日常")),
    TextStatusIcon("1050", tr("听歌"), tr("休闲")),
    TextStatusIcon("1060", tr("学习"), tr("学习")),
    TextStatusIcon("1070", tr("睡觉"), tr("日常")),
    TextStatusIcon("1080", tr("喝奶茶"), tr("日常")),
    TextStatusIcon("1090", tr("换铃声"), tr("休闲")),
)

/** iOS backgroundPresets。 */
internal fun statusBackgroundPresets(): List<TextStatusBackgroundPreset> = listOf(
    TextStatusBackgroundPreset("text_state_default_image_1", tr("静谧蓝"), 0.24f, 0.49f, 0.78f),
    TextStatusBackgroundPreset("text_state_default_image_2", tr("薄荷绿"), 0.12f, 0.67f, 0.56f),
    TextStatusBackgroundPreset("text_state_default_image_3", tr("暖暮橙"), 0.90f, 0.52f, 0.24f),
    TextStatusBackgroundPreset("text_state_default_image_4", tr("烟霞紫"), 0.56f, 0.39f, 0.76f),
    TextStatusBackgroundPreset("text_state_default_image_5", tr("极简灰"), 0.36f, 0.40f, 0.46f),
)

internal fun statusBackgroundPreset(id: String?): TextStatusBackgroundPreset? =
    statusBackgroundPresets().firstOrNull { it.id == id }

internal fun defaultStatusBackground(): TextStatusBackgroundPreset =
    statusBackgroundPreset(DEFAULT_BACKGROUND_ID) ?: statusBackgroundPresets().first()

/** iOS symbolAndColor：按 label+iconId 里的子串挑图形和颜色。 */
internal fun statusGlyphStyle(label: String, iconId: String): TextStatusGlyphStyle {
    val key = label + iconId
    return when {
        key.contains("听歌") || key.contains("音乐") ->
            TextStatusGlyphStyle(TextStatusGlyph.HEADPHONES, 0.24f, 0.26f, 0.28f)
        key.contains("铃声") ->
            TextStatusGlyphStyle(TextStatusGlyph.MUSIC_NOTE, 0.54f, 0.36f, 0.26f)
        key.contains("睡") || key.contains("数羊") || key.contains("困") ->
            TextStatusGlyphStyle(TextStatusGlyph.MOON, 0.42f, 0.50f, 0.58f)
        key.contains("咖啡") || key.contains("奶茶") || key.contains("茶") ->
            TextStatusGlyphStyle(TextStatusGlyph.CUP, 0.52f, 0.51f, 0.46f)
        key.contains("搬砖") || key.contains("忙") || key.contains("工作") ->
            TextStatusGlyphStyle(TextStatusGlyph.BRIEFCASE, 0.35f, 0.48f, 0.56f)
        key.contains("摸鱼") || key.contains("游戏") || key.contains("原神") ->
            TextStatusGlyphStyle(TextStatusGlyph.GAME_CONTROLLER, 0.46f, 0.52f, 0.36f)
        key.contains("学习") || key.contains("看书") ->
            TextStatusGlyphStyle(TextStatusGlyph.BOOK, 0.32f, 0.46f, 0.62f)
        key.contains("美滋滋") || key.contains("开心") ->
            TextStatusGlyphStyle(TextStatusGlyph.SMILE, 0.85f, 0.58f, 0.24f)
        else -> TextStatusGlyphStyle(TextStatusGlyph.SPARKLES, 0.36f, 0.52f, 0.48f)
    }
}

private val STATUS_TOPIC_GROUP_ORDER = listOf(
    "心情想法", "心情", "工作学习", "工作", "学习", "活动", "休闲", "休息", "日常", "其他",
)

/** iOS groupedTopicSections 的分组归一化（不含翻译，便于排序与测试）。 */
internal fun normalizeStatusGroupName(raw: String): String = when (raw.trim()) {
    "心情" -> "心情想法"
    "工作", "学习" -> "工作学习"
    "日常", "休闲" -> "休息"
    "" -> "其他"
    else -> raw.trim()
}

/** 归一化后的分组名 → 当前语言显示文案。 */
internal fun statusGroupLabel(group: String): String = when (group) {
    "心情想法" -> tr("心情想法")
    "心情" -> tr("心情")
    "工作学习" -> tr("工作学习")
    "工作" -> tr("工作")
    "学习" -> tr("学习")
    "活动" -> tr("活动")
    "休闲" -> tr("休闲")
    "休息" -> tr("休息")
    "日常" -> tr("日常")
    "其他" -> tr("其他")
    else -> group
}

/** 图标分组：未知分组排在最后（按名称升序）。 */
internal fun statusTopicSections(icons: List<TextStatusIcon>): List<TextStatusTopicSection> {
    val dict = LinkedHashMap<String, MutableList<TextStatusIcon>>()
    for (icon in icons) {
        val group = normalizeStatusGroupName(icon.groupName)
        dict.getOrPut(group) { mutableListOf() }.add(icon)
    }
    return dict.keys.sortedWith { a, b ->
        val ia = STATUS_TOPIC_GROUP_ORDER.indexOf(a).let { if (it < 0) 999 else it }
        val ib = STATUS_TOPIC_GROUP_ORDER.indexOf(b).let { if (it < 0) 999 else it }
        if (ia != ib) ia.compareTo(ib) else a.compareTo(b)
    }.map { group ->
        TextStatusTopicSection(
            group = group,
            label = statusGroupLabel(group),
            items = dict.getValue(group),
        )
    }
}

/** iOS isActive: expireTime == 0 || expireTime > now。 */
internal fun isTextStatusActive(expireTime: Long, nowSeconds: Long): Boolean =
    expireTime == 0L || expireTime > nowSeconds

/** iOS loadFriendStatuses 的成功处理：只留下未过期的好友状态。 */
internal fun activeFriendStatuses(
    friends: List<FriendTextStatus>,
    nowSeconds: Long,
): List<FriendTextStatus> = friends.filter { isTextStatusActive(it.expireTime, nowSeconds) }

internal fun sameStatusFriends(
    own: TextStatusSnapshot?,
    activeFriends: List<FriendTextStatus>,
): List<FriendTextStatus> {
    val iconId = own?.iconId ?: return emptyList()
    return activeFriends.filter { it.iconId == iconId }
}

internal fun displayedFriendStatuses(
    activeFriends: List<FriendTextStatus>,
    same: List<FriendTextStatus>,
    sameOnly: Boolean,
): List<FriendTextStatus> = if (sameOnly && same.isNotEmpty()) same else activeFriends

internal fun friendStatusKey(friend: FriendTextStatus): String =
    friend.username + ":" + friend.statusId

/**
 * 好友 username 列表清洗：trim、去空、去空白 / gh_ 前缀 / @openim 客服号 / 超过 128 的项，
 * 保序去重并取前 [limit] 个（iOS 上限 120，Rust 侧最多接受 200 个、每 20 个一批）。
 *
 * 注：Android 通讯录把带 @ 的 id 都归入 GROUP / WECOM / OTHER，不会进 DIRECT 列表，
 * 这里仍按 iOS 规则只排除 @openim 客服号；isKefuContact 在 Android 通讯录模型里没有对应字段。
 */
internal fun textStatusFriendUsernames(
    usernames: Iterable<String>,
    limit: Int = 120,
): List<String> {
    if (limit <= 0) return emptyList()
    val out = LinkedHashSet<String>()
    for (raw in usernames) {
        val id = raw.trim()
        if (id.isEmpty() || id.length > 128) continue
        if (id.endsWith("@openim") || id.startsWith("gh_") || id.any { it.isWhitespace() }) continue
        out.add(id)
        if (out.size >= limit) break
    }
    return out.toList()
}

/** iOS ownStatusToShow：当前状态仍有效就展示；否则看最新历史是否在 24h 内且有 activeStatusId。 */
internal fun ownStatusToShow(
    currentOwnStatus: TextStatusSnapshot?,
    histories: List<TextStatusRecord>,
    activeStatusId: String?,
    nowSeconds: Long,
): TextStatusSnapshot? {
    if (currentOwnStatus != null && isTextStatusActive(currentOwnStatus.expireTime, nowSeconds)) {
        return currentOwnStatus
    }
    val latest = histories.firstOrNull() ?: return null
    if (latest.createTime > 0 &&
        nowSeconds - latest.createTime < STATUS_ACTIVE_SECONDS &&
        activeStatusId != null
    ) {
        return TextStatusSnapshot(
            statusId = latest.statusId,
            iconId = latest.iconId,
            topicTitle = latest.topicTitle,
            description = latest.description,
            createTime = latest.createTime,
            expireTime = latest.createTime + STATUS_ACTIVE_SECONDS,
        )
    }
    return null
}

/** iOS looksLikeBase64：长度 > 48、不含空格、全是 ASCII。 */
internal fun looksLikeBase64StatusDescription(text: String): Boolean =
    text.length > 48 && !text.contains(' ') && text.all { it.code < 128 }

/** 按 Unicode 码点截断到 140 字，避免把代理对截成两半。 */
internal fun truncateStatusDescription(text: String, maxCodePoints: Int = STATUS_TEXT_MAX_LENGTH): String {
    if (maxCodePoints <= 0) return ""
    val count = text.codePointCount(0, text.length)
    if (count <= maxCodePoints) return text
    val end = text.offsetByCodePoints(0, maxCodePoints)
    return text.substring(0, end)
}

/** iOS iconLookup：兜底图标在前，服务端图标覆盖同 id 的兜底项。 */
internal fun statusIconLookup(icons: List<TextStatusIcon>): Map<String, TextStatusIcon> {
    val map = LinkedHashMap<String, TextStatusIcon>()
    for (item in fallbackTextStatusIcons()) map[item.iconId] = item
    for (item in icons) map[item.iconId] = item
    return map
}

internal fun resolvedIconLabel(record: TextStatusRecord, icons: List<TextStatusIcon>): String {
    val hit = statusIconLookup(icons)[record.iconId]
    if (hit != null && hit.label.isNotEmpty()) return hit.label
    val title = record.topicTitle?.trim().orEmpty()
    if (title.isNotEmpty()) return title
    val desc = record.description.trim()
    if (desc.isNotEmpty() && !looksLikeBase64StatusDescription(desc)) return desc
    return tr("状态")
}

internal fun resolvedIconLabel(iconId: String, icons: List<TextStatusIcon>): String =
    statusIconLookup(icons)[iconId]?.label ?: tr("状态")

/** iOS FriendTextStatusPayload.label：topicTitle 非空优先，其次 description，最后「状态」。 */
internal fun textStatusDisplayLabel(topicTitle: String?, description: String): String {
    if (!topicTitle.isNullOrEmpty()) return topicTitle
    return if (description.isEmpty()) tr("状态") else description
}

internal fun friendStatusLabel(friend: FriendTextStatus): String =
    textStatusDisplayLabel(friend.topicTitle, friend.description)

internal fun snapshotStatusLabel(status: TextStatusSnapshot): String =
    textStatusDisplayLabel(status.topicTitle, status.description)

/**
 * 我的状态历史：按本地时区的 年 → 月 分组，年/月降序；
 * 月内条目按日降序、再按 createTime 降序；topLabel 是该月出现最多的 resolvedIconLabel。
 */
internal fun groupedStatusHistories(
    histories: List<TextStatusRecord>,
    icons: List<TextStatusIcon>,
    nowSeconds: Long,
    timeZone: TimeZone = TimeZone.getDefault(),
): List<TextStatusYearBucket> {
    val byYear = LinkedHashMap<Int, LinkedHashMap<Int, MutableList<Pair<Int, TextStatusRecord>>>>()
    val cal = Calendar.getInstance(timeZone)
    for (item in histories) {
        val millis = (if (item.createTime > 0) item.createTime else nowSeconds) * 1000L
        cal.timeInMillis = millis
        val year = cal.get(Calendar.YEAR)
        val month = cal.get(Calendar.MONTH) + 1
        val day = cal.get(Calendar.DAY_OF_MONTH)
        val months = byYear.getOrPut(year) { LinkedHashMap() }
        months.getOrPut(month) { mutableListOf() }.add(day to item)
    }
    return byYear.keys.sortedDescending().map { year ->
        val monthsMap = byYear.getValue(year)
        val months = monthsMap.keys.sortedDescending().map { month ->
            val raw = monthsMap.getValue(month).sortedWith(
                compareByDescending<Pair<Int, TextStatusRecord>> { it.first }
                    .thenByDescending { it.second.createTime },
            )
            val counts = LinkedHashMap<String, Int>()
            for ((_, record) in raw) {
                val label = resolvedIconLabel(record, icons)
                counts[label] = (counts[label] ?: 0) + 1
            }
            val topLabel = counts.maxByOrNull { it.value }?.key ?: tr("状态")
            TextStatusMonthBucket(
                year = year,
                month = month,
                topLabel = topLabel,
                entries = raw.map { TextStatusHistoryEntry(it.first, it.second) },
            )
        }
        TextStatusYearBucket(year = year, months = months)
    }
}

/**
 * 错误码 → 文案：对齐 profile 包的通用错误表，并补上 text_status 专用的 missing_status_id。
 */
internal fun textStatusErrorMessage(failure: TextStatusFailure): String {
    val code = failure.code.trim()
    return when (code) {
        "busy" -> tr("微信正忙，请稍后重试。")
        "invalid_state" -> tr("微信连接当前不可用，请重新连接账号。")
        "transport_unavailable", "call_failed" -> tr("无法连接微信，请检查网络后重试。")
        "expired" -> tr("操作已过期，请返回后重新进入。")
        "cancelled" -> tr("操作已取消。")
        "invalid_page", "invalid_request", "malformed_reply", "unexpected_kind", "malformed" ->
            tr("微信返回的数据无法识别，请稍后重试。")
        "missing_status_id" -> tr("缺少状态 ID，请刷新后重试。")
        else -> failure.detail?.takeIf { it.isNotBlank() } ?: code.ifBlank { tr("操作失败，请稍后重试。") }
    }
}
