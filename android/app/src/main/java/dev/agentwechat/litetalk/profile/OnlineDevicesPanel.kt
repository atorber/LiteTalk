package dev.agentwechat.litetalk.profile

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DesktopWindows
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Laptop
import androidx.compose.material.icons.filled.TabletMac
import androidx.compose.material.icons.filled.Watch
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyDialog
import dev.agentwechat.litetalk.pyui.PyDialogSize
import dev.agentwechat.litetalk.pyui.PyEmptyState
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PySwitch
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * 已登录设备面板（对应 iOS OnlineDevicesPanel）。
 *
 * 先 get_online_info 列出设备，再对每台带 uuid 的设备逐个 ext_device_action op=info
 * 读取详情；支持手机通知开关、锁定/解锁、自动登录与退出登录（带确认弹窗）。
 * [call] 唯一的 Rust 数据入口。
 */
@Composable
internal fun OnlineDevicesPanel(
    account: String,
    call: suspend (JSONObject) -> JSONObject,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val colors = PyTheme.colors
    var devices by remember { mutableStateOf<List<OnlineDevice>>(emptyList()) }
    var details by remember { mutableStateOf<Map<String, ExtDeviceDetail>>(emptyMap()) }
    var muted by remember { mutableStateOf<Set<String>>(emptySet()) }
    var loading by remember { mutableStateOf(true) }
    var busyKey by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var revision by remember { mutableStateOf(0) }
    var confirmLogout by remember { mutableStateOf<OnlineDevice?>(null) }

    /** 拉取设备列表与详情；详情失败不阻塞列表展示。 */
    suspend fun load() {
        loading = true
        when (val r = ProfileResponses.onlineDevices(call(ProfileRequests.getOnlineInfo()))) {
            is ProfileResult.Ok -> {
                val list = r.value.devices
                devices = list
                error = null
                val next = HashMap(details)
                for (device in list) {
                    val uuid = device.uuid ?: continue
                    if (uuid.isBlank() || uuid == "local") continue
                    when (val d = ProfileResponses.extDeviceDetail(call(ProfileRequests.extDeviceInfo(uuid)))) {
                        is ProfileResult.Ok -> next[uuid] = d.value
                        is ProfileResult.Error -> Unit
                    }
                }
                details = next
            }
            is ProfileResult.Error -> error = tr("无法读取多端状态") + "：" + profileErrorMessage(r.message)
        }
        loading = false
    }

    LaunchedEffect(account, revision) { load() }

    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        PyInlineTopBar(
            title = tr("已登录设备"),
            onBack = onBack,
            actions = {
                Icon(
                    PyIcons.refresh,
                    contentDescription = tr("刷新"),
                    tint = colors.accent,
                    modifier = Modifier
                        .size(32.dp)
                        .clickableNoRipple(enabled = !loading && busyKey == null) { scope.launch { load() } }
                        .padding(6.dp),
                )
            },
        )
        Column(Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding)) {
            notice?.let { Text(it, style = PyTheme.type.footnote, color = colors.secondaryText, modifier = Modifier.padding(vertical = 6.dp)) }
            error?.let { PyErrorLine(it) }

            if (loading && devices.isEmpty()) {
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 32.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(tr("正在查询已登录设备…"), style = PyTheme.type.body, color = colors.secondaryText)
                }
            } else if (!loading && devices.isEmpty() && error == null) {
                PyEmptyState(
                    icon = PyIcons.contacts,
                    title = tr("暂无其他已登录设备"),
                    modifier = Modifier.padding(vertical = 24.dp),
                    description = tr("当前仅本机处于在线状态。"),
                )
            } else {
                devices.forEachIndexed { index, device ->
                    if (index > 0) Spacer(Modifier.size(12.dp))
                    DeviceCard(
                        device = device,
                        detail = details[device.uuid],
                        muted = device.uuid in muted,
                        busy = busyKey != null,
                        onMute = { next ->
                            val uuid = device.uuid ?: return@DeviceCard
                            muted = if (next) muted + uuid else muted - uuid
                            notice = if (next) tr("已关闭手机通知提醒") else tr("已开启手机通知提醒")
                            scope.launch {
                                busyKey = device.uuid
                                when (val r = ProfileResponses.ok(call(ProfileRequests.extDeviceMute(next)))) {
                                    is ProfileResult.Ok -> Unit
                                    is ProfileResult.Error -> error = profileErrorMessage(r.message)
                                }
                                busyKey = null
                            }
                        },
                        onLock = { locked ->
                            scope.launch {
                                busyKey = device.uuid
                                when (val r = ProfileResponses.ok(call(ProfileRequests.extDeviceLock(device.deviceType, device.uuid, locked)))) {
                                    is ProfileResult.Ok -> {
                                        notice = if (locked) tr("已解锁该设备") else tr("已锁定该设备")
                                        revision++
                                    }
                                    is ProfileResult.Error -> error = profileErrorMessage(r.message)
                                }
                                busyKey = null
                            }
                        },
                        onAutoLogin = { enabled ->
                            scope.launch {
                                busyKey = device.uuid
                                when (val r = ProfileResponses.ok(call(ProfileRequests.extDeviceAutoLogin(device.clientVersion, enabled, device.uuid, device.deviceIdBase64)))) {
                                    is ProfileResult.Ok -> {
                                        notice = if (enabled) tr("已开启自动登录该设备") else tr("已关闭自动登录该设备")
                                        revision++
                                    }
                                    is ProfileResult.Error -> error = profileErrorMessage(r.message)
                                }
                                busyKey = null
                            }
                        },
                        onLogout = { confirmLogout = device },
                    )
                }
            }
            Spacer(Modifier.size(24.dp))
        }
    }

    confirmLogout?.let { device ->
        PyDialog(
            onDismiss = { confirmLogout = null },
            title = tr("退出登录该设备？"),
            subtitle = tr("退出后该设备上的微信会话将下线。"),
            size = PyDialogSize.Sm,
            actions = {
                TextButton(onClick = { confirmLogout = null }) { Text(tr("取消")) }
                TextButton(
                    onClick = {
                        confirmLogout = null
                        scope.launch {
                            busyKey = device.uuid
                            when (val r = ProfileResponses.ok(call(ProfileRequests.extDeviceLogout(device.deviceType, device.clientVersion, device.uuid)))) {
                                is ProfileResult.Ok -> {
                                    notice = tr("已退出该设备登录")
                                    revision++
                                }
                                is ProfileResult.Error -> error = profileErrorMessage(r.message)
                            }
                            busyKey = null
                        }
                    },
                    enabled = busyKey == null,
                ) { Text(tr("退出登录"), color = PyTheme.colors.destructive) }
            },
        ) {
            Text(device.deviceName, style = PyTheme.type.body, color = PyTheme.colors.secondaryText)
        }
    }
}

