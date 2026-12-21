package dev.agentwechat.litetalk.miniprogram

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 内置小程序目录宿主单测：结构数据、匹配规则与启动上下文（对齐 iOS MiniProgramBuiltInCatalog）。
 */
class MiniProgramBuiltInsTest {
    @Test
    fun catalogKeepsThreeAppsWithUniqueIdentifiers() {
        val apps = MiniProgramBuiltIns.allApps
        assertEquals(3, apps.size)
        assertEquals(apps.size, apps.map { it.appId }.toSet().size)
        assertEquals(apps.size, apps.map { it.username }.toSet().size)
        assertEquals(apps.size, apps.map { it.sessionId }.toSet().size)
        assertEquals(
            listOf(
                MiniProgramBuiltIns.silentEarth,
                MiniProgramBuiltIns.howToLiveBetter,
                MiniProgramBuiltIns.offlineDemo,
            ),
            apps,
        )
        apps.forEach { app ->
            assertEquals(app.appId, app.id)
            assertTrue(app.appId.isNotEmpty())
            assertTrue(app.username.endsWith("@app"))
            assertTrue(app.pagePath.isNotEmpty())
            assertTrue(MiniProgramBuiltIns.isBuiltInSessionId(app.sessionId))
        }
    }

    @Test
    fun webBackedAppsUseDefaultPageAndNoQuery() {
        listOf(MiniProgramBuiltIns.silentEarth, MiniProgramBuiltIns.howToLiveBetter).forEach { app ->
            assertFalse(app.isDemo)
            assertEquals(MiniProgramBuiltIns.DEFAULT_PAGE_PATH, app.pagePath)
            assertTrue(app.query.isEmpty())
            assertNotNull(app.fallbackWebUrl)
            assertTrue(app.fallbackWebUrl!!.startsWith("https://"))
        }
        assertEquals(
            "https://octopus-os.si/experiments/silent-earth/",
            MiniProgramBuiltIns.silentEarth.fallbackWebUrl,
        )
        assertEquals(
            "https://eternity4719.github.io/HowToLiveBetter/",
            MiniProgramBuiltIns.howToLiveBetter.fallbackWebUrl,
        )
        assertEquals("wx_builtin_silent_earth", MiniProgramBuiltIns.silentEarth.appId)
        assertEquals("gh_builtin_silent_earth@app", MiniProgramBuiltIns.silentEarth.username)
        assertEquals("builtin_silent_earth", MiniProgramBuiltIns.silentEarth.sessionId)
        assertEquals("wx_builtin_howtolivebetter", MiniProgramBuiltIns.howToLiveBetter.appId)
        assertEquals("gh_builtin_howtolivebetter@app", MiniProgramBuiltIns.howToLiveBetter.username)
        assertEquals("builtin_howtolivebetter", MiniProgramBuiltIns.howToLiveBetter.sessionId)
    }

    @Test
    fun offlineDemoCarriesSettingsQueryAndNoWebUrl() {
        val demo = MiniProgramBuiltIns.offlineDemo
        assertTrue(demo.isDemo)
        assertNull(demo.fallbackWebUrl)
        assertEquals(MiniProgramBuiltIns.OFFLINE_DEMO_SESSION_ID, demo.sessionId)
        assertEquals("offline_demo", demo.sessionId)
        assertEquals("pages/index/index?from=settings", demo.pagePath)
        assertEquals(mapOf("from" to "settings"), demo.query)
        assertEquals("wx_litetalk_demo", demo.appId)
        assertEquals("gh_litetalk_demo@app", demo.username)
    }

    @Test
    fun isBuiltInSessionIdMatchesOfflineAndBuiltinPrefix() {
        assertTrue(MiniProgramBuiltIns.isBuiltInSessionId("offline_demo"))
        assertTrue(MiniProgramBuiltIns.isBuiltInSessionId("builtin_silent_earth"))
        assertTrue(MiniProgramBuiltIns.isBuiltInSessionId("builtin_"))
        assertFalse(MiniProgramBuiltIns.isBuiltInSessionId("builtin"))
        assertFalse(MiniProgramBuiltIns.isBuiltInSessionId(""))
        assertFalse(MiniProgramBuiltIns.isBuiltInSessionId("sess-123"))
        assertFalse(MiniProgramBuiltIns.isBuiltInSessionId("OFFLINE_DEMO"))
    }

    @Test
    fun appForLaunchMatchesAppIdThenUsernameThenDemoFlag() {
        assertSame(
            MiniProgramBuiltIns.silentEarth,
            MiniProgramBuiltIns.appForLaunch("wx_builtin_silent_earth", null, false),
        )
        assertSame(
            MiniProgramBuiltIns.howToLiveBetter,
            MiniProgramBuiltIns.appForLaunch("", "gh_builtin_howtolivebetter@app", false),
        )
        assertSame(
            MiniProgramBuiltIns.offlineDemo,
            MiniProgramBuiltIns.appForLaunch("wx_unknown", "gh_unknown@app", true),
        )
        assertSame(
            MiniProgramBuiltIns.offlineDemo,
            MiniProgramBuiltIns.appForLaunch("", "", true),
        )
        assertNull(MiniProgramBuiltIns.appForLaunch("wx_unknown", "gh_unknown@app", false))
        assertNull(MiniProgramBuiltIns.appForLaunch("", null, false))
        assertNull(MiniProgramBuiltIns.appForLaunch("", "", false))
        // appId 优先于 username。
        assertSame(
            MiniProgramBuiltIns.silentEarth,
            MiniProgramBuiltIns.appForLaunch(
                "wx_builtin_silent_earth",
                "gh_builtin_howtolivebetter@app",
                false,
            ),
        )
    }

