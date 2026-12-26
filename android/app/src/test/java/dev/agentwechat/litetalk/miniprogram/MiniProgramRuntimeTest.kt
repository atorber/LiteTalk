package dev.agentwechat.litetalk.miniprogram

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.json.JSONArray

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

    @Test
    fun storageCodecPreservesJsonTypesAndLegacyStrings() {
        val cases = listOf(
            "plain" to "plain",
            "" to "",
            "简体中文" to "简体中文",
            42 to 42,
            3.5 to 3.5,
            true to true,
            false to false,
            JSONObject().put("a", 1).put("b", "x") to JSONObject().put("a", 1).put("b", "x"),
            JSONArray().put(1).put("two") to JSONArray().put(1).put("two"),
        )
        for ((original, expected) in cases) {
            val encoded = MiniProgramStorageCodec.encodeValue(original)
            val decoded = MiniProgramStorageCodec.decodeStored(encoded)!!
            when (expected) {
                is JSONObject -> assertEquals(expected.toString(), (decoded.value as JSONObject).toString())
                is JSONArray -> assertEquals(expected.toString(), (decoded.value as JSONArray).toString())
                else -> assertEquals(expected, decoded.value)
            }
        }
        // Null survives as JSONObject.NULL rather than turning into the string "null".
        val nullDecoded = MiniProgramStorageCodec.decodeStored(MiniProgramStorageCodec.encodeValue(null))!!
        assertEquals(JSONObject.NULL, nullDecoded.value)
        // Legacy raw prefs strings stay readable as strings.
        assertEquals("legacy-value", MiniProgramStorageCodec.decodeStored("legacy-value")!!.value)
        assertNull(MiniProgramStorageCodec.decodeStored(null))
    }

    @Test
    fun bridgeBootstrapDefinesSynchronousSystemInfoAndStorageApis() {
        val js = MiniProgramRuntime.BRIDGE_BOOTSTRAP_JS
        listOf(
            "invokeSync",
            "getSystemInfoSync",
            "setStorageSync",
            "getStorageSync",
            "removeStorageSync",
            "clearStorageSync",
            "window.__xmMiniProgramBridgeInstalled",
        ).forEach { symbol ->
            assertTrue("BRIDGE_BOOTSTRAP_JS missing $symbol", js.contains(symbol))
        }
        assertTrue(js.contains("callWxSync('setStorageSync'"))
        assertTrue(js.contains("callWxSync('getStorageSync'"))
    }
}
