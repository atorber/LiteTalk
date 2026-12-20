package dev.agentwechat.litetalk.moments

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 朋友圈分享卡片地址与文案的宿主单测：公众号文章地址严格校验、通用 http(s) 规范化、
 * 两者之间的回退，以及 iOS 的种类 / 来源文案。宿主单测从不选择语言，因此断言中文原文。
 */
class MomentShareLinkTest {
    private val article =
        "https://mp.weixin.qq.com/s?__biz=MzA4&mid=265&idx=1&sn=abcdef&chksm=1234&scene=27"

    @Test
    fun articleDestinationAcceptsWeChatArticleLinks() {
        assertEquals(article, MomentShareLink.destination(article))
        assertEquals("https://mp.weixin.qq.com/s/abc123", MomentShareLink.destination("https://mp.weixin.qq.com/s/abc123"))
        assertEquals("https://MP.Weixin.QQ.com/s?mid=1", MomentShareLink.destination("https://MP.Weixin.QQ.com/s?mid=1"))
        assertEquals("https://mp.weixin.qq.com:443/s?mid=1", MomentShareLink.destination("https://mp.weixin.qq.com:443/s?mid=1"))
        assertEquals("https://mp.weixin.qq.com/s", MomentShareLink.destination("https://mp.weixin.qq.com/s"))
    }

    @Test
    fun articleDestinationRejectsEverythingElse() {
        assertNull(MomentShareLink.destination(null))
        assertNull(MomentShareLink.destination(""))
        assertNull(MomentShareLink.destination("http://mp.weixin.qq.com/s?mid=1"))
        assertNull(MomentShareLink.destination("https://example.com/s?mid=1"))
        assertNull(MomentShareLink.destination("https://mp.weixin.qq.com:8443/s?mid=1"))
        assertNull(MomentShareLink.destination("https://user@mp.weixin.qq.com/s?mid=1"))
        assertNull(MomentShareLink.destination("https://mp.weixin.qq.com/mp/appmsg?mid=1"))
        assertNull(MomentShareLink.destination("https://mp.weixin.qq.com/s?mid=1&evil=2"))
        assertNull(MomentShareLink.destination("https://mp.weixin.qq.com/s?mid=1#frag"))
        assertNull(MomentShareLink.destination("https://mp.weixin.qq.com/s?mid=%0A1"))
        assertNull(MomentShareLink.destination("https://mp.weixin.qq.com/s?mid= 1"))
        assertNull(MomentShareLink.destination("https://mp.weixin.qq.com\\s?mid=1"))
        assertNull(MomentShareLink.destination("https://mp.weixin.qq.com/s?mid=" + "1".repeat(MomentShareLink.MAX_URL_BYTES)))
    }

    @Test
    fun webAddressNormalizesAndEscapes() {
        assertEquals("https://example.com/", MomentShareLink.webAddress("HTTPS://Example.COM"))
        assertEquals("https://example.com/", MomentShareLink.webAddress("https://example.com:443"))
        assertEquals("http://example.com/", MomentShareLink.webAddress("http://example.com:80"))
        assertEquals("http://example.com:8080/a", MomentShareLink.webAddress("http://example.com:8080/a"))
        assertEquals("https://example.com/a%7Cb%5Ec", MomentShareLink.webAddress("https://example.com/a|b^c"))
        assertEquals("https://example.com/?q=%5Bx%5D", MomentShareLink.webAddress("https://example.com/?q=[x]"))
        assertEquals("https://example.com/%7B%7D%60%3C%3E", MomentShareLink.webAddress("https://example.com/{}`<>"))
    }

    @Test
    fun webAddressRejectsNonHttpAndMalformedAuthorities() {
        assertNull(MomentShareLink.webAddress(null))
        assertNull(MomentShareLink.webAddress(""))
        assertNull(MomentShareLink.webAddress("ftp://example.com/a"))
        assertNull(MomentShareLink.webAddress("https://"))
        assertNull(MomentShareLink.webAddress("https://user@example.com/a"))
        assertNull(MomentShareLink.webAddress("https://exa%6dple.com/a"))
        assertNull(MomentShareLink.webAddress("https://example.com:abc/a"))
        assertNull(MomentShareLink.webAddress("https://example.com:70000/a"))
        assertNull(MomentShareLink.webAddress("https://example.com/a b"))
        assertNull(MomentShareLink.webAddress("example.com/a"))
    }

    @Test
    fun openablePrefersTheArticleAndFallsBackToTheWebAddress() {
        assertEquals(article, MomentShareLink.openable(article, "https://example.com/x"))
        assertEquals("https://example.com/x", MomentShareLink.openable(null, "https://example.com/x"))
        assertEquals("https://example.com/x", MomentShareLink.openable("https://evil.example/s?mid=1", "https://example.com/x"))
        assertNull(MomentShareLink.openable("https://evil.example/s?mid=1", "ftp://example.com/x"))
        assertNull(MomentShareLink.openable(null, null))
        assertNull(MomentShareLink.openable("", ""))
    }

    @Test
    fun labelsFollowTheIosWording() {
        assertEquals("分享文章", MomentShareLink.fallbackTitle("article"))
        assertEquals("视频号内容", MomentShareLink.fallbackTitle("channels"))
        assertEquals("链接分享", MomentShareLink.fallbackTitle("unknown_kind"))
        assertEquals("公众号", MomentShareLink.kindLabel("article"))
        assertEquals("视频号小店", MomentShareLink.kindLabel("finder_shop"))
        assertEquals("链接分享", MomentShareLink.kindLabel(""))
        assertEquals("公众号", MomentShareLink.sourceLabel("article", ""))
        assertEquals("公众号", MomentShareLink.sourceLabel("article", "公众号"))
        assertEquals("公众号 · 人民日报", MomentShareLink.sourceLabel("article", "人民日报"))
    }
}
