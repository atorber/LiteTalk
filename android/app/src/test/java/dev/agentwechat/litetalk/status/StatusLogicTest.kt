package dev.agentwechat.litetalk.status

import dev.agentwechat.litetalk.i18n.tr
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

/** 微信状态纯逻辑：分组、兜底、有效时间、历史分桶、错误文案。 */
class StatusLogicTest {
    private val utc: TimeZone = TimeZone.getTimeZone("UTC")

    private fun epochSeconds(year: Int, month: Int, day: Int, hour: Int = 12): Long {
        val cal = Calendar.getInstance(utc)
        cal.clear()
        cal.set(year, month - 1, day, hour, 0, 0)
        return cal.timeInMillis / 1000L
    }

    private fun record(
        id: String,
        iconId: String = "1010",
        topicTitle: String? = "美滋滋",
        description: String = "d",
        createTime: Long = 100L,
    ) = TextStatusRecord(id, iconId, topicTitle, description, createTime, 0)

    private fun friend(
        username: String,
        iconId: String = "1010",
        expireTime: Long = 0L,
        statusId: String = "s",
    ) = FriendTextStatus(username, statusId, iconId, null, "d", 1L, expireTime)

    @Test
    fun fallbackIconsAreTwelveStableIds() {
        val icons = fallbackTextStatusIcons()
        assertEquals(12, icons.size)
        assertEquals(listOf("1010", "1011", "1012", "1013", "1021", "1032", "1045", "1050", "1060", "1070", "1080", "1090"), icons.map { it.iconId })
        assertTrue(icons.all { it.label.isNotBlank() && it.groupName.isNotBlank() })
    }

    @Test
    fun backgroundPresetsAndDefaultAreStable() {
        val presets = statusBackgroundPresets()
        assertEquals(5, presets.size)
        assertEquals(listOf("text_state_default_image_1", "text_state_default_image_2", "text_state_default_image_3", "text_state_default_image_4", "text_state_default_image_5"), presets.map { it.id })
        assertEquals(DEFAULT_BACKGROUND_ID, defaultStatusBackground().id)
        assertEquals("text_state_default_image_2", DEFAULT_BACKGROUND_ID)
        assertNull(statusBackgroundPreset("nope"))
        assertEquals(presets[2], statusBackgroundPreset(presets[2].id))
        assertTrue(presets.all { it.name.isNotBlank() })
        assertTrue(presets.all { it.red in 0f..1f && it.green in 0f..1f && it.blue in 0f..1f })
    }

    @Test
    fun statusGlyphStyleMapsLabelsAndIconIds() {
        assertEquals(TextStatusGlyph.HEADPHONES, statusGlyphStyle("听歌", "0000").glyph)
        assertEquals(TextStatusGlyph.MUSIC_NOTE, statusGlyphStyle("x", "换铃声").glyph)
        assertEquals(TextStatusGlyph.MOON, statusGlyphStyle("睡觉", "0000").glyph)
        assertEquals(TextStatusGlyph.MOON, statusGlyphStyle("数羊", "0000").glyph)
        assertEquals(TextStatusGlyph.CUP, statusGlyphStyle("喝咖啡", "0000").glyph)
        assertEquals(TextStatusGlyph.BRIEFCASE, statusGlyphStyle("搬砖中", "0000").glyph)
        assertEquals(TextStatusGlyph.GAME_CONTROLLER, statusGlyphStyle("摸鱼", "0000").glyph)
        assertEquals(TextStatusGlyph.BOOK, statusGlyphStyle("学习", "0000").glyph)
        assertEquals(TextStatusGlyph.SMILE, statusGlyphStyle("美滋滋", "0000").glyph)
        assertEquals(TextStatusGlyph.SPARKLES, statusGlyphStyle("其他", "0000").glyph)
    }

    @Test
    fun statusGlyphStyleUsesIconIdTooAndReturnsStableColors() {
        assertEquals(TextStatusGlyph.MUSIC_NOTE, statusGlyphStyle("", "换铃声").glyph)
        assertEquals(TextStatusGlyph.HEADPHONES, statusGlyphStyle("", "听歌").glyph)
        val style = statusGlyphStyle("听歌", "")
        assertEquals(0.24f, style.red, 0.0001f)
        assertEquals(0.26f, style.green, 0.0001f)
        assertEquals(0.28f, style.blue, 0.0001f)
    }

