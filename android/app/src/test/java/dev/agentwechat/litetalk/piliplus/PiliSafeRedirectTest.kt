package dev.agentwechat.litetalk.piliplus

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PiliSafeRedirectTest {
    private val api = "https://api.bilibili.com/x/web-interface/nav"

    @Test
    fun onlyHttpsRedirectTargetsAreFollowed() {
        assertEquals(
            "https://api.bilibili.com/x/web-interface/next",
            PiliSafeRedirect.next(api, "/x/web-interface/next", hopsRemaining = 4),
        )
        assertEquals(
            "https://passport.bilibili.com/login",
            PiliSafeRedirect.next(api, "https://passport.bilibili.com/login", hopsRemaining = 4),
        )
        assertNull(PiliSafeRedirect.next(api, "http://api.bilibili.com/x", hopsRemaining = 4))
        assertEquals(
            "https://evil.example/x",
            PiliSafeRedirect.next(api, "//evil.example/x", hopsRemaining = 4),
        )
        assertNull(PiliSafeRedirect.next(api, "https:///no-host", hopsRemaining = 4))
        assertNull(PiliSafeRedirect.next(api, "https://user:pass@evil.example/x", hopsRemaining = 4))
        assertNull(PiliSafeRedirect.next(api, "", hopsRemaining = 4))
        assertNull(PiliSafeRedirect.next(api, null, hopsRemaining = 4))
        assertNull(PiliSafeRedirect.next(api, "https://api.bilibili.com/a b", hopsRemaining = 4))
        assertNull(PiliSafeRedirect.next(api, "https://api.bilibili.com/x", hopsRemaining = 0))
        assertNull(PiliSafeRedirect.next(api, "https://api.bilibili.com/x\n", hopsRemaining = 4))
    }

    @Test
    fun crossOriginHttpsRedirectDropsCookieButSameOriginKeepsIt() {
        assertTrue(PiliSafeRedirect.isSameOrigin(api, "https://api.bilibili.com/x/other"))
        assertTrue(PiliSafeRedirect.isSameOrigin("https://api.bilibili.com:443/x", "https://api.bilibili.com/y"))
        assertFalse(PiliSafeRedirect.isSameOrigin(api, "https://passport.bilibili.com/login"))
        assertFalse(PiliSafeRedirect.isSameOrigin(api, "http://api.bilibili.com/x"))
        assertFalse(PiliSafeRedirect.isSameOrigin(api, "https://api.bilibili.com:8443/x"))
    }
}
