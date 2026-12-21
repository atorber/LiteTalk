package dev.agentwechat.litetalk.web

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 导航决策、自定义 scheme 与消息网页入口的宿主单测（对应 iOS decidePolicyFor / handleCustomScheme）。 */
class WebNavigationTest {
    private fun state(headers: List<WebHeader> = listOf(WebHeader("X-WECHAT-UIN", "1"))) = WebNavigationState()
        .apply {
            activeAuthHeaders = headers
            activeAuthHosts = setOf("mp.weixin.qq.com")
        }

    @Test
    fun ownedHostIsResolvedOnce() {
        val state = state()
        assertEquals(
            WebDecision.Resolve("https://mp.weixin.qq.com/s/abc"),
            WebNavigation.decide("https://mp.weixin.qq.com/s/abc", true, emptySet(), state),
        )
        state.lastA8KeyAttemptedURL = "https://mp.weixin.qq.com/s/abc"
        assertEquals(
            WebDecision.ReloadWithHeaders("https://mp.weixin.qq.com/s/abc"),
            WebNavigation.decide("https://mp.weixin.qq.com/s/abc", true, emptySet(), state),
        )
        state.lastHeaderInjectedURL = "https://mp.weixin.qq.com/s/abc"
        assertEquals(WebDecision.Allow, WebNavigation.decide("https://mp.weixin.qq.com/s/abc", true, emptySet(), state))
    }

    @Test
    fun resolvedTargetWithIdentityParametersIsNotResolvedAgain() {
        val state = WebNavigationState()
        assertEquals(
            WebDecision.Allow,
            WebNavigation.decide("https://mp.weixin.qq.com/s?pass_ticket=t", true, emptySet(), state),
        )
        state.hasResolver = false
        assertEquals(WebDecision.Allow, WebNavigation.decide("https://mp.weixin.qq.com/s/abc", true, emptySet(), state))
    }

    @Test
    fun lostHeadersAreReinjectedOnMainFrameOnly() {
        val state = state()
        state.lastA8KeyAttemptedURL = "https://mp.weixin.qq.com/s/next"
        assertEquals(
            WebDecision.ReloadWithHeaders("https://mp.weixin.qq.com/s/next"),
            WebNavigation.decide("https://mp.weixin.qq.com/s/next", true, setOf("User-Agent"), state),
        )
        assertEquals(
            WebDecision.Allow,
            WebNavigation.decide("https://mp.weixin.qq.com/s/next", true, setOf("X-WECHAT-UIN"), state),
        )
        assertEquals(WebDecision.Allow, WebNavigation.decide("https://mp.weixin.qq.com/s/frame", false, emptySet(), state))
        assertEquals(WebDecision.Allow, WebNavigation.decide("https://example.com/s/next", true, emptySet(), state))
        assertEquals(WebDecision.Allow, WebNavigation.decide("about:blank", true, emptySet(), state))
    }

    @Test
    fun nonWebSchemesAreBlocked() {
        listOf("weixin://dl/business?appid=w", "tel:10086", "file:///etc/passwd", "javascript:alert(1)", "intent://x#Intent;end")
            .forEach { assertEquals(it, WebDecision.BlockScheme, WebNavigation.decide(it, true, emptySet(), state())) }
        assertNull(WebPolicy.schemeOf("no-scheme-here"))
    }

    @Test
    fun customSchemesAreClassified() {
        assertEquals(WebCustomScheme.AskExternal("tel:10086"), classifyCustomScheme("tel:10086"))
        assertEquals(WebCustomScheme.AskExternal("mailto:a@b.c"), classifyCustomScheme("mailto:a@b.c"))
        val notice = classifyCustomScheme("weixin://dl/business?appid=wx1&path=pages/index") as WebCustomScheme.Notice
        assertTrue(notice.text.contains("小程序"))
        val profile = classifyCustomScheme("weixin://profile/gh_abc") as WebCustomScheme.Notice
        assertTrue(profile.text.contains("gh_abc"))
        assertNull(classifyCustomScheme("https://mp.weixin.qq.com/"))
    }

    @Test
    fun messageRowsExposeTheirWebLinks() {
        assertEquals(
            WebLink("https://mp.weixin.qq.com/s/1", "文章"),
            WebLinks.of(JSONObject().put("attachedLink", JSONObject().put("url", "https://mp.weixin.qq.com/s/1").put("title", "文章")).toString()),
        )
        assertEquals(
            WebLink("https://example.com/a", "页面"),
            WebLinks.of(
                JSONObject()
                    .put("forwardRich", JSONObject().put("fields", JSONObject().put("url", "https://example.com/a").put("title", "页面")))
                    .toString(),
            ),
        )
        assertNull(WebLinks.of(JSONObject().put("attachedLink", JSONObject().put("url", "javascript:alert(1)")).put("recalled", false).toString()))
        assertNull(WebLinks.of(JSONObject().put("attachedLink", JSONObject().put("url", "https://mp.weixin.qq.com/s/1")).put("recalled", true).toString()))
        assertNull(WebLinks.of(JSONObject().put("attachedText", JSONObject().put("text", "hi")).toString()))
        assertNull(WebLinks.of(""))
        assertNull(WebLinks.of("   "))
        assertNull(WebLinks.of("not json"))
    }
}