    @Test
    fun appForSessionIdMatchesOnlyKnownSessions() {
        assertSame(MiniProgramBuiltIns.offlineDemo, MiniProgramBuiltIns.appForSessionId("offline_demo"))
        assertSame(
            MiniProgramBuiltIns.silentEarth,
            MiniProgramBuiltIns.appForSessionId("builtin_silent_earth"),
        )
        assertNull(MiniProgramBuiltIns.appForSessionId("builtin_unknown"))
        assertNull(MiniProgramBuiltIns.appForSessionId(""))
    }

    @Test
    fun makeLaunchContextForDemoCarriesQueryAndAccount() {
        val context = MiniProgramBuiltIns.makeLaunchContext(
            app = MiniProgramBuiltIns.offlineDemo,
            title = "内置跨平台演示小程序",
            subtitle = "WXML / WXSS / JSBridge 本地运行时测试",
            sourceDisplayName = MiniProgramBuiltIns.SOURCE_DISPLAY_NAME,
            accountUsername = "wxid_self",
        )
        assertEquals("wx_litetalk_demo", context.appId)
        assertEquals("gh_litetalk_demo@app", context.username)
        assertEquals(MiniProgramBuiltIns.DEMO_PAGE_PATH, context.pagePath)
        assertEquals(MiniProgramBuiltIns.DEMO_QUERY, context.query)
        assertEquals(MiniProgramScene.DISCOVERY_RECENT, context.scene)
        assertEquals(1, context.version)
        assertEquals(0, context.versionType)
        assertEquals("内置跨平台演示小程序", context.title)
        assertEquals("内置小程序", context.sourceDisplayName)
        assertEquals("WXML / WXSS / JSBridge 本地运行时测试", context.description)
        assertEquals("wxid_self", context.accountUsername)
        assertTrue(context.isBuiltInDemo)
        assertNull(context.webUrl)
        assertNull(context.openableWebUrl())
        assertEquals("内置跨平台演示小程序", context.displayTitle)

        val json = context.toJson()
        assertEquals("wx_litetalk_demo", json.getString("appId"))
        assertEquals("gh_litetalk_demo@app", json.getString("username"))
        assertEquals(MiniProgramBuiltIns.DEMO_PAGE_PATH, json.getString("pagePath"))
        assertEquals("settings", json.getJSONObject("query").getString("from"))
        assertEquals(MiniProgramScene.DISCOVERY_RECENT, json.getInt("scene"))
        assertEquals(1, json.getInt("version"))
        assertEquals(0, json.getInt("versionType"))
        assertTrue(json.getBoolean("isBuiltInDemo"))
        assertEquals("wxid_self", json.getString("accountUsername"))
        assertFalse(json.has("webUrl"))
        assertFalse(json.has("generation"))
        assertFalse(json.has("account"))
    }

    @Test
    fun makeLaunchContextForWebAppExposesOpenableUrl() {
        val context = MiniProgramBuiltIns.makeLaunchContext(
            app = MiniProgramBuiltIns.silentEarth,
            title = "静默地球 · Silent Earth",
            subtitle = "人类消失后五个前沿模型的 21 轮行为实验（中文完整版）",
            sourceDisplayName = MiniProgramBuiltIns.SOURCE_DISPLAY_NAME,
            accountUsername = null,
        )
        assertEquals(MiniProgramBuiltIns.SILENT_EARTH_WEB_URL, context.webUrl)
        assertEquals(MiniProgramBuiltIns.SILENT_EARTH_WEB_URL, context.openableWebUrl())
        assertEquals(MiniProgramBuiltIns.DEFAULT_PAGE_PATH, context.pagePath)
        assertTrue(context.query.isEmpty())
        assertNull(context.accountUsername)
        assertTrue(context.isBuiltInDemo)
        val json = context.toJson()
        assertEquals(MiniProgramBuiltIns.SILENT_EARTH_WEB_URL, json.getString("webUrl"))
        assertEquals(0, json.getJSONObject("query").length())
        assertFalse(json.has("accountUsername"))

        val restored = MiniProgramLaunchContext.fromJson(json)
        assertNotNull(restored)
        assertEquals(context.appId, restored!!.appId)
        assertEquals(context.username, restored.username)
        assertEquals(context.pagePath, restored.pagePath)
        assertEquals(context.query, restored.query)
        assertEquals(context.scene, restored.scene)
        assertEquals(context.version, restored.version)
        assertEquals(context.webUrl, restored.webUrl)
        assertEquals(context.title, restored.title)
        assertTrue(restored.isBuiltInDemo)
    }
}
