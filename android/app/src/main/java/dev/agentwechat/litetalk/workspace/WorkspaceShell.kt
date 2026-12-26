package dev.agentwechat.litetalk.workspace

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.agentwechat.litetalk.BuildConfig
import dev.agentwechat.litetalk.CallPipHost
import dev.agentwechat.litetalk.MainActivity
import dev.agentwechat.litetalk.call.CallController
import dev.agentwechat.litetalk.call.CallOverlayHost
import dev.agentwechat.litetalk.contacts.ContactDirectoryStore
import dev.agentwechat.litetalk.contacts.ContactsScreen
import dev.agentwechat.litetalk.discover.DiscoverTabScreen
import dev.agentwechat.litetalk.discover.MeTabScreen
import dev.agentwechat.litetalk.discover.QrScannerScreen
import dev.agentwechat.litetalk.favorites.CloudFavoritesScreen
import dev.agentwechat.litetalk.migration.ChatMigrationScreen
import dev.agentwechat.litetalk.miniprogram.MiniProgramHostScreen
import dev.agentwechat.litetalk.miniprogram.MiniProgramLaunchParams
import dev.agentwechat.litetalk.moments.MomentsScreen
import dev.agentwechat.litetalk.native.XmNative
import dev.agentwechat.litetalk.payment.PaymentServicesScreen
import dev.agentwechat.litetalk.piliplus.PiliPlusTabScreen
import dev.agentwechat.litetalk.piliplus.WeChatShareTarget
import dev.agentwechat.litetalk.privatechat.PrivateChatScreen
import dev.agentwechat.litetalk.pyui.LocalPyAvatarLoader
import dev.agentwechat.litetalk.pyui.PyEmptyState
import dev.agentwechat.litetalk.pyui.PyGroupedCard
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyPrimaryButton
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PyTheme
import dev.agentwechat.litetalk.pyui.PyUnreadBadge
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import dev.agentwechat.litetalk.PendingExternalShare
import dev.agentwechat.litetalk.chat.ChatMediaPreparer
import dev.agentwechat.litetalk.pyui.PyAvatar
import dev.agentwechat.litetalk.settings.SettingsScreen
import dev.agentwechat.litetalk.translate.TranslatePanel
import dev.agentwechat.litetalk.settings.observeAsState
import dev.agentwechat.litetalk.settings.rememberAppPreferences
import dev.agentwechat.litetalk.webview.WeChatWebScene
import dev.agentwechat.litetalk.webview.WeChatWebViewerScreen
import dev.agentwechat.litetalk.widget.LiteTalkAppWidgetProvider
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.runtime.LaunchedEffect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 底部五栏：与 iOS 端对齐（消息 / 通讯录 / 发现 / PiliPlus / 我）；消息栏显示未静音未读总数或免打扰圆点。 */
private enum class WorkspaceTab(val label: String, val icon: ImageVector) {
    Messages("消息", PyIcons.messages),
    Contacts("通讯录", PyIcons.contacts),
    Discover("发现", PyIcons.discover),
    PiliPlus("PiliPlus", PyIcons.piliPlus),
    Me("我", PyIcons.me),
}

private data class ActiveWebViewer(
    val url: String,
    val title: String?,
    val scene: WeChatWebScene,
    val friendUsername: String? = null,
)

private data class ActivePrivateChat(
    val peerId: String,
    val peerTitle: String,
)

