package dev.agentwechat.litetalk.webview

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/** Mirrors iOS `WeChatWebScene` numeric scene codes sent to `web_a8key`. */
internal enum class WeChatWebScene(val code: Int) {
    UNKNOWN(0),
    DIRECT_CHAT(1),
    GROUP_CHAT(2),
    MOMENTS(3),
    QR_CODE(4),
    CHANNELS(7),
    FAVORITES(14),
}

/** In-memory only resolution from Rust `web_a8key` (contains credential tickets). */
internal data class WeChatWebResolution(
    val resolvedUrl: String,
    val shareUrl: String?,
    val title: String?,
    val username: String?,
    val httpHeaders: Map<String, String>,
    val userAgent: String,
    val cgiName: String,
    val authenticated: Boolean,
)

internal object WeChatWebPolicy {
    private val exactHosts = setOf("mp.weixin.qq.com", "open.weixin.qq.com", "mp.weixinbridge.com")
    private val suffixes = listOf(".weixin.qq.com", ".qq.com", ".wechat.com")
    private val allowedSchemes = setOf("http", "https", "about", "blob", "data")

    fun isAllowedScheme(scheme: String?): Boolean =
        scheme?.lowercase() in allowedSchemes

    fun needsA8KeyUpgrade(url: String): Boolean {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase() ?: return false
        if (scheme != "http" && scheme != "https") return false
        val host = uri.host?.lowercase()?.takeIf { it.isNotEmpty() } ?: return false
        val owned = host in exactHosts || suffixes.any { host.endsWith(it) }
        if (!owned) return false
        val query = uri.encodedQuery.orEmpty()
        return !query.contains("pass_ticket=") && !query.contains("exportkey=")
    }

    fun defaultUserAgent(language: String = "zh_CN"): String =
        "Mozilla/5.0 (Linux; Android ${Build.VERSION.RELEASE}; Mobile) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36 " +
            "MicroMessenger/8.0.51(0x28003339) NetType/WIFI Language/$language"

    fun clearWebsiteData() {
        runCatching {
            val cm = CookieManager.getInstance()
            cm.removeAllCookies(null)
            cm.flush()
        }
    }

    fun buildA8KeyRequest(
        url: String,
        scene: WeChatWebScene,
        friendUsername: String? = null,
        referer: String? = null,
    ): JSONObject = JSONObject().apply {
        put("action", "web_a8key")
        put("url", url)
        put("scene", scene.code)
        put("reason", 0)
        if (!friendUsername.isNullOrBlank()) put("friend_username", friendUsername)
        if (!referer.isNullOrBlank()) put("referer", referer)
        put("platform", "android")
        put("language", "zh_CN")
    }

    fun parseResolution(reply: JSONObject, fallbackUrl: String): WeChatWebResolution {
        val data = reply.optJSONObject("webA8Key") ?: reply
        val resolved = data.optString("resolvedURL").ifBlank {
            data.optString("resolved_url").ifBlank { fallbackUrl }
        }
        val headers = linkedMapOf<String, String>()
        val rawHeaders: JSONArray? = data.optJSONArray("httpHeaders") ?: data.optJSONArray("http_headers")
        if (rawHeaders != null) {
            for (i in 0 until rawHeaders.length()) {
                val h = rawHeaders.optJSONObject(i) ?: continue
                val name = h.optString("name").trim()
                val value = h.optString("value")
                if (name.isNotEmpty()) headers[name] = value
            }
        }
        return WeChatWebResolution(
            resolvedUrl = resolved,
            shareUrl = data.optString("shareURL").ifBlank { data.optString("share_url") }.ifBlank { null },
            title = data.optString("title").ifBlank { null },
            username = data.optString("username").ifBlank { null },
            httpHeaders = headers,
            userAgent = data.optString("userAgent").ifBlank {
                data.optString("user_agent").ifBlank { defaultUserAgent() }
            },
            cgiName = data.optString("cgiName").ifBlank { data.optString("cgi_name").ifBlank { "direct" } },
            authenticated = data.optBoolean("authenticated", headers.isNotEmpty() || resolved != fallbackUrl),
        )
    }

