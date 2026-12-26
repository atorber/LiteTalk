package dev.agentwechat.litetalk.miniprogram

/*
 * 小程序目录面板（对应 iOS `MiniProgramDirectoryPanel`）。
 *
 * 数据入口只有一个：宿主注入的 `call: suspend (JSONObject) -> JSONObject`
 * （宿主负责补 generation / account）。请求构造在 MiniProgramRequests，回执解析在
 * MiniProgramReplies，状态机在 MiniProgramState，行 / 卡片组件在 MiniProgramDirectoryRows。
 *
 * 本批已接线：我的 / 最近使用列表、在线搜索（分页 + 建议）、详情与启动（进度轮询）、
 * 启动成功后的网页版打开。attr_batch / bridge / send_mini_program_card 只有请求构造器与回执解析，
 * 界面未接。
 */

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.pyui.PyDialog
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyIconButton
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyNotice
import dev.agentwechat.litetalk.pyui.PyNoticeAction
import dev.agentwechat.litetalk.pyui.PyNoticeTone
import dev.agentwechat.litetalk.pyui.PyPrimaryButton
import dev.agentwechat.litetalk.pyui.PySearchField
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PySpinner
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/** 搜索防抖（与 iOS `searchDebounceTask` 的 350ms 一致）。 */
private const val MINI_PROGRAM_SEARCH_DEBOUNCE_MS = 350L

/** 搜索历史落盘用的 SharedPreferences 名与键前缀（按账号隔离）。 */
private const val MINI_PROGRAM_HISTORY_PREFS = "miniprogram_search_history"
private const val MINI_PROGRAM_HISTORY_KEY_PREFIX = "miniprogram.searchHistory."

/**
 * 小程序目录面板入口。
 *
 * @param account 当前账号（usage_list / launch 的 account 由宿主按它注入）。
 * @param call 唯一 Rust 数据入口：请求 JSON → 回执 JSON。
 * @param onBack 返回。
 * @param onOpenLink 把可打开地址交给宿主的网页查看器（只传 http(s)，不传 `wxapp://`）。
 */
@Composable
internal fun MiniProgramDirectoryPanel(
    account: String,
    call: suspend (JSONObject) -> JSONObject,
    onBack: () -> Unit,
    onOpenLink: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    key(account) {
        MiniProgramDirectoryContent(
            account = account,
            call = call,
            onBack = onBack,
            onOpenLink = onOpenLink,
            modifier = modifier,
        )
    }
}

/** 启动目标：详情弹窗与启动请求所需的一切。 */
private data class MiniProgramLaunchTarget(
    val title: String,
    val subtitle: String,
    val context: MiniProgramLaunchContext,
    /** false = 内置网页版条目：Android 没有本地包，只能打开网页版。 */
    val launchable: Boolean,
)

/**
 * 面板控制器：状态机是普通类（不依赖 Compose），界面字段用 mutableStateOf。
 *
 * 状态机每次变更调用 [bump]，界面读 [revision] 触发重组。
 */
private class MiniProgramDirectoryController {
    val usage = MiniProgramUsageState()
    val search = MiniProgramSearchState()
    val history = MiniProgramSearchHistory()

    /** 状态机版本号：读它即可让界面跟着状态机刷新。 */
    var revision by mutableStateOf(0)

    var query by mutableStateOf("")
    var recentExpanded by mutableStateOf(false)
    var starredExpanded by mutableStateOf(false)
    var manualExpanded by mutableStateOf(false)
    var manualAppId by mutableStateOf("")
    var manualUsername by mutableStateOf("")
    var manualPagePath by mutableStateOf("")

    var target by mutableStateOf<MiniProgramLaunchTarget?>(null)
    var launching by mutableStateOf(false)
    var progress by mutableStateOf<MiniProgramLaunchProgress?>(null)
    var session by mutableStateOf<MiniProgramSessionHandle?>(null)
    var failure by mutableStateOf<MiniProgramLaunchOutcome.Failed?>(null)

    fun bump() {
        revision += 1
    }

    fun openTarget(newTarget: MiniProgramLaunchTarget) {
        target = newTarget
        launching = false
        progress = null
        session = null
        failure = null
    }

    fun closeTarget() {
        target = null
        launching = false
        progress = null
        session = null
        failure = null
    }
}