    @Test
    fun normalizeStatusGroupNameFollowsIosMapping() {
        assertEquals("心情想法", normalizeStatusGroupName("心情"))
        assertEquals("工作学习", normalizeStatusGroupName("工作"))
        assertEquals("工作学习", normalizeStatusGroupName("学习"))
        assertEquals("休息", normalizeStatusGroupName("日常"))
        assertEquals("休息", normalizeStatusGroupName("休闲"))
        assertEquals("其他", normalizeStatusGroupName(""))
        assertEquals("活动", normalizeStatusGroupName("  活动  "))
        assertEquals("自定", normalizeStatusGroupName("自定"))
    }

    @Test
    fun statusTopicSectionsMergeGroupsAndSortKnownThenUnknown() {
        val icons = listOf(
            TextStatusIcon("u1", "u1", "未知B"),
            TextStatusIcon("w", "搬砖", "工作"),
            TextStatusIcon("m", "开心", "心情"),
            TextStatusIcon("a", "未知A", "未知A"),
            TextStatusIcon("c", "咖啡", "活动"),
            TextStatusIcon("s", "学习", "学习"),
        )
        val sections = statusTopicSections(icons)
        assertEquals(listOf("心情想法", "工作学习", "活动", "未知A", "未知B"), sections.map { it.group })
        assertEquals(listOf("m"), sections[0].items.map { it.iconId })
        assertEquals(listOf("w", "s"), sections[1].items.map { it.iconId })
        assertEquals(listOf("c"), sections[2].items.map { it.iconId })
        assertEquals("心情想法", sections[0].label)
        assertEquals("未知A", sections[3].label)
    }

    @Test
    fun activityAndSortingWithinUnknownIsStable() {
        val icons = listOf(
            TextStatusIcon("z", "z", "Zed"),
            TextStatusIcon("a", "a", "Alpha"),
            TextStatusIcon("c", "c", "活动"),
            TextStatusIcon("r", "r", "休息"),
        )
        val sections = statusTopicSections(icons)
        assertEquals(listOf("活动", "休息", "Alpha", "Zed"), sections.map { it.group })
    }

    @Test
    fun isTextStatusActiveHonorsZeroAndExpiryBoundary() {
        assertTrue(isTextStatusActive(0L, 1000L))
        assertTrue(isTextStatusActive(1001L, 1000L))
        assertFalse(isTextStatusActive(1000L, 1000L))
        assertFalse(isTextStatusActive(999L, 1000L))
    }

    @Test
    fun activeFriendStatusesFiltersExpiredAndKeepsNoExpiry() {
        val now = 1000L
        val friends = listOf(friend("a", expireTime = 0L), friend("b", expireTime = 1001L), friend("c", expireTime = 1000L), friend("d", expireTime = 10L))
        assertEquals(listOf("a", "b"), activeFriendStatuses(friends, now).map { it.username })
    }

    @Test
    fun sameStatusFriendsNeedsOwnIconAndMatchesIconId() {
        val own = TextStatusSnapshot("s", "1010", null, "", 0L, 0L)
        val friends = listOf(friend("a", "1010"), friend("b", "1060"), friend("c", "1010"))
        assertEquals(listOf("a", "c"), sameStatusFriends(own, friends).map { it.username })
        assertEquals(emptyList<FriendTextStatus>(), sameStatusFriends(null, friends))
    }

    @Test
    fun displayedFriendStatusesFallsBackWhenSameSetEmpty() {
        val active = listOf(friend("a"), friend("b"))
        val same = listOf(active[0])
        assertEquals(active, displayedFriendStatuses(active, same, sameOnly = false))
        assertEquals(same, displayedFriendStatuses(active, same, sameOnly = true))
        assertEquals(active, displayedFriendStatuses(active, emptyList(), sameOnly = true))
    }

    @Test
    fun friendStatusKeyUsesUsernameAndStatusId() {
        assertEquals("u:s", friendStatusKey(friend("u", statusId = "s")))
        assertEquals("u:s2", friendStatusKey(friend("u", statusId = "s2")))
    }

    @Test
    fun textStatusFriendUsernamesTrimsDedupesFiltersAndLimits() {
        val input = listOf(" wxid_a ", "", "wxid_a", "gh_abc", "wxid_b@openim", "wxid_c@other", "bad id", "x".repeat(129), "wxid_b")
        assertEquals(listOf("wxid_a", "wxid_c@other", "wxid_b"), textStatusFriendUsernames(input))
        assertEquals(listOf("wxid_a"), textStatusFriendUsernames(input, limit = 1))
        assertEquals(emptyList<String>(), textStatusFriendUsernames(input, limit = 0))
    }

