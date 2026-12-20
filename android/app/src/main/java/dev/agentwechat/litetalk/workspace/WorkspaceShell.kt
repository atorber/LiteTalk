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
import androidx.compose.runtime.LaunchedEffect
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
import org.json.JSONObject
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.agentwechat.litetalk.BuildConfig
import dev.agentwechat.litetalk.contacts.ContactsScreen
import dev.agentwechat.litetalk.favorites.CloudFavoritesScreen
import dev.agentwechat.litetalk.moments.MomentsPublishTransport
import dev.agentwechat.litetalk.moments.MomentsScreen
import dev.agentwechat.litetalk.native.XmNative
import dev.agentwechat.litetalk.notify.ReceiveService
import dev.agentwechat.litetalk.pyui.LocalPyAvatarLoader
import dev.agentwechat.litetalk.pyui.PyEmptyState
import dev.agentwechat.litetalk.pyui.PyGroupedCard
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyPrimaryButton
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PyTheme
import dev.agentwechat.litetalk.pyui.PyUnreadBadge
import dev.agentwechat.litetalk.settings.SettingsScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import dev.agentwechat.litetalk.i18n.tr

/** 底部五栏：与 iOS `workspaceTabs` 的顺序和文案一致；消息栏显示未静音未读总数或免打扰圆点。 */
private enum class WorkspaceTab(val label: String, val icon: ImageVector) {
    Messages(tr("消息"), PyIcons.messages),
    Contacts(tr("通讯录"), PyIcons.contacts),
    Moments(tr("朋友圈"), PyIcons.momentsAperture),
    Favorites(tr("收藏"), PyIcons.favorites),
    Settings(tr("设置"), PyIcons.settings),
}

