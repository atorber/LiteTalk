package dev.agentwechat.litetalk.settings

import android.Manifest
import android.content.Context
import android.os.Build
import android.util.Base64
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.native.UploadPushNative
import dev.agentwechat.litetalk.native.RustSession
import dev.agentwechat.litetalk.notifications.LiteTalkSyncService
import dev.agentwechat.litetalk.notifications.NotificationCenter
import dev.agentwechat.litetalk.pyui.PyDialog
import dev.agentwechat.litetalk.pyui.PyDialogSize
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyGroupedCard
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyNotice
import dev.agentwechat.litetalk.pyui.PyNoticeAction
import dev.agentwechat.litetalk.pyui.PyNoticeTone
import dev.agentwechat.litetalk.pyui.PyPrimaryButton
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PySectionHeader
import dev.agentwechat.litetalk.pyui.PySwitch
import dev.agentwechat.litetalk.pyui.PyTheme
import dev.agentwechat.litetalk.workspace.RouteStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.UUID

/** 持久化「结果待确认的退出登录」日志（只记录非机密操作 ID 与时间，不存凭据）。 */
internal object LogoutUncertainJournal {
    private const val PREF_NAME = "litetalk_logout_journal_v1"

    fun record(context: Context, account: String, operation: String) {
        context.applicationContext
            .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString("pending.$account", "$operation|${System.currentTimeMillis()}")
            .apply()
    }

    fun pendingOperation(context: Context, account: String): String? =
        context.applicationContext
            .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString("pending.$account", null)
            ?.substringBefore('|')
            ?.takeIf { it.isNotBlank() }

    fun clear(context: Context, account: String) {
        context.applicationContext
            .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove("pending.$account")
            .apply()
    }
}

/**
 * 账号连接、保存授权与直连线路管理页（Batch 3）：
 * - 查询/保存/忘记本机授权 (`saved_status` / `remember` / `forget`)
 * - 线路覆盖检查 (`directRouteCoverage`)、TCP 拨测 (`probeDirectRoutes`)、刷新直连配置 (`refreshDirectProfile`)
 * - 三级退出机制（断开连接 / 仅移出本机 / 向微信提交退出登录 `logout` + 不确定结果留痕）
 */
