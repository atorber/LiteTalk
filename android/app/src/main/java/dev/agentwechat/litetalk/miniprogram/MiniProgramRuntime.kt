package dev.agentwechat.litetalk.miniprogram

import android.content.Context
import android.util.Base64
import org.json.JSONObject
import java.io.File

internal data class MiniProgramLaunchParams(
    val appId: String,
    val username: String? = null,
    val pagePath: String? = null,
    val title: String? = null,
    val sourceDisplayName: String? = null,
    val description: String? = null,
    val iconUrl: String? = null,
    val webUrl: String? = null,
    val scene: Int = 1001,
    val chatPeerId: String? = null,
    val isBuiltInDemo: Boolean = false,
    val referrerAppId: String? = null,
    val referrerExtraData: String? = null,
) {
    fun toLaunchJson(accountUsername: String?, accountDisplayName: String?): JSONObject =
        JSONObject().apply {
            put("appId", appId)
            if (!username.isNullOrBlank()) put("username", username)
            if (!pagePath.isNullOrBlank()) put("pagePath", pagePath)
            if (!title.isNullOrBlank()) put("title", title)
            if (!sourceDisplayName.isNullOrBlank()) put("sourceDisplayName", sourceDisplayName)
            if (!description.isNullOrBlank()) put("description", description)
            if (!iconUrl.isNullOrBlank()) put("iconUrl", iconUrl)
            if (!webUrl.isNullOrBlank()) put("webUrl", webUrl)
            put("scene", scene)
            if (!chatPeerId.isNullOrBlank()) put("chatPeerId", chatPeerId)
            if (!accountUsername.isNullOrBlank()) put("accountUsername", accountUsername)
            if (!accountDisplayName.isNullOrBlank()) put("accountDisplayName", accountDisplayName)
            if (isBuiltInDemo) put("isBuiltInDemo", true)
            if (!referrerAppId.isNullOrBlank()) {
                val refObj = JSONObject().put("appId", referrerAppId)
                if (!referrerExtraData.isNullOrBlank()) {
                    runCatching { JSONObject(referrerExtraData) }.getOrNull()?.let { refObj.put("extraData", it) }
                }
                put("referrerInfo", refObj)
            }
        }
}

internal data class MiniProgramDirectoryItem(
    val appId: String,
    val username: String,
    val nickname: String,
    val description: String,
    val iconUrl: String,
    val isDemo: Boolean = false,
)

internal data class MiniProgramLaunchedSession(
    val sessionId: String,
    val appId: String,
    val title: String,
    val entryPath: String,
    val version: Int,
)

internal data class MiniProgramAssetPayload(
    val mimeType: String,
    val encoding: String,
    val bytes: ByteArray,
)

internal object MiniProgramRuntime {
    const val VIRTUAL_HOST = "miniprogram.local"
    const val VIRTUAL_ORIGIN = "https://$VIRTUAL_HOST"

    /** Matches iOS `MiniProgramDualRuntimeCoordinator` (Build 145) fallback for `weappGetPhoneNumber`. */
    const val OPEN_BUSINESS_VIEW_NATIVE_PHONE_FALLBACK_JSON =
        """{"errMsg":"openBusinessView:fail fallback to nativeGetPhone"}"""

    fun shouldFallbackOpenBusinessViewToNativePhone(businessType: String): Boolean =
        businessType == "weappGetPhoneNumber"

    val builtInDemos: List<MiniProgramDirectoryItem> = listOf(
        MiniProgramDirectoryItem(
            appId = "wx_demo_quiet_earth",
            username = "gh_demo_quiet_earth@app",
            nickname = "寂静地球",
            description = "内置示例小程序 · 验证 WXML/WXSS 运行时与本地资源拦截",
            iconUrl = "",
            isDemo = true,
        ),
        MiniProgramDirectoryItem(
            appId = "wx_demo_better_life",
            username = "gh_demo_better_life@app",
            nickname = "更好生活指南",
            description = "内置示例小程序 · 验证页面路由、本地存储与原生桥接",
            iconUrl = "",
            isDemo = true,
        ),
    )