/** 内置条目的中文标题 / 副标题（纯逻辑层不能引 i18n，这里按 appId 给 tr 字面量）。 */
private fun miniProgramBuiltInLabel(app: MiniProgramBuiltInApp): Pair<String, String> = when (app.appId) {
    MiniProgramBuiltIns.silentEarth.appId ->
        tr("静默地球 · Silent Earth") to tr("人类消失后五个前沿模型的 21 轮行为实验（中文完整版）")
    MiniProgramBuiltIns.howToLiveBetter.appId ->
        tr("高性价比人生指南") to tr("35 节 785 条循证决策指南 · 多维度检索与生活自查")
    else ->
        tr("内置跨平台演示小程序") to tr("WXML / WXSS / JSBridge 本地运行时测试")
}

/** 「最近使用 / 我的小程序」条目 → 启动目标（对应 iOS `openRecent`）。 */
private fun usageLaunchTarget(item: MiniProgramUsageItem, account: String): MiniProgramLaunchTarget {
    val title = item.displayName
    val context = MiniProgramLaunchContext(
        appId = item.appId,
        username = item.username.takeIf { it.isNotEmpty() },
        scene = MiniProgramScene.DISCOVERY_RECENT,
        version = item.appVersion.takeIf { it != 0 },
        versionType = item.versionType,
        title = title,
        sourceDisplayName = title,
        iconUrl = item.iconUrl.takeIf { it.isNotEmpty() },
        accountUsername = account,
    )
    return MiniProgramLaunchTarget(
        title = title,
        subtitle = item.appId,
        context = context,
        launchable = true,
    )
}

/** 在线搜索结果 → 启动目标（scene = discoverySearch 1006）。 */
private fun searchLaunchTarget(item: MiniProgramSearchItem, account: String): MiniProgramLaunchTarget {
    val title = item.displayName
    val context = MiniProgramLaunchContext(
        appId = item.appId,
        username = item.username.takeIf { it.isNotEmpty() },
        pagePath = item.pagePath.takeIf { it.isNotEmpty() },
        scene = MiniProgramScene.DISCOVERY_SEARCH,
        version = item.appVersion.takeIf { it != 0 },
        title = title,
        sourceDisplayName = title,
        description = item.description.takeIf { it.isNotEmpty() },
        iconUrl = item.iconUrl.takeIf { it.isNotEmpty() },
        accountUsername = account,
    )
    return MiniProgramLaunchTarget(
        title = title,
        subtitle = item.subtitle,
        context = context,
        launchable = true,
    )
}

/**
 * 内置条目 → 启动目标。
 *
 * 离线演示包（`is_built_in_demo`）由 Rust 本地生成；打包进 APK `assets/miniprogram/` 的
 * 内置小程序（寂静地球 / 更好生活指南）同样支持离线本地加载，网页版仅作为显式降级入口。
 */
private fun builtInLaunchTarget(app: MiniProgramBuiltInApp, account: String): MiniProgramLaunchTarget {
    val (title, subtitle) = miniProgramBuiltInLabel(app)
    val context = MiniProgramBuiltIns.makeLaunchContext(
        app = app,
        title = title,
        subtitle = subtitle,
        sourceDisplayName = tr("内置小程序"),
        accountUsername = account,
    )
    return MiniProgramLaunchTarget(
        title = title,
        subtitle = subtitle,
        context = context,
        launchable = app.isDemo || app.hasLocalBundle,
    )
}

/** 手动启动 → 启动目标（对应 iOS 手动启动卡）。 */
private fun manualLaunchTarget(
    appId: String,
    username: String,
    pagePath: String,
    account: String,
): MiniProgramLaunchTarget {
    val context = MiniProgramLaunchContext(
        appId = appId.trim(),
        username = username.trim().takeIf { it.isNotEmpty() },
        pagePath = pagePath.trim().takeIf { it.isNotEmpty() },
        scene = MiniProgramScene.DISCOVERY_RECENT,
        accountUsername = account,
    )
    val title = context.appId.ifEmpty { context.username.orEmpty() }
    return MiniProgramLaunchTarget(
        title = title,
        subtitle = "",
        context = context,
        launchable = true,
    )
}

/** 读搜索历史（按账号隔离）。 */
private fun loadMiniProgramSearchHistory(context: Context, account: String): List<String> {
    val prefs = context.getSharedPreferences(MINI_PROGRAM_HISTORY_PREFS, Context.MODE_PRIVATE)
    val raw = prefs.getString(MINI_PROGRAM_HISTORY_KEY_PREFIX + account, null) ?: return emptyList()
    return runCatching { JSONArray(raw).mpStrings() }.getOrDefault(emptyList())
}