/** 单台设备卡片。 */
@Composable
private fun DeviceCard(
    device: OnlineDevice,
    detail: ExtDeviceDetail?,
    muted: Boolean,
    busy: Boolean,
    onMute: (Boolean) -> Unit,
    onLock: (Boolean) -> Unit,
    onAutoLogin: (Boolean) -> Unit,
    onLogout: () -> Unit,
) {
    val colors = PyTheme.colors
    val locked = device.isLocked || (device.onlineStatus and 0x4L) != 0L
    val supportsAutoLogin = detail?.supportExtDeviceAutoLogin == true || device.showAutoLogin
    val autoLoginOn = detail?.enableExtDeviceAutoLogin == true || device.autoLoginEnabled
    val hostTitle = detail?.extDeviceName?.takeIf { it.isNotBlank() }
        ?: device.deviceHostName?.takeIf { it.isNotBlank() }
        ?: device.wording
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding, vertical = PyDim.rowVertical),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                deviceIcon(device),
                contentDescription = null,
                tint = colors.secondaryText,
                modifier = Modifier.size(28.dp),
            )
            Spacer(Modifier.size(12.dp))
            Column(Modifier.weight(1f)) {
                Text(device.deviceName, style = PyTheme.type.body, color = colors.primaryText)
                if (hostTitle.isNotBlank() && hostTitle != device.deviceName) {
                    Text(hostTitle, style = PyTheme.type.footnote, color = colors.secondaryText)
                }
            }
        }
        Text(
            tr("手机通知") + "：" + if (muted) tr("已关闭手机通知提醒") else tr("已开启手机通知提醒"),
            style = PyTheme.type.footnote,
            color = colors.secondaryText,
            modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 4.dp),
        )
        Text(
            tr("锁定状态") + "：" + if (locked) tr("已锁定") else tr("未锁定"),
            style = PyTheme.type.footnote,
            color = colors.secondaryText,
            modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 4.dp),
        )
        Row(
            Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            PySecondaryButton(text = if (muted) tr("开启手机通知") else tr("关闭手机通知"), onClick = { onMute(!muted) }, enabled = !busy)
            PySecondaryButton(
                text = if (locked) tr("解锁") else tr("锁定"),
                onClick = { onLock(locked) },
                enabled = !busy,
            )
        }
        if (supportsAutoLogin) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(tr("自动登录该设备"), style = PyTheme.type.body, color = colors.primaryText, modifier = Modifier.weight(1f))
                PySwitch(checked = autoLoginOn, onCheckedChange = onAutoLogin, enabled = !busy, loading = busy)
            }
        }
        PySecondaryButton(
            text = tr("退出登录"),
            onClick = onLogout,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = PyDim.pagePadding, vertical = 8.dp),
            enabled = !busy,
        )
    }
}

/** 设备图标：按 iconType 或 deviceType 选择（3 平板、4 网页、5 手表、2 笔记本，其它桌面）。 */
internal fun deviceIcon(device: OnlineDevice): ImageVector {
    val kind = if (device.iconType != 0L) device.iconType else device.deviceType
    return when (kind) {
        2L -> Icons.Filled.Laptop
        3L -> Icons.Filled.TabletMac
        4L -> Icons.Filled.Language
        5L -> Icons.Filled.Watch
        else -> Icons.Filled.DesktopWindows
    }
}

/** 无涟漪点击（图标按钮用）。 */
private fun Modifier.clickableNoRipple(enabled: Boolean, onClick: () -> Unit): Modifier =
    this.clickable(enabled = enabled, onClick = onClick)
