package dev.agentwechat.litetalk.settings

import android.util.Base64
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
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
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.chat.ChatMediaPreparer
import dev.agentwechat.litetalk.pyui.PyDialog
import dev.agentwechat.litetalk.pyui.PyDialogSize
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyEmptyState
import dev.agentwechat.litetalk.pyui.PyGroupedCard
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyNotice
import dev.agentwechat.litetalk.pyui.PyNoticeAction
import dev.agentwechat.litetalk.pyui.PyPrimaryButton
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PySectionHeader
import dev.agentwechat.litetalk.pyui.PySwitch
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * 个人资料编辑弹窗：
 * - 读取 `own_account_nickname` + `mobile_feature: get_own_profile`
 * - 保存 `mobile_feature: mod_own_profile`（昵称、个性签名、性别、地区）
 * - 修改拍一拍后缀 (`mod_pat_suffix`)
 * - 更换高清头像 (`upload_hd_head_img`)
 */
@Composable
internal fun OwnProfileEditDialog(
    accountId: String,
    initialNickname: String,
    initialSignature: String,
    featureCall: suspend (JSONObject) -> JSONObject,
    onSaved: (nickname: String, signature: String) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val colors = PyTheme.colors
    val type = PyTheme.type

    var nickname by remember { mutableStateOf(initialNickname) }
    var signature by remember { mutableStateOf(initialSignature) }
    var patSuffix by remember { mutableStateOf("") }
    var sex by remember { mutableStateOf(0) } // 0=未设置, 1=男, 2=女
    var country by remember { mutableStateOf("") }
    var province by remember { mutableStateOf("") }
    var city by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(true) }
    var saving by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }

    val avatarPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            saving = true
            notice = null
            try {
                val prepared = ChatMediaPreparer.prepareImage(context, uri, keepOriginal = false)
                if (prepared == null) {
                    notice = "无法读取所选头像图片。"
                } else {
                    val b64 = Base64.encodeToString(prepared.jpeg, Base64.NO_WRAP)
                    val reply = featureCall(
                        JSONObject()
                            .put("action", "mobile_feature")
                            .put("feature", "upload_hd_head_img")
                            .put("params", JSONObject().put("jpeg_base64", b64)),
                    )
                    val ok = reply.optString("bigHeadImgUrl").isNotBlank() ||
                        reply.optJSONObject("data")?.optString("bigHeadImgUrl")?.isNotBlank() == true ||
                        reply.optString("error").isBlank()
                    notice = if (ok) "头像已更新。" else reply.optString("error").ifBlank { "头像上传失败。" }
                }
            } catch (_: Throwable) {
                notice = "头像上传失败。"
            } finally {
                saving = false
            }
        }
    }

    LaunchedEffect(accountId) {
        loading = true
        runCatching {
            val nickReply = featureCall(JSONObject().put("action", "own_account_nickname"))
            val exactNick = nickReply.optString("nickname")
                .ifBlank { nickReply.optJSONObject("account")?.optString("nickname").orEmpty() }
            if (exactNick.isNotBlank()) nickname = exactNick
        }
        runCatching {
            val reply = featureCall(
                JSONObject()
                    .put("action", "mobile_feature")
                    .put("feature", "get_own_profile")
                    .put("params", JSONObject()),
            )
            val p = reply.optJSONObject("ownProfile")
                ?: reply.optJSONObject("data")?.optJSONObject("ownProfile")
                ?: reply.optJSONObject("data")
                ?: reply
            val n = p.optString("nickname").ifBlank { p.optString("nickName") }
            if (n.isNotBlank()) nickname = n
            val sig = p.optString("signature")
            if (sig.isNotBlank()) signature = sig
            val pat = p.optString("patSuffix").ifBlank { p.optString("pat_suffix") }
            if (pat.isNotBlank()) patSuffix = pat
            val s = p.optInt("sex", p.optInt("gender", -1))
            if (s in 0..2) sex = s
            country = p.optString("country")
            province = p.optString("province")
            city = p.optString("city")
        }
        loading = false
    }

    PyDialog(
        onDismiss = onDismiss,
        title = "编辑个人资料",
        subtitle = accountId,
        size = PyDialogSize.Md,
        actions = {
            TextButton(onClick = onDismiss, enabled = !saving) { Text("取消") }
            TextButton(
                enabled = !saving && nickname.trim().isNotEmpty(),
                onClick = {
                    scope.launch {
                        saving = true
                        notice = null
                        val profileParams = JSONObject()
                            .put("nickname", nickname.trim())
                            .put("signature", signature.trim())
                            .put("sex", sex)
                            .put("country", country.trim())
                            .put("province", province.trim())
                            .put("city", city.trim())
                        val res = runCatching {
                            featureCall(
                                JSONObject()
                                    .put("action", "mobile_feature")
                                    .put("feature", "mod_own_profile")
                                    .put("params", profileParams),
                            )
                        }
                        if (patSuffix.trim().isNotEmpty()) {
                            runCatching {
                                featureCall(
                                    JSONObject()
                                        .put("action", "mobile_feature")
                                        .put("feature", "mod_pat_suffix")
                                        .put("params", JSONObject().put("suffix", patSuffix.trim())),
                                )
                            }
                        }
                        res.onSuccess { reply ->
                            val ok = reply.optBoolean("ok", false) ||
                                reply.optJSONObject("data")?.optBoolean("ok", false) == true ||
                                reply.optString("error").isBlank()
                            if (ok) {
                                onSaved(nickname.trim(), signature.trim())
                            } else {
                                notice = reply.optString("error").ifBlank { "保存资料未通过。" }
                            }
                        }.onFailure {
                            notice = it.message ?: "保存资料失败。"
                        }
                        saving = false
                    }
                },
            ) { Text(if (saving) "保存中…" else "保存") }
        },
    ) {
        if (loading) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 18.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(8.dp))
                Text("正在读取微信个人资料…", style = type.footnote, color = colors.secondaryText)
            }
        } else {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                notice?.let {
                    Text(it, style = type.caption, color = colors.accent)
                }
                PySecondaryButton(
                    text = "从相册更换高清头像",
                    enabled = !saving,
                    onClick = { avatarPicker.launch("image/*") },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = nickname,
                    onValueChange = { nickname = it.take(32) },
                    label = { Text("昵称") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = signature,
                    onValueChange = { signature = it.take(60) },
                    label = { Text("个性签名") },
                    minLines = 2,
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = patSuffix,
                    onValueChange = { patSuffix = it.take(16) },
                    label = { Text("拍一拍后缀（可选，如「的肩膀」）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    listOf(0 to "保密", 1 to "男", 2 to "女").forEach { (code, label) ->
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = if (sex == code) colors.accent.copy(alpha = 0.14f) else colors.groupedBackground,
                            modifier = Modifier.weight(1f).clickable { sex = code },
                        ) {
                            Text(
                                text = label,
                                style = type.footnote,
                                color = if (sex == code) colors.accent else colors.primaryText,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            )
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = province,
                        onValueChange = { province = it.take(24) },
                        label = { Text("省份") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = city,
                        onValueChange = { city = it.take(24) },
                        label = { Text("城市") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

private data class OnlineDeviceEntry(
    val uuid: String,
    val name: String,
    val deviceType: Int,
    val clientVersion: Int,
    val locked: Boolean,
    val muted: Boolean,
    val summary: String,
)

/**
 * 多端在线设备管理页：
 * - 拉取 `mobile_feature: get_online_info`
 * - 支持锁定/解锁、开启/关闭手机静音、以及下线指定终端 (`ext_device_action`)
 */
@Composable
internal fun OnlineDevicesScreen(
    featureCall: suspend (JSONObject) -> JSONObject,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BackHandler(onBack = onBack)
    val scope = rememberCoroutineScope()
    val colors = PyTheme.colors
    val type = PyTheme.type

    var devices by remember { mutableStateOf<List<OnlineDeviceEntry>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var busyUuid by remember { mutableStateOf<String?>(null) }
    var phoneMuted by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }

    fun refresh() {
        scope.launch {
            loading = true
            notice = null
            runCatching {
                featureCall(
                    JSONObject()
                        .put("action", "mobile_feature")
                        .put("feature", "get_online_info")
                        .put("params", JSONObject().put("language", "zh_CN")),
                )
            }.onSuccess { reply ->
                val container = reply.optJSONObject("onlineDevices")
                    ?: reply.optJSONObject("data")?.optJSONObject("onlineDevices")
                    ?: reply.optJSONObject("data")
                    ?: reply
                val arr = container.optJSONArray("devices")
                    ?: container.optJSONArray("onlineList")
                    ?: container.optJSONArray("items")
                    ?: reply.optJSONArray("onlineDevices")
                    ?: JSONArray()
                phoneMuted = container.optBoolean("muted", container.optBoolean("pushMuted", false))
                devices = buildList {
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val dType = obj.optInt("deviceType", obj.optInt("device_type", 0))
                        val cVer = obj.optInt("clientVersion", obj.optInt("client_version", 0))
                        val uuid = obj.optString("uuid").ifBlank { obj.optString("deviceId", "dev_$i") }
                        val title = obj.optString("deviceName")
                            .ifBlank { obj.optString("title") }
                            .ifBlank { obj.optString("wording") }
                            .ifBlank { deviceTypeLabel(dType) }
                        add(
                            OnlineDeviceEntry(
                                uuid = uuid,
                                name = title,
                                deviceType = dType,
                                clientVersion = cVer,
                                locked = obj.optBoolean("locked", obj.optBoolean("isLocked", false)),
                                muted = obj.optBoolean("muted", false),
                                summary = obj.optString("summary")
                                    .ifBlank { obj.optString("onlineSummary") }
                                    .ifBlank { "类型 $dType · 版本 0x${cVer.toString(16)}" },
                            ),
                        )
                    }
                }
            }.onFailure {
                notice = "未能获取在线设备列表，请稍后重试。"
            }
            loading = false
        }
    }

    LaunchedEffect(Unit) { refresh() }

    fun runDeviceAction(entry: OnlineDeviceEntry, op: String, enabled: Boolean = false) {
        scope.launch {
            busyUuid = entry.uuid
            notice = null
            runCatching {
                featureCall(
                    JSONObject()
                        .put("action", "mobile_feature")
                        .put("feature", "ext_device_action")
                        .put(
                            "params",
                            JSONObject()
                                .put("op", op)
                                .put("uuid", entry.uuid)
                                .put("device_type", entry.deviceType)
                                .put("client_version", entry.clientVersion)
                                .put("enabled", enabled),
                        ),
                )
            }.onSuccess { reply ->
                val ok = reply.optBoolean("ok", false) ||
                    reply.optJSONObject("data")?.optBoolean("ok", false) == true ||
                    reply.optString("error").isBlank()
                if (ok) {
                    notice = when (op) {
                        "logout" -> "已下线设备「${entry.name}」。"
                        "lock" -> "已锁定设备「${entry.name}」。"
                        "unlock" -> "已解锁设备「${entry.name}」。"
                        else -> "设备操作已提交。"
                    }
                    refresh()
                } else {
                    notice = reply.optString("error").ifBlank { "设备操作失败。" }
                }
            }.onFailure {
                notice = "设备操作失败，请检查网络连接。"
            }
            busyUuid = null
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(colors.groupedBackground),
    ) {
        PyInlineTopBar(title = "多端在线设备", onBack = onBack)
        LazyColumn(
            modifier = Modifier.fillMaxWidth().weight(1f),
            contentPadding = PaddingValues(horizontal = PyDim.pagePadding, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            notice?.let { msg ->
                item {
                    PyNotice(
                        content = msg,
                        action = PyNoticeAction("知道了", onClick = { notice = null }),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            item {
                PyGroupedCard {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = PyDim.pagePadding, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("电脑登录时手机静音", style = type.body, color = colors.primaryText)
                            Text("通过协议通知静音状态同步到其他登录端", style = type.caption, color = colors.secondaryText)
                        }
                        PySwitch(
                            checked = phoneMuted,
                            onCheckedChange = { want ->
                                phoneMuted = want
                                scope.launch {
                                    runCatching {
                                        featureCall(
                                            JSONObject()
                                                .put("action", "mobile_feature")
                                                .put("feature", "ext_device_action")
                                                .put("params", JSONObject().put("op", "mute").put("enabled", want)),
                                        )
                                    }.onSuccess {
                                        notice = if (want) "已开启多端手机静音。" else "已关闭多端手机静音。"
                                    }.onFailure {
                                        notice = "静音状态同步失败。"
                                    }
                                }
                            },
                        )
                    }
                }
            }

            if (loading) {
                item {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 28.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                        Text("正在查询在线终端…", style = type.footnote, color = colors.secondaryText)
                    }
                }
            } else if (devices.isEmpty()) {
                item {
                    PyGroupedCard {
                        PyEmptyState(
                            icon = PyIcons.devices,
                            title = "暂无其他在线设备",
                            description = "当桌面端、平板或手表同时登录同一微信账号时，可在此远程锁定或下线。",
                        )
                    }
                }
            } else {
                item {
                    PySectionHeader("当前在线设备（${devices.size}）")
                    PyGroupedCard {
                        devices.forEachIndexed { index, dev ->
                            if (index > 0) PyRowDivider()
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(PyDim.pagePadding),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Icon(PyIcons.devices, contentDescription = null, tint = colors.accent, modifier = Modifier.size(22.dp))
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            text = dev.name + if (dev.locked) "（已锁定）" else "",
                                            style = type.headline,
                                            color = colors.primaryText,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(dev.summary, style = type.caption, color = colors.secondaryText)
                                    }
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    PySecondaryButton(
                                        text = if (dev.locked) "解锁" else "锁定",
                                        enabled = busyUuid == null,
                                        onClick = { runDeviceAction(dev, if (dev.locked) "unlock" else "lock") },
                                        modifier = Modifier.weight(1f),
                                    )
                                    TextButton(
                                        enabled = busyUuid == null,
                                        onClick = { runDeviceAction(dev, "logout") },
                                        modifier = Modifier.weight(1f),
                                    ) {
                                        Text(
                                            text = if (busyUuid == dev.uuid) "处理中…" else "下线此设备",
                                            color = colors.destructive,
                                            fontWeight = FontWeight.Medium,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            item {
                PyPrimaryButton(
                    text = "刷新在线设备状态",
                    enabled = !loading,
                    onClick = { refresh() },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(20.dp))
            }
        }
    }
}

private fun deviceTypeLabel(deviceType: Int): String = when (deviceType) {
    14, 15 -> "Mac 微信"
    16, 18 -> "Windows 微信"
    22 -> "iPad 微信"
    24 -> "手表微信"
    else -> "在线终端 #$deviceType"
}