/** 写搜索历史（按账号隔离）。 */
private fun saveMiniProgramSearchHistory(context: Context, account: String, terms: List<String>) {
    val prefs = context.getSharedPreferences(MINI_PROGRAM_HISTORY_PREFS, Context.MODE_PRIVATE)
    val array = JSONArray()
    terms.forEach { array.put(it) }
    prefs.edit().putString(MINI_PROGRAM_HISTORY_KEY_PREFIX + account, array.toString()).apply()
}

/**
 * 面板主体。
 *
 * 空查询：搜索历史 + 最近使用 + 我的小程序（星标）+ 手动启动 + 内置小程序。
 * 非空查询：内置小程序（匹配）+ 在线搜索结果 + 本地已使用（匹配）。
 */
@Composable
private fun MiniProgramDirectoryContent(
    account: String,
    call: suspend (JSONObject) -> JSONObject,
    onBack: () -> Unit,
    onOpenLink: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current.applicationContext
    val controller = remember { MiniProgramDirectoryController() }
    val scope = rememberCoroutineScope()
    val latestCall by rememberUpdatedState(call)
    val latestOpenLink by rememberUpdatedState(onOpenLink)
    var submitTick by remember { mutableStateOf(0) }
    var submitNow by remember { mutableStateOf(false) }

    // 状态机是普通类：读一次 revision，状态机变更后界面跟着重组。
    @Suppress("UNUSED_VARIABLE")
    val revision = controller.revision

    fun persistHistory() {
        saveMiniProgramSearchHistory(context, account, controller.history.terms)
    }

    fun refreshUsage() {
        controller.usage.beginLoad()
        controller.bump()
        scope.launch {
            controller.usage.apply(fetchMiniProgramUsage(latestCall, account))
            controller.bump()
        }
    }

    fun startLaunch(target: MiniProgramLaunchTarget) {
        controller.launching = true
        controller.progress = null
        controller.session = null
        controller.failure = null
        scope.launch {
            val (outcome, _) = MiniProgramLaunchFlow.run(
                call = latestCall,
                context = target.context,
                onProgress = { controller.progress = it },
            )
            when (outcome) {
                is MiniProgramLaunchOutcome.Launched -> controller.session = outcome.session
                is MiniProgramLaunchOutcome.Failed -> controller.failure = outcome
            }
            controller.launching = false
        }
    }

    val onLoadMore: () -> Unit = {
        if (controller.search.beginLoadMore()) {
            controller.bump()
            scope.launch {
                MiniProgramLaunchFlow.search(latestCall, controller.search)
                controller.bump()
            }
        }
    }

    LaunchedEffect(account) {
        controller.history.load(loadMiniProgramSearchHistory(context, account))
        controller.bump()
        refreshUsage()
    }

    LaunchedEffect(controller.query, submitTick) {
        val trimmed = controller.query.trim()
        if (trimmed.isEmpty()) {
            controller.search.clear()
            controller.bump()
            return@LaunchedEffect
        }
        if (!submitNow) delay(MINI_PROGRAM_SEARCH_DEBOUNCE_MS)
        submitNow = false
        controller.search.beginSearch(trimmed)
        controller.bump()
        val applied = MiniProgramLaunchFlow.search(latestCall, controller.search)
        if (applied > 0 &&
            controller.search.phase == MiniProgramSearchPhase.READY &&
            controller.search.items.isNotEmpty()
        ) {
            controller.history.record(trimmed)
            persistHistory()
        }
        controller.bump()
    }

    // LazyColumn 的 content lambda 里不能直接读状态机，先在组合作用域里取好。
    val trimmedQuery = controller.query.trim()
    val historyTerms = controller.history.terms
    val usagePhase = controller.usage.phase
    val usageFailure = controller.usage.failure
    val recent = controller.usage.recent
    val starred = controller.usage.starred
    val searchPhase = controller.search.phase
    val searchFailure = controller.search.failure
    val searchItems = controller.search.items
    val searchHasMore = controller.search.hasMore
    val builtInMatches = if (trimmedQuery.isEmpty()) {
        emptyList()
    } else {
        filterMiniProgramBuiltIns(trimmedQuery, MiniProgramBuiltIns.allApps, ::miniProgramBuiltInLabel)
    }
    val localMatches = if (trimmedQuery.isEmpty()) {
        emptyList()
    } else {
        filterMiniProgramUsage(trimmedQuery, controller.usage.all)
    }

    Column(
        modifier = modifier.fillMaxSize().background(PyTheme.colors.groupedBackground),
    ) {
        PyInlineTopBar(
            title = tr("小程序"),
            onBack = onBack,
            actions = {
                PyIconButton(
                    label = tr("刷新"),
                    onClick = { refreshUsage() },
                    icon = PyIcons.refresh,
                    enabled = usagePhase != MiniProgramLoadPhase.LOADING,
                )
            },
        )
        PySearchField(
            value = controller.query,
            onValueChange = { controller.query = it },
            placeholder = tr("搜索小程序名称或 AppID"),
            modifier = Modifier.padding(horizontal = PyDim.pagePadding),
            onSubmit = {
                submitNow = true
                submitTick += 1
            },
        )
        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = PyDim.pagePadding, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (trimmedQuery.isEmpty()) {
                if (historyTerms.isNotEmpty()) {
                    item {
                        MiniProgramSearchHistoryCard(
                            terms = historyTerms,
                            onPick = { term ->
                                controller.query = term
                                submitNow = true
                                submitTick += 1
                            },
                            onClear = {
                                controller.history.clear()
                                persistHistory()
                                controller.bump()
                            },
                        )
                    }
                }
                item {
                    when {
                        usagePhase == MiniProgramLoadPhase.LOADING && recent.isEmpty() && starred.isEmpty() -> {
                            MiniProgramSurfaceCard {
                                Row(
                                    modifier = Modifier.padding(vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    PySpinner()
                                    Text(
                                        text = tr("正在加载小程序目录"),
                                        style = PyTheme.type.footnote,
                                        color = PyTheme.colors.secondaryText,
                                    )
                                }
                            }
                        }
                        usagePhase == MiniProgramLoadPhase.FAILED && recent.isEmpty() && starred.isEmpty() -> {
                            MiniProgramSurfaceCard {
                                PyNotice(
                                    title = tr("加载失败"),
                                    content = usageFailure?.displayCode.orEmpty().ifEmpty { tr("未知错误") },
                                    tone = PyNoticeTone.Error,
                                    action = PyNoticeAction(text = tr("重试"), onClick = { refreshUsage() }),
                                )
                            }
                        }
                        else -> {
                            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                MiniProgramUsageGridCard(
                                    title = tr("最近使用"),
                                    items = recent,
                                    expanded = controller.recentExpanded,
                                    onToggleExpanded = {
                                        controller.recentExpanded = !controller.recentExpanded
                                    },
                                    emptyText = tr("暂无最近使用的小程序"),
                                    onOpen = { item ->
                                        controller.openTarget(usageLaunchTarget(item, account))
                                    },
                                )
                                MiniProgramUsageGridCard(
                                    title = tr("我的小程序（星标）"),
                                    items = starred,
                                    expanded = controller.starredExpanded,
                                    onToggleExpanded = {
                                        controller.starredExpanded = !controller.starredExpanded
                                    },
                                    emptyText = tr("暂无星标小程序"),
                                    onOpen = { item ->
                                        controller.openTarget(usageLaunchTarget(item, account))
                                    },
                                )
                            }
                        }
                    }
                }
                item {
                    MiniProgramManualLauncherCard(
                        expanded = controller.manualExpanded,
                        onToggle = { controller.manualExpanded = !controller.manualExpanded },
                        appId = controller.manualAppId,
                        onAppIdChange = { controller.manualAppId = it },
                        username = controller.manualUsername,
                        onUsernameChange = { controller.manualUsername = it },
                        pagePath = controller.manualPagePath,
                        onPagePathChange = { controller.manualPagePath = it },
                        onLaunch = {
                            controller.openTarget(
                                manualLaunchTarget(
                                    appId = controller.manualAppId,
                                    username = controller.manualUsername,
                                    pagePath = controller.manualPagePath,
                                    account = account,
                                ),
                            )
                        },
                    )
                }
                item {
                    MiniProgramBuiltInCard(
                        title = tr("内置小程序（离线可用）"),
                        apps = MiniProgramBuiltIns.allApps,
                        labelOf = ::miniProgramBuiltInLabel,
                        onOpen = { app -> controller.openTarget(builtInLaunchTarget(app, account)) },
                    )
                }
            } else {
                if (builtInMatches.isNotEmpty()) {
                    item {
                        MiniProgramBuiltInCard(
                            title = tr("内置小程序（匹配）"),
                            apps = builtInMatches,
                            labelOf = ::miniProgramBuiltInLabel,
                            onOpen = { app -> controller.openTarget(builtInLaunchTarget(app, account)) },
                        )
                    }
                }
                item {
                    MiniProgramOnlineSearchCard(
                        phase = searchPhase,
                        items = searchItems,
                        failure = searchFailure,
                        hasMore = searchHasMore,
                        onRetry = {
                            submitNow = true
                            submitTick += 1
                        },
                        onLoadMore = onLoadMore,
                        onOpen = { item -> controller.openTarget(searchLaunchTarget(item, account)) },
                    )
                }
                if (localMatches.isNotEmpty()) {
                    item {
                        MiniProgramUsageGridCard(
                            title = tr("本地已使用（匹配）"),
                            items = localMatches,
                            expanded = true,
                            onToggleExpanded = {},
                            emptyText = "",
                            onOpen = { item -> controller.openTarget(usageLaunchTarget(item, account)) },
                        )
                    }
                }
            }
        }
    }

    val target = controller.target
    if (target != null) {
        MiniProgramLaunchDialog(
            target = target,
            launching = controller.launching,
            progress = controller.progress,
            session = controller.session,
            failure = controller.failure,
            onLaunch = { startLaunch(target) },
            onOpenLink = { url -> latestOpenLink(url) },
            onDismiss = { controller.closeTarget() },
        )
    }
}