    fun cacheDirPath(context: Context): String {
        val dir = File(context.cacheDir, "miniprogram_wxapkg")
        if (!dir.exists()) dir.mkdirs()
        return dir.absolutePath
    }

    fun parseLaunchedSession(reply: JSONObject, fallbackTitle: String): MiniProgramLaunchedSession? {
        val mp = reply.optJSONObject("miniProgram")
            ?: reply.optJSONObject("miniprogram")
            ?: reply.optJSONObject("session")
            ?: reply
        val sessionId = mp.optString("sessionId").ifBlank { mp.optString("session_id") }
        if (sessionId.isBlank()) return null
        val appId = mp.optString("appId").ifBlank { mp.optString("app_id") }
        val title = mp.optString("title")
            .ifBlank { mp.optString("nickname") }
            .ifBlank { fallbackTitle.ifBlank { appId } }
        val entryPath = mp.optString("bootPath")
            .ifBlank { mp.optString("boot_path") }
            .ifBlank { "/__boot__.html" }
        val version = mp.optInt("version", 0)
        return MiniProgramLaunchedSession(
            sessionId = sessionId,
            appId = appId,
            title = title,
            entryPath = if (entryPath.startsWith("/")) entryPath else "/$entryPath",
            version = version,
        )
    }

    fun parseAssetReply(reply: JSONObject, path: String): MiniProgramAssetPayload? {
        val asset = reply.optJSONObject("asset")
            ?: reply.optJSONObject("miniProgramAsset")
            ?: reply
        val bodyBase64 = asset.optString("bodyBase64")
            .ifBlank { asset.optString("body_base64") }
            .ifBlank { asset.optString("contentBase64") }
            .ifBlank { asset.optString("data") }
        val bodyText = asset.optString("body")
            .ifBlank { asset.optString("text") }
            .ifBlank { asset.optString("html") }

        val bytes = when {
            bodyBase64.isNotBlank() -> runCatching {
                Base64.decode(bodyBase64, Base64.DEFAULT)
            }.getOrNull()
            bodyText.isNotEmpty() -> bodyText.toByteArray(Charsets.UTF_8)
            else -> null
        } ?: return null

        val rawMime = asset.optString("mimeType")
            .ifBlank { asset.optString("contentType") }
            .ifBlank { asset.optString("mime_type") }
            .ifBlank { guessMimeType(path) }
        val mime = rawMime.substringBefore(';').trim().ifBlank { "application/octet-stream" }
        val encoding = if (mime.startsWith("text/") || mime.contains("javascript") || mime.contains("json")) {
            "UTF-8"
        } else {
            ""
        }
        return MiniProgramAssetPayload(mimeType = mime, encoding = encoding, bytes = bytes)
    }

    fun parseUsageList(reply: JSONObject): List<MiniProgramDirectoryItem> {
        val items = reply.optJSONArray("items")
            ?: reply.optJSONObject("usageList")?.optJSONArray("items")
            ?: reply.optJSONArray("records")
            ?: return emptyList()
        return buildList {
            for (i in 0 until items.length()) {
                val obj = items.optJSONObject(i) ?: continue
                val appId = obj.optString("appId").ifBlank { obj.optString("app_id") }
                val username = obj.optString("username")
                if (appId.isBlank() && username.isBlank()) continue
                add(
                    MiniProgramDirectoryItem(
                        appId = appId,
                        username = username,
                        nickname = obj.optString("nickname")
                            .ifBlank { obj.optString("title") }
                            .ifBlank { appId.ifBlank { username } },
                        description = obj.optString("signature")
                            .ifBlank { obj.optString("description") },
                        iconUrl = obj.optString("iconUrl")
                            .ifBlank { obj.optString("brandIconUrl") },
                    ),
                )
            }
        }
    }