    /** Injects WeChat's `WeixinJSBridge` shim into article and web pages. */
    fun bridgeScript(accountUsername: String, fontLevel: Int = 2): String {
        val safeAccount = JSONObject.quote(accountUsername)
        val scalePct = when (fontLevel.coerceIn(1, 5)) {
            1 -> 88
            2 -> 100
            3 -> 114
            4 -> 128
            else -> 142
        }
        return """
            (function() {
              if (window.WeixinJSBridge) return;
              window.__wxjs_environment = "browser";
              window.__xiaomei_account = { username: $safeAccount };
              window.__xiaomei_font_level = $fontLevel;
              var handlers = {};
              window.WeixinJSBridge = {
                invoke: function(api, params, callback) {
                  var res = { err_msg: api + ":ok" };
                  if (api === "getNetworkType") res = { err_msg: "network_type:wifi" };
                  else if (api === "checkJsApi") res = { err_msg: "checkJsApi:ok", checkResult: {} };
                  else if (api === "getFontSizeCallback") res = { err_msg: "getFontSizeCallback:ok", fontSize: $fontLevel };
                  try {
                    if (window.__xmAndroidWebBridge) {
                      window.__xmAndroidWebBridge.postMessage(JSON.stringify({ api: api, params: params || {} }));
                    }
                  } catch (e) {}
                  if (typeof callback === "function") setTimeout(function() { callback(res); }, 0);
                },
                on: function(event, callback) { handlers[event] = callback; },
                call: function(api, params) { this.invoke(api, params); },
                log: function() {}
              };
              try {
                document.documentElement.style.webkitTextSizeAdjust = "$scalePct%";
                var ev = document.createEvent("Event");
                ev.initEvent("WeixinJSBridgeReady", false, false);
                document.dispatchEvent(ev);
              } catch (e) {}
            })();
        """.trimIndent()
    }
}