/**
 * 登录后的唯一工作区壳：持有唯一的 [InboxController] 与 [CallController]，五个标签共享同一连接与账号。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun WorkspaceShell(
    saved: SavedAccount,
    modifier: Modifier = Modifier,
    onSwitchAccount: () -> Unit = {},
    pendingShare: PendingExternalShare? = null,
    onClearPendingShare: () -> Unit = {},
    pendingOpenThreadId: String? = null,
    onClearPendingOpenThread: () -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val controller = remember(saved.account) { InboxController(context, saved) }
    val callController = remember(saved.account, controller) {
        CallController(
            context = context.applicationContext,
            scope = scope,
            featureCall = controller::featureCall,
            takeAudioPort = controller::takeCallAudio,
            takeVideoPort = controller::takeCallVideo,
            onSuspendForPip = controller::suspendForCallPip,
            accountId = saved.account,
            takeConferenceVideo = controller::takeConferenceVideo,
            forwardedCall = controller::featureCallForwarded,
        )
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var active by remember { mutableStateOf(false) }

    DisposableEffect(controller, callController) {
        controller.onCallEvents = { events ->
            callController.handleSyncCallEvents(events) { callerId ->
                controller.threads.firstOrNull { it.id == callerId }?.title ?: callerId
            }
        }
        CallPipHost.shouldAutoEnterPip = { callController.shouldEnterPipOnUserLeave }
        CallPipHost.onPipModeChanged = { inPip -> callController.onPictureInPictureChanged(inPip) }
        onDispose {
            controller.onCallEvents = null
            CallPipHost.shouldAutoEnterPip = { false }
            CallPipHost.onPipModeChanged = {}
            callController.close()
        }
    }

    DisposableEffect(controller, lifecycle) {
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        fun updateForeground() {
            active = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && !keyguard.isKeyguardLocked
            controller.setForeground(active)
        }
        val observer = LifecycleEventObserver { _, _ -> updateForeground() }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                    active = false
                    controller.setForeground(false)
                } else updateForeground()
            }
        }
        ContextCompat.registerReceiver(
            context, receiver,
            // 亮屏也要复核一次：有的设备解锁后不发 USER_PRESENT，只发 SCREEN_ON。
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        lifecycle.addObserver(observer)
        dev.agentwechat.litetalk.notifications.LiteTalkSyncService.onPassivePushTick = controller::tickPassivePush
        updateForeground()
        onDispose {
            dev.agentwechat.litetalk.notifications.LiteTalkSyncService.onPassivePushTick = null
            lifecycle.removeObserver(observer)
            context.unregisterReceiver(receiver)
            controller.dispose()
        }
    }

    var tab by remember(saved.account) { mutableStateOf(WorkspaceTab.Messages) }
    var unreadJumpTick by remember(saved.account) { mutableStateOf(0) }
    var activeWebViewer by remember(saved.account) { mutableStateOf<ActiveWebViewer?>(null) }
    var minimizedWebViewer by remember(saved.account) { mutableStateOf<ActiveWebViewer?>(null) }
    var activeMiniProgram by remember(saved.account) { mutableStateOf<MiniProgramLaunchParams?>(null) }
    var minimizedMiniProgram by remember(saved.account) { mutableStateOf<MiniProgramLaunchParams?>(null) }
    var activePrivateChat by remember(saved.account) { mutableStateOf<ActivePrivateChat?>(null) }
    var showMigration by remember(saved.account) { mutableStateOf(false) }
    var showPaymentServices by remember(saved.account) { mutableStateOf(false) }
    var showQrScanner by remember(saved.account) { mutableStateOf(false) }
    var showTranslate by remember(saved.account) { mutableStateOf(false) }
    val appPrefs = rememberAppPreferences()
    val prefSnapshot = appPrefs.observeAsState()

    val state = controller.state
    val colors = PyTheme.colors
    val avatarLoader = remember(saved.account, controller) {
        AccountAvatarLoader(context.applicationContext, saved.account, controller::fetchAvatarBytes)
    }
    SideEffect {
        avatarLoader.epoch = controller.connectionLease
    }
    val chatting = tab == WorkspaceTab.Messages && controller.selectedThread != null
    val imeVisible = WindowInsets.ime.asPaddingValues().calculateBottomPadding() > 0.dp
    val unmutedUnreadTotal = controller.threads.sumOf { thread ->
        val muted = controller.threadPreference(thread.id)?.effectiveMuted == true
        if (!muted && thread.unreadCount > 0) thread.unreadCount else 0
    }
    val hasMutedUnread = controller.threads.any { thread ->
        val muted = controller.threadPreference(thread.id)?.effectiveMuted == true
        muted && thread.unreadCount > 0
    }
    LaunchedEffect(pendingOpenThreadId) {
        if (!pendingOpenThreadId.isNullOrBlank()) {
            controller.openThread(pendingOpenThreadId)
            tab = WorkspaceTab.Messages
            onClearPendingOpenThread()
        }
    }
    LaunchedEffect(controller.threads.size, unmutedUnreadTotal) {
        LiteTalkAppWidgetProvider.requestUpdate(context.applicationContext)
    }
    val hasModalOverlay = activeWebViewer != null ||
        activeMiniProgram != null ||
        activePrivateChat != null ||
        showMigration ||
        showPaymentServices ||
        showQrScanner ||
        showTranslate

    BackHandler(enabled = !hasModalOverlay && tab != WorkspaceTab.Messages) {
        tab = WorkspaceTab.Messages
    }

    CompositionLocalProvider(LocalPyAvatarLoader provides avatarLoader) {
        Box(modifier = modifier.fillMaxSize()) {
            Scaffold(
                modifier = Modifier.fillMaxSize(),
                containerColor = colors.groupedBackground,
                bottomBar = {
                    if (!(chatting && imeVisible) && !callController.inPipMode) {
                        WorkspaceBottomBar(
                            selected = tab,
                            messagesUnreadCount = unmutedUnreadTotal,
                            messagesMutedDot = unmutedUnreadTotal == 0 && hasMutedUnread,
                            contactsBadgeCount = controller.incomingFriends.size,
                            onSelect = { next ->
                                if (next != tab) {
                                    tab = next
                                } else if (next == WorkspaceTab.Messages && controller.selectedThread != null) {
                                    controller.closeThread()
                                } else if (next == WorkspaceTab.Messages) {
                                    unreadJumpTick++
                                }
                            },
                        )
                    }
                },
            ) { inner ->
                Box(Modifier.fillMaxSize().padding(inner).consumeWindowInsets(inner)) {
                    when (tab) {
                        WorkspaceTab.Messages -> InboxScreen(
                            saved = saved,
                            controller = controller,
                            active = active,
                            modifier = Modifier.fillMaxSize(),
                            onSwitchAccount = onSwitchAccount,
                            unreadJumpTick = unreadJumpTick,
                            onStartCall = { peerId, peerName, video ->
                                if (peerId.endsWith("@chatroom")) {
                                    scope.launch {
                                        val invitees = withContext(Dispatchers.IO) {
                                            runCatching {
                                                ContactDirectoryStore(context.applicationContext, saved.account).use { store ->
                                                    store.members(peerId)?.roster?.members
                                                        ?.map { it.id }
                                                        ?.filter { it != saved.account }
                                                        .orEmpty()
                                                }
                                            }.getOrDefault(emptyList())
                                        }
                                        callController.startConferenceCall(peerId, peerName, invitees, video)
                                    }
                                } else {
                                    callController.startOutgoingCall(peerId, peerName, video)
                                }
                            },
                            onOpenPrivateChat = { peerId, peerTitle ->
                                activePrivateChat = ActivePrivateChat(peerId, peerTitle)
                            },
                            onOpenWebUrl = { url, title, isGroup ->
                                activeWebViewer = ActiveWebViewer(
                                    url = url,
                                    title = title,
                                    scene = if (isGroup) WeChatWebScene.GROUP_CHAT else WeChatWebScene.DIRECT_CHAT,
                                )
                            },
                            onOpenMiniProgram = { appId, pagePath, title, webUrl, peerId ->
                                activeMiniProgram = MiniProgramLaunchParams(
                                    appId = appId,
                                    pagePath = pagePath,
                                    title = title,
                                    webUrl = webUrl,
                                    scene = if (peerId.endsWith("@chatroom")) 1008 else 1007,
                                    chatPeerId = peerId,
                                )
                            },
                            onOpenScanner = { showQrScanner = true },
                        )
                        WorkspaceTab.Contacts -> key(saved.account, controller.connectionLease) {
                            ContactsScreen(
                                account = saved.account,
                                call = controller::featureCall,
                                onBack = null,
                                onOpenThread = { id ->
                                    controller.openThread(id)
                                    tab = WorkspaceTab.Messages
                                },
                                modifier = Modifier.fillMaxSize(),
                                incomingFriends = controller.incomingFriends,
                                onFriendRequestHandled = controller::dismissFriendRequest,
                            )
                        }
                        WorkspaceTab.Discover -> DiscoverTabScreen(
                            featureCall = controller::featureCall,
                            momentsContent = { onBack ->
                                if (state is InboxState.Connected) {
                                    key(saved.account, controller.connectionLease) {
                                        MomentsScreen(
                                            account = saved.account,
                                            call = controller::featureCall,
                                            onBack = onBack,
                                            modifier = Modifier.fillMaxSize(),
                                            publishMoment = controller::publishMoment,
                                            fetchMedia = controller::fetchMomentMedia,
                                        )
                                    }
                                } else {
                                    LockedTab(
                                        icon = PyIcons.moments,
                                        title = if (state is InboxState.Paused) "连接已暂停" else "朋友圈需要授权连接",
                                        description = if (state is InboxState.Paused) "回到消息标签点『立即恢复』即可继续。" else "连接当前账号后，才能查看朋友圈。",
                                    )
                                }
                            },
                            onOpenWebUrl = { url, title, scene ->
                                activeWebViewer = ActiveWebViewer(url = url, title = title, scene = scene)
                            },
                            onLaunchMiniProgram = { params ->
                                activeMiniProgram = params
                            },
                            onOpenMigration = {
                                showMigration = true
                            },
                            onOpenScanner = {
                                showQrScanner = true
                            },
                        )
                        WorkspaceTab.PiliPlus -> PiliPlusTabScreen(
                            accountId = saved.account,
                            shareTargets = remember(controller.threads) {
                                controller.threads
                                    .filter { it.id != saved.account }
                                    .map { WeChatShareTarget(it.id, it.title) }
                            },
                            onShareToWeChat = { threadId, title, desc, url ->
                                controller.sendShareCard(threadId, title, desc, url)
                            },
                            onOpenInWebView = { url, title ->
                                activeWebViewer = ActiveWebViewer(
                                    url = url,
                                    title = title,
                                    scene = WeChatWebScene.UNKNOWN,
                                )
                            },
                        )
                        WorkspaceTab.Me -> MeTabScreen(
                            accountId = saved.account,
                            accountDisplayName = saved.account,
                            featureCall = controller::featureCall,
                            favoritesContent = { onBack ->
                                if (state is InboxState.Connected) {
                                    key(saved.account, controller.connectionLease) {
                                        CloudFavoritesScreen(
                                            account = saved.account,
                                            call = controller::featureCall,
                                            onBack = onBack,
                                            modifier = Modifier.fillMaxSize(),
                                            uploadNotePlan = controller::uploadFavoriteNote,
                                            fetchAsset = controller::fetchFavoriteMedia,
                                        )
                                    }
                                } else {
                                    LockedTab(
                                        icon = PyIcons.favorites,
                                        title = if (state is InboxState.Paused) "连接已暂停" else "收藏需要授权账号",
                                        description = if (state is InboxState.Paused) "回到消息标签点『立即恢复』即可继续。" else "连接当前账号后，才能查看云收藏。",
                                    )
                                }
                            },
                            settingsContent = { onBack ->
                                SettingsScreen(
                                    onBack = onBack,
                                    modifier = Modifier.fillMaxSize(),
                                    onSelectAccount = { onSwitchAccount() },
                                    account = saved.account,
                                    callFeature = controller::featureCall,
                                    onAccountDisconnected = onSwitchAccount,
                                    onOpenTranslate = { showTranslate = true },
                                    footer = if (BuildConfig.DEBUG) {
                                        {
                                            DeveloperSelfCheck(
                                                modifier = Modifier.fillMaxWidth(),
                                                edgePadding = 0.dp,
                                            )
                                        }
                                    } else {
                                        null
                                    },
                                )
                            },
                            onOpenPaymentServices = { showPaymentServices = true },
                            onOpenMigration = { showMigration = true },
                        )
                    }
                }
            }

            // Full-screen authenticated WeChat WebView overlay
            activeWebViewer?.let { viewer ->
                Box(modifier = Modifier.fillMaxSize()) {
                    WeChatWebViewerScreen(
                        url = viewer.url,
                        account = saved.account,
                        scene = viewer.scene,
                        call = controller::featureCall,
                        onClose = { activeWebViewer = null },
                        initialTitle = viewer.title,
                        friendUsername = viewer.friendUsername,
                        onLaunchMiniProgram = { appId, path ->
                            activeWebViewer = null
                            activeMiniProgram = MiniProgramLaunchParams(
                                appId = appId,
                                pagePath = path,
                                scene = 1001,
                            )
                        },
                    )
                    if (prefSnapshot.floatingWindowEnabled) {
                        Surface(
                            shape = RoundedCornerShape(20.dp),
                            color = colors.cardBackground.copy(alpha = 0.94f),
                            shadowElevation = 4.dp,
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .padding(end = 16.dp, bottom = 28.dp)
                                .clickable {
                                    minimizedWebViewer = viewer
                                    activeWebViewer = null
                                },
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Icon(PyIcons.pip, contentDescription = "浮窗最小化", tint = colors.accent, modifier = Modifier.size(16.dp))
                                Text("浮窗", style = PyTheme.type.caption, color = colors.primaryText)
                            }
                        }
                    }
                }
            }

            // Full-screen MiniProgram runtime overlay
            activeMiniProgram?.let { mpParams ->
                Box(modifier = Modifier.fillMaxSize()) {
                    MiniProgramHostScreen(
                        params = mpParams,
                        accountUsername = saved.account,
                        accountDisplayName = saved.account,
                        featureCall = controller::featureCall,
                        forwardedCall = controller::featureCallForwarded,
                        onOpenFallbackWebUrl = { url, title ->
                            activeWebViewer = ActiveWebViewer(url = url, title = title, scene = WeChatWebScene.UNKNOWN)
                        },
                        onClose = { activeMiniProgram = null },
                    )
                    if (prefSnapshot.floatingWindowEnabled) {
                        Surface(
                            shape = RoundedCornerShape(20.dp),
                            color = colors.cardBackground.copy(alpha = 0.94f),
                            shadowElevation = 4.dp,
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .padding(end = 16.dp, bottom = 28.dp)
                                .clickable {
                                    minimizedMiniProgram = mpParams
                                    activeMiniProgram = null
                                },
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Icon(PyIcons.pip, contentDescription = "浮窗最小化", tint = colors.accent, modifier = Modifier.size(16.dp))
                                Text("浮窗", style = PyTheme.type.caption, color = colors.primaryText)
                            }
                        }
                    }
                }
            }

            // End-to-End Encrypted Private Chat overlay
            activePrivateChat?.let { priv ->
                PrivateChatScreen(
                    account = saved.account,
                    peer = priv.peerId,
                    peerTitle = priv.peerTitle,
                    onSendPlainTextEnvelope = { cardOrEnvelope ->
                        controller.openThread(priv.peerId)
                        controller.sendText(cardOrEnvelope)
                    },
                    onBack = { activePrivateChat = null },
                )
            }

            // LAN Chat Migration Receiver overlay
            if (showMigration) {
                ChatMigrationScreen(
                    account = saved.account,
                    call = controller::featureCall,
                    onBack = { showMigration = false },
                )
            }

            // Payment Services (WCPaySign / Invoices / Receipt Addresses) overlay
            if (showPaymentServices) {
                PaymentServicesScreen(
                    call = controller::featureCall,
                    onBack = { showPaymentServices = false },
                )
            }

            // Real Camera2 + ZXing QR Scanner overlay
            if (showQrScanner) {
                QrScannerScreen(
                    featureCall = controller::featureCall,
                    onOpenWebUrl = { url, title ->
                        showQrScanner = false
                        activeWebViewer = ActiveWebViewer(url = url, title = title, scene = WeChatWebScene.UNKNOWN)
                    },
                    onBack = { showQrScanner = false },
                )
            }

            // Reachable TranslatePanel entry (text / offline image OCR / web translation)
            if (showTranslate) {
                TranslatePanel(
                    account = saved.account,
                    call = controller::featureCall,
                    onBack = { showTranslate = false },
                    modifier = Modifier.fillMaxSize(),
                )
            }

            // Global Floating Window multitasking capsule (when minimized WebView / MiniProgram exists)
            if (prefSnapshot.floatingWindowEnabled && !hasModalOverlay && (minimizedWebViewer != null || minimizedMiniProgram != null)) {
                val isMp = minimizedMiniProgram != null
                val label = if (isMp) {
                    minimizedMiniProgram!!.title?.takeIf { it.isNotBlank() } ?: "小程序浮窗"
                } else {
                    minimizedWebViewer!!.title?.takeIf { it.isNotBlank() } ?: "网页浮窗"
                }
                Surface(
                    shape = RoundedCornerShape(24.dp),
                    color = colors.cardBackground,
                    shadowElevation = 6.dp,
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(end = 14.dp, bottom = if (chatting) 84.dp else 92.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .clickable {
                                if (isMp) {
                                    activeMiniProgram = minimizedMiniProgram
                                    minimizedMiniProgram = null
                                } else {
                                    activeWebViewer = minimizedWebViewer
                                    minimizedWebViewer = null
                                }
                            }
                            .padding(start = 12.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = if (isMp) PyIcons.miniProgram else PyIcons.web,
                            contentDescription = null,
                            tint = colors.accent,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = label,
                            style = PyTheme.type.caption,
                            color = colors.primaryText,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(end = 2.dp),
                        )
                        Icon(
                            imageVector = PyIcons.close,
                            contentDescription = "关闭浮窗",
                            tint = colors.tertiaryText,
                            modifier = Modifier
                                .size(16.dp)
                                .clickable {
                                    if (isMp) minimizedMiniProgram = null else minimizedWebViewer = null
                                },
                        )
                    }
                }
            }

            // System Share Receiver target picker dialog
            pendingShare?.let { share ->
                ExternalShareTargetDialog(
                    share = share,
                    threads = controller.threads.filter { it.id != saved.account },
                    onDismiss = onClearPendingShare,
                    onSendToThread = { thread ->
                        scope.launch {
                            controller.openThread(thread.id)
                            tab = WorkspaceTab.Messages
                            if (!share.text.isNullOrBlank()) {
                                controller.sendText(share.text)
                            }
                            for (uri in share.uris) {
                                val resolvedMime = share.mimeType
                                    ?: context.contentResolver.getType(uri)
                                    ?: ""
                                if (resolvedMime.startsWith("image/")) {
                                    val prepared = ChatMediaPreparer.prepareImage(context, uri, keepOriginal = false)
                                    if (prepared != null) {
                                        runCatching { controller.sendPicture(thread.id, prepared.jpeg) }
                                    }
                                } else {
                                    val prepared = ChatMediaPreparer.prepareFile(context, uri)
                                    if (prepared != null) {
                                        runCatching {
                                            controller.sendFile(
                                                recipient = thread.id,
                                                name = prepared.displayName,
                                                sourceFile = prepared.tempFile,
                                                byteCount = prepared.byteCount,
                                                sha256 = prepared.sha256,
                                            )
                                        }
                                        runCatching { prepared.tempFile.delete() }
                                    }
                                }
                            }
                            onClearPendingShare()
                        }
                    },
                )
            }

            // 1:1 & Conference Audio/Video Call overlay / PiP view / Floating minimized pill
            CallOverlayHost(
                controller = callController,
                onRequestEnterPip = {
                    (context as? MainActivity)?.enterCallPictureInPicture()
                },
            )
        }
    }
}

@Composable
private fun ExternalShareTargetDialog(
    share: PendingExternalShare,
    threads: List<Conversation>,
    onDismiss: () -> Unit,
    onSendToThread: (Conversation) -> Unit,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    var query by remember { mutableStateOf("") }
    var sending by remember { mutableStateOf(false) }
    val filtered = remember(threads, query) {
        val q = query.trim()
        if (q.isEmpty()) threads.take(30)
        else threads.filter { it.title.contains(q, ignoreCase = true) || it.id.contains(q, ignoreCase = true) }.take(30)
    }
    val summary = buildString {
        if (!share.text.isNullOrBlank()) append("文本：${share.text.take(40)}")
        if (share.uris.isNotEmpty()) {
            if (isNotEmpty()) append(" · ")
            append("${share.uris.size} 个媒体/文件")
        }
    }
    AlertDialog(
        onDismissRequest = { if (!sending) onDismiss() },
        containerColor = colors.cardBackground,
        title = {
            Text("发送给聊天对象", style = type.headline, color = colors.primaryText)
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (summary.isNotBlank()) {
                    Text(
                        text = summary,
                        style = type.footnote,
                        color = colors.secondaryText,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = { Text("搜索联系人或群聊") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 280.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    if (filtered.isEmpty()) {
                        Text(
                            text = "没有匹配的会话",
                            style = type.footnote,
                            color = colors.tertiaryText,
                            modifier = Modifier.padding(vertical = 16.dp),
                        )
                    } else {
                        filtered.forEach { thread ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable(enabled = !sending) {
                                        sending = true
                                        onSendToThread(thread)
                                    }
                                    .padding(vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                PyAvatar(
                                    id = thread.id,
                                    label = thread.title,
                                    size = 36.dp,
                                )
                                Text(
                                    text = thread.title,
                                    style = type.body,
                                    color = colors.primaryText,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            PyRowDivider()
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !sending) {
                Text("取消", color = colors.secondaryText)
            }
        },
    )
}

@Composable
private fun LockedTab(icon: ImageVector, title: String, description: String) {
    // PyEmptyState 自带左右留白与上下间距，这里只负责居中。
    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        PyEmptyState(icon = icon, title = title, description = description)
    }
}

@Composable
private fun WorkspaceBottomBar(
    selected: WorkspaceTab,
    messagesUnreadCount: Int,
    messagesMutedDot: Boolean,
    contactsBadgeCount: Int = 0,
    onSelect: (WorkspaceTab) -> Unit,
) {
    val colors = PyTheme.colors
    Column(Modifier.fillMaxWidth()) {
        PyRowDivider()
        NavigationBar(
            containerColor = colors.cardBackground,
            tonalElevation = 0.dp,
        ) {
            WorkspaceTab.entries.forEach { tab ->
                NavigationBarItem(
                    selected = selected == tab,
                    onClick = { onSelect(tab) },
                    icon = {
                        if (tab == WorkspaceTab.Messages && (messagesUnreadCount > 0 || messagesMutedDot)) {
                            BadgedBox(
                                badge = {
                                    if (messagesUnreadCount > 0) {
                                        PyUnreadBadge(count = messagesUnreadCount)
                                    } else {
                                        PyUnreadBadge(count = 1, muted = true)
                                    }
                                },
                            ) {
                                Icon(
                                    imageVector = tab.icon,
                                    contentDescription = tab.label,
                                    modifier = Modifier.size(24.dp),
                                )
                            }
                        } else if (tab == WorkspaceTab.Contacts && contactsBadgeCount > 0) {
                            BadgedBox(
                                badge = { PyUnreadBadge(count = contactsBadgeCount) },
                            ) {
                                Icon(
                                    imageVector = tab.icon,
                                    contentDescription = tab.label,
                                    modifier = Modifier.size(24.dp),
                                )
                            }
                        } else {
                            Icon(
                                imageVector = tab.icon,
                                contentDescription = tab.label,
                                modifier = Modifier.size(24.dp),
                            )
                        }
                    },
                    label = { Text(tab.label, style = PyTheme.type.caption) },
                    alwaysShowLabel = true,
                    colors = NavigationBarItemDefaults.colors(
                        selectedIconColor = colors.accent,
                        selectedTextColor = colors.accent,
                        indicatorColor = colors.accent.copy(alpha = 0.12f),
                        unselectedIconColor = colors.secondaryText,
                        unselectedTextColor = colors.secondaryText,
                    ),
                )
            }
        }
    }
}

internal sealed interface NativeCheckState {
    data object Idle : NativeCheckState
    data object Running : NativeCheckState
    data class Done(val loopback: Int, val pictureBytes: Int, val abi: String) : NativeCheckState
    data class Failed(val message: String) : NativeCheckState
}

/**
 * 原 MainActivity 里的"开发者自检"区（原生层信息 + 运行按钮 + 结果卡片）原样搬到这里。
 * 登录页默认展开（保持登录流程可见）；设置标签底部默认折叠。
 */
