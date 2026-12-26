package dev.agentwechat.litetalk.miniprogram

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 本地离线资产路由、MIME 映射、路径穿越拦截、显式 fallbackWebUrl 策略、
 * 不支持能力降级载荷与导航栏配色/一次性回调单测。
 */
class MiniProgramLocalAssetsTest {

    @Test
    fun resolveRequestRoutesValidOfflineAssetsAndUtf8ChinesePaths() {
        val indexRoute = MiniProgramLocalAssetRouter.resolveRequest(
            scheme = "https",
            host = MiniProgramLocalAssetRouter.LOCAL_ASSET_HOST,
            rawPath = "/miniprogram/silent-earth/index.html",
            allowedSubdirectory = "silent-earth",
        )
        assertTrue(indexRoute is LocalAssetRouteResult.Resolved)
        indexRoute as LocalAssetRouteResult.Resolved
        assertEquals("miniprogram/silent-earth/index.html", indexRoute.assetPath)
        assertEquals("silent-earth", indexRoute.subdirectory)
        assertEquals("text/html", indexRoute.mimeType)
        assertEquals("UTF-8", indexRoute.encoding)

        // Trailing slash defaults to index.html (used by howtolivebetter href="./")
        val dirRoute = MiniProgramLocalAssetRouter.resolveRequest(
            scheme = "https",
            host = MiniProgramLocalAssetRouter.LOCAL_ASSET_HOST,
            rawPath = "/miniprogram/howtolivebetter/",
            allowedSubdirectory = "howtolivebetter",
        ) as LocalAssetRouteResult.Resolved
        assertEquals("miniprogram/howtolivebetter/index.html", dirRoute.assetPath)

        // __boot__.html alias maps to index.html
        val bootRoute = MiniProgramLocalAssetRouter.resolveRequest(
            scheme = "https",
            host = MiniProgramLocalAssetRouter.LOCAL_ASSET_HOST,
            rawPath = "/miniprogram/howtolivebetter/__boot__.html?from=test#sec1",
            allowedSubdirectory = "howtolivebetter",
        ) as LocalAssetRouteResult.Resolved
        assertEquals("miniprogram/howtolivebetter/index.html", bootRoute.assetPath)

        // Percent-encoded UTF-8 Chinese markdown path
        val mdRoute = MiniProgramLocalAssetRouter.resolveRequest(
            scheme = "https",
            host = MiniProgramLocalAssetRouter.LOCAL_ASSET_HOST,
            rawPath = "/miniprogram/howtolivebetter/book/01-%E4%B8%8D%E8%A6%81%E6%97%A9%E6%AD%BB.md",
            allowedSubdirectory = "howtolivebetter",
        ) as LocalAssetRouteResult.Resolved
        assertEquals("miniprogram/howtolivebetter/book/01-不要早死.md", mdRoute.assetPath)
        assertEquals("text/markdown", mdRoute.mimeType)
        assertEquals("UTF-8", mdRoute.encoding)
    }

    @Test
    fun resolveRequestIgnoresUnrelatedHosts() {
        val external = MiniProgramLocalAssetRouter.resolveRequest(
            scheme = "https",
            host = "octopus-os.si",
            rawPath = "/experiments/silent-earth/",
        )
        assertEquals(LocalAssetRouteResult.NotIntercepted, external)

        val runtimeHost = MiniProgramLocalAssetRouter.resolveRequest(
            scheme = "https",
            host = MiniProgramRuntime.VIRTUAL_HOST,
            rawPath = "/__boot__.html",
        )
        assertEquals(LocalAssetRouteResult.NotIntercepted, runtimeHost)
    }

