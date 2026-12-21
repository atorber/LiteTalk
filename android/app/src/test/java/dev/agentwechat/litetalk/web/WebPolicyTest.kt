package dev.agentwechat.litetalk.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** WebPolicy 的宿主单测，向量与 iOS WeChatWebPolicy 一致。 */
class WebPolicyTest {
    @Test
    fun ownedHostsNeedA8KeyUpgrade() {
        listOf(
            "https://mp.weixin.qq.com/s/abc",
            "https://open.weixin.qq.com/connect/oauth2/authorize",
            "https://mp.weixinbridge.com/mp/waerrpage",
            "https://weixin110.qq.com/cgi-bin/mmspamreport",
            "https://res.wx.qq.com/a/",
            "http://x.weixin.qq.com/y",
        ).forEach { assertTrue(it, WebPolicy.needsA8KeyUpgrade(it)) }
    }

    @Test
    fun identityParametersAndForeignHostsSkipUpgrade() {
        assertFalse(WebPolicy.needsA8KeyUpgrade("https://mp.weixin.qq.com/s?pass_ticket=abc"))
        assertFalse(WebPolicy.needsA8KeyUpgrade("https://mp.weixin.qq.com/s?__biz=M&exportkey=x"))
        assertTrue(WebPolicy.needsA8KeyUpgrade("https://mp.weixin.qq.com/s?__biz=M#exportkey=x"))
        assertFalse(WebPolicy.needsA8KeyUpgrade("https://example.com/a?pass_ticket=1"))
        assertFalse(WebPolicy.needsA8KeyUpgrade("about:blank"))
        assertFalse(WebPolicy.needsA8KeyUpgrade(""))
    }

    @Test
    fun hostAndSchemeParsingIsLenient() {
        assertEquals("mp.weixin.qq.com", WebPolicy.hostOf("https://MP.WeiXin.QQ.COM:443/s?a=1#f"))
        assertEquals("2001:db8::1", WebPolicy.hostOf("https://[2001:db8::1]:8443/x"))
        assertNull(WebPolicy.hostOf("https://user:pw@/x"))
        assertNull(WebPolicy.hostOf("weixin://dl/business"))
        assertEquals("weixin", WebPolicy.schemeOf("weixin://dl/business?appid=w"))
        assertEquals("about", WebPolicy.schemeOf("about:blank"))
        assertEquals("https", WebPolicy.schemeOf("HTTPS://a.b"))
        assertTrue(WebPolicy.isHttpUrl("https://a.b/c"))
        assertFalse(WebPolicy.isHttpUrl("https://a b/c"))
        assertFalse(WebPolicy.isHttpUrl("https://a.b/" + "x".repeat(WebPolicy.MAX_URL_LENGTH)))
    }

    @Test
    fun weixin110PageDetection() {
        assertTrue(WebPolicy.isWeixin110Page("https://weixin110.qq.com/x"))
        assertTrue(WebPolicy.isWeixin110Page("https://a.weixin110.qq.com/x"))
        assertTrue(WebPolicy.isWeixin110Page("https://weixin110.wechat.com/x"))
        assertFalse(WebPolicy.isWeixin110Page("https://weixin110.com/x"))
        assertFalse(WebPolicy.isWeixin110Page("about:blank"))
    }

    @Test
    fun userAgentAndSchemes() {
        assertEquals(
            "Mozilla/5.0 (Linux) MicroMessenger/8.0.81(0x18005123) NetType/WIFI Language/zh_CN",
            WebPolicy.defaultUserAgent("Mozilla/5.0 (Linux)  "),
        )
        assertEquals(
            "Mozilla/5.0 (iPhone) MicroMessenger/8.0.50 NetType/WIFI",
            WebPolicy.defaultUserAgent("Mozilla/5.0 (iPhone) MicroMessenger/8.0.50 NetType/WIFI"),
        )
        listOf("http", "HTTPS", "about", "blob", "data").forEach { assertTrue(it, WebPolicy.isAllowedNavigationScheme(it)) }
        listOf("weixin", "tel", "file", "javascript", "intent").forEach { assertFalse(it, WebPolicy.isAllowedNavigationScheme(it)) }
        assertFalse(WebPolicy.isAllowedNavigationScheme(null))
        assertEquals("网页", WebPolicy.displayHost("about:blank"))
    }
}
