package dev.agentwechat.litetalk.workspace

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.contacts.FriendAddPanel
import dev.agentwechat.litetalk.contacts.FriendRequestLedger
import dev.agentwechat.litetalk.contacts.PreferencesFriendRequestJournal
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.moments.MomentsMediaTransport
import dev.agentwechat.litetalk.moments.MomentsPublishTransport
import dev.agentwechat.litetalk.moments.MomentsScreen
import dev.agentwechat.litetalk.miniprogram.MiniProgramDirectoryPanel
import dev.agentwechat.litetalk.official.OfficialAccountsPanel
import dev.agentwechat.litetalk.official.OfficialAccountDetail
import dev.agentwechat.litetalk.profile.DesktopLoginConfirmPanel
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyEmptyState
import dev.agentwechat.litetalk.pyui.PyGroupedCard
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyLargeTitle
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PyTheme
import dev.agentwechat.litetalk.pyui.PyUnreadBadge
import dev.agentwechat.litetalk.radar.RadarFriendsPanel
import dev.agentwechat.litetalk.scanner.QrScanResult
import dev.agentwechat.litetalk.scanner.QrScannerScreen
import dev.agentwechat.litetalk.search.GlobalSearchPanel
import dev.agentwechat.litetalk.topstory.TopStoryPanel
import dev.agentwechat.litetalk.web.WebScene
import dev.agentwechat.litetalk.web.WeChatWebScreen
import org.json.JSONObject

/**
 * 发现页里的二级页面。iOS 的 `DiscoverTabView` 用 NavigationLink 逐层推入；Android 用同级状态机表达，
 * 返回键总是回到发现根页（与 iOS 的返回根一致）。
 */
internal enum class DiscoverPage {
    Root,
    Moments,
    Scanner,
    Search,
    Official,
    DesktopLogin,
    Web,
    QrResult,
    Friend,
    MiniProgram,
    Radar,
    TopStory,
}

/** 标签根页里打开的应用内网页目标（发现页 / 我页共用）。 */
internal data class WorkspaceWebTarget(val url: String, val title: String?, val scene: WebScene)

/** 未连接时的标签占位：各标签共用同一套文案来源。 */
@Composable
internal fun WorkspaceLockedTab(icon: ImageVector, title: String, description: String) {
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        PyEmptyState(icon = icon, title = title, description = description)
    }
}

