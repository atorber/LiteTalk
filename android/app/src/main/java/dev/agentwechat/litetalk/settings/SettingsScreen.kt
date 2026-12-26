package dev.agentwechat.litetalk.settings

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.layout.width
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
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyGroupedCard
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyLargeTitle
import dev.agentwechat.litetalk.pyui.PyRowDivider
import androidx.compose.foundation.border
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.graphics.Color
import dev.agentwechat.litetalk.AppPrivacyHost
import dev.agentwechat.litetalk.call.RingBackSettingsScreen
import dev.agentwechat.litetalk.pyui.PySectionHeader
import dev.agentwechat.litetalk.pyui.PySegmentedControl
import dev.agentwechat.litetalk.pyui.PySwitch
import dev.agentwechat.litetalk.pyui.PyTheme
import dev.agentwechat.litetalk.workspace.RouteStore
import dev.agentwechat.litetalk.workspace.SavedAccount
import org.json.JSONObject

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
    callFeature: (suspend (JSONObject) -> JSONObject)? = null,
    onAccountDisconnected: (() -> Unit)? = null,
    onOpenTranslate: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val preferences = rememberAppPreferences()
    val value = preferences.observeAsState()
    var accountsPage by rememberSaveable { mutableStateOf(false) }
    var connectionPage by rememberSaveable { mutableStateOf(false) }
    var ringBackPage by rememberSaveable { mutableStateOf(false) }
    var hearingAidPage by rememberSaveable { mutableStateOf(false) }
    var savedCount by remember { mutableStateOf<Int?>(null) }
    var autoDownloadAccount by remember { mutableStateOf<String?>(null) }
    var autoDownloadBytes by remember { mutableStateOf(0L) }
    var notifications by remember { mutableStateOf(false) }
    var microphone by remember { mutableStateOf("") }
    var camera by remember { mutableStateOf("") }
    var notice by remember { mutableStateOf<String?>(null) }
    RefreshOnResume {
        val accounts = runCatching { RouteStore.accepted(context) }.getOrNull()
        savedCount = accounts?.size
        // 调用方（壳层）可传当前账号；旧调用点不传时，仅在本机恰好一个账号时使用它。
        val resolved = account?.takeIf { it.isNotBlank() } ?: accounts?.singleOrNull()?.account
        autoDownloadAccount = resolved
        autoDownloadBytes = if (resolved != null) preferences.autoDownloadMaxBytes(resolved) else 0L
        notifications = NotificationManagerCompat.from(context).areNotificationsEnabled()
        microphone = permissionTitle(context, Manifest.permission.RECORD_AUDIO)
        camera = permissionTitle(context, Manifest.permission.CAMERA)
    }
    if (accountsPage) {
        AccountsScreen(onBack = { accountsPage = false }, onSelect = onSelectAccount, modifier = modifier)
        return
    }
    if (ringBackPage && callFeature != null) {
        RingBackSettingsScreen(
            callFeature = callFeature,
            onBack = { ringBackPage = false },
            modifier = modifier,
        )
        return
    }
    if (hearingAidPage) {
        HearingAidAssistantScreen(
            onBack = { hearingAidPage = false },
            modifier = modifier,
        )
        return
    }
    if (connectionPage && autoDownloadAccount != null) {
        AccountConnectionScreen(
            account = autoDownloadAccount!!,
            callFeature = callFeature,
            onDisconnectOnly = {
                connectionPage = false
                onAccountDisconnected?.invoke()
            },
            onRemovedLocalOrLoggedOut = {
                connectionPage = false
                onAccountDisconnected?.invoke()
            },
            onBack = { connectionPage = false },
            modifier = modifier,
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
            PyLargeTitle(title = "设置")
        } else {
            // 被推入时（登录落地页）用带返回的内联栏，缩进与 ChatScreen 一致（组件自带 4dp）。
            PyInlineTopBar(title = "设置", onBack = onBack)
        }
        Column(Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding)) {
            SettingsSection("外观", footer = "跟随系统会随设备的深浅色设置切换。") {
                PySegmentedControl(
                    options = AppAppearance.entries.map { it.title },
                    selectedIndex = AppAppearance.entries.indexOf(value.appearance).coerceAtLeast(0),
                    onSelect = { preferences.setAppearance(AppAppearance.entries[it]) },
                    modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 10.dp),
                )
            }
            SettingsSection("字号", footer = "以系统字号为基础调整，实时应用于所有页面。") {
                PySegmentedControl(
                    options = AppTextSize.entries.map { it.title },
                    selectedIndex = AppTextSize.entries.indexOf(value.textSize).coerceAtLeast(0),
                    onSelect = { preferences.setTextSize(AppTextSize.entries[it]) },
                    modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 10.dp),
                )
                PyRowDivider()
                val isDark = value.appearance == AppAppearance.DARK ||
                    (value.appearance == AppAppearance.SYSTEM && isSystemInDarkTheme())
                val previewCanvas = if (value.wallpaper == ChatWallpaper.DEFAULT) {
                    colors.chatCanvas
                } else {
                    Color(if (isDark) value.wallpaper.darkHex else value.wallpaper.lightHex)
                }
                val bubbleCorner = value.bubbleStyle.cornerDp.dp
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(previewCanvas)
                        .padding(horizontal = PyDim.pagePadding, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.Start)
                            .clip(RoundedCornerShape(topStart = 4.dp, topEnd = bubbleCorner, bottomEnd = bubbleCorner, bottomStart = bubbleCorner))
                            .background(colors.incomingBubble)
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                    ) {
                        Text("周末见，记得带上好心情。", style = type.body, color = colors.onIncomingBubble)
                    }
                    Box(
                        modifier = Modifier
                            .align(Alignment.End)
                            .clip(RoundedCornerShape(topStart = bubbleCorner, topEnd = 4.dp, bottomEnd = bubbleCorner, bottomStart = bubbleCorner))
                            .background(colors.outgoingBubble)
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                    ) {
                        Text("好呀，到时候见！", style = type.body, color = colors.onOutgoingBubble)
                    }
                }
            }
            SettingsSection("聊天壁纸与气泡样式", footer = "壁纸与气泡圆角实时应用于所有单聊和群聊页面。") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = PyDim.pagePadding, vertical = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    val isDark = value.appearance == AppAppearance.DARK ||
                        (value.appearance == AppAppearance.SYSTEM && isSystemInDarkTheme())
                    ChatWallpaper.entries.forEach { preset ->
                        val selected = value.wallpaper == preset
                        val swatchColor = Color(if (isDark) preset.darkHex else preset.lightHex)
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                            modifier = Modifier.clickable { preferences.setChatWallpaper(preset) },
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(34.dp)
                                    .clip(CircleShape)
                                    .background(swatchColor)
                                    .border(
                                        width = if (selected) 2.5.dp else 1.dp,
                                        color = if (selected) colors.accent else colors.separator,
                                        shape = CircleShape,
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (selected) {
                                    Icon(PyIcons.check, contentDescription = preset.title, tint = colors.accent, modifier = Modifier.size(16.dp))
                                }
                            }
                            Text(
                                text = preset.title.take(4),
                                style = type.caption2,
                                color = if (selected) colors.accent else colors.secondaryText,
                            )
                        }
                    }
                }
                PyRowDivider()
                PySegmentedControl(
                    options = ChatBubbleStyle.entries.map { it.title },
                    selectedIndex = ChatBubbleStyle.entries.indexOf(value.bubbleStyle).coerceAtLeast(0),
                    onSelect = { preferences.setChatBubbleStyle(ChatBubbleStyle.entries[it]) },
                    modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 10.dp),
                )
                PyRowDivider()
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { preferences.setFloatingWindowEnabled(!value.floatingWindowEnabled) }
                        .padding(horizontal = PyDim.pagePadding, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("多任务全局浮窗", style = type.body, color = colors.primaryText)
                        Text("浏览网页、小程序或文章时可最小化为悬浮胶囊快速切回", style = type.caption, color = colors.secondaryText)
                    }
                    Spacer(Modifier.width(8.dp))
                    PySwitch(
                        checked = value.floatingWindowEnabled,
                        onCheckedChange = { preferences.setFloatingWindowEnabled(it) },
                    )
                }
            }
            SettingsSection("账号与授权", footer = "本机保存状态不代表账号当前在线。可在账号连接页面查看连接结果。") {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable { accountsPage = true }
                        .padding(horizontal = PyDim.pagePadding, vertical = PyDim.rowVertical),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("本机账号", style = type.body, color = colors.primaryText)
                        Text(
                            savedCount?.let { "已保存 $it 个账号 · 查看与编辑备注" } ?: "暂时无法读取账号",
                            style = type.footnote,
                            color = colors.secondaryText,
                        )
                    }
                    Icon(PyIcons.chevronRight, contentDescription = null, tint = colors.tertiaryText, modifier = Modifier.size(16.dp))
                }
            }
            val autoAccount = autoDownloadAccount
            SettingsSection(
                "自动下载",
                footer = "上限按账号保存在这台设备上。打开会话时，不超过上限的图片、语音与文件将自动预取到账号隔离的本机缓存中，再次查看无需重复消耗流量。",
            ) {
                if (autoAccount == null) {
                    Text(
                        "保存并连接一个账号后可设置自动下载。",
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
            SettingsSection("系统权限", footer = "权限允许后，仍需相应功能支持才能使用。") {
                StatusRow("通知", if (notifications) "系统已允许" else "系统未允许")
                PyRowDivider()
                StatusRow("麦克风", microphone)
                PyRowDivider()
                StatusRow("相机", camera)
                PyRowDivider()
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable {
                            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
                            runCatching { context.startActivity(intent) }
                                .onFailure { notice = "无法打开系统设置，请从设备设置中找到小而美。" }
                        }
                        .padding(horizontal = PyDim.pagePadding, vertical = PyDim.rowVertical),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("打开系统设置", style = type.body, color = colors.accent, modifier = Modifier.weight(1f))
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
            Spacer(Modifier.height(12.dp))
            NotificationPrivacyLanguageCards(
                preferences = preferences,
                onApplyPrivacyFlag = { AppPrivacyHost.applySecureFlag(it) },
                onNotice = { notice = it },
            )
            if (callFeature != null) {
                SettingsSection("通话与来电铃声", footer = "搜索、试听并设置微信来电铃声；拨出通话自动播放柔和回铃音，并接入 Android Telecom 系统通话管理与视频画中画。") {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable { ringBackPage = true }
                            .padding(horizontal = PyDim.pagePadding, vertical = PyDim.rowVertical),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(PyIcons.music, contentDescription = null, tint = colors.accent, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(10.dp))
                        Text("微信来电铃声（RingBack）", style = type.body, color = colors.primaryText, modifier = Modifier.weight(1f))
                        Icon(PyIcons.chevronRight, contentDescription = null, tint = colors.tertiaryText, modifier = Modifier.size(16.dp))
                    }
                }
            }
            SettingsSection("无障碍与关怀辅助", footer = "提供实时语音转大字字幕、耳机人声增益放大与文字语音播报，辅助听障与长辈沟通。") {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable { hearingAidPage = true }
                        .padding(horizontal = PyDim.pagePadding, vertical = PyDim.rowVertical),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(PyIcons.speaker, contentDescription = null, tint = colors.accent, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(10.dp))
                    Text("无障碍 · 听障助听模式", style = type.body, color = colors.primaryText, modifier = Modifier.weight(1f))
                    Icon(PyIcons.chevronRight, contentDescription = null, tint = colors.tertiaryText, modifier = Modifier.size(16.dp))
                }
            }
            if (autoAccount != null) {
                SettingsSection("连接、线路与账号安全", footer = "支持查询本机授权、TCP 直连拨测、刷新路由及分级退出。") {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable { connectionPage = true }
                            .padding(horizontal = PyDim.pagePadding, vertical = PyDim.rowVertical),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(PyIcons.security, contentDescription = null, tint = colors.accent, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(10.dp))
                        Text("连接与账号生命周期管理", style = type.body, color = colors.primaryText, modifier = Modifier.weight(1f))
                        Icon(PyIcons.chevronRight, contentDescription = null, tint = colors.tertiaryText, modifier = Modifier.size(16.dp))
                    }
                }
            }
            if (onOpenTranslate != null) {
                SettingsSection("翻译与图片 OCR", footer = "端侧离线中文 OCR + 一键翻译，支持聊天图片长按本地识别。") {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable { onOpenTranslate() }
                            .padding(horizontal = PyDim.pagePadding, vertical = PyDim.rowVertical),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(PyIcons.image, contentDescription = null, tint = colors.accent, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(10.dp))
                        Text("图片 OCR 与翻译", style = type.body, color = colors.primaryText, modifier = Modifier.weight(1f))
                        Icon(PyIcons.chevronRight, contentDescription = null, tint = colors.tertiaryText, modifier = Modifier.size(16.dp))
                    }
                }
            }
            SettingsSection("关于小而美", footer = "偏好与账号备注仅保存在这台设备。") {
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding, vertical = PyDim.rowVertical),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text("小而美", style = type.body, color = colors.primaryText)
                    Text("版本 ${BuildConfig.VERSION_NAME}", style = type.footnote, color = colors.secondaryText)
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
        if (selected) Icon(PyIcons.check, contentDescription = "已选择", tint = colors.accent, modifier = Modifier.size(18.dp))
    }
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
    if (!declared) return "当前版本未启用"
    return if (ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED) "已允许" else "未允许"
}
