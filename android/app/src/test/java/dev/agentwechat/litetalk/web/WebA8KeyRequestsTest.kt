package dev.agentwechat.litetalk.web

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** web_a8key 请求与回执的宿主单测（Rust webview_a8key.rs 的 camelCase 回执）。 */
class WebA8KeyRequestsTest {
    @Test
    fun requestCarriesSceneAndOptionalIdentity() {
        val body = WebA8Key.request(
            url = "https://mp.weixin.qq.com/s/abc",
            scene = WebScene.GroupChat,
            reason = 1,
            peerID = "wxid_abc",
            referer = "https://mp.weixin.qq.com/s?prev",
            cookieBase64 = "AAAA",
        )
        assertEquals("web_a8key", body.getString("action"))
        assertEquals("https://mp.weixin.qq.com/s/abc", body.getString("url"))
        assertEquals(2, body.getInt("scene"))
        assertEquals(1, body.getInt("reason"))
        assertEquals("android", body.getString("platform"))
        assertEquals("zh_CN", body.getString("language"))
        assertEquals("wxid_abc", body.getString("friend_username"))
        assertEquals("https://mp.weixin.qq.com/s?prev", body.getString("referer"))
        assertEquals("AAAA", body.getString("cookie_base64"))
    }

    @Test
    fun blankOptionalFieldsAreOmitted() {
        val body = WebA8Key.request("https://a.qq.com/b", WebScene.Moments, peerID = "", referer = "  ")
        assertEquals(3, body.getInt("scene"))
        assertEquals(0, body.getInt("reason"))
        listOf("friend_username", "referer", "cookie_base64").forEach { assertFalse(it, body.has(it)) }
    }

    @Test(expected = IllegalArgumentException::class)
    fun nonHttpUrlIsRejectedBeforeSending() {
        WebA8Key.request("weixin://dl/business", WebScene.QrCode)
    }

    private fun reply(build: JSONObject.() -> Unit = {}): JSONObject = JSONObject()
        .put("kind", "web_a8key")
        .put("webA8Key", page())
        .apply(build)

    private fun page(): JSONObject = JSONObject()
        .put("resolvedURL", "https://mp.weixin.qq.com/s?pass_ticket=t&exportkey=e")
        .put("shareURL", "https://mp.weixin.qq.com/s/abc")
        .put("title", "文章")
        .put("username", "gh_123")
        .put("actionCode", "4")
        .put("cookieBase64", "QUJD")
        .put("userAgent", "Mozilla/5.0 (iPhone) MicroMessenger/8.0.81")
        .put("cgiName", "/cgi-bin/mmpay-bin tenpay")
        .put("authenticated", true)
        .put(
            "httpHeaders",
            JSONArray()
                .put(JSONObject().put("name", "X-WECHAT-UIN").put("value", "123"))
                .put(JSONObject().put("name", "Referer").put("value", "https://mp.weixin.qq.com/")),
        )

    @Test
    fun resolutionIsParsedFromCamelCaseReply() {
        val resolution = WebA8Key.resolve(reply())
        assertNotNull(resolution)
        resolution!!
        assertEquals("https://mp.weixin.qq.com/s?pass_ticket=t&exportkey=e", resolution.target)
        assertEquals("https://mp.weixin.qq.com/s/abc", resolution.shareURL)
        assertEquals("文章", resolution.title)
        assertEquals("gh_123", resolution.username)
        assertEquals(4, resolution.actionCode)
        assertTrue(resolution.recommendsExternalBrowser)
        assertNull(resolution.officialAccount)
        assertEquals(listOf("X-WECHAT-UIN", "Referer"), resolution.httpHeaders.map { it.name })
        assertEquals("123", resolution.headerMap["X-WECHAT-UIN"])
        assertEquals(setOf("mp.weixin.qq.com"), resolution.authorizedHosts)
        assertEquals("QUJD", resolution.cookieBase64)
        assertEquals("Mozilla/5.0 (iPhone) MicroMessenger/8.0.81", resolution.userAgent)
        assertEquals("已使用当前微信身份", resolution.authStatusText)
    }

    @Test
    fun stringNumbersAndActionCodeThreeAreAccepted() {
        val resolution =
            WebA8Key.resolve(reply { getJSONObject("webA8Key").put("actionCode", "3").put("authenticated", false) })!!
        assertEquals(3, resolution.actionCode)
        assertEquals("gh_123", resolution.officialAccount)
        assertEquals("未获得微信身份（/cgi-bin/mmpay-bin tenpay）", resolution.authStatusText)
    }

    @Test
    fun malformedRepliesAreRejected() {
        assertNull(WebA8Key.resolve(reply { put("kind", "moments_feed") }))
        assertNull(WebA8Key.resolve(JSONObject().put("kind", "web_a8key")))
        assertNull(WebA8Key.resolve(reply { getJSONObject("webA8Key").put("resolvedURL", "javascript:alert(1)") }))
        assertNull(WebA8Key.resolve(reply { getJSONObject("webA8Key").put("resolvedURL", "https://a.b/" + "x".repeat(9000)) }))
        assertNull(WebA8Key.resolve(reply { getJSONObject("webA8Key").put("userAgent", " ") }))
        assertNull(
            WebA8Key.resolve(
                reply {
                    getJSONObject("webA8Key").put("httpHeaders", JSONArray().put(JSONObject().put("name", "bad header").put("value", "1")))
                },
            ),
        )
        assertNull(
            WebA8Key.resolve(
                reply {
                    getJSONObject("webA8Key")
                        .put(
                            "httpHeaders",
                            JSONArray().put(JSONObject().put("name", "X-Leak").put("value", "x".repeat(9000))),
                        )
                },
            ),
        )
        assertNull(WebA8Key.resolve(reply { getJSONObject("webA8Key").put("httpHeaders", JSONArray(List(33) { JSONObject().put("name", "X-$it").put("value", "v") })) }))
    }
}