    @Test
    fun textStatusFriendUsernamesDefaultLimitIs120() {
        val many = (0 until 150).map { "wxid_" + it }
        val result = textStatusFriendUsernames(many)
        assertEquals(120, result.size)
        assertEquals("wxid_0", result.first())
        assertEquals("wxid_119", result.last())
    }

    @Test
    fun ownStatusToShowPrefersActiveCurrentSnapshot() {
        val current = TextStatusSnapshot("s1", "1010", "美滋滋", "", 100L, 1000L)
        val latest = record("old", createTime = 500L)
        assertEquals(current, ownStatusToShow(current, listOf(latest), "s1", 999L))
    }

    @Test
    fun ownStatusToShowFallsBackToFreshHistoryWithActiveStatusId() {
        val now = 1000L
        val latest = record("h1", createTime = 500L)
        val shown = ownStatusToShow(null, listOf(latest), "h1", now)
        assertNotNull(shown)
        assertEquals("h1", shown!!.statusId)
        assertEquals("1010", shown.iconId)
        assertEquals("美滋滋", shown.topicTitle)
        assertEquals("d", shown.description)
        assertEquals(500L, shown.createTime)
        assertEquals(500L + STATUS_ACTIVE_SECONDS, shown.expireTime)
        // 当前状态过期后也会走同一兜底分支。
        val expired = TextStatusSnapshot("sx", "1010", "旧", "", 100L, 999L)
        assertNotNull(ownStatusToShow(expired, listOf(latest), "h1", now))
    }

    @Test
    fun ownStatusToShowRejectsStaleHistoryOrMissingActiveId() {
        val latest = record("h1", createTime = 500L)
        assertNull(ownStatusToShow(null, listOf(latest), "h1", 500L + STATUS_ACTIVE_SECONDS))
        assertNull(ownStatusToShow(null, listOf(latest), null, 600L))
        assertNull(ownStatusToShow(null, listOf(record("h0", createTime = 0L)), "h0", 600L))
        assertNull(ownStatusToShow(null, emptyList(), "h1", 600L))
    }

    @Test
    fun looksLikeBase64StatusDescriptionMatchesIosHeuristic() {
        assertTrue(looksLikeBase64StatusDescription("A".repeat(49)))
        assertFalse(looksLikeBase64StatusDescription("A".repeat(48)))
        assertFalse(looksLikeBase64StatusDescription("A".repeat(49) + " "))
        assertFalse(looksLikeBase64StatusDescription("中文".repeat(30)))
        assertFalse(looksLikeBase64StatusDescription(""))
    }

    @Test
    fun truncateStatusDescriptionUsesCodePoints() {
        assertEquals("abc", truncateStatusDescription("abc"))
        val ascii = "a".repeat(150)
        assertEquals(140, truncateStatusDescription(ascii).length)
        val emoji = "😀".repeat(141)
        val trimmed = truncateStatusDescription(emoji)
        assertEquals(140, trimmed.codePointCount(0, trimmed.length))
        assertEquals(280, trimmed.length)
        assertEquals("", truncateStatusDescription(emoji, maxCodePoints = 0))
    }

    @Test
    fun statusIconLookupFallsBackAndServerOverridesSameId() {
        val server = listOf(TextStatusIcon("1010", "新标签", "新组"), TextStatusIcon("9999", "额外", "x"))
        val map = statusIconLookup(server)
        assertEquals("新标签", map.getValue("1010").label)
        assertEquals("心情", map.getValue("1011").groupName)
        assertEquals("额外", map.getValue("9999").label)
        assertEquals(13, map.size)
    }

    @Test
    fun resolvedIconLabelPrefersServerIconThenTopicTitleThenDescription() {
        val icons = listOf(TextStatusIcon("1010", "图标名", "组"))
        assertEquals("图标名", resolvedIconLabel(record("r", "1010", "主题", "描述"), icons))
        assertEquals("主题", resolvedIconLabel(record("r", "unknown", " 主题 ", "描述"), icons))
        assertEquals("主题", resolvedIconLabel(record("r", "unknown", "主题", "描述"), icons))
        assertEquals("描述", resolvedIconLabel(record("r", "unknown", null, " 描述 "), icons))
        assertEquals("状态", resolvedIconLabel(record("r", "unknown", null, "A".repeat(50)), icons))
        assertEquals(tr("状态"), resolvedIconLabel("unknown", icons))
        assertEquals("图标名", resolvedIconLabel("1010", icons))
        assertEquals(fallbackTextStatusIcons().first { it.iconId == "1011" }.label, resolvedIconLabel("1011", icons))
    }

