package dev.agentwechat.litetalk.official

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 账号识别、分组与链接可打开性测试。 */
class OfficialAccountsTest {
    @Test
    fun businessCandidateAcceptsGhIds() {
        assertTrue(OfficialAccounts.isBusinessCandidate("gh_abc123_X"))
        assertTrue(OfficialAccounts.isBusinessCandidate("gh_" + "a".repeat(OfficialAccounts.MAX_SUFFIX_LENGTH)))
    }

    @Test
    fun businessCandidateRejectsInvalidIds() {
        assertFalse(OfficialAccounts.isBusinessCandidate("gh_"))
        assertFalse(OfficialAccounts.isBusinessCandidate("gh_" + "a".repeat(OfficialAccounts.MAX_SUFFIX_LENGTH + 1)))
        assertFalse(OfficialAccounts.isBusinessCandidate("GH_abc"))
        assertFalse(OfficialAccounts.isBusinessCandidate("wxid_abc"))
        assertFalse(OfficialAccounts.isBusinessCandidate("gh_abc-def"))
        assertFalse(OfficialAccounts.isBusinessCandidate("gh_abc@openim"))
        assertFalse(OfficialAccounts.isBusinessCandidate("filehelper"))
        assertFalse(OfficialAccounts.isBusinessCandidate(""))
    }

    @Test
    fun classifyMapsBusinessKind() {
        assertEquals(OfficialAccountKind.SERVICE, OfficialAccounts.classify("service"))
        assertEquals(OfficialAccountKind.SERVICE, OfficialAccounts.classify(" Service "))
        assertEquals(OfficialAccountKind.SUBSCRIPTION, OfficialAccounts.classify("official"))
        assertEquals(OfficialAccountKind.OTHER, OfficialAccounts.classify("other"))
        assertEquals(OfficialAccountKind.OTHER, OfficialAccounts.classify(null))
        assertEquals(OfficialAccountKind.OTHER, OfficialAccounts.classify(""))
    }

    @Test
    fun accountOfUsesTitlePriority() {
        val full = OfficialContactProfile(
            id = "gh_a",
            displayName = "显示名",
            remark = "备注",
            nickname = "昵称",
            businessKind = "service",
        )
        assertEquals("备注", OfficialAccounts.accountOf(full).title)
        assertEquals(OfficialAccountKind.SERVICE, OfficialAccounts.accountOf(full).kind)
        assertEquals("昵称", OfficialAccounts.accountOf(full.copy(remark = null)).title)
        assertEquals("显示名", OfficialAccounts.accountOf(full.copy(remark = null, nickname = null)).title)
        assertEquals("gh_a", OfficialAccounts.accountOf(full.copy(remark = null, nickname = null, displayName = "")).title)
    }

    @Test
    fun partitionSplitsDedupeAndKeepsServiceExclusive() {
        val accounts = listOf(
            account("gh_s1", "服务一号", OfficialAccountKind.SERVICE),
            account("gh_o1", "订阅一号", OfficialAccountKind.SUBSCRIPTION),
            account("gh_s1", "服务一号重复", OfficialAccountKind.SERVICE),
            account("gh_x1", "未分类", OfficialAccountKind.OTHER),
            account("gh_s2", "服务二号", OfficialAccountKind.SERVICE),
        )
        val lists = OfficialAccounts.partition(accounts)
        assertEquals(listOf("gh_s1", "gh_s2"), lists.service.map { it.id })
        assertEquals("服务一号", lists.service.first().title)
        assertEquals(listOf("gh_o1", "gh_x1"), lists.subscription.map { it.id })
        assertTrue(OfficialAccounts.partition(emptyList()).service.isEmpty())
    }

    @Test
    fun filterMatchesTitleCaseInsensitively() {
        val accounts = listOf(
            account("gh_a", "LiteTalk 官方", OfficialAccountKind.SERVICE),
            account("gh_b", "测试服务号", OfficialAccountKind.SERVICE),
        )
        assertEquals(listOf("gh_a"), OfficialAccounts.filter(accounts, "litetalk").map { it.id })
        assertEquals(listOf("gh_b"), OfficialAccounts.filter(accounts, " 服务号 ").map { it.id })
        assertEquals(accounts, OfficialAccounts.filter(accounts, "   "))
        assertEquals(emptyList<OfficialAccount>(), OfficialAccounts.filter(accounts, "不存在"))
    }

    @Test
    fun openableUrlAcceptsHttpAndHttps() {
        assertEquals("http://example.com", OfficialLinks.openableUrl("http://example.com"))
        assertEquals("https://mp.weixin.qq.com/s?a=1&b=2", OfficialLinks.openableUrl("  https://mp.weixin.qq.com/s?a=1&b=2  "))
        assertEquals("HTTPS://EXAMPLE.COM/A", OfficialLinks.openableUrl("HTTPS://EXAMPLE.COM/A"))
    }

    @Test
    fun openableUrlRejectsNonWebUrls() {
        assertNull(OfficialLinks.openableUrl(null))
        assertNull(OfficialLinks.openableUrl(""))
        assertNull(OfficialLinks.openableUrl("   "))
        assertNull(OfficialLinks.openableUrl("javascript:alert(1)"))
        assertNull(OfficialLinks.openableUrl("weixin://dl/business"))
        assertNull(OfficialLinks.openableUrl("ftp://example.com/a"))
        assertNull(OfficialLinks.openableUrl("http://"))
        assertNull(OfficialLinks.openableUrl("https:///path"))
        assertNull(OfficialLinks.openableUrl("//example.com/a"))
        assertNull(OfficialLinks.openableUrl("https://exa mple.com/a"))
        assertNull(OfficialLinks.openableUrl("https://example.com/a\nb"))
        assertNull(OfficialLinks.openableUrl("https://\u0000example.com"))
    }

    private fun account(id: String, title: String, kind: OfficialAccountKind) =
        OfficialAccount(id = id, title = title, kind = kind)
}
