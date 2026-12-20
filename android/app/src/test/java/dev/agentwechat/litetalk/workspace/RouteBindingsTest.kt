package dev.agentwechat.litetalk.workspace

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** 本机授权记录编解码的宿主单测（RouteBindings 是纯函数，不需要 Android Context）。 */
class RouteBindingsTest {
    private fun profile(account: String, extra: String = ""): ByteArray =
        ("{\"account\":\"$account\"$extra}").toByteArray(Charsets.UTF_8)

    @Test
    fun keyIsLowercased() {
        assertEquals("account.wxid_abc", RouteBindings.key("WXID_ABC"))
    }

    @Test
    fun encodeThenDecodeRoundTrips() {
        val paired = profile("wxid_abc")
        val value = RouteBindings.encode("wxid_abc", RouteBindings.encodeProfile(paired))
        val decoded = RouteBindings.decode(RouteBindings.key("wxid_abc"), value)
        assertNotNull(decoded)
        assertEquals("wxid_abc", decoded!!.account)
        assertArrayEquals(paired, decoded.pairedProfile)
        assertArrayEquals(paired, decoded.routeProfile)
    }

    @Test
    fun decodeRejectsInconsistentBindings() {
        val good = RouteBindings.encode("wxid_abc", RouteBindings.encodeProfile(profile("wxid_abc")))
        val key = RouteBindings.key("wxid_abc")
        assertNull(RouteBindings.decode("account.other", good))
        assertNull(RouteBindings.decode(key, JSONObject(good).put("accepted", false).toString()))
        assertNull(RouteBindings.decode(key, JSONObject(good).put("version", 2).toString()))
        assertNull(RouteBindings.decode(key, JSONObject(good).put("account", "wxid_other").toString()))
        assertNull(
            RouteBindings.decode(key, RouteBindings.encode("wxid_abc", RouteBindings.encodeProfile(profile("wxid_other")))),
        )
        assertNull(RouteBindings.decode(key, "not json"))
        assertNull(RouteBindings.decode(key, JSONObject(good).put("routeProfile", "!!!").toString()))
    }

    @Test
    fun withRouteKeepsPairedBytesAndStoresFreshRoute() {
        val paired = profile("wxid_abc")
        val value = RouteBindings.encode("wxid_abc", RouteBindings.encodeProfile(paired))
        val fresh = profile("wxid_abc", ",\"host\":\"1.2.3.4\"")
        val updated = RouteBindings.withRoute(value, fresh)
        assertNotNull(updated)
        val decoded = RouteBindings.decode(RouteBindings.key("wxid_abc"), updated!!)
        assertNotNull(decoded)
        assertArrayEquals(paired, decoded!!.pairedProfile)
        assertArrayEquals(fresh, decoded.routeProfile)
    }

    @Test
    fun withRouteRejectsForeignOrOversizedRoutes() {
        val value = RouteBindings.encode("wxid_abc", RouteBindings.encodeProfile(profile("wxid_abc")))
        assertNull(RouteBindings.withRoute(value, profile("wxid_other")))
        assertNull(RouteBindings.withRoute(value, ByteArray(0)))
        assertNull(RouteBindings.withRoute(value, ByteArray(RouteBindings.MAX_PROFILE_BYTES + 1)))
        assertNull(RouteBindings.withRoute("not json", profile("wxid_abc")))
    }

    @Test
    fun decodeProfileEnforcesSizeAndEncoding() {
        assertNull(RouteBindings.decodeProfile(""))
        assertNull(RouteBindings.decodeProfile("!!!"))
        assertNull(RouteBindings.decodeProfile(RouteBindings.encodeProfile(ByteArray(RouteBindings.MAX_PROFILE_BYTES + 1))))
        assertArrayEquals(
            byteArrayOf(1, 2, 3),
            RouteBindings.decodeProfile(RouteBindings.encodeProfile(byteArrayOf(1, 2, 3))),
        )
    }

    @Test
    fun accountOfReadsProfileAccount() {
        assertEquals("wxid_abc", RouteBindings.accountOf(profile("wxid_abc")))
        assertNull(RouteBindings.accountOf("{}".toByteArray(Charsets.UTF_8)))
        assertNull(RouteBindings.accountOf(byteArrayOf(1, 2, 3)))
    }
}