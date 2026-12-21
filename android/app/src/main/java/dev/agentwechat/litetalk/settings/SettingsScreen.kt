package dev.agentwechat.litetalk.settings

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.agentwechat.litetalk.BuildConfig
import dev.agentwechat.litetalk.mediacache.MediaCacheSettingsPanel
import dev.agentwechat.litetalk.notify.MessageNotifier
import dev.agentwechat.litetalk.notify.ReceiveService
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyGroupedCard
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyLargeTitle
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PySectionHeader
import dev.agentwechat.litetalk.pyui.PySegmentedControl
import dev.agentwechat.litetalk.pyui.PySwitch
import dev.agentwechat.litetalk.pyui.PyTheme
import dev.agentwechat.litetalk.workspace.RouteStore
import dev.agentwechat.litetalk.workspace.InboxController
import dev.agentwechat.litetalk.workspace.SavedAccount
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.i18n.AppLanguage

/**
 * 设置页。正文列左右各 PyDim.pagePadding（16dp），与壳层追加的开发者自检区
 * （edgePadding = 16.dp）对齐。
 *
 * [onBack] 为 null 表示这是标签根页面：用大标题、不显示返回、不拦截系统返回键。
 * 从登录页推入时（onBack != null）用带返回的内联栏。
 */
@Composable
internal fun SettingsScreen(
    onBack: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    onSelectAccount: ((SavedAccount) -> Unit)? = null,
    account: String? = null,
    footer: (@Composable () -> Unit)? = null,
    /** 当前账号的前台连接；为 null 时账号页只能做本机操作（不能向微信提交退出）。 */
    controller: InboxController? = null,
    /** 当前账号退出或被移除后调用，让宿主结束工作区。 */
    onLoggedOut: (() -> Unit)? = null,
    /** 路由刷新成功后回调，宿主据此替换当前账号的路由，供下次连接使用。 */
    onRouteRefreshed: ((SavedAccount) -> Unit)? = null,
) {
    val context = LocalContext.current
    val preferences = rememberAppPreferences()
    val value = preferences.observeAsState()
    var accountsPage by rememberSaveable { mutableStateOf(false) }
    var mediaCacheAccount by rememberSaveable { mutableStateOf<String?>(null) }
    var savedCount by remember { mutableStateOf<Int?>(null) }
    var autoDownloadAccount by remember { mutableStateOf<String?>(null) }
    var autoDownloadBytes by remember { mutableStateOf(0L) }
    var notifications by remember { mutableStateOf(false) }
    var microphone by remember { mutableStateOf("") }
    var camera by remember { mutableStateOf("") }
    var notice by remember { mutableStateOf<String?>(null) }
    var backgroundReceive by remember { mutableStateOf(false) }
    RefreshOnResume {
        val accounts = runCatching { RouteStore.accepted(context) }.getOrNull()
        savedCount = accounts?.size
        // 调用方（壳层）可传当前账号；旧调用点不传时，仅在本机恰好一个账号时使用它。
        val resolved = account?.takeIf { it.isNotBlank() } ?: accounts?.singleOrNull()?.account
        autoDownloadAccount = resolved
        autoDownloadBytes = if (resolved != null) preferences.autoDownloadMaxBytes(resolved) else 0L
        notifications = NotificationManagerCompat.from(context).areNotificationsEnabled()
        backgroundReceive = resolved != null && preferences.backgroundReceive(resolved)
        microphone = permissionTitle(context, Manifest.permission.RECORD_AUDIO)
        camera = permissionTitle(context, Manifest.permission.CAMERA)
    }
    val mediaCacheOpen = mediaCacheAccount
    if (mediaCacheOpen != null) {
        MediaCacheSettingsPanel(account = mediaCacheOpen, onBack = { mediaCacheAccount = null }, modifier = modifier)
        return
    }
    if (accountsPage) {
        AccountsScreen(
            onBack = { accountsPage = false },
            onSelect = onSelectAccount,
            modifier = modifier,
            controller = controller,
            onLoggedOut = onLoggedOut,
            onRouteRefreshed = onRouteRefreshed,
        )
        return
    }
    // 标签根页面不拦截系统返回；只有被推入时才返回上一层。
    if (onBack != null) BackHandler(onBack = onBack)

    val colors = PyTheme.colors
    val type = PyTheme.type
    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        if (onBack == null) {
            // PyLargeTitle 自带左右 16dp，与正文列（PyDim.pagePadding）对齐。
            PyLargeTitle(title = tr("设置"))
        } else {
            // 被推入时（登录落地页）用带返回的内联栏，缩进与 ChatScreen 一致（组件自带 4dp）。
            PyInlineTopBar(title = tr("设置"), onBack = onBack)
        }
        Column(Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding)) {
            SettingsSection(tr("外观"), footer = tr("跟随系统会随设备的深浅色设置切换。")) {
                PySegmentedControl(
                    options = AppAppearance.entries.map { it.title },
                    selectedIndex = AppAppearance.entries.indexOf(value.appearance).coerceAtLeast(0),
                    onSelect = { preferences.setAppearance(AppAppearance.entries[it]) },
                    modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 10.dp),
                )
            }
            SettingsSection(tr("语言"), footer = tr("切换后立即应用到所有页面。")) {
                PySegmentedControl(
                    options = AppLanguage.entries.map { it.title },
                    selectedIndex = AppLanguage.entries.indexOf(value.language).coerceAtLeast(0),
                    onSelect = { preferences.setLanguage(AppLanguage.entries[it]) },
                    modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 10.dp),
                )
            }
            SettingsSection(tr("字号"), footer = tr("以系统字号为基础调整，实时应用于所有页面。")) {
                PySegmentedControl(
                    options = AppTextSize.entries.map { it.title },
                    selectedIndex = AppTextSize.entries.indexOf(value.textSize).coerceAtLeast(0),
                    onSelect = { preferences.setTextSize(AppTextSize.entries[it]) },
                    modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 10.dp),
                )
                PyRowDivider()
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(colors.chatCanvas)
                        .padding(horizontal = PyDim.pagePadding, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.Start)
                            .clip(RoundedCornerShape(topStart = 4.dp, topEnd = 14.dp, bottomEnd = 14.dp, bottomStart = 14.dp))
                            .background(colors.incomingBubble)
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                    ) {
                        Text(tr("周末见，记得带上好心情。"), style = type.body, color = colors.onIncomingBubble)
                    }
                    Box(
                        modifier = Modifier
                            .align(Alignment.End)
                            .clip(RoundedCornerShape(topStart = 14.dp, topEnd = 4.dp, bottomEnd = 14.dp, bottomStart = 14.dp))
                            .background(colors.outgoingBubble)
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                    ) {
                        Text(tr("好呀，到时候见！"), style = type.body, color = colors.onOutgoingBubble)
                    }
                }
            }
            SettingsSection(tr("账号与授权"), footer = tr("本机保存状态不代表账号当前在线。可在账号连接页面查看连接结果。")) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable { accountsPage = true }
                        .padding(horizontal = PyDim.pagePadding, vertical = PyDim.rowVertical),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(tr("本机账号"), style = type.body, color = colors.primaryText)
                        Text(
                            savedCount?.let { tr("已保存 {0} 个账号 · 查看与编辑备注", it) } ?: tr("暂时无法读取账号"),
                            style = type.footnote,
                            color = colors.secondaryText,
                        )
                    }
                    Icon(PyIcons.chevronRight, contentDescription = null, tint = colors.tertiaryText, modifier = Modifier.size(16.dp))
                }
            }
            val autoAccount = autoDownloadAccount
            SettingsSection(
                tr("自动下载"),
                // 说明必须与实际行为一致：下限按账号存在本机，但安卓端还没有账号隔离的媒体磁盘缓存，
                // 预取下来的字节会立刻释放（见 InboxController 的 PREFETCH_ENABLED），所以这里只保存
                // 偏好、并明确告诉用户当前仍需手动下载，不承诺任何自动行为。
                footer = tr("上限按账号保存在这台设备上。本版本的媒体缓存尚未移植，图片、视频与文件仍需手动下载；") +
                    tr("这里的选择会在缓存层落地后生效。"),
            ) {
                if (autoAccount == null) {
                    Text(
                        tr("保存并连接一个账号后可设置自动下载。"),
                        style = type.footnote,
                        color = colors.secondaryText,
                        modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = PyDim.rowVertical),
                    )
                } else {
                    Column(Modifier.selectableGroup()) {
                        AutoDownloadLimit.entries.forEachIndexed { index, option ->
                            if (index > 0) PyRowDivider()
                            ChoiceRow(
                                option.title,
                                selected = AutoDownloadLimit.fromBytes(autoDownloadBytes) == option,
                                onClick = {
                                    preferences.setAutoDownloadMaxBytes(autoAccount, option.bytes)
                                    autoDownloadBytes = preferences.autoDownloadMaxBytes(autoAccount)
                                },
                            )
                        }
                    }
                }
            }
            SettingsSection(
                tr("媒体缓存"),
                footer = tr("按账号保存的媒体缓存索引。可查看用量、调整上限或清理普通缓存；手动保留的原件不受影响。"),
            ) {
                val cacheTarget = account?.takeIf { it.isNotBlank() } ?: autoDownloadAccount
                if (cacheTarget == null) {
                    Text(
                        tr("保存并连接一个账号后可管理媒体缓存。"),
                        style = type.footnote,
                        color = colors.secondaryText,
                        modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = PyDim.rowVertical),
                    )
                } else {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable { mediaCacheAccount = cacheTarget }
                            .padding(horizontal = PyDim.pagePadding, vertical = PyDim.rowVertical),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(tr("媒体缓存"), style = type.body, color = colors.primaryText)
                            Text(tr("查看用量、容量上限与清理普通缓存"), style = type.footnote, color = colors.secondaryText)
                        }
                        Icon(PyIcons.chevronRight, contentDescription = null, tint = colors.tertiaryText, modifier = Modifier.size(16.dp))
                    }
                }
            }
            SettingsSection(
                tr("后台收信"),
                footer = tr("开启后离开界面仍保持连接并收取新消息，耗电会增加；常驻通知里可随时「停止接收」。"),
            ) {
                val notificationRequest = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
                PySwitch(
                    checked = account != null && backgroundReceive,
                    onCheckedChange = { value ->
                        val target = account ?: return@PySwitch
                        if (value && !MessageNotifier.allowed(context)) {
                            notificationRequest.launch(Manifest.permission.POST_NOTIFICATIONS)
                            notice = tr("请先允许通知，再开启后台收信。")
                            return@PySwitch
                        }
                        preferences.setBackgroundReceive(target, value)
                        backgroundReceive = preferences.backgroundReceive(target)
                        if (!value) ReceiveService.stop(context)
                        if (value) requestIgnoringBatteryOptimizations(context)
                    },
                    label = tr("离开后继续接收消息"),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = PyDim.pagePadding, vertical = PyDim.rowVertical),
                )
                if (account != null && backgroundReceive) {
                    StatusRow(tr("前台服务"), if (ReceiveService.running) tr("正在接收") else tr("离开界面后启动"))
                }
            }
            SettingsSection(tr("系统权限"), footer = tr("权限允许后，仍需相应功能支持才能使用。")) {
                StatusRow(tr("通知"), if (notifications) tr("系统已允许") else tr("系统未允许"))
                PyRowDivider()
                StatusRow(tr("麦克风"), microphone)
                PyRowDivider()
                StatusRow(tr("相机"), camera)
                PyRowDivider()
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable {
                            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
                            runCatching { context.startActivity(intent) }
                                .onFailure { notice = tr("无法打开系统设置，请从设备设置中找到小而美。") }
                        }
                        .padding(horizontal = PyDim.pagePadding, vertical = PyDim.rowVertical),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(tr("打开系统设置"), style = type.body, color = colors.accent, modifier = Modifier.weight(1f))
                    Icon(PyIcons.chevronRight, contentDescription = null, tint = colors.tertiaryText, modifier = Modifier.size(16.dp))
                }
                notice?.let {
                    Text(
                        it,
                        style = type.footnote,
                        color = colors.destructive,
                        modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = PyDim.rowVertical),
                    )
                }
            }
            SettingsSection(tr("关于小而美"), footer = tr("偏好与账号备注仅保存在这台设备。")) {
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding, vertical = PyDim.rowVertical),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(tr("小而美"), style = type.body, color = colors.primaryText)
                    Text(tr("版本 {0}", BuildConfig.VERSION_NAME), style = type.footnote, color = colors.secondaryText)
                }
            }
            if (footer != null) {
                Spacer(Modifier.height(16.dp))
                footer()
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

/** 一组设置：小标题 + 分组卡片 + 可选说明行。 */
@Composable
private fun SettingsSection(
    title: String,
    footer: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(Modifier.fillMaxWidth().padding(top = 16.dp)) {
        PySectionHeader(title)
        PyGroupedCard(content = content)
        if (footer != null) {
            Text(
                footer,
                style = PyTheme.type.footnote,
                color = PyTheme.colors.secondaryText,
                modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 6.dp),
            )
        }
    }
}

