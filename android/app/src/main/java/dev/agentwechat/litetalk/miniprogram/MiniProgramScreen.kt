package dev.agentwechat.litetalk.miniprogram

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Bitmap
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.os.Build
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import dev.agentwechat.litetalk.pyui.PyAvatar
import dev.agentwechat.litetalk.pyui.PyDialog
import dev.agentwechat.litetalk.pyui.PyDialogSize
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyEmptyState
import dev.agentwechat.litetalk.pyui.PyGroupedCard
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyPrimaryButton
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PySearchField
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PySectionHeader
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * MiniProgram directory screen: recently used (`miniprogram_usage_list`),
 * online search (`miniprogram_search`), manual AppID / gh_id launcher
 * (`miniprogram_attr_lookup`), and built-in offline mini-programs.
 */
@Composable
internal fun MiniProgramDirectoryScreen(
    featureCall: suspend (JSONObject) -> JSONObject,
    onLaunch: (MiniProgramLaunchParams) -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val colors = PyTheme.colors
    val type = PyTheme.type

    var query by remember { mutableStateOf("") }
    var manualInput by remember { mutableStateOf("") }
    var recentItems by remember { mutableStateOf<List<MiniProgramDirectoryItem>>(emptyList()) }
    var searchResults by remember { mutableStateOf<List<MiniProgramDirectoryItem>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    val cacheDir = remember(context) { MiniProgramRuntime.cacheDirPath(context) }

    fun loadRecent() {
        scope.launch {
            loading = true
            errorMessage = null
            runCatching {
                featureCall(
                    JSONObject().apply {
                        put("action", "miniprogram_usage_list")
                        put("history_count", 30)
                        put("cache_dir", cacheDir)
                    },
                )
            }.onSuccess { reply ->
                if (reply.optString("kind") == "problem") {
                    errorMessage = reply.optString("code", "加载失败")
                } else {
                    val baseItems = MiniProgramRuntime.parseUsageList(reply)
                    recentItems = baseItems
                    if (baseItems.isNotEmpty()) {
                        val batchReq = JSONArray()
                        baseItems.take(20).forEach { entry ->
                            batchReq.put(
                                JSONObject().apply {
                                    if (entry.appId.isNotBlank()) put("app_id", entry.appId)
                                    if (entry.username.isNotBlank()) put("username", entry.username)
                                },
                            )
                        }
                        runCatching {
                            featureCall(
                                JSONObject().apply {
                                    put("action", "miniprogram_attr_batch")
                                    put("items", batchReq)
                                    put("cache_dir", cacheDir)
                                },
                            )
                        }.onSuccess { attrReply ->
                            val attrMap = MiniProgramRuntime.parseAttrBatch(attrReply)
                            if (attrMap.isNotEmpty()) {
                                recentItems = baseItems.map { item ->
                                    val hydrated = attrMap[item.appId] ?: attrMap[item.username]
                                    if (hydrated != null) {
                                        item.copy(
                                            appId = hydrated.appId.ifBlank { item.appId },
                                            username = hydrated.username.ifBlank { item.username },
                                            nickname = hydrated.nickname.ifBlank { item.nickname },
                                            description = hydrated.description.ifBlank { item.description },
                                            iconUrl = hydrated.iconUrl.ifBlank { item.iconUrl },
                                        )
                                    } else {
                                        item
                                    }
                                }
                            }
                        }
                    }
                }
            }.onFailure {
                errorMessage = it.message ?: "无法获取最近使用的小程序"
            }
            loading = false
        }
    }

    fun performSearch() {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) {
            searchResults = emptyList()
            return
        }
        scope.launch {
            loading = true
            errorMessage = null
            runCatching {
                featureCall(
                    JSONObject().apply {
                        put("action", "miniprogram_search")
                        put("query", trimmed)
                        put("offset", 0)
                        put("cache_dir", cacheDir)
                    },
                )
            }.onSuccess { reply ->
                searchResults = MiniProgramRuntime.parseUsageList(reply)
                if (searchResults.isEmpty() && reply.optString("kind") == "problem") {
                    errorMessage = "搜索失败：${reply.optString("code")}"
                }
            }.onFailure {
                errorMessage = it.message ?: "搜索小程序失败"
            }
            loading = false
        }
    }

    fun launchManual() {
        val raw = manualInput.trim()
        if (raw.isEmpty()) return
        val isUsername = raw.startsWith("gh_") || raw.endsWith("@app")
        scope.launch {
            loading = true
            val resolved = runCatching {
                featureCall(
                    JSONObject().apply {
                        put("action", "miniprogram_attr_lookup")
                        if (isUsername) put("username", raw) else put("app_id", raw)
                        put("cache_dir", cacheDir)
                    },
                )
            }.getOrNull()?.let { MiniProgramRuntime.parseAttrLookup(it) }
            loading = false
            onLaunch(
                MiniProgramLaunchParams(
                    appId = resolved?.appId?.ifBlank { if (isUsername) "" else raw } ?: if (isUsername) "" else raw,
                    username = resolved?.username?.ifBlank { if (isUsername) raw else null } ?: if (isUsername) raw else null,
                    title = resolved?.nickname?.ifBlank { raw } ?: raw,
                    description = resolved?.description?.ifBlank { null },
                    iconUrl = resolved?.iconUrl?.ifBlank { null },
                    scene = 1001,
                ),
            )
        }
    }

    LaunchedEffect(Unit) {
        loadRecent()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.groupedBackground)
            .statusBarsPadding(),
    ) {
        PyInlineTopBar(
            title = "小程序",
            onBack = onBack,
            actions = {
                Box(
                    modifier = Modifier
                        .size(PyDim.minTouch)
                        .clip(RoundedCornerShape(50))
                        .clickable { loadRecent() },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = PyIcons.refresh,
                        contentDescription = "刷新",
                        tint = colors.accent,
                        modifier = Modifier.size(20.dp),
                    )
                }
            },
        )

        Column(modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 8.dp)) {
            PySearchField(
                value = query,
                onValueChange = {
                    query = it
                    if (it.isBlank()) searchResults = emptyList()
                },
                placeholder = "搜索小程序名称或关键词",
                onSubmit = { performSearch() },
            )
        }

        if (loading) {
            LinearProgressIndicator(
                modifier = Modifier.fillMaxWidth(),
                color = colors.accent,
            )
        }

        errorMessage?.let { msg ->
            Text(
                text = msg,
                style = type.footnote,
                color = colors.destructive,
                modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 6.dp),
            )
        }

        LazyColumn(
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(horizontal = PyDim.pagePadding, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (searchResults.isNotEmpty()) {
                item {
                    PySectionHeader("搜索结果")
                    PyGroupedCard {
                        searchResults.forEachIndexed { idx, item ->
                            if (idx > 0) PyRowDivider()
                            MiniProgramItemRow(item = item) {
                                onLaunch(
                                    MiniProgramLaunchParams(
                                        appId = item.appId,
                                        username = item.username.ifBlank { null },
                                        title = item.nickname,
                                        description = item.description.ifBlank { null },
                                        iconUrl = item.iconUrl.ifBlank { null },
                                        scene = 1005,
                                    ),
                                )
                            }
                        }
                    }
                }
            }

            item {
                PySectionHeader("最近使用")
                if (recentItems.isEmpty() && !loading) {
                    PyGroupedCard {
                        PyEmptyState(
                            icon = PyIcons.miniProgram,
                            title = "暂无最近使用记录",
                            description = "可点击上方搜索、直接输入 AppID，或离线运行下方内置小程序。",
                        )
                    }
                } else if (recentItems.isNotEmpty()) {
                    PyGroupedCard {
                        recentItems.forEachIndexed { idx, item ->
                            if (idx > 0) PyRowDivider()
                            MiniProgramItemRow(item = item) {
                                onLaunch(
                                    MiniProgramLaunchParams(
                                        appId = item.appId,
                                        username = item.username.ifBlank { null },
                                        title = item.nickname,
                                        description = item.description.ifBlank { null },
                                        iconUrl = item.iconUrl.ifBlank { null },
                                        scene = 1001,
                                    ),
                                )
                            }
                        }
                    }
                }
            }

            item {
                PySectionHeader("内置小程序（离线可用）")
                PyGroupedCard {
                    MiniProgramRuntime.builtInDemos.forEachIndexed { idx, demo ->
                        if (idx > 0) PyRowDivider()
                        MiniProgramItemRow(item = demo) {
                            onLaunch(
                                MiniProgramLaunchParams(
                                    appId = demo.appId,
                                    username = demo.username,
                                    title = demo.nickname,
                                    description = demo.description,
                                    webUrl = demo.fallbackWebUrl,
                                    scene = 1001,
                                    isBuiltInDemo = true,
                                ),
                            )
                        }
                    }
                }
            }

            item {
                PySectionHeader("通过 AppID / 原始 ID 启动")
                PyGroupedCard {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        OutlinedTextField(
                            value = manualInput,
                            onValueChange = { manualInput = it },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            label = { Text("AppID (wx...) 或 gh_...@app") },
                        )
                        PyPrimaryButton(
                            text = "启动小程序",
                            onClick = { launchManual() },
                            enabled = manualInput.trim().isNotEmpty(),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun MiniProgramItemRow(
    item: MiniProgramDirectoryItem,
    onClick: () -> Unit,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        PyAvatar(
            id = item.appId.ifBlank { item.username },
            label = item.nickname,
            size = 42.dp,
            symbol = if (item.isDemo) PyIcons.miniProgram else null,
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = item.nickname,
                style = type.headline,
                color = colors.primaryText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val subtitle = item.description.ifBlank { item.appId.ifBlank { item.username } }
            Text(
                text = subtitle,
                style = type.footnote,
                color = colors.secondaryText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Icon(
            imageVector = PyIcons.chevronRight,
            contentDescription = null,
            tint = colors.tertiaryText,
            modifier = Modifier.size(18.dp),
        )
    }
}

/**
 * Full-screen MiniProgram single-WebView host:
 * - Built-in offline mini-programs (Silent Earth / HowToLiveBetter) load directly from
 *   APK `assets/miniprogram/<subdir>/` via safe `shouldInterceptRequest` virtual HTTPS origin
 *   (`https://appassets.androidplatform.net/miniprogram/...`) with strict path-traversal rejection.
 * - `fallbackWebUrl` is strictly an explicit user-triggered fallback/external action.
 * - Remote / Rust runtime mini-programs launch via `miniprogram_launch` + `miniprogram_asset`.
 * - Native UI overlays (ActionSheet, Modal, Toast/Loading, Picker), capsule top bar with
 *   dynamic color & status-bar contrast sync, explicit capability degradation notices, and
 *   thorough teardown / leak cleanup on exit.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun MiniProgramHostScreen(
    params: MiniProgramLaunchParams,
    accountUsername: String?,
    accountDisplayName: String?,
    featureCall: suspend (JSONObject) -> JSONObject,
    forwardedCall: suspend (JSONObject) -> JSONObject,
    onOpenFallbackWebUrl: ((String, String) -> Unit)? = null,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val colors = PyTheme.colors
    val type = PyTheme.type

    // Dedicated session coroutine scope cancelled deterministically on dispose.
    val sessionScope = remember(params) { CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate) }
    val disposed = remember(params) { AtomicBoolean(false) }
    val sessionTempId = remember(params) { UUID.randomUUID().toString().replace("-", "").take(12) }

    val matchedBuiltIn = remember(params) {
        MiniProgramBuiltIns.appForLaunch(
            appId = params.appId,
            username = params.username,
            isBuiltInDemo = params.isBuiltInDemo,
        )
    }
    val initialNavStyle = remember(matchedBuiltIn) {
        MiniProgramHostUiRules.resolveNavigationBarStyle(
            backgroundHex = matchedBuiltIn?.navigationBackgroundHex,
            frontColorHex = if (matchedBuiltIn?.navigationTextLight == true) "#ffffff" else null,
            fallbackLightForeground = false,
        )
    }

    var session by remember(params) { mutableStateOf<MiniProgramLaunchedSession?>(null) }
    var launchStage by remember(params) { mutableStateOf("正在准备小程序运行环境…") }
    var launchProgress by remember(params) { mutableFloatStateOf(0.15f) }
    var errorMessage by remember(params) { mutableStateOf<String?>(null) }
    var explicitFallbackUrl by remember(params) {
        mutableStateOf(matchedBuiltIn?.fallbackWebUrl ?: params.webUrl?.takeIf { it.isNotBlank() })
    }
    var relaunchNonce by remember(params) { mutableStateOf(0) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var webCanGoBack by remember(params) { mutableStateOf(false) }
    var dynamicTitle by remember(params) { mutableStateOf<String?>(null) }
    var navStyle by remember(params) { mutableStateOf(initialNavStyle) }
    var navLoading by remember(params) { mutableStateOf(false) }
    var pageStack by remember(params) { mutableStateOf<List<String>>(emptyList()) }

    // Mutually exclusive HUD & native dialog overlays
    var hudState by remember(params) { mutableStateOf<MiniProgramHudState?>(null) }
    var hudTimerJob by remember(params) { mutableStateOf<Job?>(null) }
    var showMoreMenu by remember(params) { mutableStateOf(false) }
    var unsupportedBanner by remember(params) { mutableStateOf<MiniProgramUnsupportedCapability?>(null) }
    var phoneAuthPrompt by remember(params) { mutableStateOf<PendingPhoneAuthPrompt?>(null) }
    var phoneAuthSubmitting by remember(params) { mutableStateOf(false) }
    var modalPrompt by remember(params) { mutableStateOf<PendingModalPrompt?>(null) }
    var actionSheetPrompt by remember(params) { mutableStateOf<PendingActionSheetPrompt?>(null) }
    var pickerPrompt by remember(params) { mutableStateOf<PendingPickerPrompt?>(null) }
    var pendingMediaCallback by remember(params) { mutableStateOf<MiniProgramOneShotCallback?>(null) }

    fun resolveJsCallback(callbackId: String, payload: JSONObject) {
        if (disposed.get()) return
        val wv = webViewRef ?: return
        val quotedPayload = JSONObject.quote(payload.toString())
        val quotedId = JSONObject.quote(callbackId)
        wv.post {
            if (!disposed.get()) {
                wv.evaluateJavascript(
                    "window.__xmBridgeResolve && window.__xmBridgeResolve($quotedId, $quotedPayload);",
                    null,
                )
            }
        }
    }

    fun showToastHud(title: String, icon: String = "success", durationMs: Long = 1500L, mask: Boolean = false) {
        if (disposed.get()) return
        hudTimerJob?.cancel()
        hudState = MiniProgramHudState.Toast(title = title, icon = icon, mask = mask)
        val clamped = MiniProgramHostUiRules.normalizeToastDurationMs(durationMs)
        hudTimerJob = sessionScope.launch {
            delay(clamped)
            if (hudState is MiniProgramHudState.Toast) {
                hudState = null
            }
        }
    }

    fun showLoadingHud(title: String, mask: Boolean = true) {
        if (disposed.get()) return
        hudTimerJob?.cancel()
        hudTimerJob = null
        hudState = MiniProgramHudState.Loading(title = title, mask = mask)
    }

    fun hideHud() {
        hudTimerJob?.cancel()
        hudTimerJob = null
        hudState = null
    }

    // Status-bar icon contrast synchronization (restored cleanly on exit).
    DisposableEffect(context, view, navStyle) {
        val window = (context as? Activity)?.window
        val controller = if (window != null) WindowCompat.getInsetsController(window, view) else null
        val previousLightStatusBars = controller?.isAppearanceLightStatusBars
        if (controller != null && navStyle.backgroundArgb != null) {
            controller.isAppearanceLightStatusBars = !navStyle.lightForeground
        }
        onDispose {
            if (controller != null && previousLightStatusBars != null) {
                controller.isAppearanceLightStatusBars = previousLightStatusBars
            }
        }
    }

    val mediaPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        val cb = pendingMediaCallback ?: return@rememberLauncherForActivityResult
        pendingMediaCallback = null
        sessionScope.launch(Dispatchers.IO) {
            if (uris.isEmpty()) {
                cb.complete(JSONObject().put("error", "chooseMedia:fail cancel"))
                return@launch
            }
            val mediaDir = File(context.cacheDir, "mp_media/$sessionTempId").apply { mkdirs() }
            val paths = JSONArray()
            val filesArr = JSONArray()
            uris.take(9).forEachIndexed { idx, uri ->
                val mime = context.contentResolver.getType(uri).orEmpty()
                val ext = when {
                    mime.contains("video") -> "mp4"
                    mime.contains("png") -> "png"
                    else -> "jpg"
                }
                val dst = File(mediaDir, "pick_${System.currentTimeMillis()}_$idx.$ext")
                val copied = runCatching {
                    context.contentResolver.openInputStream(uri)?.use { inp ->
                        dst.outputStream().use { out -> inp.copyTo(out) }
                    }
                    dst.exists() && dst.length() > 0L
                }.getOrDefault(false)
                if (copied) {
                    paths.put(dst.absolutePath)
                    filesArr.put(
                        JSONObject()
                            .put("tempFilePath", dst.absolutePath)
                            .put("size", dst.length())
                            .put("fileType", if (mime.contains("video")) "video" else "image"),
                    )
                }
            }
            cb.complete(
                JSONObject()
                    .put("tempFilePaths", paths)
                    .put("tempFiles", filesArr)
                    .put("type", "mix")
                    .put("errMsg", "chooseMedia:ok"),
            )
        }
    }

    val bleBridge = remember(context, params) {
        MiniProgramBleBridge(context) { eventName, payload ->
            if (disposed.get()) return@MiniProgramBleBridge
            val wv = webViewRef ?: return@MiniProgramBleBridge
            val qName = JSONObject.quote(eventName)
            val qPayload = JSONObject.quote(payload.toString())
            wv.post {
                if (!disposed.get()) {
                    wv.evaluateJavascript(
                        "window.__xmDispatchEvent && window.__xmDispatchEvent($qName, $qPayload);",
                        null,
                    )
                }
            }
        }
    }

    val cloudAdapter = remember(session?.sessionId, session?.appId) {
        session?.let { active ->
            MiniProgramWeChatCloud(
                appId = active.appId,
                sessionId = active.sessionId,
                invokeOperateWxData = forwardedCall,
            )
        }
    }

    val cacheDir = remember(context) { MiniProgramRuntime.cacheDirPath(context) }
    val mpStoragePrefs = remember(context, params.appId, params.username) {
        context.applicationContext.getSharedPreferences(
            "mp_storage_${params.appId.ifBlank { params.username ?: "default" }.hashCode()}",
            Context.MODE_PRIVATE,
        )
    }

    fun handleBackAction() {
        val wv = webViewRef
        when {
            pageStack.size > 1 -> {
                val popped = pageStack.dropLast(1)
                pageStack = popped
                val target = popped.last()
                val quoted = JSONObject.quote(target)
                wv?.evaluateJavascript(
                    "window.__xmOnRouteChange && window.__xmOnRouteChange($quoted, ${popped.size});",
                    null,
                )
                if (wv != null && wv.canGoBack()) {
                    wv.goBack()
                    webCanGoBack = wv.canGoBack()
                }
            }
            wv != null && wv.canGoBack() -> {
                wv.goBack()
                webCanGoBack = wv.canGoBack()
            }
            else -> onClose()
        }
    }

    BackHandler(enabled = true) {
        when {
            showMoreMenu -> showMoreMenu = false
            actionSheetPrompt != null -> {
                val p = actionSheetPrompt
                actionSheetPrompt = null
                p?.callback?.complete(JSONObject().put("error", "showActionSheet:fail cancel"))
            }
            pickerPrompt != null -> {
                val p = pickerPrompt
                pickerPrompt = null
                p?.callback?.complete(JSONObject().put("error", "showPicker:fail cancel"))
            }
            modalPrompt != null -> {
                val p = modalPrompt
                modalPrompt = null
                p?.callback?.complete(
                    JSONObject().put("confirm", false).put("cancel", true).put("errMsg", "showModal:ok"),
                )
            }
            else -> handleBackAction()
        }
    }

    // Launch flow: check offline local bundle policy FIRST; never silently hit remote fallbackWebUrl.
    LaunchedEffect(params, relaunchNonce) {
        session = null
        errorMessage = null
        unsupportedBanner = null
        navStyle = initialNavStyle
        navLoading = false
        webCanGoBack = false
        launchStage = "正在检查本地离线资源…"
        launchProgress = 0.25f

        val strategy = MiniProgramBuiltInLaunchPolicy.resolve(
            appId = params.appId,
            username = params.username,
            isBuiltInDemo = params.isBuiltInDemo,
            fallbackWebUrl = params.webUrl,
            assetExists = { assetPath ->
                runCatching { context.assets.open(assetPath).use { true } }.getOrDefault(false)
            },
        )

        when (strategy) {
            is MiniProgramLaunchStrategy.LocalOfflineBundle -> {
                explicitFallbackUrl = strategy.explicitFallbackWebUrl
                launchProgress = 1f
                val resolvedTitle = params.title?.takeIf { it.isNotBlank() } ?: when (strategy.app.appId) {
                    MiniProgramBuiltIns.silentEarth.appId -> "寂静地球 · Silent Earth"
                    MiniProgramBuiltIns.howToLiveBetter.appId -> "更好生活指南"
                    else -> strategy.app.appId
                }
                session = MiniProgramLaunchedSession(
                    sessionId = strategy.app.sessionId,
                    appId = strategy.app.appId,
                    title = resolvedTitle,
                    entryPath = "/${MiniProgramLocalAssetRouter.ENTRY_FILE}",
                    version = 1,
                    localBundleSubdirectory = strategy.subdirectory,
                    localEntryUrl = strategy.entryUrl,
                    explicitFallbackWebUrl = strategy.explicitFallbackWebUrl,
                )
                dynamicTitle = resolvedTitle
                pageStack = listOf(strategy.entryUrl)
                return@LaunchedEffect
            }
            is MiniProgramLaunchStrategy.MissingLocalBundle -> {
                explicitFallbackUrl = strategy.explicitFallbackWebUrl
                errorMessage = strategy.userMessage
                return@LaunchedEffect
            }
            is MiniProgramLaunchStrategy.RuntimeLaunch -> {
                explicitFallbackUrl = strategy.explicitFallbackWebUrl
            }
        }

        launchStage = "正在获取小程序包与运行配置…"
        val launchId = "mp_${UUID.randomUUID().toString().replace("-", "").take(12)}"
        val progressPoller = launch {
            while (session == null && errorMessage == null) {
                delay(350)
                val progressReply = runCatching {
                    featureCall(
                        JSONObject().apply {
                            put("action", "miniprogram_launch_progress")
                            put("launch_id", launchId)
                        },
                    )
                }.getOrNull() ?: continue
                val progressObj = progressReply.optJSONObject("progress") ?: progressReply
                val stage = progressObj.optString("stage").ifBlank { progressObj.optString("message") }
                if (stage.isNotBlank()) launchStage = stage
                val ratio = progressObj.optDouble("progress", -1.0)
                if (ratio in 0.0..1.0) launchProgress = ratio.toFloat()
            }
        }

        val reply = runCatching {
            forwardedCall(
                JSONObject().apply {
                    put("action", "miniprogram_launch")
                    put("launch", params.toLaunchJson(accountUsername, accountDisplayName))
                    put("cache_dir", cacheDir)
                    put("launch_id", launchId)
                },
            )
        }.getOrElse { failure ->
            progressPoller.cancel()
            errorMessage = failure.message ?: "启动小程序失败"
            return@LaunchedEffect
        }

        progressPoller.cancel()
        if (reply.optString("kind") == "problem") {
            errorMessage = reply.optString("message").ifBlank { reply.optString("code", "启动失败") }
            return@LaunchedEffect
        }

        val launched = MiniProgramRuntime.parseLaunchedSession(reply, params.title ?: params.appId)
        if (launched == null) {
            errorMessage = "未返回有效的小程序会话信息"
            return@LaunchedEffect
        }
        launchProgress = 1f
        session = launched.copy(explicitFallbackWebUrl = explicitFallbackUrl)
        dynamicTitle = launched.title
        pageStack = listOf(params.pagePath?.takeIf { it.isNotBlank() } ?: launched.entryPath)
    }

    // Thorough teardown & leak cleanup on exit/dispose.
    DisposableEffect(params) {
        onDispose {
            disposed.set(true)
            hudTimerJob?.cancel()
            hudTimerJob = null
            hudState = null

            // Cancel any pending one-shot callbacks so nothing hangs or leaks.
            modalPrompt?.callback?.complete(JSONObject().put("error", "showModal:fail host closed"))
            modalPrompt = null
            actionSheetPrompt?.callback?.complete(JSONObject().put("error", "showActionSheet:fail host closed"))
            actionSheetPrompt = null
            pickerPrompt?.callback?.complete(JSONObject().put("error", "showPicker:fail host closed"))
            pickerPrompt = null
            pendingMediaCallback?.complete(JSONObject().put("error", "chooseMedia:fail host closed"))
            pendingMediaCallback = null
            phoneAuthPrompt?.callback?.complete(JSONObject().put("error", "getPhoneNumber:fail host closed"))
            phoneAuthPrompt = null

            sessionScope.cancel()
            bleBridge.teardown()
            MiniProgramDeviceApis.resetWindowEffects(context)

            val wv = webViewRef
            webViewRef = null
            if (wv != null) {
                teardownWebViewSafely(wv)
            }

            // Clean up session-scoped temp media cache files without blocking the main thread.
            val tempDir = File(context.cacheDir, "mp_media/$sessionTempId")
            if (tempDir.exists()) {
                CoroutineScope(Dispatchers.IO).launch {
                    runCatching { tempDir.deleteRecursively() }
                }
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.cardBackground),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            val activeTitle = dynamicTitle ?: session?.title ?: params.title ?: params.appId
            val activeSubtitle = session?.let { s ->
                val badge = if (s.localBundleSubdirectory != null) "离线版" else "v${s.version}"
                val depthInfo = if (pageStack.size > 1) " · 第${pageStack.size}页" else ""
                "$badge$depthInfo"
            }

            MiniProgramHostTopBar(
                title = activeTitle,
                subtitle = activeSubtitle,
                showBack = true,
                navLoading = navLoading,
                style = navStyle,
                onBack = ::handleBackAction,
                onMore = { showMoreMenu = true },
                onClose = onClose,
            )

            unsupportedBanner?.let { cap ->
                MiniProgramCapabilityDegradationBanner(
                    capability = cap,
                    onDismiss = { unsupportedBanner = null },
                )
            }

            when {
                errorMessage != null -> {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(24.dp),
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        PyEmptyState(
                            icon = PyIcons.warning,
                            title = "无法打开小程序",
                            description = errorMessage,
                        )
                        Spacer(modifier = Modifier.height(16.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            PyPrimaryButton(
                                text = "重试",
                                onClick = {
                                    val old = webViewRef
                                    webViewRef = null
                                    if (old != null) teardownWebViewSafely(old)
                                    relaunchNonce++
                                },
                            )
                            val webFallback = explicitFallbackUrl
                            if (!webFallback.isNullOrBlank() && onOpenFallbackWebUrl != null) {
                                PySecondaryButton(
                                    text = "网页版打开",
                                    onClick = {
                                        onClose()
                                        onOpenFallbackWebUrl(webFallback, activeTitle)
                                    },
                                )
                            }
                        }
                    }
                }
                session == null -> {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(32.dp),
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        CircularProgressIndicator(color = colors.accent)
                        Spacer(modifier = Modifier.height(18.dp))
                        Text(
                            text = params.title ?: params.appId,
                            style = type.headline,
                            color = colors.primaryText,
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = launchStage,
                            style = type.footnote,
                            color = colors.secondaryText,
                        )
                        Spacer(modifier = Modifier.height(14.dp))
                        LinearProgressIndicator(
                            progress = { launchProgress },
                            modifier = Modifier.fillMaxWidth(0.65f),
                            color = colors.accent,
                        )
                    }
                }
                else -> {
                    val activeSession = session!!
                    val launchUrl = activeSession.localEntryUrl
                        ?: "${MiniProgramRuntime.VIRTUAL_ORIGIN}${activeSession.entryPath}"

                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { ctx ->
                            WebView(ctx).apply {
                                settings.javaScriptEnabled = true
                                settings.domStorageEnabled = true
                                settings.databaseEnabled = true
                                settings.allowFileAccess = false
                                settings.allowContentAccess = false
                                settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW

                                val jsBridge = object {
                                    @JavascriptInterface
                                    fun invoke(callbackId: String, method: String, paramsJson: String) {
                                        if (disposed.get()) return
                                        sessionScope.launch(Dispatchers.IO) {
                                            if (disposed.get()) return@launch
                                            val parsedParams = runCatching {
                                                JSONObject(paramsJson.ifBlank { "{}" })
                                            }.getOrElse { JSONObject() }

                                            // 1. Explicit capability degradation (NO silent no-op, NO fake success).
                                            val unsupported = MiniProgramUnsupportedCapabilities.match(method, parsedParams)
                                            if (unsupported != null) {
                                                post {
                                                    if (!disposed.get()) {
                                                        unsupportedBanner = unsupported
                                                        showToastHud(unsupported.title, icon = "error", durationMs = 2200L)
                                                    }
                                                }
                                                resolveJsCallback(
                                                    callbackId,
                                                    MiniProgramUnsupportedCapabilities.buildErrorPayload(method, unsupported),
                                                )
                                                return@launch
                                            }

                                            // 2. openBusinessView -> native phone fallback rule.
                                            if (method == "openBusinessView" &&
                                                MiniProgramRuntime.shouldFallbackOpenBusinessViewToNativePhone(
                                                    parsedParams.optString("businessType"),
                                                )
                                            ) {
                                                resolveJsCallback(
                                                    callbackId,
                                                    JSONObject(MiniProgramRuntime.OPEN_BUSINESS_VIEW_NATIVE_PHONE_FALLBACK_JSON),
                                                )
                                                return@launch
                                            }

                                            val localHandled: JSONObject? = when (method) {
                                                "getSystemInfo", "getSystemInfoSync" -> {
                                                    buildMiniProgramSystemInfo(ctx)
                                                }
                                                "setNavigationBarTitle" -> {
                                                    val title = parsedParams.optString("title")
                                                    if (title.isNotBlank()) {
                                                        post { if (!disposed.get()) dynamicTitle = title }
                                                    }
                                                    JSONObject().put("errMsg", "setNavigationBarTitle:ok")
                                                }
                                                "setNavigationBarColor" -> {
                                                    val nextStyle = MiniProgramHostUiRules.resolveNavigationBarStyle(
                                                        backgroundHex = parsedParams.optString("backgroundColor").ifBlank { null },
                                                        frontColorHex = parsedParams.optString("frontColor").ifBlank { null },
                                                        fallbackLightForeground = navStyle.lightForeground,
                                                    )
                                                    post { if (!disposed.get()) navStyle = nextStyle }
                                                    JSONObject().put("errMsg", "setNavigationBarColor:ok")
                                                }
                                                "showNavigationBarLoading" -> {
                                                    post { if (!disposed.get()) navLoading = true }
                                                    JSONObject().put("errMsg", "showNavigationBarLoading:ok")
                                                }
                                                "hideNavigationBarLoading" -> {
                                                    post { if (!disposed.get()) navLoading = false }
                                                    JSONObject().put("errMsg", "hideNavigationBarLoading:ok")
                                                }
                                                "showToast" -> {
                                                    val msg = parsedParams.optString("title")
                                                    val icon = parsedParams.optString("icon", "success")
                                                    val duration = parsedParams.optLong("duration", 1500L)
                                                    val mask = parsedParams.optBoolean("mask", false)
                                                    if (msg.isNotBlank()) {
                                                        post { showToastHud(msg, icon = icon, durationMs = duration, mask = mask) }
                                                    }
                                                    JSONObject().put("errMsg", "showToast:ok")
                                                }
                                                "hideToast" -> {
                                                    post {
                                                        if (hudState is MiniProgramHudState.Toast) hideHud()
                                                    }
                                                    JSONObject().put("errMsg", "hideToast:ok")
                                                }
                                                "showLoading" -> {
                                                    val msg = parsedParams.optString("title").ifBlank { "加载中…" }
                                                    val mask = parsedParams.optBoolean("mask", true)
                                                    post { showLoadingHud(msg, mask = mask) }
                                                    JSONObject().put("errMsg", "showLoading:ok")
                                                }
                                                "hideLoading" -> {
                                                    post {
                                                        if (hudState is MiniProgramHudState.Loading) hideHud()
                                                    }
                                                    JSONObject().put("errMsg", "hideLoading:ok")
                                                }
                                                "showActionSheet" -> {
                                                    val rawItems = parsedParams.optJSONArray("itemList")
                                                    val items = buildList {
                                                        if (rawItems != null) {
                                                            for (i in 0 until rawItems.length()) {
                                                                val entry = rawItems.optString(i).trim()
                                                                if (entry.isNotEmpty()) add(entry)
                                                            }
                                                        }
                                                    }
                                                    if (items.isEmpty()) {
                                                        JSONObject().put("error", "showActionSheet:fail empty itemList")
                                                    } else {
                                                        val cb = MiniProgramOneShotCallback(callbackId, ::resolveJsCallback)
                                                        val alertText = parsedParams.optString("alertText").ifBlank { null }
                                                        val itemColor = MiniProgramHostUiRules.parseHexColorArgb(
                                                            parsedParams.optString("itemColor").ifBlank { null },
                                                        )
                                                        post {
                                                            if (disposed.get()) {
                                                                cb.complete(JSONObject().put("error", "showActionSheet:fail host closed"))
                                                            } else {
                                                                actionSheetPrompt?.callback?.complete(
                                                                    JSONObject().put("error", "showActionSheet:fail superseded"),
                                                                )
                                                                actionSheetPrompt = PendingActionSheetPrompt(
                                                                    callback = cb,
                                                                    alertText = alertText,
                                                                    items = items,
                                                                    itemColorArgb = itemColor,
                                                                )
                                                            }
                                                        }
                                                        return@launch
                                                    }
                                                }
                                                "showPicker", "openPicker" -> {
                                                    val rawRange = parsedParams.optJSONArray("range")
                                                        ?: parsedParams.optJSONArray("items")
                                                    val items = buildList {
                                                        if (rawRange != null) {
                                                            for (i in 0 until rawRange.length()) {
                                                                add(rawRange.optString(i))
                                                            }
                                                        }
                                                    }
                                                    if (items.isEmpty()) {
                                                        JSONObject().put("error", "$method:fail empty range")
                                                    } else {
                                                        val cb = MiniProgramOneShotCallback(callbackId, ::resolveJsCallback)
                                                        val title = parsedParams.optString("title").ifBlank { "选择项目" }
                                                        val initialIndex = parsedParams.optInt("value", 0)
                                                        post {
                                                            if (disposed.get()) {
                                                                cb.complete(JSONObject().put("error", "$method:fail host closed"))
                                                            } else {
                                                                pickerPrompt?.callback?.complete(
                                                                    JSONObject().put("error", "$method:fail superseded"),
                                                                )
                                                                pickerPrompt = PendingPickerPrompt(
                                                                    callback = cb,
                                                                    title = title,
                                                                    items = items,
                                                                    initialIndex = initialIndex,
                                                                )
                                                            }
                                                        }
                                                        return@launch
                                                    }
                                                }
                                                "showModal" -> {
                                                    val cb = MiniProgramOneShotCallback(callbackId, ::resolveJsCallback)
                                                    post {
                                                        if (disposed.get()) {
                                                            cb.complete(JSONObject().put("error", "showModal:fail host closed"))
                                                        } else {
                                                            modalPrompt?.callback?.complete(
                                                                JSONObject().put("error", "showModal:fail superseded"),
                                                            )
                                                            modalPrompt = PendingModalPrompt(
                                                                callback = cb,
                                                                title = parsedParams.optString("title").ifBlank { "提示" },
                                                                content = parsedParams.optString("content"),
                                                                confirmText = parsedParams.optString("confirmText").ifBlank { "确定" },
                                                                cancelText = parsedParams.optString("cancelText").ifBlank { "取消" },
                                                                showCancel = parsedParams.optBoolean("showCancel", true),
                                                                confirmColorArgb = MiniProgramHostUiRules.parseHexColorArgb(
                                                                    parsedParams.optString("confirmColor").ifBlank { null },
                                                                ),
                                                                cancelColorArgb = MiniProgramHostUiRules.parseHexColorArgb(
                                                                    parsedParams.optString("cancelColor").ifBlank { null },
                                                                ),
                                                                editable = parsedParams.optBoolean("editable", false),
                                                                placeholderText = parsedParams.optString("placeholderText"),
                                                            )
                                                        }
                                                    }
                                                    return@launch
                                                }
                                                "navigateTo" -> {
                                                    val url = parsedParams.optString("url")
                                                    if (url.isNotBlank()) {
                                                        post {
                                                            if (!disposed.get()) {
                                                                pageStack = (pageStack + url).takeLast(10)
                                                                evaluateJavascript(
                                                                    "window.__xmOnRouteChange && window.__xmOnRouteChange(${JSONObject.quote(url)}, ${pageStack.size});",
                                                                    null,
                                                                )
                                                            }
                                                        }
                                                    }
                                                    JSONObject().put("errMsg", "navigateTo:ok")
                                                }
                                                "redirectTo" -> {
                                                    val url = parsedParams.optString("url")
                                                    if (url.isNotBlank()) {
                                                        post {
                                                            if (!disposed.get()) {
                                                                pageStack = pageStack.dropLast(1) + url
                                                                evaluateJavascript(
                                                                    "window.__xmOnRouteChange && window.__xmOnRouteChange(${JSONObject.quote(url)}, ${pageStack.size});",
                                                                    null,
                                                                )
                                                            }
                                                        }
                                                    }
                                                    JSONObject().put("errMsg", "redirectTo:ok")
                                                }
                                                "reLaunch", "switchTab" -> {
                                                    val url = parsedParams.optString("url")
                                                    if (url.isNotBlank()) {
                                                        post {
                                                            if (!disposed.get()) {
                                                                pageStack = listOf(url)
                                                                evaluateJavascript(
                                                                    "window.__xmOnRouteChange && window.__xmOnRouteChange(${JSONObject.quote(url)}, 1);",
                                                                    null,
                                                                )
                                                            }
                                                        }
                                                    }
                                                    JSONObject().put("errMsg", "$method:ok")
                                                }
                                                "navigateBack" -> {
                                                    val delta = parsedParams.optInt("delta", 1).coerceAtLeast(1)
                                                    post {
                                                        if (!disposed.get()) {
                                                            val remaining = if (pageStack.size > delta) {
                                                                pageStack.dropLast(delta)
                                                            } else {
                                                                pageStack.take(1)
                                                            }
                                                            pageStack = remaining
                                                            val top = remaining.lastOrNull().orEmpty()
                                                            evaluateJavascript(
                                                                "window.__xmOnRouteChange && window.__xmOnRouteChange(${JSONObject.quote(top)}, ${remaining.size});",
                                                                null,
                                                            )
                                                        }
                                                    }
                                                    JSONObject().put("errMsg", "navigateBack:ok")
                                                }
                                                "setStorage", "setStorageSync" -> {
                                                    val key = parsedParams.optString("key")
                                                    if (key.isNotBlank()) {
                                                        mpStoragePrefs.edit()
                                                            .putString(key, MiniProgramStorageCodec.encodeValue(parsedParams.opt("data")))
                                                            .apply()
                                                    }
                                                    JSONObject().put("errMsg", "$method:ok")
                                                }
                                                "getStorage", "getStorageSync" -> {
                                                    val key = parsedParams.optString("key")
                                                    val value = if (key.isNotBlank()) mpStoragePrefs.getString(key, null) else null
                                                    val decoded = MiniProgramStorageCodec.decodeStored(value)
                                                    JSONObject().put("data", decoded?.value ?: JSONObject.NULL).put("errMsg", "$method:ok")
                                                }
                                                "removeStorage", "removeStorageSync" -> {
                                                    val key = parsedParams.optString("key")
                                                    if (key.isNotBlank()) mpStoragePrefs.edit().remove(key).apply()
                                                    JSONObject().put("errMsg", "$method:ok")
                                                }
                                                "clearStorage", "clearStorageSync" -> {
                                                    mpStoragePrefs.edit().clear().apply()
                                                    JSONObject().put("errMsg", "$method:ok")
                                                }
                                                "setClipboardData" -> {
                                                    val data = parsedParams.optString("data")
                                                    post {
                                                        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                                        cm?.setPrimaryClip(ClipData.newPlainText("miniprogram", data))
                                                        showToastHud("内容已复制", icon = "success", durationMs = 1500L)
                                                    }
                                                    JSONObject().put("errMsg", "setClipboardData:ok")
                                                }
                                                "getClipboardData" -> {
                                                    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                                    val text = cm?.primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
                                                    JSONObject().put("data", text).put("errMsg", "getClipboardData:ok")
                                                }
                                                "getPhoneNumber", "getRealtimePhoneNumber", "weappGetPhoneNumber" -> {
                                                    val openType = if (
                                                        method == "getRealtimePhoneNumber" ||
                                                        parsedParams.optString("openType") == "getRealtimePhoneNumber"
                                                    ) {
                                                        "getRealtimePhoneNumber"
                                                    } else {
                                                        "getPhoneNumber"
                                                    }
                                                    val prepReply = runCatching {
                                                        forwardedCall(
                                                            JSONObject().apply {
                                                                put("action", "miniprogram_bridge")
                                                                put("session_id", activeSession.sessionId)
                                                                put("method", "getPhoneNumberPrepare")
                                                                put("params", JSONObject().put("openType", openType))
                                                            },
                                                        )
                                                    }.getOrElse { failure ->
                                                        JSONObject().put("error", failure.message ?: "getPhoneNumber:fail")
                                                    }
                                                    val resultObj = prepReply.optJSONObject("result") ?: prepReply
                                                    val token = resultObj.optString("token")
                                                    if (token.isNotBlank()) {
                                                        val cb = MiniProgramOneShotCallback(callbackId, ::resolveJsCallback)
                                                        post {
                                                            if (disposed.get()) {
                                                                cb.complete(JSONObject().put("error", "getPhoneNumber:fail host closed"))
                                                            } else {
                                                                phoneAuthPrompt?.callback?.complete(
                                                                    JSONObject().put("error", "getPhoneNumber:fail superseded"),
                                                                )
                                                                phoneAuthPrompt = PendingPhoneAuthPrompt(
                                                                    callback = cb,
                                                                    sessionId = activeSession.sessionId,
                                                                    token = token,
                                                                    appName = resultObj.optString("appName").ifBlank {
                                                                        dynamicTitle ?: activeSession.title
                                                                    },
                                                                    maskedMobile = resultObj.optString("maskedMobile").ifBlank { "微信绑定手机号" },
                                                                    subLabel = resultObj.optString("subLabel").ifBlank { "微信绑定号码" },
                                                                    isRealtime = openType == "getRealtimePhoneNumber",
                                                                )
                                                            }
                                                        }
                                                        return@launch
                                                    }
                                                    prepReply
                                                }
                                                "getLocation" -> MiniProgramDeviceApis.getLocation(ctx)
                                                "getNetworkType" -> MiniProgramDeviceApis.getNetworkType(ctx)
                                                "getBatteryInfo", "getBatteryInfoSync" -> MiniProgramDeviceApis.getBatteryInfo(ctx)
                                                "vibrateShort" -> MiniProgramDeviceApis.vibrate(
                                                    ctx,
                                                    isLong = false,
                                                    intensity = parsedParams.optString("type", "medium"),
                                                )
                                                "vibrateLong" -> MiniProgramDeviceApis.vibrate(ctx, isLong = true)
                                                "setKeepScreenOn" -> MiniProgramDeviceApis.setKeepScreenOn(
                                                    ctx,
                                                    parsedParams.optBoolean("keepScreenOn", false),
                                                )
                                                "setScreenBrightness" -> MiniProgramDeviceApis.setScreenBrightness(
                                                    ctx,
                                                    parsedParams.optDouble("value", 0.5).toFloat(),
                                                )
                                                "getScreenBrightness" -> MiniProgramDeviceApis.getScreenBrightness(ctx)
                                                "chooseImage", "chooseMedia" -> {
                                                    val mediaTypes = parsedParams.optJSONArray("mediaType")
                                                    val wantsVideo = mediaTypes != null && (0 until mediaTypes.length()).any {
                                                        mediaTypes.optString(it).equals("video", ignoreCase = true)
                                                    }
                                                    val mimes = if (wantsVideo) arrayOf("image/*", "video/*") else arrayOf("image/*")
                                                    val cb = MiniProgramOneShotCallback(callbackId, ::resolveJsCallback)
                                                    post {
                                                        if (disposed.get()) {
                                                            cb.complete(JSONObject().put("error", "$method:fail host closed"))
                                                        } else {
                                                            pendingMediaCallback?.complete(
                                                                JSONObject().put("error", "$method:fail superseded"),
                                                            )
                                                            pendingMediaCallback = cb
                                                            runCatching { mediaPickerLauncher.launch(mimes) }.onFailure { err ->
                                                                pendingMediaCallback = null
                                                                cb.complete(
                                                                    JSONObject().put("error", "$method:fail ${err.message}"),
                                                                )
                                                            }
                                                        }
                                                    }
                                                    return@launch
                                                }
                                                else -> {
                                                    when {
                                                        method.startsWith("cloud.") || method == "callFunction" || method.startsWith("cloudDb") -> {
                                                            cloudAdapter?.handleMethod(method, parsedParams)
                                                                ?: JSONObject().put("error", "$method:fail cloud adapter unavailable")
                                                        }
                                                        else -> bleBridge.handle(method, parsedParams)
                                                    }
                                                }
                                            }

                                            val reply = localHandled ?: if (activeSession.localBundleSubdirectory != null) {
                                                JSONObject().put("error", "$method:fail unsupported in offline bundle")
                                            } else {
                                                runCatching {
                                                    forwardedCall(
                                                        JSONObject().apply {
                                                            put("action", "miniprogram_bridge")
                                                            put("session_id", activeSession.sessionId)
                                                            put("method", method)
                                                            put("params", parsedParams)
                                                        },
                                                    )
                                                }.getOrElse { failure ->
                                                    JSONObject().put("error", failure.message ?: "bridge_error")
                                                }
                                            }
                                            resolveJsCallback(callbackId, reply)
                                        }
                                    }

                                    @JavascriptInterface
                                    fun invokeSync(method: String, paramsJson: String): String {
                                        val reply = if (disposed.get()) {
                                            JSONObject().put("error", "host closed").put("errMsg", "$method:fail host closed")
                                        } else {
                                            runCatching {
                                                val params = JSONObject(paramsJson.ifBlank { "{}" })
                                                when (method) {
                                                    "getSystemInfoSync", "getSystemInfo" -> JSONObject()
                                                        .put("data", buildMiniProgramSystemInfo(ctx))
                                                        .put("errMsg", "$method:ok")
                                                    "setStorageSync", "setStorage" -> {
                                                        val key = params.optString("key")
                                                        if (key.isBlank()) {
                                                            JSONObject().put("error", "$method:fail key required")
                                                        } else {
                                                            mpStoragePrefs.edit()
                                                                .putString(key, MiniProgramStorageCodec.encodeValue(params.opt("data")))
                                                                .apply()
                                                            JSONObject().put("errMsg", "$method:ok")
                                                        }
                                                    }
                                                    "getStorageSync", "getStorage" -> {
                                                        val key = params.optString("key")
                                                        val stored = if (key.isNotBlank()) mpStoragePrefs.getString(key, null) else null
                                                        val decoded = MiniProgramStorageCodec.decodeStored(stored)
                                                        JSONObject()
                                                            .put("data", decoded?.value ?: JSONObject.NULL)
                                                            .put("errMsg", "$method:ok")
                                                    }
                                                    "removeStorageSync", "removeStorage" -> {
                                                        val key = params.optString("key")
                                                        if (key.isNotBlank()) mpStoragePrefs.edit().remove(key).apply()
                                                        JSONObject().put("errMsg", "$method:ok")
                                                    }
                                                    "clearStorageSync", "clearStorage" -> {
                                                        mpStoragePrefs.edit().clear().apply()
                                                        JSONObject().put("errMsg", "$method:ok")
                                                    }
                                                    else -> JSONObject().put("error", "$method:fail unsupported sync method")
                                                }
                                            }.getOrElse { err ->
                                                JSONObject().put(
                                                    "error",
                                                    "$method:fail ${err.message ?: "sync_bridge_error"}",
                                                )
                                            }
                                        }
                                        return reply.toString()
                                    }
                                }
                                addJavascriptInterface(jsBridge, "AndroidMiniProgramBridge")

                                webChromeClient = object : WebChromeClient() {
                                    override fun onReceivedTitle(view: WebView?, title: String?) {
                                        val clean = title?.trim().orEmpty()
                                        if (clean.isNotEmpty() && !clean.startsWith("http") && !disposed.get()) {
                                            dynamicTitle = clean
                                        }
                                    }
                                }

                                webViewClient = object : WebViewClient() {
                                    override fun shouldInterceptRequest(
                                        view: WebView?,
                                        request: WebResourceRequest?,
                                    ): WebResourceResponse? {
                                        val uri = request?.url ?: return null

                                        // 1. Offline bundled assets via virtual HTTPS host.
                                        when (
                                            val route = MiniProgramLocalAssetRouter.resolveRequest(
                                                scheme = uri.scheme,
                                                host = uri.host,
                                                rawPath = uri.encodedPath,
                                                allowedSubdirectory = activeSession.localBundleSubdirectory,
                                                allowAnySubdirectory = activeSession.localBundleSubdirectory != null,
                                            )
                                        ) {
                                            is LocalAssetRouteResult.Rejected -> {
                                                return WebResourceResponse(
                                                    "text/plain",
                                                    "UTF-8",
                                                    403,
                                                    "Forbidden",
                                                    emptyMap(),
                                                    ByteArrayInputStream(route.reason.toByteArray(Charsets.UTF_8)),
                                                )
                                            }
                                            is LocalAssetRouteResult.Resolved -> {
                                                val stream = runCatching {
                                                    ctx.assets.open(route.assetPath)
                                                }.getOrNull() ?: return WebResourceResponse(
                                                    "text/plain",
                                                    "UTF-8",
                                                    404,
                                                    "Not Found",
                                                    MiniProgramLocalAssetRouter.responseHeaders(),
                                                    ByteArrayInputStream("Asset not found: ${route.relativePath}".toByteArray(Charsets.UTF_8)),
                                                )
                                                return WebResourceResponse(
                                                    route.mimeType,
                                                    route.encoding,
                                                    200,
                                                    "OK",
                                                    MiniProgramLocalAssetRouter.responseHeaders(),
                                                    stream,
                                                )
                                            }
                                            LocalAssetRouteResult.NotIntercepted -> Unit
                                        }

                                        // 2. Runtime Rust-hosted assets via miniprogram.local.
                                        if (uri.host != MiniProgramRuntime.VIRTUAL_HOST) {
                                            return super.shouldInterceptRequest(view, request)
                                        }
                                        val assetPath = uri.encodedPath?.ifBlank { activeSession.entryPath }
                                            ?: activeSession.entryPath
                                        val reply = runCatching {
                                            runBlocking(Dispatchers.IO) {
                                                forwardedCall(
                                                    JSONObject().apply {
                                                        put("action", "miniprogram_asset")
                                                        put("session_id", activeSession.sessionId)
                                                        put("path", assetPath)
                                                    },
                                                )
                                            }
                                        }.getOrNull() ?: return WebResourceResponse(
                                            "text/plain",
                                            "UTF-8",
                                            404,
                                            "Not Found",
                                            emptyMap(),
                                            ByteArrayInputStream(ByteArray(0)),
                                        )
                                        val payload = MiniProgramRuntime.parseAssetReply(reply, assetPath)
                                            ?: return WebResourceResponse(
                                                "text/plain",
                                                "UTF-8",
                                                404,
                                                "Not Found",
                                                emptyMap(),
                                                ByteArrayInputStream(ByteArray(0)),
                                            )
                                        return WebResourceResponse(
                                            payload.mimeType,
                                            payload.encoding,
                                            200,
                                            "OK",
                                            mapOf(
                                                "Access-Control-Allow-Origin" to MiniProgramRuntime.VIRTUAL_ORIGIN,
                                                "Cache-Control" to "no-store",
                                            ),
                                            ByteArrayInputStream(payload.bytes),
                                        )
                                    }

                                    override fun onPageFinished(view: WebView?, url: String?) {
                                        if (disposed.get()) return
                                        webCanGoBack = view?.canGoBack() == true
                                        view?.evaluateJavascript(MiniProgramRuntime.BRIDGE_BOOTSTRAP_JS, null)
                                    }

                                    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                        super.onPageStarted(view, url, favicon)
                                        // Install window.wx before first-paint page scripts can call sync APIs.
                                        if (!disposed.get()) {
                                            view?.evaluateJavascript(MiniProgramRuntime.BRIDGE_BOOTSTRAP_JS, null)
                                        }
                                    }

                                    override fun onReceivedError(
                                        view: WebView?,
                                        request: WebResourceRequest?,
                                        error: WebResourceError?,
                                    ) {
                                        if (request?.isForMainFrame == true && !disposed.get()) {
                                            val desc = error?.description?.toString().orEmpty().ifBlank { "页面加载失败" }
                                            errorMessage = "离线页面加载失败：$desc"
                                        }
                                    }

                                    override fun shouldOverrideUrlLoading(
                                        view: WebView?,
                                        request: WebResourceRequest?,
                                    ): Boolean {
                                        val uri: Uri = request?.url ?: return false
                                        if (MiniProgramLocalAssetRouter.isLocalAssetHost(uri.host)) {
                                            val route = MiniProgramLocalAssetRouter.resolveRequest(
                                                scheme = uri.scheme,
                                                host = uri.host,
                                                rawPath = uri.encodedPath,
                                                allowedSubdirectory = activeSession.localBundleSubdirectory,
                                                allowAnySubdirectory = activeSession.localBundleSubdirectory != null,
                                            )
                                            return route !is LocalAssetRouteResult.Resolved
                                        }
                                        if (uri.host == MiniProgramRuntime.VIRTUAL_HOST) return false
                                        val scheme = uri.scheme?.lowercase()
                                        if (scheme == "http" || scheme == "https") {
                                            if (activeSession.localBundleSubdirectory != null && onOpenFallbackWebUrl != null) {
                                                onOpenFallbackWebUrl(uri.toString(), activeTitle)
                                                return true
                                            }
                                            return false
                                        }
                                        return true
                                    }
                                }

                                webViewRef = this
                                loadUrl(launchUrl)
                            }
                        },
                    )
                }
            }
        }

        hudState?.let { hud ->
            MiniProgramHudOverlay(hud = hud)
        }
    }

    if (showMoreMenu) {
        val currentTitle = dynamicTitle ?: session?.title ?: params.title ?: params.appId
        MiniProgramMoreMenuDialog(
            title = currentTitle,
            appId = session?.appId ?: params.appId,
            isOfflineBundle = session?.localBundleSubdirectory != null,
            explicitFallbackWebUrl = explicitFallbackUrl,
            onRelaunch = {
                val old = webViewRef
                webViewRef = null
                if (old != null) teardownWebViewSafely(old)
                relaunchNonce++
            },
            onOpenFallbackWebUrl = onOpenFallbackWebUrl?.let { openWeb ->
                { url ->
                    onClose()
                    openWeb(url, currentTitle)
                }
            },
            onCopyAppId = {
                val id = session?.appId ?: params.appId
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("miniprogram_appid", id))
                showToastHud("已复制 AppID", icon = "success")
            },
            onClearStorage = {
                mpStoragePrefs.edit().clear().apply()
                webViewRef?.evaluateJavascript("try{localStorage.clear();sessionStorage.clear();}catch(e){}", null)
                showToastHud("已清除本地缓存", icon = "success")
            },
            onDismiss = { showMoreMenu = false },
        )
    }

    phoneAuthPrompt?.let { prompt ->
        fun submitDecision(allow: Boolean) {
            if (phoneAuthSubmitting) return
            phoneAuthSubmitting = true
            sessionScope.launch(Dispatchers.IO) {
                val confirmReply = runCatching {
                    forwardedCall(
                        JSONObject().apply {
                            put("action", "miniprogram_bridge")
                            put("session_id", prompt.sessionId)
                            put("method", "getPhoneNumberConfirm")
                            put(
                                "params",
                                JSONObject()
                                    .put("token", prompt.token)
                                    .put("allow", allow),
                            )
                        },
                    )
                }.getOrElse { failure ->
                    JSONObject().put("error", failure.message ?: "getPhoneNumber:fail")
                }
                prompt.callback.complete(confirmReply)
                sessionScope.launch(Dispatchers.Main.immediate) {
                    phoneAuthSubmitting = false
                    phoneAuthPrompt = null
                }
            }
        }

        PyDialog(
            title = "申请获取你的手机号",
            onDismiss = { submitDecision(false) },
            size = PyDialogSize.Sm,
            actions = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    PyPrimaryButton(
                        text = if (phoneAuthSubmitting) "确认中…" else "允许",
                        enabled = !phoneAuthSubmitting,
                        onClick = { submitDecision(true) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    PySecondaryButton(
                        text = "拒绝",
                        enabled = !phoneAuthSubmitting,
                        onClick = { submitDecision(false) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "「${prompt.appName}」申请获取你的${if (prompt.isRealtime) "实时验证" else ""}手机号",
                    style = type.body,
                    color = colors.primaryText,
                )
                PyRowDivider()
                Text(
                    text = prompt.maskedMobile,
                    style = type.headline,
                    color = colors.primaryText,
                )
                Text(
                    text = prompt.subLabel,
                    style = type.caption,
                    color = colors.secondaryText,
                )
            }
        }
    }

    modalPrompt?.let { modal ->
        MiniProgramModalDialog(
            modal = modal,
            onResolved = { modalPrompt = null },
        )
    }

    actionSheetPrompt?.let { sheet ->
        MiniProgramActionSheetDialog(
            prompt = sheet,
            onResolved = { actionSheetPrompt = null },
        )
    }

    pickerPrompt?.let { picker ->
        MiniProgramPickerDialog(
            prompt = picker,
            onResolved = { pickerPrompt = null },
        )
    }
}

/**
 * 完整安全销毁单个 WebView 实例：
 * - 注销 JSBridge 接口、清空监听与 client；
 * - 停止加载与音视频媒体播放（仅调用该实例的 `onPause()`，不使用会冻结其他 WebView 的全局 `pauseTimers()`）；
 * - 加载 `about:blank`、从父 ViewGroup 摘除并 `destroy()`。
 */
private fun teardownWebViewSafely(webView: WebView) {
    runCatching { webView.removeJavascriptInterface("AndroidMiniProgramBridge") }
    runCatching {
        webView.evaluateJavascript(
            "try{document.querySelectorAll('video,audio').forEach(function(m){m.pause();m.src='';});}catch(e){}",
            null,
        )
    }
    runCatching { webView.stopLoading() }
    runCatching { webView.onPause() }
    runCatching { webView.webViewClient = WebViewClient() }
    runCatching { webView.webChromeClient = null }
    runCatching { webView.setDownloadListener(null) }
    runCatching { webView.loadUrl("about:blank") }
    runCatching { webView.clearHistory() }
    runCatching { webView.removeAllViews() }
    runCatching { (webView.parent as? ViewGroup)?.removeView(webView) }
    runCatching { webView.destroy() }
}

/** Shared system-info payload for async `wx.getSystemInfo` and sync `wx.getSystemInfoSync`. */
private fun buildMiniProgramSystemInfo(ctx: Context): JSONObject {
    val dm = ctx.resources.displayMetrics
    return JSONObject().apply {
        put("brand", Build.BRAND)
        put("model", Build.MODEL)
        put("system", "Android ${Build.VERSION.RELEASE}")
        put("platform", "android")
        put("pixelRatio", dm.density.toDouble())
        put("screenWidth", (dm.widthPixels / dm.density).toInt())
        put("screenHeight", (dm.heightPixels / dm.density).toInt())
        put("windowWidth", (dm.widthPixels / dm.density).toInt())
        put("windowHeight", (dm.heightPixels / dm.density).toInt())
        put("language", java.util.Locale.getDefault().toLanguageTag())
        put("SDKVersion", "3.4.0")
    }
}