@Composable
internal fun DeveloperSelfCheck(
    modifier: Modifier = Modifier,
    initiallyExpanded: Boolean = false,
    edgePadding: Dp = 0.dp,
) {
    val scope = rememberCoroutineScope()
    var state by remember { mutableStateOf<NativeCheckState>(NativeCheckState.Idle) }
    var expanded by rememberSaveable { mutableStateOf(initiallyExpanded) }
    val colors = PyTheme.colors
    val type = PyTheme.type

    Column(modifier.fillMaxWidth()) {
        HorizontalDivider(color = colors.separator)
        Row(
            Modifier
                .fillMaxWidth()
                .clickable { expanded = !expanded }
                .padding(horizontal = edgePadding, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("开发者自检", style = type.headline, color = colors.primaryText)
            Spacer(Modifier.weight(1f))
            Text(if (expanded) "收起" else "展开", style = type.caption, color = colors.accent)
        }
        if (expanded) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = 380.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = edgePadding)
                    .padding(bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                PyGroupedCard(modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("原生层", style = type.headline, color = colors.primaryText)
                        Text(
                            "库：libxiaomei.so（libxiaomei_protocol_bridge.a 静态链接）",
                            style = type.footnote,
                            color = colors.primaryText,
                        )
                        Text(
                            "构建目标：${XmNative.runCatching { buildTarget() }.getOrDefault("未加载")}",
                            style = type.footnote,
                            color = colors.primaryText,
                        )
                        Text("包名：${BuildConfig.APPLICATION_ID}", style = type.footnote, color = colors.primaryText)
                    }
                }

                PyPrimaryButton(
                    text = if (state is NativeCheckState.Running) "自检中…" else "运行原生自检",
                    onClick = {
                        state = NativeCheckState.Running
                        scope.launch {
                            val next = withContext(Dispatchers.IO) {
                                runCatching {
                                    NativeCheckState.Done(
                                        loopback = XmNative.loopbackCheck(),
                                        pictureBytes = XmNative.demoPicture()?.size ?: 0,
                                        abi = XmNative.buildTarget(),
                                    )
                                }.getOrElse { NativeCheckState.Failed(it.message ?: it.toString()) }
                            }
                            state = next
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = state !is NativeCheckState.Running,
                )

                PyGroupedCard(modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("结果", style = type.headline, color = colors.primaryText)
                        when (val current = state) {
                            NativeCheckState.Idle -> Text("尚未运行。", style = type.footnote, color = colors.primaryText)
                            NativeCheckState.Running -> Text(
                                "正在调用 xm_loopback_check 与 xm_demo_picture…",
                                style = type.footnote,
                                color = colors.primaryText,
                            )
                            is NativeCheckState.Failed -> Text(
                                "失败：${current.message}",
                                style = type.footnote,
                                color = colors.destructive,
                            )
                            is NativeCheckState.Done -> {
                                Text(
                                    "xm_loopback_check = ${current.loopback}（1 表示通过）",
                                    style = type.footnote,
                                    color = colors.primaryText,
                                )
                                Text(
                                    "xm_demo_picture = ${current.pictureBytes} 字节",
                                    style = type.footnote,
                                    color = colors.primaryText,
                                )
                                Text("ABI = ${current.abi}", style = type.footnote, color = colors.primaryText)
                            }
                        }
                    }
                }
            }
        }
    }
}