@Composable
private fun ChoiceRow(title: String, selected: Boolean, onClick: () -> Unit) {
    val colors = PyTheme.colors
    Row(
        Modifier
            .fillMaxWidth()
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = PyDim.pagePadding, vertical = PyDim.rowVertical),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, style = PyTheme.type.body, color = colors.primaryText, modifier = Modifier.weight(1f))
        if (selected) Icon(PyIcons.check, contentDescription = tr("已选择"), tint = colors.accent, modifier = Modifier.size(18.dp))
    }
}

/** 直接请求把本应用加入电池优化白名单；失败则静默（系统可能禁止该跳转）。 */
private fun requestIgnoringBatteryOptimizations(context: Context) {
    val power = context.getSystemService(PowerManager::class.java) ?: return
    if (power.isIgnoringBatteryOptimizations(context.packageName)) return
    val intent = Intent(
        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
        Uri.parse("package:" + context.packageName),
    )
    runCatching { context.startActivity(intent) }
}

@Composable
private fun StatusRow(title: String, status: String) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    Row(
        Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding, vertical = PyDim.rowVertical),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, style = type.body, color = colors.primaryText, modifier = Modifier.weight(1f))
        Text(status, style = type.footnote, color = colors.secondaryText)
    }
}

@Composable
internal fun RefreshOnResume(refresh: () -> Unit) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val latest = androidx.compose.runtime.rememberUpdatedState(refresh)
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) latest.value() }
        lifecycle.addObserver(observer)
        latest.value()
        onDispose { lifecycle.removeObserver(observer) }
    }
}

private fun permissionTitle(context: Context, permission: String): String {
    @Suppress("DEPRECATION")
    val declared = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
        .requestedPermissions.orEmpty().contains(permission)
    if (!declared) return tr("当前版本未启用")
    return if (ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED) tr("已允许") else tr("未允许")
}