@Composable
internal fun AccountConnectionScreen(
    account: String,
    callFeature: (suspend (JSONObject) -> JSONObject)?,
    onDisconnectOnly: () -> Unit,
    onRemovedLocalOrLoggedOut: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BackHandler(onBack = onBack)
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val colors = PyTheme.colors
    val type = PyTheme.type

    var savedStatus by remember { mutableStateOf("查询中…") }
    var coverageText by remember { mutableStateOf("未检测") }
    var routeValidationNote by remember { mutableStateOf<String?>(null) }
    var probeSummary by remember { mutableStateOf<String?>(null) }
    var pendingUncertainOp by remember { mutableStateOf(LogoutUncertainJournal.pendingOperation(context, account)) }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    var confirmingAction by remember { mutableStateOf<String?>(null) } // "forget" | "wechat_logout"
    var showOnlineDevices by remember { mutableStateOf(false) }

    if (showOnlineDevices && callFeature != null) {
        OnlineDevicesScreen(
            featureCall = callFeature,
            onBack = { showOnlineDevices = false },
            modifier = modifier,
        )
        return
    }

    LaunchedEffect(account) {
        val savedRoute = runCatching { RouteStore.accepted(context).firstOrNull { it.account == account } }.getOrNull()
        if (savedRoute != null) {
            val routeValid = withContext(Dispatchers.IO) {
                runCatching { RustSession.isDirectProfile(savedRoute.profile) }.getOrDefault(false)
            }
            val diagnosticProfile = if (routeValid) {
                savedRoute.profile
            } else {
                // Saved route was not a valid bootstrap profile: resolve the compiled bootstrap
                // names with prepareDirectProfile and validate that returned profile before use.
                val envelope = withContext(Dispatchers.IO) {
                    runCatching { RustSession.prepareDirectProfile(account) }.getOrNull()
                }
                val profile = envelope
                    ?.let { runCatching { JSONObject(String(it, Charsets.UTF_8)) }.getOrNull() }
                    ?.takeIf { it.optString("kind") == "direct_profile" }
                    ?.optString("profile")
                    ?.takeIf { it.isNotBlank() }
                    ?.let { runCatching { Base64.decode(it, Base64.DEFAULT) }.getOrNull() }
                    ?.takeIf { it.isNotEmpty() }
                if (profile != null &&
                    withContext(Dispatchers.IO) {
                        runCatching { RustSession.isDirectProfile(profile) }.getOrDefault(false)
                    }
                ) profile else null
            }
            if (diagnosticProfile != null) {
                val mask = withContext(Dispatchers.IO) {
                    runCatching { UploadPushNative.directRouteCoverage(diagnosticProfile) }.getOrDefault(0)
                }
                coverageText = formatRouteCoverage(mask)
                routeValidationNote = if (routeValid) {
                    "已保存直连配置校验通过（RustSession.isDirectProfile）"
                } else {
                    "已保存路由校验失败，当前使用内置直连引导配置诊断（prepareDirectProfile）"
                }
            } else {
                coverageText = "当前未读取到有效直连路由"
                routeValidationNote = "未能校验已保存路由或构建内置直连配置"
            }
        } else {
            coverageText = "当前未读取到已保存直连路由"
            routeValidationNote = null
        }
        if (callFeature != null) {
            runCatching { callFeature(JSONObject().put("action", "saved_status")) }
                .onSuccess { reply ->
                    savedStatus = when (reply.optString("kind")) {
                        "saved" -> "已保存本机授权（支持免扫码重连）"
                        "not_saved" -> "未保存本机授权（断开后需重新扫码）"
                        else -> reply.optString("kind").ifBlank { "状态未知" }
                    }
                }
                .onFailure { savedStatus = "当前未连接会话" }
        } else {
            savedStatus = "当前未连接会话"
        }
    }

    Column(modifier.fillMaxSize()) {
        PyInlineTopBar(title = "连接与账号安全", onBack = onBack)
        LazyColumn(
            modifier = Modifier.fillMaxWidth().weight(1f),
            contentPadding = PaddingValues(horizontal = PyDim.pagePadding, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            notice?.let { msg -> item { PyNotice(content = msg, action = PyNoticeAction("知道了", onClick = { notice = null }), modifier = Modifier.fillMaxWidth()) } }
            pendingUncertainOp?.let { op ->
                item {
                    PyNotice(
                        content = "上一次向微信提交退出登录结果未确认（操作号 ${op.take(8)}…）。请先在手机微信确认设备状态，切勿盲目重复提交。",
                        tone = PyNoticeTone.Warning,
                        action = PyNoticeAction("已确认", onClick = {
                            LogoutUncertainJournal.clear(context, account)
                            pendingUncertainOp = null
                        }),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            item {
                PySectionHeader("本机授权状态")
                PyGroupedCard {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(PyDim.pagePadding),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text("当前账号：$account", style = type.headline, color = colors.primaryText)
                        Text(savedStatus, style = type.subheadline, color = colors.secondaryText)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            PyPrimaryButton(
                                text = "保存本机授权",
                                enabled = !busy && callFeature != null,
                                onClick = {
                                    scope.launch {
                                        busy = true
                                        runCatching { callFeature!!.invoke(JSONObject().put("action", "remember")) }
                                            .onSuccess { r ->
                                                if (r.optString("kind") == "saved") {
                                                    savedStatus = "已保存本机授权（支持免扫码重连）"
                                                    notice = "已将当前登录授权加密保存到 Android Keystore。"
                                                } else {
                                                    notice = r.optString("error").ifBlank { "保存未完成。" }
                                                }
                                            }
                                            .onFailure { notice = "保存本机授权失败。" }
                                        busy = false
                                    }
                                },
                                modifier = Modifier.weight(1f),
                            )
                            PySecondaryButton(
                                text = "移出本机授权",
                                enabled = !busy,
                                onClick = { confirmingAction = "forget" },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }

            item {
                PySectionHeader("直连线路诊断与刷新")
                PyGroupedCard {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(PyDim.pagePadding),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text("线路能力：$coverageText", style = type.subheadline, color = colors.primaryText)
                        routeValidationNote?.let {
                            Text(it, style = type.caption, color = colors.tertiaryText)
                        }
                        probeSummary?.let {
                            Text(it, style = type.footnote, color = colors.secondaryText)
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            PySecondaryButton(
                                text = if (busy) "处理中…" else "检测直连连通性",
                                enabled = !busy,
                                onClick = {
                                    scope.launch {
                                        busy = true
                                        probeSummary = null
                                        val saved = runCatching {
                                            RouteStore.accepted(context).firstOrNull { it.account == account }
                                        }.getOrNull()
                                        if (saved == null) {
                                            notice = "未找到该账号的直连路由配置。"
                                        } else {
                                            val raw = withContext(Dispatchers.IO) {
                                                runCatching { UploadPushNative.probeDirectRoutes(saved.profile) }.getOrNull()
                                            }
                                            if (raw != null) {
                                                val json = runCatching { JSONObject(String(raw, Charsets.UTF_8)) }.getOrNull()
                                                probeSummary = json?.let { j ->
                                                    val shortOk = j.optBoolean("shortReachable", j.optBoolean("short_ok", false))
                                                    val longOk = j.optBoolean("longReachable", j.optBoolean("long_ok", false))
                                                    "短连：${if (shortOk) "可达" else "不可达"} · 长连：${if (longOk) "可达" else "不可达"}"
                                                } ?: "已完成直连 TCP 握手探测。"
                                            } else {
                                                notice = "线路探测返回为空。"
                                            }
                                        }
                                        busy = false
                                    }
                                },
                                modifier = Modifier.weight(1f),
                            )
                            PySecondaryButton(
                                text = "刷新直连路由",
                                enabled = !busy,
                                onClick = {
                                    scope.launch {
                                        busy = true
                                        val saved = runCatching {
                                            RouteStore.accepted(context).firstOrNull { it.account == account }
                                        }.getOrNull()
                                        if (saved == null) {
                                            notice = "未找到可刷新的路由。"
                                        } else {
                                            val raw = withContext(Dispatchers.IO) {
                                                runCatching { UploadPushNative.refreshDirectProfile(saved.profile) }.getOrNull()
                                            }
                                            val env = raw?.let { runCatching { JSONObject(String(it, Charsets.UTF_8)) }.getOrNull() }
                                            val refreshedB64 = env?.optString("profile").orEmpty()
                                            if (env?.optString("kind") == "direct_profile" && refreshedB64.isNotBlank()) {
                                                val newBytes = runCatching { Base64.decode(refreshedB64, Base64.DEFAULT) }.getOrNull()
                                                if (newBytes != null && newBytes.isNotEmpty() &&
                                                    withContext(Dispatchers.IO) {
                                                        runCatching { RustSession.isDirectProfile(newBytes) }.getOrDefault(false)
                                                    }
                                                ) {
                                                    val newMask = withContext(Dispatchers.IO) {
                                                        runCatching { UploadPushNative.directRouteCoverage(newBytes) }.getOrDefault(0)
                                                    }
                                                    coverageText = formatRouteCoverage(newMask)
                                                    routeValidationNote = "刷新后的直连配置校验通过（RustSession.isDirectProfile）"
                                                    notice = "已通过内置 DNS 刷新最新直连路由配置。"
                                                } else {
                                                    notice = "刷新路由解码失败。"
                                                }
                                            } else {
                                                notice = env?.optString("error")?.ifBlank { "路由刷新失败，请检查网络。" } ?: "路由刷新失败。"
                                            }
                                        }
                                        busy = false
                                    }
                                },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }

            item {
                PySectionHeader("多端在线设备")
                PyGroupedCard {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = callFeature != null) { showOnlineDevices = true }
                            .padding(horizontal = PyDim.pagePadding, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(PyIcons.devices, contentDescription = null, tint = colors.accent, modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text("查看与管理在线设备", style = type.body, color = colors.primaryText)
                            Text("支持远程锁定、手机通知静音及强制下线其他终端", style = type.caption, color = colors.secondaryText)
                        }
                        Icon(PyIcons.chevronRight, contentDescription = null, tint = colors.tertiaryText, modifier = Modifier.size(16.dp))
                    }
                }
            }

            item {
                PySectionHeader("退出与会话控制")
                PyGroupedCard {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(PyDim.pagePadding),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        PySecondaryButton(
                            text = "仅断开当前连接（保留本机授权）",
                            enabled = !busy,
                            onClick = {
                                LiteTalkSyncService.stop(context)
                                onDisconnectOnly()
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        TextButton(
                            onClick = { confirmingAction = "wechat_logout" },
                            enabled = !busy && callFeature != null,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("向微信提交退出登录（注销本设备）", color = colors.destructive)
                        }
                    }
                }
                Spacer(Modifier.height(24.dp))
            }
        }
    }

    when (confirmingAction) {
        "forget" -> PyDialog(
            onDismiss = { confirmingAction = null },
            title = "仅移出本机授权？",
            subtitle = account,
            size = PyDialogSize.Sm,
            actions = {
                TextButton(onClick = { confirmingAction = null }) { Text("取消") }
                TextButton(
                    onClick = {
                        confirmingAction = null
                        scope.launch {
                            busy = true
                            LiteTalkSyncService.stop(context)
                            runCatching { callFeature?.invoke(JSONObject().put("action", "forget")) }
                            busy = false
                            onRemovedLocalOrLoggedOut()
                        }
                    },
                ) { Text("确认移出", color = colors.destructive) }
            },
        ) {
            Text("将清除此设备保存的加密授权，下次连接需要重新扫码；不会向微信服务器发送退出请求。", style = type.body, color = colors.secondaryText)
        }

        "wechat_logout" -> PyDialog(
            onDismiss = { confirmingAction = null },
            title = "向微信提交退出登录？",
            subtitle = account,
            size = PyDialogSize.Sm,
            actions = {
                TextButton(onClick = { confirmingAction = null }) { Text("取消") }
                TextButton(
                    onClick = {
                        confirmingAction = null
                        scope.launch {
                            busy = true
                            val op = UUID.randomUUID().toString()
                            LiteTalkSyncService.stop(context)
                            runCatching {
                                callFeature!!.invoke(
                                    JSONObject()
                                        .put("action", "logout")
                                        .put("account", account)
                                        .put("operation", op),
                                )
                            }.onSuccess { reply ->
                                val kind = reply.optString("kind")
                                if (kind.contains("accepted") || kind == "logged_out" || kind == "not_saved") {
                                    LogoutUncertainJournal.clear(context, account)
                                    onRemovedLocalOrLoggedOut()
                                } else if (kind.contains("needs_review") || kind.contains("unconfirmed")) {
                                    LogoutUncertainJournal.record(context, account, op)
                                    pendingUncertainOp = op
                                    notice = "退出请求已发出但未收到微信最终确认，已记录操作号避免重复提交。"
                                } else {
                                    notice = reply.optString("error").ifBlank { "退出请求未通过（$kind）。" }
                                }
                            }.onFailure {
                                LogoutUncertainJournal.record(context, account, op)
                                pendingUncertainOp = op
                                notice = "退出请求网络中断，结果待确认。"
                            }
                            busy = false
                        }
                    },
                ) { Text("确认退出微信", color = colors.destructive) }
            },
        ) {
            Text("将向微信服务器提交退出登录并清除本机授权，手机微信端将立即下线此设备。", style = type.body, color = colors.secondaryText)
        }
    }
}

/**
 * 通知、后台保活、应用切换隐私遮罩 (`FLAG_SECURE`) 与应用语言设置卡片，嵌入 `SettingsScreen`。
 */
@Composable
internal fun NotificationPrivacyLanguageCards(
    preferences: AppPreferences,
    onApplyPrivacyFlag: (Boolean) -> Unit,
    onNotice: (String) -> Unit,
) {
    val context = LocalContext.current
    val colors = PyTheme.colors
    val type = PyTheme.type

    var notifEnabled by remember { mutableStateOf(preferences.notificationsEnabled()) }
    var hidePreview by remember { mutableStateOf(preferences.notificationsHidePreview()) }
    var bgSyncEnabled by remember { mutableStateOf(preferences.backgroundSyncEnabled()) }
    var privacyMask by remember { mutableStateOf(preferences.appSwitcherPrivacy()) }
    var language by remember { mutableStateOf(preferences.appLanguage()) }

    val notifPermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            notifEnabled = true
            preferences.setNotificationsEnabled(true)
            onNotice("已开启新消息本地通知。")
        } else {
            onNotice("系统通知权限被拒绝，请在系统设置中允许通知。")
        }
    }

    PySectionHeader("通知与后台保活")
    PyGroupedCard {
        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding, vertical = 6.dp)) {
            SettingToggleRow(
                title = "新消息通知提醒",
                subtitle = "非当前打开且未免打扰的会话弹出通知",
                checked = notifEnabled,
                onCheckedChange = { want ->
                    if (want && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                        !NotificationCenter.hasPostPermission(context)
                    ) {
                        notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    } else {
                        notifEnabled = want
                        preferences.setNotificationsEnabled(want)
                    }
                },
            )
            PyRowDivider()
            SettingToggleRow(
                title = "锁屏隐藏消息详情",
                subtitle = "通知栏仅提示「你收到了一条新消息」",
                checked = hidePreview,
                onCheckedChange = {
                    hidePreview = it
                    preferences.setNotificationsHidePreview(it)
                },
            )
            PyRowDivider()
            SettingToggleRow(
                title = "后台长连接保活（前台服务）",
                subtitle = "开启后显示低干扰常驻通知以保持后台收消息",
                checked = bgSyncEnabled,
                onCheckedChange = { enabled ->
                    bgSyncEnabled = enabled
                    preferences.setBackgroundSyncEnabled(enabled)
                    if (enabled) {
                        LiteTalkSyncService.start(context)
                        onNotice("已启动后台消息同步保活服务。")
                    } else {
                        LiteTalkSyncService.stop(context)
                        onNotice("已停止后台消息同步保活服务。")
                    }
                },
            )
            PyRowDivider()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable {
                        val ok = NotificationCenter.sendTestNotification(context)
                        onNotice(if (ok) "已发送测试通知。" else "无法发送通知，请先授予系统通知权限。")
                    }
                    .padding(vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(PyIcons.notifications, contentDescription = null, tint = colors.accent, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(10.dp))
                Text("发送测试通知", style = type.body, color = colors.accent)
            }
        }
    }

    Spacer(Modifier.height(12.dp))
    PySectionHeader("隐私与语言")
    PyGroupedCard {
        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding, vertical = 6.dp)) {
            SettingToggleRow(
                title = "应用切换隐私保护",
                subtitle = "启用系统 FLAG_SECURE，隐藏多任务卡片缩略图并防截屏",
                checked = privacyMask,
                onCheckedChange = { enabled ->
                    privacyMask = enabled
                    preferences.setAppSwitcherPrivacy(enabled)
                    onApplyPrivacyFlag(enabled)
                    onNotice(if (enabled) "已开启应用切换隐私保护。" else "已关闭应用切换隐私保护。")
                },
            )
            PyRowDivider()
            Column(modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(PyIcons.language, contentDescription = null, tint = colors.secondaryText, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("界面语言", style = type.body, color = colors.primaryText)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AppLanguage.entries.forEach { item ->
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = if (language == item) colors.accent.copy(alpha = 0.14f) else colors.groupedBackground,
                            modifier = Modifier.clickable {
                                language = item
                                preferences.setAppLanguage(item)
                                onNotice("语言偏好已保存为「${item.title}」。")
                            },
                        ) {
                            Text(
                                text = item.title,
                                style = type.footnote,
                                color = if (language == item) colors.accent else colors.primaryText,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = type.body, color = colors.primaryText)
            Text(subtitle, style = type.caption, color = colors.secondaryText)
        }
        Spacer(Modifier.width(8.dp))
        PySwitch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

private fun formatRouteCoverage(mask: Int): String {
    if ((mask and 0x01) == 0) return "路由无效"
    val caps = buildList {
        add("基础直连")
        if ((mask and 0x02) != 0) add("头像")
        if ((mask and 0x04) != 0) add("表情")
        if ((mask and 0x08) != 0) add("企微")
        if ((mask and 0x10) != 0) add("视频号")
        if ((mask and 0x20) != 0 || (mask and 0x40) != 0) add("IPv6")
    }
    return caps.joinToString(" · ")
}