    @Test
    fun resolveRequestRejectsPathTraversalCrossBundleAndUnsafeInputs() {
        val rejectedCases = listOf(
            Triple("http", MiniProgramLocalAssetRouter.LOCAL_ASSET_HOST, "/miniprogram/silent-earth/index.html"),
            Triple("https", MiniProgramLocalAssetRouter.LOCAL_ASSET_HOST, "/miniprogram/silent-earth/../howtolivebetter/index.html"),
            Triple("https", MiniProgramLocalAssetRouter.LOCAL_ASSET_HOST, "/miniprogram/silent-earth/%2e%2e/howtolivebetter/index.html"),
            Triple("https", MiniProgramLocalAssetRouter.LOCAL_ASSET_HOST, "/miniprogram/silent-earth/%2E%2E/secret.txt"),
            Triple("https", MiniProgramLocalAssetRouter.LOCAL_ASSET_HOST, "/miniprogram/silent-earth/./index.html"),
            Triple("https", MiniProgramLocalAssetRouter.LOCAL_ASSET_HOST, "/miniprogram/silent-earth/a\\b.html"),
            Triple("https", MiniProgramLocalAssetRouter.LOCAL_ASSET_HOST, "/miniprogram/silent-earth/a%5cb.html"),
            Triple("https", MiniProgramLocalAssetRouter.LOCAL_ASSET_HOST, "/miniprogram/silent-earth/index.html%00.png"),
            Triple("https", MiniProgramLocalAssetRouter.LOCAL_ASSET_HOST, "/miniprogram/silent-earth/%ZZ"),
            Triple("https", MiniProgramLocalAssetRouter.LOCAL_ASSET_HOST, "/other/silent-earth/index.html"),
            Triple("https", MiniProgramLocalAssetRouter.LOCAL_ASSET_HOST, "/miniprogram/"),
            Triple("https", MiniProgramLocalAssetRouter.LOCAL_ASSET_HOST, "/miniprogram/silent-earth//index.html"),
        )
        rejectedCases.forEach { (scheme, host, path) ->
            val result = MiniProgramLocalAssetRouter.resolveRequest(
                scheme = scheme,
                host = host,
                rawPath = path,
                allowedSubdirectory = "silent-earth",
            )
            assertTrue("Expected Rejected for $scheme://$host$path, got $result", result is LocalAssetRouteResult.Rejected)
        }

        // Cross-bundle access blocked when allowedSubdirectory is locked to silent-earth
        val crossBundle = MiniProgramLocalAssetRouter.resolveRequest(
            scheme = "https",
            host = MiniProgramLocalAssetRouter.LOCAL_ASSET_HOST,
            rawPath = "/miniprogram/howtolivebetter/index.html",
            allowedSubdirectory = "silent-earth",
        )
        assertTrue(crossBundle is LocalAssetRouteResult.Rejected)

        // Runtime (non-bundled) mini-programs must not read bundled offline assets at all.
        val runtimeAccess = MiniProgramLocalAssetRouter.resolveRequest(
            scheme = "https",
            host = MiniProgramLocalAssetRouter.LOCAL_ASSET_HOST,
            rawPath = "/miniprogram/silent-earth/index.html",
            allowedSubdirectory = null,
            allowAnySubdirectory = false,
        )
        assertTrue(runtimeAccess is LocalAssetRouteResult.Rejected)
    }

    @Test
    fun percentDecodingRejectsInvalidUtf8InsteadOfReplacingWithReplacementChar() {
        listOf(
            "/miniprogram/silent-earth/%FF",
            "/miniprogram/silent-earth/%C3%28",
            "/miniprogram/silent-earth/%E4%B8",
            "/miniprogram/silent-earth/%80",
        ).forEach { path ->
            val result = MiniProgramLocalAssetRouter.resolveRequest(
                scheme = "https",
                host = MiniProgramLocalAssetRouter.LOCAL_ASSET_HOST,
                rawPath = path,
                allowedSubdirectory = "silent-earth",
            )
            assertTrue("Expected Rejected for $path, got $result", result is LocalAssetRouteResult.Rejected)
        }
    }

