package dev.agentwechat.litetalk.miniprogram

import android.content.Context
import android.util.Base64
import org.json.JSONObject
import org.json.JSONArray
import java.io.File

/**
 * Preserves WeChat storage JSON value types (string / number / boolean /
 * object / array / null) across SharedPreferences strings. Legacy raw strings
 * written before this codec remain readable as strings.
 */
internal data class MiniProgramStoredValue(val value: Any?)

internal object MiniProgramStorageCodec {
    private const val PREFIX = "xmjson1:"

    fun encodeValue(data: Any?): String {
        val (type, value) = when (data) {
            null, JSONObject.NULL -> "null" to JSONObject.NULL
            is JSONObject -> "object" to data
            is JSONArray -> "array" to data
            is Boolean -> "boolean" to data
            is Number -> "number" to data
            is String -> "string" to data
            else -> "string" to data.toString()
        }
        return PREFIX + JSONObject().put("type", type).put("value", value).toString()
    }

    fun decodeStored(stored: String?): MiniProgramStoredValue? {
        if (stored == null) return null
        if (!stored.startsWith(PREFIX)) return MiniProgramStoredValue(stored)
        val envelope = runCatching { JSONObject(stored.removePrefix(PREFIX)) }.getOrNull() ?: return null
        return when (val type = envelope.optString("type")) {
            "null" -> MiniProgramStoredValue(JSONObject.NULL)
            "string" -> MiniProgramStoredValue(envelope.optString("value"))
            "boolean" -> MiniProgramStoredValue(envelope.optBoolean("value"))
            "number" -> {
                val raw = envelope.opt("value")
                val number: Number = when (raw) {
                    is Int, is Long, is Double, is Float -> raw as Number
                    is java.math.BigDecimal -> {
                        if (raw.scale() <= 0) raw.longValueExactOrFallback() else raw.toDouble()
                    }
                    is Number -> raw.toDouble()
                    else -> 0
                }
                MiniProgramStoredValue(number)
            }
            "object" -> MiniProgramStoredValue(envelope.optJSONObject("value") ?: JSONObject())
            "array" -> MiniProgramStoredValue(envelope.optJSONArray("value") ?: JSONArray())
            else -> if (type.isEmpty()) null else MiniProgramStoredValue(stored)
        }
    }

    private fun java.math.BigDecimal.longValueExactOrFallback(): Number = runCatching {
        val long = longValueExact()
        if (long in Int.MIN_VALUE..Int.MAX_VALUE) long.toInt() else long
    }.getOrElse { toDouble() }
}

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
                val ref = JSONObject().put("appId", referrerAppId.trim())
                val rawExtra = referrerExtraData?.trim()
                if (!rawExtra.isNullOrEmpty()) {
                    val parsed = runCatching { JSONObject(rawExtra) }.getOrNull()
                    if (parsed != null) ref.put("extraData", parsed)
                    else ref.put("extraData", rawExtra)
                }
                put("referrerInfo", ref)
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
    val fallbackWebUrl: String? = null,
)

internal data class MiniProgramLaunchedSession(
    val sessionId: String,
    val appId: String,
    val title: String,
    val entryPath: String,
    val version: Int,
    /** 非空时表示加载 APK 内 `assets/miniprogram/<subdir>/` 的本地离线资产。 */
    val localBundleSubdirectory: String? = null,
    /** 本地离线资产入口完整 URL（https://appassets.androidplatform.net/miniprogram/...）。 */
    val localEntryUrl: String? = null,
    /** 显式网页版地址（绝不静默跳转）。 */
    val explicitFallbackWebUrl: String? = null,
)

internal data class MiniProgramAssetPayload(
    val mimeType: String,
    val encoding: String,
    val bytes: ByteArray,
)

internal object MiniProgramRuntime {
    const val VIRTUAL_HOST = "miniprogram.local"
    const val VIRTUAL_ORIGIN = "https://$VIRTUAL_HOST"

    const val OPEN_BUSINESS_VIEW_NATIVE_PHONE_FALLBACK_JSON: String =
        """{"errMsg":"openBusinessView:fail fallback to nativeGetPhone"}"""

