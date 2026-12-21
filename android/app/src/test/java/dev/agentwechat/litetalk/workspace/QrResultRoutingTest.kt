package dev.agentwechat.litetalk.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 扫码结果路由规则：对齐 iOS `QRScannerAndPersonalQR.swift` 的 `isGroupPath` / 用户名判定。 */
class QrResultRoutingTest {
    @Test
    fun groupPathIsTheLowercasedPathPrefix() {
        assertTrue(QrResultRouting.isGroupPath("https://weixin.qq.com/g/AbCd123"))
        assertTrue(QrResultRouting.isGroupPath("https://weixin.qq.com/G/AbCd123"))
        assertFalse(QrResultRouting.isGroupPath("https://weixin.qq.com/r/AbCd123"))
        assertFalse(QrResultRouting.isGroupPath("https://weixin.qq.com/cgi-bin/readtemplate"))
        assertFalse(QrResultRouting.isGroupPath("weixin://dl/chatmigrate"))
        assertFalse(QrResultRouting.isGroupPath("not a url"))
    }

    @Test
    fun officialUsernameRequiresGhPrefixAfterTrim() {
        assertEquals("gh_1234abcd", QrResultRouting.officialUsername(" gh_1234abcd "))
        assertNull(QrResultRouting.officialUsername("gh_"))
        assertNull(QrResultRouting.officialUsername("wxid_abc"))
        assertNull(QrResultRouting.officialUsername(""))
        assertNull(QrResultRouting.officialUsername(null))
    }

    @Test
    fun friendQueryRejectsOfficialAccountsAndGroupRoomNames() {
        assertEquals("wxid_abc", QrResultRouting.friendQuery("wxid_abc", group = false))
        assertEquals("+8613800000000", QrResultRouting.friendQuery("+8613800000000", group = false))
        assertNull(QrResultRouting.friendQuery("gh_1234abcd", group = false))
        assertNull(QrResultRouting.friendQuery("gh_1234abcd", group = true))
        assertNull(QrResultRouting.friendQuery("12345@chatroom", group = true))
        assertNull(QrResultRouting.friendQuery("12345@im.chatroom", group = true))
        assertNull(QrResultRouting.friendQuery("wxid_with space", group = false))
        assertNull(QrResultRouting.friendQuery("  ", group = false))
        assertNull(QrResultRouting.friendQuery(null, group = true))
    }

    @Test
    fun groupPathAcceptsQueryAndFragmentAndStripsThem() {
        assertTrue(QrResultRouting.isGroupPath("https://weixin.qq.com/g/abc?scene=1#frag"))
        assertFalse(QrResultRouting.isGroupPath("https://weixin.qq.com/g"))
    }
}