    @Test
    fun mimeTypesCoverWebModulesStylesDataFontsAndImages() {
        assertEquals("text/html" to "UTF-8", MiniProgramLocalAssetRouter.mimeTypeAndEncoding("index.html"))
        assertEquals("application/javascript" to "UTF-8", MiniProgramLocalAssetRouter.mimeTypeAndEncoding("app.mjs"))
        assertEquals("application/javascript" to "UTF-8", MiniProgramLocalAssetRouter.mimeTypeAndEncoding("bundle.js?v=2"))
        assertEquals("text/css" to "UTF-8", MiniProgramLocalAssetRouter.mimeTypeAndEncoding("styles.css"))
        assertEquals("application/json" to "UTF-8", MiniProgramLocalAssetRouter.mimeTypeAndEncoding("updates.json"))
        assertEquals("text/markdown" to "UTF-8", MiniProgramLocalAssetRouter.mimeTypeAndEncoding("README.md"))
        assertEquals("image/svg+xml" to "UTF-8", MiniProgramLocalAssetRouter.mimeTypeAndEncoding("silent-earth.svg"))
        assertEquals("image/webp" to null, MiniProgramLocalAssetRouter.mimeTypeAndEncoding("ads/mcyyy-side.webp"))
        assertEquals("image/png" to null, MiniProgramLocalAssetRouter.mimeTypeAndEncoding("ads/wechat-reward.png"))
        assertEquals("font/woff2" to null, MiniProgramLocalAssetRouter.mimeTypeAndEncoding("fonts/inter.woff2"))
        assertEquals("application/wasm" to null, MiniProgramLocalAssetRouter.mimeTypeAndEncoding("engine.wasm"))
        assertEquals("application/octet-stream" to null, MiniProgramLocalAssetRouter.mimeTypeAndEncoding("blob.unknown"))
    }

    @Test
    fun launchPolicyPrefersLocalBundleAndKeepsFallbackWebUrlExplicitOnly() {
        val local = MiniProgramBuiltInLaunchPolicy.resolve(
            appId = MiniProgramBuiltIns.silentEarth.appId,
            username = MiniProgramBuiltIns.silentEarth.username,
            isBuiltInDemo = true,
            fallbackWebUrl = MiniProgramBuiltIns.SILENT_EARTH_WEB_URL,
            assetExists = { it == "miniprogram/silent-earth/index.html" },
        )
        assertTrue(local is MiniProgramLaunchStrategy.LocalOfflineBundle)
        local as MiniProgramLaunchStrategy.LocalOfflineBundle
        assertEquals("https://appassets.androidplatform.net/miniprogram/silent-earth/index.html", local.entryUrl)
        assertEquals(MiniProgramBuiltIns.SILENT_EARTH_WEB_URL, local.explicitFallbackWebUrl)

        // Legacy demo aliases also route to offline bundle
        val legacyAlias = MiniProgramBuiltInLaunchPolicy.resolve(
            appId = "wx_demo_better_life",
            username = "gh_demo_better_life@app",
            isBuiltInDemo = true,
            fallbackWebUrl = null,
            assetExists = { it == "miniprogram/howtolivebetter/index.html" },
        )
        assertTrue(legacyAlias is MiniProgramLaunchStrategy.LocalOfflineBundle)
        assertEquals(
            "https://appassets.androidplatform.net/miniprogram/howtolivebetter/index.html",
            (legacyAlias as MiniProgramLaunchStrategy.LocalOfflineBundle).entryUrl,
        )

        // Missing local bundle does NOT silently load remote URL; returns explicit error + fallback URL
        val missing = MiniProgramBuiltInLaunchPolicy.resolve(
            appId = MiniProgramBuiltIns.howToLiveBetter.appId,
            username = null,
            isBuiltInDemo = false,
            fallbackWebUrl = null,
            assetExists = { false },
        )
        assertTrue(missing is MiniProgramLaunchStrategy.MissingLocalBundle)
        missing as MiniProgramLaunchStrategy.MissingLocalBundle
        assertEquals("miniprogram/howtolivebetter/index.html", missing.expectedAssetPath)
        assertEquals(MiniProgramBuiltIns.HOW_TO_LIVE_BETTER_WEB_URL, missing.explicitFallbackWebUrl)
        assertTrue(missing.userMessage.contains("离线资源"))

        // Offline demo (Rust runtime) and external app use RuntimeLaunch
        val demo = MiniProgramBuiltInLaunchPolicy.resolve(
            appId = MiniProgramBuiltIns.offlineDemo.appId,
            username = null,
            isBuiltInDemo = true,
            fallbackWebUrl = null,
            assetExists = { true },
        )
        assertTrue(demo is MiniProgramLaunchStrategy.RuntimeLaunch)
        assertNull((demo as MiniProgramLaunchStrategy.RuntimeLaunch).explicitFallbackWebUrl)
    }