    @Test
    fun displayLabelsMatchIosFallbackOrder() {
        assertEquals("主题", textStatusDisplayLabel("主题", "描述"))
        assertEquals("描述", textStatusDisplayLabel(null, "描述"))
        assertEquals("描述", textStatusDisplayLabel("", "描述"))
        assertEquals("状态", textStatusDisplayLabel(null, ""))
        val f = FriendTextStatus("u", "s", "i", null, "描述", 0L, 0L)
        assertEquals("描述", friendStatusLabel(f))
        assertEquals("主题", friendStatusLabel(f.copy(topicTitle = "主题")))
        assertEquals("状态", friendStatusLabel(f.copy(description = "")))
        val snapshot = TextStatusSnapshot("s", "i", null, "描述", 0L, 0L)
        assertEquals("描述", snapshotStatusLabel(snapshot))
        assertEquals("主题", snapshotStatusLabel(snapshot.copy(topicTitle = "主题")))
    }

    @Test
    fun groupedStatusHistoriesSortsYearMonthAndDayAndPicksTopLabel() {
        val t1 = epochSeconds(2025, 12, 20, 12)
        val t2 = epochSeconds(2025, 12, 20, 8)
        val t3 = epochSeconds(2025, 12, 19, 23)
        val t4 = epochSeconds(2025, 1, 5, 10)
        val t5 = epochSeconds(2024, 5, 1, 10)
        val recs = listOf(
            record("r4", "1060", "学习", createTime = t4),
            record("r2", "1010", "美滋滋", createTime = t2),
            record("r1", "1010", "美滋滋", createTime = t1),
            record("r5", "1010", "美滋滋", createTime = t5),
            record("r3", "1060", "学习", createTime = t3),
        )
        val icons = listOf(TextStatusIcon("1010", "美滋滋", "心情"), TextStatusIcon("1060", "学习", "学习"))
        val buckets = groupedStatusHistories(recs, icons, nowSeconds = epochSeconds(2025, 12, 21), timeZone = utc)
        assertEquals(listOf(2025, 2024), buckets.map { it.year })
        assertEquals(listOf(12, 1), buckets[0].months.map { it.month })
        assertEquals(listOf(5), buckets[1].months.map { it.month })
        val dec = buckets[0].months[0]
        assertEquals(listOf("r1", "r2", "r3"), dec.entries.map { it.record.statusId })
        assertEquals(listOf(20, 20, 19), dec.entries.map { it.day })
        assertEquals("美滋滋", dec.topLabel)
        assertEquals("学习", buckets[0].months[1].topLabel)
        assertEquals("美滋滋", buckets[1].months[0].topLabel)
    }

    @Test
    fun groupedStatusHistoriesUsesNowForZeroCreateTime() {
        val now = epochSeconds(2025, 7, 9)
        val buckets = groupedStatusHistories(listOf(record("z", createTime = 0L)), emptyList(), now, utc)
        assertEquals(2025, buckets.single().year)
        assertEquals(7, buckets.single().months.single().month)
        assertEquals(9, buckets.single().months.single().entries.single().day)
    }

    @Test
    fun textStatusErrorMessageMapsKnownCodes() {
        assertEquals(tr("微信正忙，请稍后重试。"), textStatusErrorMessage(TextStatusFailure("busy")))
        assertEquals(tr("微信连接当前不可用，请重新连接账号。"), textStatusErrorMessage(TextStatusFailure("invalid_state")))
        assertEquals(tr("无法连接微信，请检查网络后重试。"), textStatusErrorMessage(TextStatusFailure("transport_unavailable")))
        assertEquals(tr("无法连接微信，请检查网络后重试。"), textStatusErrorMessage(TextStatusFailure("call_failed")))
        assertEquals(tr("操作已过期，请返回后重新进入。"), textStatusErrorMessage(TextStatusFailure("expired")))
        assertEquals(tr("操作已取消。"), textStatusErrorMessage(TextStatusFailure("cancelled")))
        assertEquals(tr("微信返回的数据无法识别，请稍后重试。"), textStatusErrorMessage(TextStatusFailure("malformed")))
        assertEquals(tr("缺少状态 ID，请刷新后重试。"), textStatusErrorMessage(TextStatusFailure("missing_status_id")))
    }

    @Test
    fun textStatusErrorMessageFallsBackToDetailThenCode() {
        assertEquals("detail", textStatusErrorMessage(TextStatusFailure("weird", "detail")))
        assertEquals("weird", textStatusErrorMessage(TextStatusFailure("weird")))
        assertEquals(tr("操作失败，请稍后重试。"), textStatusErrorMessage(TextStatusFailure("", "  ")))
    }
}