/**
 * 登录后的唯一工作区壳：持有唯一的 [InboxController]，五个标签共享同一连接与账号。
 *
 * 前台 / 锁屏生命周期逻辑原先在 InboxScreen 中，现原样上提到这里。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun WorkspaceShell(
    saved: SavedAccount,
    modifier: Modifier = Modifier,
    onSwitchAccount: () -> Unit = {},
    /** 从通知点进来要打开的会话；打开后由 [onThreadHandled] 清掉，避免重复打开。 */
    pendingThread: String? = null,
    onThreadHandled: () -> Unit = {},
    /** 当前账号退出或被移除后由账号页调用，宿主据此结束工作区。 */
    onLoggedOut: () -> Unit = {},
    /** 账号页刷新了当前账号的路由，宿主保存新路由供下次连接使用。 */
    onRouteRefreshed: (SavedAccount) -> Unit = {},
) {
    val context = LocalContext.current
    val controller = remember(saved.account) { InboxController(context, saved) }
    val shellScope = rememberCoroutineScope()
    // 互动收件箱提到壳层：台账在进入工作区时就解码，朋友圈页顶栏与标签都能直接读未读数。
    val interactions = remember(saved.account, controller, shellScope) {
        controller.momentsInteractions(shellScope)
    }
    LaunchedEffect(interactions) { interactions.start() }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var active by remember { mutableStateOf(false) }
    val keyguard = context.getSystemService(KeyguardManager::class.java)
    // 界面可见性与前后台收信分开：后台收信开启且前台服务在跑时，离开界面仍保持同步，
    // 新消息改由系统通知提醒；服务被停掉时立即回到普通前后台行为。
    fun updateForeground() {
        val visible = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && !keyguard.isKeyguardLocked
        // 前台与否由控制器统一决定：可见、或后台收信请求已发出、或前台服务仍在运行，都保持同步。
        active = controller.onAppVisibilityChanged(visible)
    }
    LaunchedEffect(ReceiveService.running, ReceiveService.stoppedByUser, controller) { updateForeground() }
    DisposableEffect(controller, lifecycle) {
        val observer = LifecycleEventObserver { _, _ -> updateForeground() }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) = updateForeground()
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
        updateForeground()
        onDispose {
            lifecycle.removeObserver(observer)
            context.unregisterReceiver(receiver)
            controller.dispose()
        }
    }

    var tab by remember(saved.account) { mutableStateOf(WorkspaceTab.Messages) }
    LaunchedEffect(pendingThread) {
        val thread = pendingThread?.takeIf { it.isNotBlank() } ?: return@LaunchedEffect
        controller.openThread(thread)
        tab = WorkspaceTab.Messages
        onThreadHandled()
    }
    var unreadJumpTick by remember(saved.account) { mutableStateOf(0) }
    val state = controller.state
    val colors = PyTheme.colors
    val avatarLoader = remember(saved.account, controller) {
        AccountAvatarLoader(context.applicationContext, saved.account, controller::fetchAvatarBytes)
    }
    SideEffect {
        avatarLoader.epoch = controller.connectionLease
    }
    // 聊天页保留标签栏（iOS 未隐藏），但键盘弹出时让内容区延伸到窗口底部，
    // 使 ChatScreen 的 imePadding() 恰好把输入条顶到键盘上沿（不额外留出标签栏高度）。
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

    // 非消息标签根页面按系统返回键：先切回「消息」标签（符合安卓导航直觉）。
    // 消息标签根页面不拦截返回键，交还系统退到桌面。
    BackHandler(enabled = tab != WorkspaceTab.Messages) { tab = WorkspaceTab.Messages }

    CompositionLocalProvider(LocalPyAvatarLoader provides avatarLoader) {
        Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = colors.groupedBackground,
        bottomBar = {
            if (!(chatting && imeVisible)) {
                WorkspaceBottomBar(
                    selected = tab,
                    messagesUnreadCount = unmutedUnreadTotal,
                    messagesMutedDot = unmutedUnreadTotal == 0 && hasMutedUnread,
                    onSelect = { next ->
                        if (next != tab) {
                            tab = next
                        } else if (next == WorkspaceTab.Messages && controller.selectedThread != null) {
                            // 再点一次当前"消息"标签 = 回到消息列表（iOS 再点当前 tab 回到根页的行为）。
                            controller.closeThread()
                        } else if (next == WorkspaceTab.Messages) {
                            // 在消息列表根页再点一次「消息」标签 = 跳到下一条未读会话（微信/飞书效率交互）。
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
                )
                WorkspaceTab.Contacts -> key(saved.account, controller.connectionLease) {
                    ContactsScreen(
                        account = saved.account,
                        call = controller::featureCall,
                        onBack = null, // 标签根页面：不显示返回、不注册返回
                        onOpenThread = { id ->
                            controller.openThread(id)
                            tab = WorkspaceTab.Messages
                        },
                        friendRows = { controller.friendRequestRows() },
                        forgetFriendRequest = { serverID -> controller.forgetFriendRequest(serverID) },
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                WorkspaceTab.Moments -> if (state is InboxState.Connected) {
                    key(saved.account, controller.connectionLease) {
                        MomentsScreen(
                            account = saved.account,
                            call = controller::featureCall,
                            onBack = null, // 标签根页面：不显示返回、不注册返回
                            interactions = interactions,
                            publish = object : MomentsPublishTransport {
                                override suspend fun publish(intent: JSONObject, media: List<ByteArray>): JSONObject? =
                                    controller.publishMoment(intent, media)
                            },
                            media = controller.momentsMediaTransport(),
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                } else {
                    LockedTab(
                        icon = PyIcons.moments,
                        // 已授权但连接只是被系统暂停时，不能再说“需要授权连接”。
                        title = if (state is InboxState.Paused) tr("连接已暂停") else tr("朋友圈需要授权连接"),
                        description = if (state is InboxState.Paused) tr("回到消息标签点『立即恢复』即可继续。") else tr("连接当前账号后，才能查看朋友圈。"),
                    )
                }
                WorkspaceTab.Favorites -> if (state is InboxState.Connected) {
                    key(saved.account, controller.connectionLease) {
                        CloudFavoritesScreen(
                            account = saved.account,
                            call = controller::featureCall,
                            onBack = null, // 标签根页面：不显示返回、不注册返回
                            uploadNote = { request -> controller.uploadFavoriteNote(request) },
                            readAsset = { record, asset, onProgress -> controller.readFavoriteAsset(record, asset, onProgress) },
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                } else {
                    LockedTab(
                        icon = PyIcons.favorites,
                        // 已授权但连接只是被系统暂停时，不能再说“需要授权账号”。
                        title = if (state is InboxState.Paused) tr("连接已暂停") else tr("收藏需要授权账号"),
                        description = if (state is InboxState.Paused) tr("回到消息标签点『立即恢复』即可继续。") else tr("连接当前账号后，才能查看云收藏。"),
                    )
                }
                WorkspaceTab.Settings -> SettingsScreen(
                    onBack = null, // 标签根页面：不显示返回、不注册返回
                    modifier = Modifier.fillMaxSize(),
                    onSelectAccount = { onSwitchAccount() },
                    // 自动下载阈值按账号存；多账号时必须显式给出当前账号，否则设置页会隐藏该分组。
                    account = saved.account,
                    // 只有当前账号的前台连接可以向微信提交退出；本机操作不需要连接。
                    controller = controller,
                    onLoggedOut = onLoggedOut,
                    onRouteRefreshed = onRouteRefreshed,
                    // 开发者自检放进设置页自身滚动流末尾，且仅 Debug 包展示，避免钉死在底部或嵌套滚动。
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
            }
        }
    }
    }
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
            Text(tr("开发者自检"), style = type.headline, color = colors.primaryText)
            Spacer(Modifier.weight(1f))
            Text(if (expanded) tr("收起") else tr("展开"), style = type.caption, color = colors.accent)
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
                        Text(tr("原生层"), style = type.headline, color = colors.primaryText)
                        Text(
                            tr("库：libxiaomei.so（libxiaomei_protocol_bridge.a 静态链接）"),
                            style = type.footnote,
                            color = colors.primaryText,
                        )
                        Text(
                            tr("构建目标：{0}", XmNative.runCatching { buildTarget() }.getOrDefault("未加载")),
                            style = type.footnote,
                            color = colors.primaryText,
                        )
                        Text(tr("包名：{0}", BuildConfig.APPLICATION_ID), style = type.footnote, color = colors.primaryText)
                    }
                }

                PyPrimaryButton(
                    text = if (state is NativeCheckState.Running) tr("自检中…") else tr("运行原生自检"),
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
                        Text(tr("结果"), style = type.headline, color = colors.primaryText)
                        when (val current = state) {
                            NativeCheckState.Idle -> Text(tr("尚未运行。"), style = type.footnote, color = colors.primaryText)
                            NativeCheckState.Running -> Text(
                                tr("正在调用 xm_loopback_check 与 xm_demo_picture…"),
                                style = type.footnote,
                                color = colors.primaryText,
                            )
                            is NativeCheckState.Failed -> Text(
                                tr("失败：{0}", current.message),
                                style = type.footnote,
                                color = colors.destructive,
                            )
                            is NativeCheckState.Done -> {
                                Text(
                                    tr("xm_loopback_check = {0}（1 表示通过）", current.loopback),
                                    style = type.footnote,
                                    color = colors.primaryText,
                                )
                                Text(
                                    tr("xm_demo_picture = {0} 字节", current.pictureBytes),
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