/**
 * Built-in authenticated WeChat WebView (`GetA8Key` + `WeixinJSBridge`),
 * aligned with iOS `WeChatWebViewerCore`.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun WeChatWebViewerScreen(
    url: String,
    account: String,
    scene: WeChatWebScene,
    call: suspend (JSONObject) -> JSONObject,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    initialTitle: String? = null,
    friendUsername: String? = null,
    onLaunchMiniProgram: ((appId: String, path: String?) -> Unit)? = null,
    onOpenBizProfile: ((username: String) -> Unit)? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val colors = PyTheme.colors
    val type = PyTheme.type

    var title by remember(url) { mutableStateOf(initialTitle ?: "加载中…") }
    var currentUrl by remember(url) { mutableStateOf(url) }
    var progress by remember { mutableIntStateOf(0) }
    var resolving by remember(url) { mutableStateOf(true) }
    var resolution by remember(url) { mutableStateOf<WeChatWebResolution?>(null) }
    var notice by remember(url) { mutableStateOf<String?>(null) }
    var fontLevel by remember { mutableIntStateOf(2) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }

    LaunchedEffect(url, account) {
        resolving = true
        notice = null
        if (!WeChatWebPolicy.isAllowedScheme(runCatching { Uri.parse(url).scheme }.getOrNull())) {
            notice = "不支持的链接协议"
            resolving = false
            return@LaunchedEffect
        }
        val resolved = runCatching {
            val reply = call(WeChatWebPolicy.buildA8KeyRequest(url, scene, friendUsername))
            if (reply.optString("kind") == "error") {
                null
            } else {
                WeChatWebPolicy.parseResolution(reply, url)
            }
        }.getOrNull() ?: WeChatWebResolution(
            resolvedUrl = url,
            shareUrl = url,
            title = initialTitle,
            username = null,
            httpHeaders = emptyMap(),
            userAgent = WeChatWebPolicy.defaultUserAgent(),
            cgiName = "fallback",
            authenticated = false,
        )
        resolution = resolved
        currentUrl = resolved.resolvedUrl
        if (!resolved.title.isNullOrBlank()) title = resolved.title
        resolving = false
    }

    BackHandler {
        val wv = webViewRef
        if (wv != null && wv.canGoBack()) {
            wv.goBack()
        } else {
            onClose()
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            webViewRef?.apply {
                stopLoading()
                removeJavascriptInterface("__xmAndroidWebBridge")
                destroy()
            }
            webViewRef = null
        }
    }

    val jsBridge = remember(account, onClose, onLaunchMiniProgram, onOpenBizProfile) {
        object {
            @JavascriptInterface
            fun postMessage(raw: String) {
                val payload = runCatching { JSONObject(raw) }.getOrNull() ?: return
                val api = payload.optString("api")
                val params = payload.optJSONObject("params") ?: JSONObject()
                when (api) {
                    "closeWindow" -> scope.launch { onClose() }
                    "setPageTitle" -> {
                        val nextTitle = params.optString("title")
                        if (nextTitle.isNotBlank()) scope.launch { title = nextTitle }
                    }
                    "copyText", "setClipboardData" -> {
                        val text = params.optString("text").ifBlank { params.optString("data") }
                        if (text.isNotBlank()) {
                            scope.launch {
                                copyToClipboard(context, text)
                                notice = "已复制到剪贴板"
                            }
                        }
                    }
                    "launchMiniProgram", "openEmbeddedWeApp" -> {
                        val appId = params.optString("appId").ifBlank { params.optString("targetAppId") }
                        val path = params.optString("path").ifBlank { null }
                        if (appId.isNotBlank()) scope.launch { onLaunchMiniProgram?.invoke(appId, path) }
                    }
                    "profile", "openBizProfile" -> {
                        val user = params.optString("username")
                        if (user.isNotBlank()) scope.launch { onOpenBizProfile?.invoke(user) }
                    }
                }
            }
        }
    }

    Column(modifier = modifier.fillMaxSize().background(colors.groupedBackground)) {
        PyInlineTopBar(
            title = title,
            subtitle = resolution?.let {
                val host = runCatching { Uri.parse(currentUrl).host }.getOrNull().orEmpty()
                if (it.authenticated) "$host · 已鉴权 (${it.cgiName})" else host
            },
            onBack = onClose,
            actions = {
                IconButton(onClick = {
                    fontLevel = if (fontLevel >= 4) 1 else fontLevel + 1
                    val pct = when (fontLevel) {
                        1 -> 88
                        2 -> 100
                        3 -> 114
                        else -> 128
                    }
                    webViewRef?.settings?.textZoom = pct
                    notice = "网页字号：$pct%"
                }) {
                    Text("Aa", style = type.footnote, color = colors.accent)
                }
                IconButton(onClick = { webViewRef?.reload() }) {
                    Icon(PyIcons.refresh, contentDescription = "刷新", tint = colors.accent, modifier = Modifier.size(20.dp))
                }
                IconButton(onClick = {
                    copyToClipboard(context, resolution?.shareUrl ?: currentUrl)
                    notice = "已复制链接"
                }) {
                    Icon(PyIcons.copy, contentDescription = "复制链接", tint = colors.accent, modifier = Modifier.size(20.dp))
                }
                IconButton(onClick = {
                    val target = resolution?.shareUrl ?: currentUrl
                    runCatching {
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(target)))
                    }.onFailure { notice = "无法唤起外部浏览器" }
                }) {
                    Icon(PyIcons.openInBrowser, contentDescription = "浏览器打开", tint = colors.accent, modifier = Modifier.size(20.dp))
                }
            },
        )
        PyRowDivider()
        if (resolving || (progress in 1..99)) {
            LinearProgressIndicator(
                progress = { if (resolving) 0.2f else progress / 100f },
                modifier = Modifier.fillMaxWidth().height(2.dp),
                color = colors.accent,
            )
        }
        notice?.let { msg ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(colors.cardBackground)
                    .clickable { notice = null }
                    .padding(horizontal = PyDim.pagePadding, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(msg, style = type.caption, color = colors.secondaryText, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            PyRowDivider()
        }

        val resolved = resolution
        if (resolved == null) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(if (resolving) "正在通过 GetA8Key 鉴权…" else (notice ?: "无法加载页面"), style = type.subheadline, color = colors.secondaryText)
            }
        } else {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    WebView(ctx).apply {
                        settings.apply {
                            javaScriptEnabled = true
                            domStorageEnabled = true
                            databaseEnabled = true
                            useWideViewPort = true
                            loadWithOverviewMode = true
                            builtInZoomControls = true
                            displayZoomControls = false
                            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                            userAgentString = resolved.userAgent
                        }
                        CookieManager.getInstance().setAcceptCookie(true)
                        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                        addJavascriptInterface(jsBridge, "__xmAndroidWebBridge")
                        webChromeClient = object : WebChromeClient() {
                            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                progress = newProgress
                            }

                            override fun onReceivedTitle(view: WebView?, receivedTitle: String?) {
                                if (!receivedTitle.isNullOrBlank()) title = receivedTitle
                            }
                        }
                        webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                                val next = request.url?.toString() ?: return true
                                if (!WeChatWebPolicy.isAllowedScheme(request.url?.scheme)) {
                                    notice = "已拦截非网页跳转：${request.url?.scheme}"
                                    return true
                                }
                                if (WeChatWebPolicy.needsA8KeyUpgrade(next)) {
                                    scope.launch {
                                        val upgraded = runCatching {
                                            val r = call(WeChatWebPolicy.buildA8KeyRequest(next, scene, friendUsername, currentUrl))
                                            if (r.optString("kind") == "error") null else WeChatWebPolicy.parseResolution(r, next)
                                        }.getOrNull()
                                        if (upgraded != null) {
                                            currentUrl = upgraded.resolvedUrl
                                            view.loadUrl(upgraded.resolvedUrl, upgraded.httpHeaders)
                                        } else {
                                            currentUrl = next
                                            view.loadUrl(next)
                                        }
                                    }
                                    return true
                                }
                                currentUrl = next
                                return false
                            }

                            override fun onPageFinished(view: WebView, finishedUrl: String?) {
                                if (!finishedUrl.isNullOrBlank()) currentUrl = finishedUrl
                                view.evaluateJavascript(WeChatWebPolicy.bridgeScript(account, fontLevel), null)
                            }
                        }
                        loadUrl(resolved.resolvedUrl, resolved.httpHeaders)
                        webViewRef = this
                    }
                },
                update = { view ->
                    webViewRef = view
                },
            )
        }
    }
}

private fun copyToClipboard(context: Context, value: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    cm.setPrimaryClip(ClipData.newPlainText("url", value))
}