/** iOS `TabIconRow`：分组图标 + 标题 + 右侧角标与箭头。 */
@Composable
internal fun WorkspaceNavRow(
    title: String,
    icon: ImageVector,
    onClick: () -> Unit,
    badge: Int = 0,
    badgeText: String? = null,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = PyDim.pagePadding, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = colors.accent,
            modifier = Modifier.size(22.dp),
        )
        Spacer(Modifier.width(PyDim.rowSpacing))
        Text(title, style = type.body, color = colors.primaryText, modifier = Modifier.weight(1f))
        if (badge > 0) {
            PyUnreadBadge(count = badge)
            Spacer(Modifier.width(8.dp))
        } else if (badgeText != null) {
            Text(badgeText, style = type.caption2, color = colors.unreadBadge)
            Spacer(Modifier.width(8.dp))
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
 * 发现页（iOS `DiscoverTabView`）：朋友圈、扫一扫、搜一搜、公众号与服务号、小程序，外加应用内网页。
 *
 * 页面栈用 [DiscoverPage] 表达，避免 Compose 里引入导航库；返回键统一回发现根页。
 */
@Composable
internal fun DiscoverTab(
    account: String,
    call: suspend (JSONObject) -> JSONObject,
    connected: Boolean,
    interactions: dev.agentwechat.litetalk.moments.MomentsInteractionsController,
    publish: MomentsPublishTransport?,
    media: MomentsMediaTransport?,
    modifier: Modifier = Modifier,
) {
    var page by remember(account) { mutableStateOf(DiscoverPage.Root) }
    var officialRef by remember(account) { mutableStateOf<Pair<String, String>?>(null) }
    var loginURL by remember(account) { mutableStateOf<String?>(null) }
    var web by remember(account) { mutableStateOf<WorkspaceWebTarget?>(null) }
    var qrResult by remember(account) { mutableStateOf<QrScanResult?>(null) }
    var friendQuery by remember(account) { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    val friendLedger = remember(account) {
        FriendRequestLedger(PreferencesFriendRequestJournal(context, account))
    }
    LaunchedEffect(account) { friendLedger.load() }
    // 扫码结果页的二级页面（公众号 / 添加好友）用扫码时的 WebScene.QrCode 重新解析。
    val openWeb: (String, String?, WebScene) -> Unit = { url, title, scene ->
        web = WorkspaceWebTarget(url, title, scene)
        page = DiscoverPage.Web
    }
    // 二级页面的前置数据在扫描/打开网页时先写入；数据缺失时视为回到根页，不改状态（避免在组合期写状态）。
    val current = when {
        page == DiscoverPage.Web && web == null -> DiscoverPage.Root
        page == DiscoverPage.DesktopLogin && loginURL == null -> DiscoverPage.Root
        page == DiscoverPage.QrResult && qrResult == null -> DiscoverPage.Root
        page == DiscoverPage.Friend && friendQuery.isNullOrBlank() -> DiscoverPage.Root
        else -> page
    }

    // 二级页面先于壳层的“回消息标签”拦截系统返回键：先回到发现根页。
    BackHandler(enabled = page != DiscoverPage.Root) {
        page = DiscoverPage.Root
        web = null
        loginURL = null
        qrResult = null
        friendQuery = null
    }

    when (current) {
        DiscoverPage.Moments -> {
            MomentsScreen(
                account = account,
                call = call,
                onBack = { page = DiscoverPage.Root },
                interactions = interactions,
                publish = publish,
                media = media,
                modifier = modifier,
            )
            return
        }
        DiscoverPage.Scanner -> {
            QrScannerScreen(
                modifier = modifier,
                onBack = { page = DiscoverPage.Root },
                onResult = { result ->
                    if (result is QrScanResult.DesktopLogin) {
                        loginURL = result.url
                        page = DiscoverPage.DesktopLogin
                    } else {
                        // 其余八类都先进扫码结果页（对齐 iOS scannedResultSheet 的九类分别给动作）。
                        qrResult = result
                        page = DiscoverPage.QrResult
                    }
                },
            )
            return
        }
        DiscoverPage.Search -> {
            GlobalSearchPanel(
                account = account,
                call = call,
                onBack = { page = DiscoverPage.Root },
                onOpenArticle = { url, title -> openWeb(url, title, WebScene.Unknown) },
                onOpenLink = { url -> openWeb(url, null, WebScene.Unknown) },
                modifier = modifier,
            )
            return
        }
        DiscoverPage.QrResult -> {
            val result = qrResult
            if (result != null) {
                QrResultPage(
                    result = result,
                    account = account,
                    call = call,
                    connected = connected,
                    onBack = { page = DiscoverPage.Root },
                    onOpenWeb = { url, title -> openWeb(url, title, WebScene.QrCode) },
                    onOpenOfficial = { username, title ->
                        officialRef = username to title
                        page = DiscoverPage.Official
                    },
                    onOpenFriend = { query ->
                        friendQuery = query
                        page = DiscoverPage.Friend
                    },
                    modifier = modifier,
                )
                return
            }
        }
        DiscoverPage.Friend -> {
            val query = friendQuery
            if (!query.isNullOrBlank()) {
                FriendAddPanel(
                    account = account,
                    ledger = friendLedger,
                    call = call,
                    onClose = { page = DiscoverPage.QrResult },
                    modifier = modifier,
                    initialQuery = query,
                )
                return
            }
        }
        DiscoverPage.MiniProgram -> {
            MiniProgramDirectoryPanel(
                account = account,
                call = call,
                onBack = { page = DiscoverPage.Root },
                onOpenLink = { url -> openWeb(url, null, WebScene.Unknown) },
                modifier = modifier,
            )
            return
        }
        DiscoverPage.Official -> {
            val ref = officialRef
            if (ref == null) {
                OfficialAccountsPanel(
                    account = account,
                    call = call,
                    onBack = { page = DiscoverPage.Root },
                    onOpenArticle = { url, title -> openWeb(url, title, WebScene.Unknown) },
                    modifier = modifier,
                )
            } else {
                OfficialAccountDetail(
                    account = account,
                    call = call,
                    username = ref.first,
                    title = ref.second,
                    onBack = { officialRef = null },
                    onOpenArticle = { url, title -> openWeb(url, title, WebScene.Unknown) },
                    modifier = modifier,
                )
            }
            return
        }
        DiscoverPage.DesktopLogin -> {
            val url = loginURL
            if (url != null) {
                DesktopLoginConfirmPanel(
                    account = account,
                    call = call,
                    loginURL = url,
                    onBack = { page = DiscoverPage.Root },
                    modifier = modifier,
                    onResultHandled = {
                        loginURL = null
                        page = DiscoverPage.Root
                    },
                )
                return
            }
        }
        DiscoverPage.Web -> {
            val target = web
            if (target != null) {
                WeChatWebScreen(
                    initialURL = target.url,
                    account = account,
                    call = call,
                    onDismiss = {
                        web = null
                        page = DiscoverPage.Root
                    },
                    modifier = modifier,
                    initialTitle = target.title,
                    scene = target.scene,
                )
                return
            }
            page = DiscoverPage.Root
        }
        DiscoverPage.Radar -> {
            RadarFriendsPanel(account = account, call = call, onBack = { page = DiscoverPage.Root }, modifier = modifier)
            return
        }
        DiscoverPage.TopStory -> {
            TopStoryPanel(account = account, call = call, onBack = { page = DiscoverPage.Root }, modifier = modifier)
            return
        }
        DiscoverPage.Root -> Unit
    }

    DiscoverRoot(
        connected = connected,
        unreadInteractions = interactions.unreadCount,
        onOpenMoments = { page = DiscoverPage.Moments },
        onOpenScanner = { page = DiscoverPage.Scanner },
        onOpenSearch = { page = DiscoverPage.Search },
        onOpenOfficial = {
            officialRef = null
            page = DiscoverPage.Official
        },
        onOpenMiniProgram = { page = DiscoverPage.MiniProgram },
        onOpenRadar = { page = DiscoverPage.Radar },
        onOpenTopStory = { page = DiscoverPage.TopStory },
        modifier = modifier,
    )
}

@Composable
private fun DiscoverRoot(
    connected: Boolean,
    unreadInteractions: Int,
    onOpenMoments: () -> Unit,
    onOpenScanner: () -> Unit,
    onOpenSearch: () -> Unit,
    onOpenOfficial: () -> Unit,
    onOpenMiniProgram: () -> Unit,
    onOpenRadar: () -> Unit,
    onOpenTopStory: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = PyTheme.colors
    Column(modifier.fillMaxSize()) {
        PyLargeTitle(title = tr("发现"))
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(bottom = 24.dp),
        ) {
            PyGroupedCard(modifier = Modifier.padding(horizontal = PyDim.pagePadding)) {
                WorkspaceNavRow(
                    title = tr("朋友圈"),
                    icon = PyIcons.momentsAperture,
                    onClick = onOpenMoments,
                    badge = unreadInteractions,
                )
                PyRowDivider()
                WorkspaceNavRow(title = tr("扫一扫"), icon = PyIcons.qrcode, onClick = onOpenScanner)
                PyRowDivider()
                WorkspaceNavRow(title = tr("搜一搜"), icon = PyIcons.search, onClick = onOpenSearch)
                PyRowDivider()
                WorkspaceNavRow(title = tr("公众号与服务号"), icon = PyIcons.article, onClick = onOpenOfficial)
                PyRowDivider()
                WorkspaceNavRow(title = tr("小程序"), icon = PyIcons.widgets, onClick = onOpenMiniProgram)
                PyRowDivider()
                WorkspaceNavRow(title = tr("雷达加朋友"), icon = PyIcons.radar, onClick = onOpenRadar)
                PyRowDivider()
                WorkspaceNavRow(title = tr("看一看"), icon = PyIcons.topStory, onClick = onOpenTopStory)
            }
            if (!connected) {
                Text(
                    text = tr("连接当前账号后才能使用发现页的全部入口。"),
                    style = PyTheme.type.footnote,
                    color = colors.secondaryText,
                    modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 12.dp),
                )
            }
        }
    }
}
