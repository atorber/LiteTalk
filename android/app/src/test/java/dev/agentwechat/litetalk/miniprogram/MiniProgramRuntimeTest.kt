package dev.agentwechat.litetalk.miniprogram

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MiniProgramRuntimeTest {
    @Test
    fun toLaunchJsonIncludesReferrerInfoWhenPresent() {
        val params = MiniProgramLaunchParams(
            appId = "wxchild123",
            pagePath = "pages/index/index?from=parent",
            scene = 1037,
            referrerAppId = "wxparent456",
            referrerExtraData = """{"ticket":"abc","step":2}""",
        )
        val json = params.toLaunchJson(accountUsername = "me", accountDisplayName = "Me")
        assertEquals("wxchild123", json.getString("appId"))
        assertEquals(1037, json.getInt("scene"))
        val referrer = json.optJSONObject("referrerInfo")
        assertNotNull(referrer)
        assertEquals("wxparent456", referrer!!.getString("appId"))
        val extra = referrer.optJSONObject("extraData")
        assertNotNull(extra)
        assertEquals("abc", extra!!.getString("ticket"))
        assertEquals(2, extra.getInt("step"))
    }

    @Test
    fun toLaunchJsonOmitsReferrerInfoWhenBlank() {
        val params = MiniProgramLaunchParams(appId = "wxsolo")
        val json = params.toLaunchJson(accountUsername = null, accountDisplayName = null)
        assertNull(json.optJSONObject("referrerInfo"))
    }

    @Test
    fun openBusinessViewFallbackMatchesBuild145Rule() {
        assertTrue(MiniProgramRuntime.shouldFallbackOpenBusinessViewToNativePhone("weappGetPhoneNumber"))
        assertFalse(MiniProgramRuntime.shouldFallbackOpenBusinessViewToNativePhone("otherBusiness"))
        val fallback = JSONObject(MiniProgramRuntime.OPEN_BUSINESS_VIEW_NATIVE_PHONE_FALLBACK_JSON)
        assertEquals("openBusinessView:fail fallback to nativeGetPhone", fallback.getString("errMsg"))
    }
}
