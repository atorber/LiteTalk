package dev.agentwechat.litetalk.piliplus

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Cookie 解析与请求头拼装测试。 */
class PiliCookieTest {

    @Test
    fun parseCookieStringReadsKnownKeysOnly() {
        val parsed = PiliCookie.parseCookieString(
            "SESSDATA=abc; bili_jct=xyz%2F; DedeUserID=123; buvid3=b3; unknown=zz; =empty; buvid4=   ",
            PiliCredentials(),
        )
        assertEquals("abc", parsed.sessdata)
        assertEquals("xyz%2F", parsed.biliJct)
        assertEquals("123", parsed.dedeUserID)
        assertEquals("b3", parsed.buvid3)
        assertEquals("", parsed.buvid4)
        assertTrue(parsed.isLoggedIn)
    }

    @Test
    fun parseCookieStringKeepsExistingValues() {
        val current = PiliCredentials(sessdata = "old", biliJct = "old", buvid3 = "b3")
        val parsed = PiliCookie.parseCookieString("DedeUserID=9", current)
        assertEquals("old", parsed.sessdata)
        assertEquals("9", parsed.dedeUserID)
        assertEquals("b3", parsed.buvid3)
    }

    @Test
    fun parseCookieStringIgnoresBrokenPairs() {
        val parsed = PiliCookie.parseCookieString(";;;novalue; SESSDATA = spaced ;", PiliCredentials())
        assertEquals("spaced", parsed.sessdata)
    }

    @Test
    fun cookieHeaderOrdersBuvidThenAuth() {
        val c = PiliCredentials(sessdata = "s", biliJct = "j", dedeUserID = "d", buvid3 = "b3", buvid4 = "b4")
        assertEquals("buvid3=b3; buvid4=b4; SESSDATA=s; bili_jct=j; DedeUserID=d", PiliCookie.cookieHeader(c, true))
        assertEquals("buvid3=b3; buvid4=b4", PiliCookie.cookieHeader(c, false))
    }

    @Test
    fun cookieHeaderOmitsAuthWhenNotLoggedIn() {
        val c = PiliCredentials(sessdata = "s", buvid3 = "b3")
        assertEquals("buvid3=b3", PiliCookie.cookieHeader(c, true))
        assertEquals("", PiliCookie.cookieHeader(PiliCredentials(), true))
    }

    @Test
    fun extractCookiesReadsSetCookieCaseInsensitively() {
        val headers = linkedMapOf(
            "Set-Cookie" to listOf("SESSDATA=abc; Path=/; Domain=.bilibili.com; HttpOnly", "other=1; Path=/"),
            "set-cookie" to listOf("bili_jct=token; Path=/", "buvid3=; Path=/"),
        )
        val found = PiliCookie.extractCookies(headers)
        assertEquals(listOf("SESSDATA" to "abc", "bili_jct" to "token"), found)
    }

    @Test
    fun parseLoginRedirectQueryDecodesKnownKeys() {
        val parsed = PiliCookie.parseLoginRedirectQuery(
            "https://passport.bilibili.com/x/passport-login/web/crossDomain?DedeUserID=123&SESSDATA=abc%2Fdef&bili_jct=xyz&gourl=https%3A%2F%2Fwww.bilibili.com",
        )
        assertEquals("123", parsed["DedeUserID"])
        assertEquals("abc/def", parsed["SESSDATA"])
        assertEquals("xyz", parsed["bili_jct"])
        assertEquals(3, parsed.size)
        assertTrue(PiliCookie.parseLoginRedirectQuery("https://a.b/c").isEmpty())
    }

    @Test
    fun withCookieAndFillOnlyTouchKnownFields() {
        val base = PiliCredentials()
        assertSame(base, base.withCookie("nope", "x"))
        assertEquals(PiliCredentials(sessdata = "s"), base.withCookie("SESSDATA", "s").fillCookieIfEmpty("SESSDATA", "other"))
        assertEquals(PiliCredentials(sessdata = "s"), base.fillCookieIfEmpty("SESSDATA", "s").fillCookieIfEmpty("buvid3", "b"))
    }
}