    fun parseAttrLookup(reply: JSONObject): MiniProgramDirectoryItem? {
        val obj = reply.optJSONObject("attr")
            ?: reply.optJSONObject("miniProgramAttr")
            ?: reply.optJSONObject("item")
            ?: reply.optJSONObject("data")
            ?: reply
        val appId = obj.optString("appId").ifBlank { obj.optString("app_id") }
        val username = obj.optString("username")
        if (appId.isBlank() && username.isBlank()) return null
        return MiniProgramDirectoryItem(
            appId = appId,
            username = username,
            nickname = obj.optString("nickname")
                .ifBlank { obj.optString("title") }
                .ifBlank { appId.ifBlank { username } },
            description = obj.optString("signature").ifBlank { obj.optString("description") },
            iconUrl = obj.optString("iconUrl").ifBlank { obj.optString("brandIconUrl") },
        )
    }

    fun parseAttrBatch(reply: JSONObject): Map<String, MiniProgramDirectoryItem> {
        val arr = reply.optJSONArray("items")
            ?: reply.optJSONArray("attrs")
            ?: reply.optJSONObject("data")?.optJSONArray("items")
            ?: return emptyMap()
        val out = LinkedHashMap<String, MiniProgramDirectoryItem>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val parsed = parseAttrLookup(obj) ?: continue
            if (parsed.appId.isNotBlank()) out[parsed.appId] = parsed
            if (parsed.username.isNotBlank()) out[parsed.username] = parsed
        }
        return out
    }

    fun guessMimeType(path: String): String {
        val lower = path.substringBefore('?').lowercase()
        return when {
            lower.endsWith(".html") || lower.endsWith(".htm") -> "text/html"
            lower.endsWith(".js") || lower.endsWith(".mjs") -> "application/javascript"
            lower.endsWith(".css") || lower.endsWith(".wxss") -> "text/css"
            lower.endsWith(".json") -> "application/json"
            lower.endsWith(".svg") -> "image/svg+xml"
            lower.endsWith(".png") -> "image/png"
            lower.endsWith(".jpg") || lower.endsWith(".jpeg") -> "image/jpeg"
            lower.endsWith(".webp") -> "image/webp"
            lower.endsWith(".gif") -> "image/gif"
            lower.endsWith(".wasm") -> "application/wasm"
            lower.endsWith(".woff2") -> "font/woff2"
            else -> "application/octet-stream"
        }
    }

    /**
     * Injected before MiniProgram scripts execute so `window.__xmNativeBridge`
     * routes `wx.*` API invocations back to Kotlin (native JSAPI + page stack) -> Rust `miniprogram_bridge`.
     */
    const val BRIDGE_BOOTSTRAP_JS: String = """
        (function() {
            if (window.__xmMiniProgramBridgeInstalled) return;
            window.__xmMiniProgramBridgeInstalled = true;
            var pending = {};
            var seq = 1;
            window.__xmBridgeResolve = function(id, payloadJson) {
                var cb = pending[id];
                if (!cb) return;
                delete pending[id];
                try {
                    var parsed = JSON.parse(payloadJson || '{}');
                    if (parsed && parsed.error) {
                        cb.reject(parsed.error);
                    } else {
                        cb.resolve(parsed);
                    }
                } catch (e) {
                    cb.resolve({ raw: payloadJson });
                }
            };
            window.__xmInvokeBridge = function(method, params) {
                return new Promise(function(resolve, reject) {
                    var id = 'mpcb_' + (seq++);
                    pending[id] = { resolve: resolve, reject: reject };
                    try {
                        AndroidMiniProgramBridge.invoke(id, String(method || ''), JSON.stringify(params || {}));
                    } catch (err) {
                        delete pending[id];
                        reject(String(err));
                    }
                });
            };
            window.__xmOnRouteChange = function(route, depth) {
                try {
                    window.dispatchEvent(new CustomEvent('xm:route', { detail: { route: route, depth: depth } }));
                } catch (e) {}
            };
        })();
    """
}