    @Test
    fun unsupportedCapabilitiesReturnStructuredDegradationPayloads() {
        val webgl = MiniProgramUnsupportedCapabilities.match("createWebGLContext")
        assertEquals(MiniProgramUnsupportedCapability.MINIGAME_WEBGL, webgl)

        val webglCanvas = MiniProgramUnsupportedCapabilities.match(
            "createCanvas",
            JSONObject().put("type", "webgl2"),
        )
        assertEquals(MiniProgramUnsupportedCapability.MINIGAME_WEBGL, webglCanvas)
        assertNull(MiniProgramUnsupportedCapabilities.match("createCanvas", JSONObject().put("type", "2d")))

        assertEquals(
            MiniProgramUnsupportedCapability.RTMP_LIVE_PUSHER,
            MiniProgramUnsupportedCapabilities.match("createLivePusherContext"),
        )
        assertEquals(
            MiniProgramUnsupportedCapability.RTMP_LIVE_PUSHER,
            MiniProgramUnsupportedCapabilities.match("livePusher.start"),
        )
        assertEquals(
            MiniProgramUnsupportedCapability.NATIVE_MAP_OVERLAY,
            MiniProgramUnsupportedCapabilities.match("createMapContext"),
        )
        assertEquals(
            MiniProgramUnsupportedCapability.NATIVE_MAP_OVERLAY,
            MiniProgramUnsupportedCapabilities.match("map.moveToLocation"),
        )
        assertEquals(
            MiniProgramUnsupportedCapability.CLOUD_DB_WATCH,
            MiniProgramUnsupportedCapabilities.match("cloud.database.watch"),
        )
        assertEquals(
            MiniProgramUnsupportedCapability.CLOUD_DB_WATCH,
            MiniProgramUnsupportedCapabilities.match("watch"),
        )

        MiniProgramUnsupportedCapability.entries.forEach { cap ->
            val payload = MiniProgramUnsupportedCapabilities.buildErrorPayload("testMethod", cap)
            assertTrue(payload.getBoolean("unsupported"))
            assertEquals(cap.code, payload.getString("capability"))
            assertEquals(cap.errCode, payload.getInt("errCode"))
            assertTrue(payload.getString("error").contains("testMethod:fail"))
            assertTrue(payload.getString("errMsg").contains(cap.code))
            assertTrue(payload.getString("reason").isNotBlank())
        }
    }

    @Test
    fun cloudAdapterReturnsExplicitWatchDegradationPayload() = runBlocking {
        val cloud = MiniProgramWeChatCloud(
            appId = "wx_test",
            sessionId = "sess_1",
            invokeOperateWxData = { error("watch must not invoke network") },
        )
        val resp = cloud.handleMethod("cloud.database.watch", JSONObject().put("collection", "todos"))
        assertTrue(resp.getBoolean("unsupported"))
        assertEquals(MiniProgramUnsupportedCapability.CLOUD_DB_WATCH.code, resp.getString("capability"))
        assertEquals(MiniProgramUnsupportedCapability.CLOUD_DB_WATCH.errCode, resp.getInt("errCode"))
        assertTrue(resp.getString("errMsg").contains("watch"))
    }

    @Test
    fun navigationStyleAndOneShotCallbackBehaveDeterministically() {
        val darkNav = MiniProgramHostUiRules.resolveNavigationBarStyle(
            backgroundHex = "#000000",
            frontColorHex = null,
            fallbackLightForeground = false,
        )
        assertNotNull(darkNav.backgroundArgb)
        assertTrue(darkNav.lightForeground)

        val lightNav = MiniProgramHostUiRules.resolveNavigationBarStyle(
            backgroundHex = "#ffffff",
            frontColorHex = "#000000",
            fallbackLightForeground = true,
        )
        assertFalse(lightNav.lightForeground)

        assertEquals(500L, MiniProgramHostUiRules.normalizeToastDurationMs(100L))
        assertEquals(1500L, MiniProgramHostUiRules.normalizeToastDurationMs(null))
        assertEquals(10_000L, MiniProgramHostUiRules.normalizeToastDurationMs(60_000L))

        val delivered = mutableListOf<Pair<String, String>>()
        val cb = MiniProgramOneShotCallback("cb_1") { id, json ->
            delivered.add(id to json.optString("errMsg"))
        }
        assertTrue(cb.complete(JSONObject().put("errMsg", "showModal:ok")))
        assertFalse(cb.complete(JSONObject().put("errMsg", "duplicate")))
        assertTrue(cb.isDelivered)
        assertEquals(listOf("cb_1" to "showModal:ok"), delivered)
    }
}
