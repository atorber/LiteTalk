package dev.agentwechat.litetalk.miniprogram

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.os.Build
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.graphics.Color
import org.json.JSONArray
import java.io.File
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
import androidx.compose.foundation.lazy.itemsIndexed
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.util.UUID

/**
 * MiniProgram directory screen: recently used (`miniprogram_usage_list`),
 * online search (`miniprogram_search`), manual AppID / gh_id launcher
 * (`miniprogram_attr_lookup`), and built-in runtime demos.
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
                            description = "可点击上方搜索、直接输入 AppID，或运行下方内置示例小程序。",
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
                PySectionHeader("内置示例小程序")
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
 * Full-screen MiniProgram WebView runtime host backed by Rust's `wechat-ext-miniprogram`:
 * - Launches via `miniprogram_launch` with progress polling (`miniprogram_launch_progress`).
 * - Intercepts `https://miniprogram.local/...` via `shouldInterceptRequest` -> `miniprogram_asset`.
 * - Bridges `window.__xmInvokeBridge(method, params)` -> `miniprogram_bridge` (via `callForwarded`).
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
    val scope = rememberCoroutineScope()
    val colors = PyTheme.colors
    val type = PyTheme.type

    var session by remember(params) { mutableStateOf<MiniProgramLaunchedSession?>(null) }
    var launchStage by remember(params) { mutableStateOf("正在准备小程序运行环境…") }
    var launchProgress by remember(params) { mutableFloatStateOf(0.15f) }
    var errorMessage by remember(params) { mutableStateOf<String?>(null) }
    var relaunchNonce by remember(params) { mutableStateOf(0) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var dynamicTitle by remember(params) { mutableStateOf<String?>(null) }
    var pageStack by remember(params) { mutableStateOf<List<String>>(emptyList()) }
    var toastText by remember(params) { mutableStateOf<String?>(null) }
    var phoneAuthPrompt by remember(params) { mutableStateOf<PendingPhoneAuthPrompt?>(null) }
    var phoneAuthSubmitting by remember(params) { mutableStateOf(false) }
    var modalPrompt by remember(params) { mutableStateOf<PendingModalPrompt?>(null) }
    var pendingMediaCallbackId by remember(params) { mutableStateOf<String?>(null) }

    fun resolveJsCallback(callbackId: String, payload: JSONObject) {
        val quotedPayload = JSONObject.quote(payload.toString())
        val quotedId = JSONObject.quote(callbackId)
        webViewRef?.post {
            webViewRef?.evaluateJavascript(
                "window.__xmBridgeResolve && window.__xmBridgeResolve($quotedId, $quotedPayload);",
                null,
            )
        }
    }

    val mediaPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        val cbId = pendingMediaCallbackId ?: return@rememberLauncherForActivityResult
        pendingMediaCallbackId = null
        scope.launch(Dispatchers.IO) {
            if (uris.isEmpty()) {
                resolveJsCallback(cbId, JSONObject().put("error", "chooseMedia:fail cancel"))
                return@launch
            }
            val mediaDir = File(context.cacheDir, "mp_media").apply { mkdirs() }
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
            resolveJsCallback(
                cbId,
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
            val qName = JSONObject.quote(eventName)
            val qPayload = JSONObject.quote(payload.toString())
            webViewRef?.post {
                webViewRef?.evaluateJavascript(
                    "window.__xmDispatchEvent && window.__xmDispatchEvent($qName, $qPayload);",
                    null,
                )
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
    val mpStoragePrefs = remember(context, params.appId) {
        context.applicationContext.getSharedPreferences(
            "mp_storage_${params.appId.ifBlank { params.username ?: "default" }.hashCode()}",
            Context.MODE_PRIVATE,
        )
    }

    LaunchedEffect(params, relaunchNonce) {
        session = null
        errorMessage = null
        launchStage = "正在获取小程序包与运行配置…"
        launchProgress = 0.2f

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
        session = launched
        dynamicTitle = launched.title
        pageStack = listOf(params.pagePath?.takeIf { it.isNotBlank() } ?: launched.entryPath)
    }

    LaunchedEffect(toastText) {
        if (toastText != null) {
            delay(2000)
            toastText = null
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            bleBridge.teardown()
            webViewRef?.destroy()
            webViewRef = null
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.cardBackground)
            .statusBarsPadding(),
    ) {
        PyInlineTopBar(
            title = dynamicTitle ?: session?.title ?: params.title ?: params.appId,
            subtitle = session?.let {
                val depthInfo = if (pageStack.size > 1) " · 第${pageStack.size}页" else ""
                "v${it.version} · ${it.appId}$depthInfo"
            },
            onBack = {
                val wv = webViewRef
                if (pageStack.size > 1) {
                    val popped = pageStack.dropLast(1)
                    pageStack = popped
                    val target = popped.last()
                    val quoted = JSONObject.quote(target)
                    wv?.evaluateJavascript("window.__xmOnRouteChange && window.__xmOnRouteChange($quoted, ${popped.size});", null)
                    if (wv != null && wv.canGoBack()) wv.goBack()
                } else if (wv != null && wv.canGoBack()) {
                    wv.goBack()
                } else {
                    onClose()
                }
            },
            actions = {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(18.dp))
                        .background(colors.groupedBackground)
                        .padding(horizontal = 6.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        imageVector = PyIcons.refresh,
                        contentDescription = "重新进入",
                        tint = colors.primaryText,
                        modifier = Modifier
                            .size(20.dp)
                            .clickable { relaunchNonce++ },
                    )
                    Icon(
                        imageVector = PyIcons.close,
                        contentDescription = "关闭小程序",
                        tint = colors.primaryText,
                        modifier = Modifier
                            .size(20.dp)
                            .clickable(onClick = onClose),
                    )
                }
            },
        )
        PyRowDivider()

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
                        PyPrimaryButton(text = "重试", onClick = { relaunchNonce++ })
                        val webFallback = params.webUrl
                        if (!webFallback.isNullOrBlank() && onOpenFallbackWebUrl != null) {
                            PySecondaryButton(
                                text = "网页版打开",
                                onClick = {
                                    onClose()
                                    onOpenFallbackWebUrl(webFallback, params.title ?: params.appId)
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
                                    scope.launch(Dispatchers.IO) {
                                        val parsedParams = runCatching {
                                            JSONObject(paramsJson.ifBlank { "{}" })
                                        }.getOrElse { JSONObject() }

                                        val localHandled: JSONObject? = when (method) {
                                            "getSystemInfo", "getSystemInfoSync" -> {
                                                val dm = ctx.resources.displayMetrics
                                                JSONObject().apply {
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
                                            "setNavigationBarTitle" -> {
                                                val title = parsedParams.optString("title")
                                                if (title.isNotBlank()) {
                                                    post { dynamicTitle = title }
                                                }
                                                JSONObject().put("errMsg", "setNavigationBarTitle:ok")
                                            }
                                            "showToast" -> {
                                                val msg = parsedParams.optString("title")
                                                if (msg.isNotBlank()) {
                                                    post { toastText = msg }
                                                }
                                                JSONObject().put("errMsg", "showToast:ok")
                                            }
                                            "hideToast" -> {
                                                post { toastText = null }
                                                JSONObject().put("errMsg", "hideToast:ok")
                                            }
                                            "navigateTo" -> {
                                                val url = parsedParams.optString("url")
                                                if (url.isNotBlank()) {
                                                    post {
                                                        pageStack = (pageStack + url).takeLast(10)
                                                        evaluateJavascript(
                                                            "window.__xmOnRouteChange && window.__xmOnRouteChange(${JSONObject.quote(url)}, ${pageStack.size});",
                                                            null,
                                                        )
                                                    }
                                                }
                                                JSONObject().put("errMsg", "navigateTo:ok")
                                            }
                                            "redirectTo" -> {
                                                val url = parsedParams.optString("url")
                                                if (url.isNotBlank()) {
                                                    post {
                                                        pageStack = pageStack.dropLast(1) + url
                                                        evaluateJavascript(
                                                            "window.__xmOnRouteChange && window.__xmOnRouteChange(${JSONObject.quote(url)}, ${pageStack.size});",
                                                            null,
                                                        )
                                                    }
                                                }
                                                JSONObject().put("errMsg", "redirectTo:ok")
                                            }
                                            "reLaunch", "switchTab" -> {
                                                val url = parsedParams.optString("url")
                                                if (url.isNotBlank()) {
                                                    post {
                                                        pageStack = listOf(url)
                                                        evaluateJavascript(
                                                            "window.__xmOnRouteChange && window.__xmOnRouteChange(${JSONObject.quote(url)}, 1);",
                                                            null,
                                                        )
                                                    }
                                                }
                                                JSONObject().put("errMsg", "$method:ok")
                                            }
                                            "navigateBack" -> {
                                                val delta = parsedParams.optInt("delta", 1).coerceAtLeast(1)
                                                post {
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
                                                JSONObject().put("errMsg", "navigateBack:ok")
                                            }
                                            "setStorage", "setStorageSync" -> {
                                                val key = parsedParams.optString("key")
                                                val data = parsedParams.opt("data")?.toString().orEmpty()
                                                if (key.isNotBlank()) {
                                                    mpStoragePrefs.edit().putString(key, data).apply()
                                                }
                                                JSONObject().put("errMsg", "$method:ok")
                                            }
                                            "getStorage", "getStorageSync" -> {
                                                val key = parsedParams.optString("key")
                                                val value = if (key.isNotBlank()) mpStoragePrefs.getString(key, null) else null
                                                JSONObject().put("data", value ?: JSONObject.NULL).put("errMsg", "$method:ok")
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
                                                    toastText = "内容已复制"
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
                                                    post {
                                                        phoneAuthPrompt = PendingPhoneAuthPrompt(
                                                            callbackId = callbackId,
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
                                                post {
                                                    pendingMediaCallbackId = callbackId
                                                    runCatching { mediaPickerLauncher.launch(mimes) }.onFailure { err ->
                                                        pendingMediaCallbackId = null
                                                        resolveJsCallback(
                                                            callbackId,
                                                            JSONObject().put("error", "$method:fail ${err.message}"),
                                                        )
                                                    }
                                                }
                                                return@launch
                                            }
                                            "showModal" -> {
                                                post {
                                                    modalPrompt = PendingModalPrompt(
                                                        callbackId = callbackId,
                                                        title = parsedParams.optString("title").ifBlank { "提示" },
                                                        content = parsedParams.optString("content"),
                                                        confirmText = parsedParams.optString("confirmText").ifBlank { "确定" },
                                                        cancelText = parsedParams.optString("cancelText").ifBlank { "取消" },
                                                        showCancel = parsedParams.optBoolean("showCancel", true),
                                                    )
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

                                        val reply = localHandled ?: runCatching {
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
                                        val quotedPayload = JSONObject.quote(reply.toString())
                                        val quotedId = JSONObject.quote(callbackId)
                                        post {
                                            evaluateJavascript(
                                                "window.__xmBridgeResolve && window.__xmBridgeResolve($quotedId, $quotedPayload);",
                                                null,
                                            )
                                        }
                                    }
                                }
                            }
                            addJavascriptInterface(jsBridge, "AndroidMiniProgramBridge")

                            webViewClient = object : WebViewClient() {
                                override fun shouldInterceptRequest(
                                    view: WebView?,
                                    request: WebResourceRequest?,
                                ): WebResourceResponse? {
                                    val uri = request?.url ?: return null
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
                                    view?.evaluateJavascript(MiniProgramRuntime.BRIDGE_BOOTSTRAP_JS, null)
                                }

                                override fun shouldOverrideUrlLoading(
                                    view: WebView?,
                                    request: WebResourceRequest?,
                                ): Boolean {
                                    val uri: Uri = request?.url ?: return false
                                    if (uri.host == MiniProgramRuntime.VIRTUAL_HOST) return false
                                    val scheme = uri.scheme?.lowercase()
                                    return scheme != "http" && scheme != "https"
                                }
                            }

                            webViewRef = this
                            loadUrl("${MiniProgramRuntime.VIRTUAL_ORIGIN}${activeSession.entryPath}")
                        }
                    },
                )
            }
        }
        toastText?.let { msg ->
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 20.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = msg,
                    style = type.footnote,
                    color = Color.White,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color.Black.copy(alpha = 0.78f))
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
        }
    }

    phoneAuthPrompt?.let { prompt ->
        fun submitDecision(allow: Boolean) {
            if (phoneAuthSubmitting) return
            phoneAuthSubmitting = true
            scope.launch(Dispatchers.IO) {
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
                val quotedPayload = JSONObject.quote(confirmReply.toString())
                val quotedId = JSONObject.quote(prompt.callbackId)
                webViewRef?.post {
                    webViewRef?.evaluateJavascript(
                        "window.__xmBridgeResolve && window.__xmBridgeResolve($quotedId, $quotedPayload);",
                        null,
                    )
                    phoneAuthSubmitting = false
                    phoneAuthPrompt = null
                } ?: run {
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
        PyDialog(
            title = modal.title,
            onDismiss = {
                modalPrompt = null
                resolveJsCallback(
                    modal.callbackId,
                    JSONObject().put("confirm", false).put("cancel", true).put("errMsg", "showModal:ok"),
                )
            },
            size = PyDialogSize.Sm,
            actions = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    PyPrimaryButton(
                        text = modal.confirmText,
                        onClick = {
                            modalPrompt = null
                            resolveJsCallback(
                                modal.callbackId,
                                JSONObject().put("confirm", true).put("cancel", false).put("errMsg", "showModal:ok"),
                            )
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (modal.showCancel) {
                        PySecondaryButton(
                            text = modal.cancelText,
                            onClick = {
                                modalPrompt = null
                                resolveJsCallback(
                                    modal.callbackId,
                                    JSONObject().put("confirm", false).put("cancel", true).put("errMsg", "showModal:ok"),
                                )
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            },
        ) {
            if (modal.content.isNotBlank()) {
                Text(modal.content, style = type.body, color = colors.primaryText)
            }
        }
    }
}

private data class PendingModalPrompt(
    val callbackId: String,
    val title: String,
    val content: String,
    val confirmText: String,
    val cancelText: String,
    val showCancel: Boolean,
)

private data class PendingPhoneAuthPrompt(
    val callbackId: String,
    val sessionId: String,
    val token: String,
    val appName: String,
    val maskedMobile: String,
    val subLabel: String,
    val isRealtime: Boolean,
)
