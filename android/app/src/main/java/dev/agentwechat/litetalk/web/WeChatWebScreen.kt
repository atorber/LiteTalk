package dev.agentwechat.litetalk.web

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.webkit.CookieManager
import android.webkit.JsResult
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.GeolocationPermissions
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.foundation.shape.RoundedCornerShape
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import dev.agentwechat.litetalk.i18n.tr

/** Snapshot of one open page, published to Compose by the controller. */
internal data class WebUiState(
    val title: String = "",
    val currentURL: String = "",
    val isLoading: Boolean = true,
    val error: String? = null,
    val recommendedExternalURL: String? = null,
    val weixin110: Boolean = false,
    val authStatusText: String? = null,
    val officialAccount: String? = null,
    val canGoBack: Boolean = false,
    val canGoForward: Boolean = false,
)

/**
 * The in-app WeChat web viewer (iOS WeChatWebViewer). Pages on owned WeChat hosts are resolved through
 * `web_a8key` for the signed-in account before they load, then loaded with the returned browser identity and
 * headers; a main-frame request that drops those headers is reloaded with them.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun WeChatWebScreen(
    initialURL: String,
    account: String,
    call: suspend (JSONObject) -> JSONObject,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    initialTitle: String? = null,
    scene: WebScene = WebScene.DirectChat,
    peerID: String? = null,
    onOpenExternal: ((String) -> Unit)? = null,
) {
    val colors = PyTheme.colors
    val clipboard = LocalClipboardManager.current
    val controller = remember(initialURL, account, call) {
        WeChatWebController(initialURL, initialTitle, scene, peerID, account, call, onOpenExternal)
    }
    val ui = controller.ui
    val currentURL = ui.currentURL.ifEmpty { initialURL }
    BackHandler { if (controller.canGoBack()) controller.goBack() else onDismiss() }
    LaunchedEffect(controller.notice) {
        if (controller.notice != null) {
            delay(2500)
            controller.notice = null
        }
    }
    DisposableEffect(Unit) {
        onDispose { controller.close() }
    }

    Column(modifier = modifier.fillMaxSize().background(colors.groupedBackground)) {
        PyInlineTopBar(
            title = ui.title.ifBlank { initialTitle ?: WebPolicy.displayHost(initialURL) },
            onBack = onDismiss,
            subtitle = WebPolicy.displayHost(currentURL),
            actions = {
                if (ui.isLoading) CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
            },
        )
        Column(Modifier.fillMaxWidth().background(colors.cardBackground)) {
            when {
                ui.recommendedExternalURL != null -> WebBanner(
                    text = tr("微信建议在外部浏览器打开此页面"),
                    actionLabel = tr("直接加载"),
                    onAction = controller::loadDirect,
                    secondaryLabel = tr("浏览器打开"),
                    onSecondary = { controller.openExternal(ui.recommendedExternalURL ?: initialURL) },
                )
                ui.weixin110 -> WebBanner(
                    text = tr("微信客户端安全拦截了当前跳转"),
                    actionLabel = tr("直接加载"),
                    onAction = controller::loadDirect,
                )
            }
            ui.authStatusText?.let { status ->
                Text(
                    text = status,
                    fontSize = 12.sp,
                    color = colors.secondaryText,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding, vertical = 8.dp),
                )
            }
            ui.officialAccount?.let { biz ->
                Text(
                    text = tr("关联公众号：{0}（查看主页尚待接入）", biz),
                    fontSize = 12.sp,
                    color = colors.secondaryText,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding, vertical = 8.dp),
                )
            }
        }
        Box(Modifier.weight(1f)) {
            AndroidView(
                factory = { context -> WebView(context) },
                modifier = Modifier.fillMaxSize(),
                update = { view -> controller.attach(view) },
            )
            if (ui.error != null) {
                Column(
                    modifier = Modifier.fillMaxSize().background(colors.cardBackground),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(tr("网页没有载入"), fontWeight = FontWeight.SemiBold, color = colors.primaryText, fontSize = 16.sp)
                    Spacer(Modifier.height(8.dp))
                    Text(ui.error ?: "", fontSize = 12.sp, color = colors.secondaryText, modifier = Modifier.padding(horizontal = 16.dp))
                    Spacer(Modifier.height(PyDim.pagePadding))
                    TextButton(onClick = controller::retry) { Text(tr("重试")) }
                }
            }
        }
        WebBottomBar(
            canGoBack = ui.canGoBack,
            canGoForward = ui.canGoForward,
            onBack = controller::goBack,
            onForward = controller::goForward,
            onReload = controller::reload,
            onCopy = {
                clipboard.setText(AnnotatedString(currentURL))
                controller.notice = tr("链接已复制")
            },
            onExternal = { controller.openExternal(currentURL) },
        )
    }
    controller.externalRequest?.let { url ->
        AlertDialog(
            onDismissRequest = { controller.externalRequest = null },
            title = { Text(tr("在系统应用中打开？")) },
            text = { Text(url.take(512)) },
            confirmButton = {
                TextButton(onClick = { controller.externalRequest = null; controller.openExternal(url) }) { Text(tr("打开")) }
            },
            dismissButton = { TextButton(onClick = { controller.externalRequest = null }) { Text(tr("取消")) } },
        )
    }
    controller.notice?.let { message ->
        Box(Modifier.fillMaxSize()) {
            Text(
                text = message,
                fontSize = 13.sp,
                color = Color.White,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 88.dp)
                    .background(Color(0xCC1F1F1F), RoundedCornerShape(10.dp))
                    .padding(horizontal = PyDim.pagePadding, vertical = 8.dp),
            )
        }
    }
}

@Composable
private fun WebBanner(
    text: String,
    actionLabel: String,
    onAction: () -> Unit,
    secondaryLabel: String? = null,
    onSecondary: (() -> Unit)? = null,
) {
    val colors = PyTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text, fontSize = 13.sp, color = colors.primaryText, modifier = Modifier.weight(1f))
        TextButton(onClick = onAction) { Text(actionLabel) }
        if (secondaryLabel != null && onSecondary != null) {
            TextButton(onClick = onSecondary) { Text(secondaryLabel) }
        }
    }
}

@Composable
private fun WebBottomBar(
    canGoBack: Boolean,
    canGoForward: Boolean,
    onBack: () -> Unit,
    onForward: () -> Unit,
    onReload: () -> Unit,
    onCopy: () -> Unit,
    onExternal: () -> Unit,
) {
    val colors = PyTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth().background(colors.cardBackground),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TextButton(onClick = onBack, enabled = canGoBack) { Text(tr("后退")) }
        TextButton(onClick = onForward, enabled = canGoForward) { Text(tr("前进")) }
        TextButton(onClick = onReload) { Text(tr("刷新")) }
        TextButton(onClick = onCopy) { Text(tr("复制链接")) }
        TextButton(onClick = onExternal) { Text(tr("浏览器打开")) }
    }
}

/** Owns the WebView, the A8Key navigation memory and the page state for one open page. */
internal class WeChatWebController(
    private val initialURL: String,
    initialTitle: String?,
    private val scene: WebScene,
    private val peerID: String?,
    private val account: String,
    private val call: suspend (JSONObject) -> JSONObject,
    private val onOpenExternal: ((String) -> Unit)?,
) {
    var ui by mutableStateOf(WebUiState(title = initialTitle ?: "", currentURL = initialURL))
        private set
    var externalRequest by mutableStateOf<String?>(null)
    var notice by mutableStateOf<String?>(null)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val nav = WebNavigationState()
    private var webView: WebView? = null
    private var defaultUA = ""
    private var lastCookieBase64: String? = null
    private var loadJob: Job? = null
    private var closed = false

    fun attach(view: WebView) {
        if (closed || webView === view) return
        webView = view
        WebSession.ensureAccount(view.context, account)
        defaultUA = view.settings.userAgentString ?: ""
        view.settings.javaScriptEnabled = true
        view.settings.domStorageEnabled = true
        view.settings.allowFileAccess = false
        view.settings.allowContentAccess = false
        view.settings.setGeolocationEnabled(false)
        view.settings.userAgentString = WebPolicy.defaultUserAgent(defaultUA)
        CookieManager.getInstance().setAcceptCookie(true)
        view.webViewClient = client()
        view.webChromeClient = chrome(view.context)
        navigate(initialURL, 0, null, force = false)
    }

    fun close() {
        closed = true
        scope.cancel()
        webView?.stopLoading()
        webView?.destroy()
        webView = null
    }

    fun canGoBack(): Boolean = webView?.canGoBack() == true
    fun goBack() { webView?.goBack() }
    fun goForward() { webView?.goForward() }
    fun reload() { webView?.reload() }

    /** 「重试」: resolve the current address again even if it already carries identity parameters. */
    fun retry() {
        navigate(ui.currentURL.ifEmpty { initialURL }, 0, null, force = true)
    }

    /** 「直接加载」: load the original address with the default browser identity, no A8Key upgrade. */
    fun loadDirect() {
        val view = webView ?: return
        nav.lastA8KeyAttemptedURL = initialURL
        nav.activeAuthHeaders = emptyList()
        nav.activeAuthHosts = emptySet()
        ui = ui.copy(recommendedExternalURL = null, authStatusText = null, error = null, weixin110 = false)
        view.settings.userAgentString = WebPolicy.defaultUserAgent(defaultUA)
        view.loadUrl(initialURL)
    }

    fun openExternal(url: String) {
        if (onOpenExternal != null) {
            onOpenExternal(url)
            return
        }
        val context = webView?.context ?: return
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE))
        } catch (_: ActivityNotFoundException) {
            notice = tr("没有可打开此链接的应用")
        } catch (_: SecurityException) {
            notice = tr("系统拒绝了这次打开")
        }
    }

    fun navigate(url: String, reason: Int, referer: String?, force: Boolean) {
        val view = webView ?: return
        nav.lastA8KeyAttemptedURL = url
        nav.activeAuthHeaders = emptyList()
        nav.activeAuthHosts = emptySet()
        nav.lastHeaderInjectedURL = null
        ui = ui.copy(
            isLoading = true,
            error = null,
            recommendedExternalURL = null,
            currentURL = url,
            weixin110 = WebPolicy.isWeixin110Page(url),
        )
        loadJob?.cancel()
        val wantsResolution = force || WebPolicy.needsA8KeyUpgrade(url)
        loadJob = scope.launch {
            val resolution = if (wantsResolution) resolve(url, reason, referer, lastCookieBase64) else null
            if (closed) return@launch
            val target = resolution?.target ?: url
            nav.lastA8KeyAttemptedURL = target
            val headers = resolution?.let { info ->
                nav.activeAuthHeaders = info.httpHeaders
                nav.activeAuthHosts = info.authorizedHosts
                info.headerMap
            } ?: emptyMap()
            view.settings.userAgentString = resolution?.userAgent ?: WebPolicy.defaultUserAgent(defaultUA)
            resolution?.cookieBase64?.let { lastCookieBase64 = it }
            ui = ui.copy(
                authStatusText = if (wantsResolution) resolution?.authStatusText ?: tr("未获得微信身份") else null,
                recommendedExternalURL = if (resolution?.recommendsExternalBrowser == true) target else null,
                officialAccount = resolution?.officialAccount,
            )
            if (headers.isEmpty()) view.loadUrl(target) else view.loadUrl(target, headers)
        }
    }

    private suspend fun resolve(url: String, reason: Int, referer: String?, cookieBase64: String?): WebResolution? {
        return try {
            WebA8Key.resolve(call(WebA8Key.request(url, scene, reason, peerID, referer, cookieBase64)))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    private fun handleCustom(url: String) {
        when (val custom = classifyCustomScheme(url)) {
            is WebCustomScheme.AskExternal -> externalRequest = custom.url
            is WebCustomScheme.Notice -> notice = custom.text
            null -> notice = tr("已阻止不支持的跳转（{0}）", WebPolicy.schemeOf(url) ?: "未知")
        }
    }

    private fun client() = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val url = request.url.toString()
            return when (val decision = WebNavigation.decide(url, request.isForMainFrame, request.requestHeaders.keys, nav)) {
                WebDecision.Allow -> false
                WebDecision.BlockScheme -> {
                    handleCustom(url)
                    true
                }
                is WebDecision.Resolve -> {
                    navigate(decision.url, 1, view.url, force = false)
                    true
                }
                is WebDecision.ReloadWithHeaders -> {
                    nav.lastHeaderInjectedURL = decision.url
                    view.loadUrl(decision.url, nav.activeAuthHeaders.associate { it.name to it.value })
                    true
                }
            }
        }

        override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
            ui = ui.copy(currentURL = url, isLoading = true, error = null, weixin110 = WebPolicy.isWeixin110Page(url))
        }

        override fun onPageFinished(view: WebView, url: String) {
            ui = ui.copy(
                isLoading = false,
                title = ui.title.ifBlank { view.title.orEmpty() },
                canGoBack = view.canGoBack(),
                canGoForward = view.canGoForward(),
            )
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (request.isForMainFrame) {
                ui = ui.copy(error = error.description?.toString() ?: tr("加载失败"), isLoading = false)
            }
        }
    }

    private fun chrome(context: Context) = object : WebChromeClient() {
        override fun onJsAlert(view: WebView, url: String, message: String, result: JsResult): Boolean {
            AlertDialog.Builder(context)
                .setMessage(message)
                .setPositiveButton(tr("好")) { _, _ -> result.confirm() }
                .setOnCancelListener { result.cancel() }
                .show()
            return true
        }

        override fun onGeolocationPermissionsShowPrompt(origin: String, callback: GeolocationPermissions.Callback) {
            callback.invoke(origin, false, false)
        }
    }
}