/**
 * 详情 / 启动弹窗：条目信息 + 启动进度 + 成功后的会话 ID / 网页版入口 + 失败重试。
 */
@Composable
private fun MiniProgramLaunchDialog(
    target: MiniProgramLaunchTarget,
    launching: Boolean,
    progress: MiniProgramLaunchProgress?,
    session: MiniProgramSessionHandle?,
    failure: MiniProgramLaunchOutcome.Failed?,
    onLaunch: () -> Unit,
    onOpenLink: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val webUrl = session?.openableUrl ?: target.context.openableWebUrl()
    PyDialog(
        onDismiss = onDismiss,
        title = target.title.ifEmpty { tr("微信小程序") },
        subtitle = target.subtitle.takeIf { it.isNotEmpty() },
        busy = launching,
        closeOnBackdrop = !launching,
        body = {
            MiniProgramKeyValueRow(
                label = tr("AppID"),
                value = target.context.appId.ifEmpty { tr("未知") },
            )
            val username = target.context.username
            if (!username.isNullOrEmpty()) {
                MiniProgramKeyValueRow(label = tr("原始 ID"), value = username)
            }
            val pagePath = target.context.pagePath
            if (!pagePath.isNullOrEmpty()) {
                MiniProgramKeyValueRow(label = tr("页面路径"), value = pagePath)
            }
            Spacer(modifier = Modifier.size(10.dp))
            when {
                launching -> {
                    MiniProgramProgressBlock(
                        progress = progress ?: MiniProgramLaunchProgress(message = tr("正在启动")),
                    )
                }
                session != null -> {
                    PyNotice(
                        title = tr("已启动"),
                        content = tr("小程序运行时本批未接入；宿主可按会话 ID 加载页面资源。"),
                        tone = PyNoticeTone.Success,
                    )
                    MiniProgramKeyValueRow(label = tr("会话 ID"), value = session.sessionId)
                }
                failure != null -> {
                    PyNotice(
                        title = tr("启动失败"),
                        content = failure.message.ifEmpty { failure.kind.name },
                        tone = PyNoticeTone.Error,
                    )
                    failure.logs.takeLast(5).forEach { log ->
                        Text(
                            text = log,
                            style = PyTheme.type.caption2,
                            color = PyTheme.colors.tertiaryText,
                            maxLines = 2,
                        )
                    }
                }
                !target.launchable -> {
                    PyNotice(
                        title = tr("仅提供网页版"),
                        content = "该条目未包含本地离线包，可直接打开网页版。",
                        tone = PyNoticeTone.Info,
                    )
                }
            }
        },
        actions = {
            if (webUrl != null) {
                PySecondaryButton(
                    text = tr("打开网页版"),
                    onClick = { onOpenLink(webUrl) },
                    modifier = Modifier.weight(1f),
                )
            }
            if (!launching && session == null && target.launchable) {
                PyPrimaryButton(
                    text = if (failure != null) tr("重试") else tr("启动"),
                    onClick = onLaunch,
                    modifier = Modifier.weight(1f),
                )
            }
        },
    )
}
