package dev.agentwechat.litetalk.topstory

import dev.agentwechat.litetalk.i18n.tr
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 看一看的文案拼装与联系人列表展示规则。 */
class TopStoryTextTest {
    @Test
    fun tabAndEmptyTitles() {
        assertEquals(tr("朋友"), TopStoryText.tabTitle(TopStoryFeedTab.Friends))
        assertEquals(tr("推荐"), TopStoryText.tabTitle(TopStoryFeedTab.Recommend))
        assertEquals(tr("精选公众号"), TopStoryText.tabTitle(TopStoryFeedTab.BizRecommend))
        assertEquals(tr("视频"), TopStoryText.tabTitle(TopStoryFeedTab.Video))
        assertEquals(tr("暂无朋友在看内容"), TopStoryText.emptyTitle(TopStoryFeedTab.Friends))
        assertEquals(tr("暂无热点推荐"), TopStoryText.emptyTitle(TopStoryFeedTab.Recommend))
        assertEquals(tr("暂无精选公众号推荐"), TopStoryText.emptyTitle(TopStoryFeedTab.BizRecommend))
        assertEquals(tr("暂无推荐视频"), TopStoryText.emptyTitle(TopStoryFeedTab.Video))
    }

    @Test
    fun friendHeaderSwitchesOnFriendCount() {
        assertEquals(tr("朋友在看"), TopStoryText.friendHeader(TopStoryItem()))
        assertEquals(tr("{0} 在看", "小红"), TopStoryText.friendHeader(TopStoryItem(friendNames = listOf("小红"))))
        assertEquals(
            tr("{0} 等 {1} 位朋友在看", "小红", 3),
            TopStoryText.friendHeader(TopStoryItem(friendNames = listOf("小红", "小明", "小刚"))),
        )
        // 空白名字被过滤，只剩一个有效名字时用单人说法
        assertEquals(
            tr("{0} 在看", "小红"),
            TopStoryText.friendHeader(TopStoryItem(friendNames = listOf(" ", "小红", ""))),
        )
        assertEquals(tr("朋友在看"), TopStoryText.friendHeader(TopStoryItem(friendNames = listOf("  "))))
    }

    @Test
    fun interactionLabelsAndQuotes() {
        assertEquals(tr("“{0}”", "朋友说"), TopStoryText.quote("朋友说"))
        assertEquals(tr("在看"), TopStoryText.wowLabel(TopStoryItem(wowCount = 0)))
        assertEquals(tr("在看 {0}", 12), TopStoryText.wowLabel(TopStoryItem(wowCount = 12)))
        assertEquals(tr("评论"), TopStoryText.commentLabel(TopStoryItem(commentCount = 0)))
        assertEquals("7", TopStoryText.commentLabel(TopStoryItem(commentCount = 7)))
        assertEquals(tr("稍后看"), TopStoryText.watchLaterLabel(false))
        assertEquals(tr("已加稍后看"), TopStoryText.watchLaterLabel(true))
        assertEquals(tr("回复 @{0}", "小红"), TopStoryText.replyToLabel("小红"))
        assertEquals(tr("昵称：{0}", "小红"), TopStoryText.nicknameLine("小红"))
        assertEquals(tr("微信号：{0}", "wx_1"), TopStoryText.aliasLine("wx_1"))
    }

    @Test
    fun durationIsMinutesAndSeconds() {
        assertEquals("0:00", TopStoryText.durationLabel(0))
        assertEquals("0:09", TopStoryText.durationLabel(9))
        assertEquals("1:05", TopStoryText.durationLabel(65))
        assertEquals("60:00", TopStoryText.durationLabel(3600))
        assertEquals("0:00", TopStoryText.durationLabel(-3))
    }

    @Test
    fun contactLabelPrefersRemarkAndShowsNicknameSubtitle() {
        val profile = JSONObject().put("remark", "老同学").put("nickname", "张三").put("alias", "zhangsan")
        val label = topStoryContactLabel("wxid_1", profile)
        assertEquals("老同学", label.displayName)
        assertEquals(tr("昵称：{0}", "张三"), label.subtitle)
    }

    @Test
    fun contactLabelWithSameRemarkAndNicknameFallsBackToAlias() {
        val profile = JSONObject().put("remark", "张三").put("nickname", "张三").put("alias", "zhangsan")
        val label = topStoryContactLabel("wxid_1", profile)
        assertEquals("张三", label.displayName)
        assertEquals(tr("微信号：{0}", "zhangsan"), label.subtitle)
    }

    @Test
    fun contactLabelSkipsWxidAliasAndAliasEqualToUsername() {
        assertEquals("张三", topStoryContactLabel("wxid_1", JSONObject().put("nickname", "张三").put("alias", "wxid_abc")).displayName)
        assertNull(topStoryContactLabel("wxid_1", JSONObject().put("nickname", "张三").put("alias", "wxid_abc")).subtitle)
        val same = topStoryContactLabel("zhangsan", JSONObject().put("nickname", "张三").put("alias", "zhangsan"))
        assertNull(same.subtitle)
    }

    @Test
    fun contactLabelFallsBackToDisplayNameOrUsername() {
        assertEquals(TopStoryContactLabel("展示名", null), topStoryContactLabel("wxid_1", JSONObject().put("displayName", "展示名")))
        assertEquals(TopStoryContactLabel("wxid_1", null), topStoryContactLabel("wxid_1", null))
        assertEquals(TopStoryContactLabel("wxid_1", null), topStoryContactLabel("wxid_1", JSONObject().put("remark", "  ").put("nickname", JSONObject.NULL)))
    }
}