    fun shouldFallbackOpenBusinessViewToNativePhone(businessType: String?): Boolean =
        businessType?.trim() == "weappGetPhoneNumber"

    val builtInDemos: List<MiniProgramDirectoryItem> = listOf(
        MiniProgramDirectoryItem(
            appId = MiniProgramBuiltIns.silentEarth.appId,
            username = MiniProgramBuiltIns.silentEarth.username,
            nickname = "寂静地球 · Silent Earth",
            description = "离线内置小程序 · 人类消失后五个前沿模型的 21 轮行为实验（中文完整版）",
            iconUrl = "",
            isDemo = true,
            fallbackWebUrl = MiniProgramBuiltIns.silentEarth.fallbackWebUrl,
        ),
        MiniProgramDirectoryItem(
            appId = MiniProgramBuiltIns.howToLiveBetter.appId,
            username = MiniProgramBuiltIns.howToLiveBetter.username,
            nickname = "更好生活指南 · HowToLiveBetter",
            description = "离线内置小程序 · 35 节 785 条循证决策指南 · 多维度检索与生活自查",
            iconUrl = "",
            isDemo = true,
            fallbackWebUrl = MiniProgramBuiltIns.howToLiveBetter.fallbackWebUrl,
        ),
        MiniProgramDirectoryItem(
            appId = MiniProgramBuiltIns.offlineDemo.appId,
            username = MiniProgramBuiltIns.offlineDemo.username,
            nickname = "内置跨平台演示小程序",
            description = "WXML / WXSS / JSBridge 本地运行时测试",
            iconUrl = "",
            isDemo = true,
            fallbackWebUrl = null,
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
        val encoding = if (mime.startsWith("text/") || mime.contains("javascript") || mime.contains("json") || mime.contains("svg")) {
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

    fun guessMimeType(path: String): String =
        MiniProgramLocalAssetRouter.mimeTypeAndEncoding(path).first

    /**
     * Injected into MiniProgram pages so `window.__xmNativeBridge` / `window.wx.*`
     * routes API calls cleanly to Kotlin (native UI, navigation bar, storage, device,
     * cloud, and explicit unsupported-capability degradations) -> Rust `miniprogram_bridge`.
     */
    const val BRIDGE_BOOTSTRAP_JS: String = """
        (function() {
            if (window.__xmMiniProgramBridgeInstalled) return;
            window.__xmMiniProgramBridgeInstalled = true;
            var pending = {};
            var listeners = {};
            var seq = 1;
            window.__xmBridgeResolve = function(id, payloadJson) {
                var cb = pending[id];
                if (!cb) return;
                delete pending[id];
                try {
                    var parsed = JSON.parse(payloadJson || '{}');
                    if (parsed && (parsed.error || parsed.unsupported)) {
                        cb.reject(parsed);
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
                        reject({ errMsg: String(err), error: String(err) });
                    }
                });
            };
            window.__xmDispatchEvent = function(eventName, payloadJson) {
                var data = {};
                try { data = JSON.parse(payloadJson || '{}'); } catch (e) {}
                var list = listeners[eventName] || [];
                for (var i = 0; i < list.length; i++) {
                    try { list[i](data); } catch (e) {}
                }
                try {
                    window.dispatchEvent(new CustomEvent('xm:' + eventName, { detail: data }));
                } catch (e) {}
            };
            window.__xmOnRouteChange = function(route, depth) {
                try {
                    window.dispatchEvent(new CustomEvent('xm:route', { detail: { route: route, depth: depth } }));
                } catch (e) {}
            };

            function normalizeErr(method, err) {
                if (err && typeof err === 'object') {
                    if (!err.errMsg) err.errMsg = String(err.error || (method + ':fail'));
                    return err;
                }
                return { errMsg: String(err || (method + ':fail')) };
            }

            function callWxAsync(method, opts, extraParams) {
                var o = opts || {};
                var params = Object.assign({}, o, extraParams || {});
                delete params.success; delete params.fail; delete params.complete;
                return window.__xmInvokeBridge(method, params).then(function(res) {
                    if (typeof o.success === 'function') o.success(res);
                    if (typeof o.complete === 'function') o.complete(res);
                    return res;
                }, function(err) {
                    var errObj = normalizeErr(method, err);
                    if (typeof o.fail === 'function') o.fail(errObj);
                    if (typeof o.complete === 'function') o.complete(errObj);
                    return Promise.reject(errObj);
                });
            }

            function bindListener(eventName) {
                return function(fn) {
                    if (typeof fn !== 'function') return;
                    if (!listeners[eventName]) listeners[eventName] = [];
                    listeners[eventName].push(fn);
                };
            }

            window.wx = window.wx || {};
            var wxObj = window.wx;
            var directMethods = [
                'openBluetoothAdapter', 'closeBluetoothAdapter', 'getBluetoothAdapterState',
                'startBluetoothDevicesDiscovery', 'stopBluetoothDevicesDiscovery', 'getBluetoothDevices',
                'createBLEConnection', 'closeBLEConnection', 'getBLEDeviceServices',
                'getBLEDeviceCharacteristics', 'readBLECharacteristicValue', 'writeBLECharacteristicValue',
                'notifyBLECharacteristicValueChange', 'getLocation', 'getNetworkType',
                'getBatteryInfo', 'vibrateShort', 'vibrateLong', 'setKeepScreenOn',
                'setScreenBrightness', 'getScreenBrightness', 'chooseImage', 'chooseMedia',
                'showModal', 'showActionSheet', 'showToast', 'hideToast', 'showLoading', 'hideLoading',
                'showPicker', 'setNavigationBarTitle', 'setNavigationBarColor',
                'showNavigationBarLoading', 'hideNavigationBarLoading',
                'navigateTo', 'redirectTo', 'reLaunch', 'switchTab', 'navigateBack',
                'setStorage', 'getStorage', 'removeStorage', 'clearStorage',
                'setClipboardData', 'getClipboardData', 'getSystemInfo',
                'createWebGLContext', 'getWebGLContext', 'createCanvasContext3D'
            ];
            for (var i = 0; i < directMethods.length; i++) {
                (function(m) {
                    if (typeof wxObj[m] !== 'function') {
                        wxObj[m] = function(opts) { return callWxAsync(m, opts); };
                    }
                })(directMethods[i]);
            }

            // Synchronous WeChat APIs executed directly on the JavaBridge thread.
            function callWxSync(method, params) {
                try {
                    var raw = AndroidMiniProgramBridge.invokeSync(String(method || ''), JSON.stringify(params || {}));
                    return JSON.parse(raw || '{}');
                } catch (e) {
                    return { error: String(e), errMsg: String(method || '') + ':fail' };
                }
            }
            function syncFailure(method, res) {
                var msg = (res && (res.error || res.errMsg)) || (method + ':fail');
                var err = new Error(String(msg));
                err.errMsg = String(msg);
                throw err;
            }
            wxObj.getSystemInfoSync = function() {
                var res = callWxSync('getSystemInfoSync', {});
                if (res && res.data && typeof res.data === 'object') return res.data;
                if (res && res.error) syncFailure('getSystemInfoSync', res);
                return {};
            };
            wxObj.setStorageSync = function(key, data) {
                var res = callWxSync('setStorageSync', {
                    key: key == null ? '' : String(key),
                    data: data === undefined ? null : data
                });
                if (!res || res.error) syncFailure('setStorageSync', res);
            };
            wxObj.getStorageSync = function(key) {
                var res = callWxSync('getStorageSync', { key: key == null ? '' : String(key) });
                if (!res || res.error) syncFailure('getStorageSync', res);
                var v = res.data;
                return (v === null || v === undefined) ? '' : v;
            };
            wxObj.removeStorageSync = function(key) {
                var res = callWxSync('removeStorageSync', { key: key == null ? '' : String(key) });
                if (!res || res.error) syncFailure('removeStorageSync', res);
            };
            wxObj.clearStorageSync = function() {
                var res = callWxSync('clearStorageSync', {});
                if (!res || res.error) syncFailure('clearStorageSync', res);
            };

            function unsupportedContext(ctxMethod, ops) {
                window.__xmInvokeBridge(ctxMethod, {}).catch(function() {});
                var proxy = { __unsupported: true, __capability: ctxMethod };
                for (var i = 0; i < ops.length; i++) {
                    (function(op) {
                        proxy[op] = function(opts) {
                            return callWxAsync(ctxMethod, opts, { operation: op });
                        };
                    })(ops[i]);
                }
                return proxy;
            }

            wxObj.createLivePusherContext = function() {
                return unsupportedContext('createLivePusherContext', ['start', 'stop', 'pause', 'resume', 'switchCamera', 'snapshot']);
            };
            wxObj.createMapContext = function(mapId) {
                return unsupportedContext('createMapContext', ['getCenterLocation', 'moveToLocation', 'translateMarker', 'includePoints', 'addMarkers']);
            };
            if (typeof wxObj.createCanvas !== 'function') {
                wxObj.createCanvas = function(opts) {
                    if (opts && String(opts.type || '').toLowerCase().indexOf('webgl') >= 0) {
                        window.__xmInvokeBridge('createCanvas', { type: opts.type }).catch(function() {});
                        return null;
                    }
                    return document.createElement('canvas');
                };
            }

            wxObj.onBluetoothDeviceFound = wxObj.onBluetoothDeviceFound || bindListener('onBluetoothDeviceFound');
            wxObj.onBLEConnectionStateChange = wxObj.onBLEConnectionStateChange || bindListener('onBLEConnectionStateChange');
            wxObj.onBLECharacteristicValueChange = wxObj.onBLECharacteristicValueChange || bindListener('onBLECharacteristicValueChange');

            function makeCollection(colName, state) {
                var st = Object.assign({ query: {}, limit: 20, offset: 0 }, state || {});
                return {
                    where: function(q) { return makeCollection(colName, Object.assign({}, st, { query: q || {} })); },
                    limit: function(n) { return makeCollection(colName, Object.assign({}, st, { limit: n })); },
                    skip: function(n) { return makeCollection(colName, Object.assign({}, st, { offset: n })); },
                    doc: function(id) { return makeCollection(colName, Object.assign({}, st, { query: { _id: id } })); },
                    get: function(o) { return callWxAsync('cloud.database.get', o, { collectionName: colName, query: st.query, limit: st.limit, offset: st.offset }); },
                    add: function(o) { return callWxAsync('cloud.database.add', o, { collectionName: colName, data: (o && o.data) || {} }); },
                    set: function(o) { return callWxAsync('cloud.database.set', o, { collectionName: colName, query: st.query, data: (o && o.data) || {} }); },
                    update: function(o) { return callWxAsync('cloud.database.update', o, { collectionName: colName, query: st.query, data: (o && o.data) || {} }); },
                    remove: function(o) { return callWxAsync('cloud.database.remove', o, { collectionName: colName, query: st.query }); },
                    count: function(o) { return callWxAsync('cloud.database.count', o, { collectionName: colName, query: st.query }); },
                    watch: function(o) {
                        var opts = o || {};
                        window.__xmInvokeBridge('cloud.database.watch', { collectionName: colName, query: st.query })
                            .catch(function(err) {
                                var errObj = normalizeErr('cloud.database.watch', err);
                                if (typeof opts.onError === 'function') opts.onError(errObj);
                            });
                        return { close: function() { return Promise.resolve(); } };
                    }
                };
            }

            wxObj.cloud = {
                DYNAMIC_CURRENT_ENV: 'DYNAMIC_CURRENT_ENV',
                init: function(o) { return callWxAsync('cloud.init', o); },
                callFunction: function(o) { return callWxAsync('cloud.callFunction', o); },
                getTempFileURL: function(o) { return callWxAsync('cloud.getTempFileURL', o); },
                deleteFile: function(o) { return callWxAsync('cloud.deleteFile', o); },
                database: function(cfg) {
                    return {
                        collection: function(name) { return makeCollection(name, { env: cfg && cfg.env }); }
                    };
                }
            };
        })();
    """
}
