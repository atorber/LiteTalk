package dev.agentwechat.litetalk.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 分类筛选的纯函数测试：peer family 镜像 rust 的 xm_conversation_peer_family、
 * 分类推导（含公众号 / 服务号需要 businessKind 的规则）、多选筛选、持久化编解码。
 */
class ConversationFilterTest {
    private fun conversation(id: String) = Conversation(id, "preview", 1_000L, false)

    // ---- peer family（rust directory.rs:286-309 的镜像） ----

    @Test
    fun peerFamilyMirrorsRustRules() {
        assertEquals(0, conversationPeerFamily(""))
        assertEquals(0, conversationPeerFamily("bad id"))
        assertEquals(0, conversationPeerFamily("bad\nid"))
        assertEquals(0, conversationPeerFamily("x".repeat(513)))
        assertEquals(1, conversationPeerFamily("weixin"))
        assertEquals(1, conversationPeerFamily("filehelper"))
        assertEquals(1, conversationPeerFamily("gh_22b87fa7cb3c"))
        assertEquals(2, conversationPeerFamily("12345678901@chatroom"))
        assertEquals(2, conversationPeerFamily("team@im.chatroom"))
        assertEquals(2, conversationPeerFamily("group@qy_g"))
        // 企业微信身份（@openim）不是群，也不是 @im.chatroom 里的排除分支命中的对象。
        assertEquals(4, conversationPeerFamily("bad@openim"))
        assertEquals(3, conversationPeerFamily("gh_abc123XYZ__9"))
        assertEquals(5, conversationPeerFamily("gh_"))
        assertEquals(5, conversationPeerFamily("gh_中文后缀"))
        assertEquals(4, conversationPeerFamily("wxid_abc123"))
    }

    @Test
    fun businessCandidateRequiresLegalGhSuffix() {
        // 合法后缀：1..125 字节的 [0-9A-Za-z_]。
        assertEquals(3, conversationPeerFamily("gh_" + "a".repeat(125)))
        assertEquals(5, conversationPeerFamily("gh_" + "a".repeat(126)))
        // 5（畸形）不会被误判进 3，也因此没有默认分类。
        assertEquals(5, conversationPeerFamily("gh_a-b"))
    }

    // ---- 分类推导 ----

    @Test
    fun groupsAlwaysClassifyAsGroup() {
        assertEquals(ConversationCategory.GROUP, conversationCategory("12345@chatroom", businessKind = null))
        assertEquals(ConversationCategory.GROUP, conversationCategory("12345@chatroom", businessKind = "official"))
    }

    @Test
    fun directChatsClassifyByFamilyAndBusinessKind() {
        assertEquals(ConversationCategory.DIRECT, conversationCategory("wxid_abc", businessKind = null))
        assertEquals(ConversationCategory.DIRECT, conversationCategory("wxid_abc", businessKind = ""))
        assertEquals(ConversationCategory.OFFICIAL, conversationCategory("wxid_abc", businessKind = "official"))
        assertEquals(ConversationCategory.SERVICE, conversationCategory("wxid_abc", businessKind = "service"))
        // businessKind == other 一律不分类。
        assertEquals(null, conversationCategory("wxid_abc", businessKind = "other"))
    }

    @Test
    fun businessPeersNeedBusinessKindToClassify() {
        // family 3（gh_ 商业号）：没读过资料就先不分类，读到 official/service 才分类。
        assertEquals(null, conversationCategory("gh_abc123", businessKind = null))
        assertEquals(ConversationCategory.OFFICIAL, conversationCategory("gh_abc123", businessKind = "official"))
        assertEquals(ConversationCategory.SERVICE, conversationCategory("gh_abc123", businessKind = "service"))
        // 内置（family 1）与畸形 gh_（family 5）永远不分类。
        assertEquals(null, conversationCategory("weixin", businessKind = "official"))
        assertEquals(null, conversationCategory("gh_", businessKind = "official"))
    }

    // ---- 多选筛选 ----

    private val kinds = mapOf(
        "wxid_a" to null,           // 单聊
        "room@chatroom" to "other", // 群聊（kind 无关）
        "wxid_off" to "official",   // 公众号
        "wxid_srv" to "service",    // 服务号
        "weixin" to "official",     // 内置：不分类
        "gh_" to "official",        // 畸形：不分类
    )

    private fun categoryOf(conversation: Conversation) =
        conversationCategory(conversation.id, kinds[conversation.id])

    @Test
    fun emptySelectionShowsEverything() {
        val threads = listOf("wxid_a", "room@chatroom", "wxid_off", "wxid_srv", "weixin", "gh_")
            .map(::conversation)
        assertEquals(threads, threads.filteredBy(emptySet(), ::categoryOf))
    }

    @Test
    fun selectionFiltersByCategoryAndHidesUnclassifiable() {
        val threads = listOf("wxid_a", "room@chatroom", "wxid_off", "wxid_srv", "weixin", "gh_")
            .map(::conversation)
        val dmOnly = threads.filteredBy(setOf(ConversationCategory.DIRECT), ::categoryOf)
        assertEquals(listOf("wxid_a"), dmOnly.map { it.id })
        // 多选 = 并集。
        val dmAndGroup = threads.filteredBy(setOf(ConversationCategory.DIRECT, ConversationCategory.GROUP), ::categoryOf)
        assertEquals(listOf("wxid_a", "room@chatroom"), dmAndGroup.map { it.id })
    }

    @Test
    fun unmatchedSelectionShowsEmptyStateList() {
        val threads = listOf("wxid_a", "room@chatroom").map(::conversation)
        assertTrue(threads.filteredBy(setOf(ConversationCategory.SERVICE), ::categoryOf).isEmpty())
    }

    // ---- 胶囊开关与持久化编解码 ----

    @Test
    fun togglingKeepsEnumDeclarationOrder() {
        var selected = emptySet<ConversationCategory>()
        selected = toggleConversationCategory(selected, ConversationCategory.DIRECT)
        selected = toggleConversationCategory(selected, ConversationCategory.GROUP)
        assertEquals(listOf(ConversationCategory.DIRECT, ConversationCategory.GROUP), selected.toList())
        selected = toggleConversationCategory(selected, ConversationCategory.SERVICE)
        selected = toggleConversationCategory(selected, ConversationCategory.DIRECT)
        assertEquals(listOf(ConversationCategory.GROUP, ConversationCategory.SERVICE), selected.toList())
        selected = toggleConversationCategory(selected, ConversationCategory.GROUP)
        selected = toggleConversationCategory(selected, ConversationCategory.SERVICE)
        assertTrue(selected.isEmpty())
    }

    @Test
    fun categoryEncodingRoundTrips() {
        val selected = setOf(ConversationCategory.OFFICIAL, ConversationCategory.DIRECT)
        assertEquals(selected, decodeCategories(encodeCategories(selected)))
        assertEquals(emptySet<ConversationCategory>(), decodeCategories(encodeCategories(emptySet())))
    }

    @Test
    fun decodingDropsUnknownIdsAndSurvivesCorruption() {
        // 未知 id 忽略（向前兼容：以后新增分类不会崩）。
        assertEquals(setOf(ConversationCategory.DIRECT), decodeCategories("""["dm","future"]"""))
        // 坏缓存一律退回「全部」，不能让坏数据把列表清空成空态以外的行为。
        assertEquals(emptySet<ConversationCategory>(), decodeCategories("not json"))
        assertEquals(emptySet<ConversationCategory>(), decodeCategories(null))
        assertEquals(emptySet<ConversationCategory>(), decodeCategories(""))
    }
}
