package dev.agentwechat.litetalk.profile

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyEmptyState
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyPrimaryButton
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PySwitch
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * 电脑/网页扫码登录确认面板（对应 iOS DesktopLoginConfirmSection）。
 *
 * [loginURL] 为扫码得到的 login.weixin.qq.com/login.wechat.com/l/ 链接。
 * 先 ext_device_login_confirm op=get 读取确认信息，再由用户选择确认登录或取消；
 * [onResultHandled] 在任一操作成功（或取消）后回调，宿主据此关闭页面或刷新二维码。
 */
@Composable
internal fun DesktopLoginConfirmPanel(
    account: String,
    call: suspend (JSONObject) -> JSONObject,
    loginURL: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    onResultHandled: () -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val colors = PyTheme.colors
    var info by remember { mutableStateOf<LoginConfirmInfo?>(null) }
    var loading by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var syncMsg by rememberSaveable { mutableStateOf(true) }
    var autoLogin by rememberSaveable { mutableStateOf(false) }
    var revision by remember { mutableStateOf(0) }

    /** 读取确认信息。 */
    suspend fun loadConfirmInfo() {
        loading = true
        status = null
        when (val r = ProfileResponses.loginConfirm(call(ProfileRequests.extDeviceLoginConfirm("get", loginURL, false, false)))) {
            is ProfileResult.Ok -> {
                val outcome = r.value
                info = outcome.info
                error = outcome.info?.errorMessage
            }
            is ProfileResult.Error -> error = profileErrorMessage(r.message)
        }
        loading = false
    }

    LaunchedEffect(account, loginURL, revision) { loadConfirmInfo() }

    /** 提交确认或取消；成功回调 onResultHandled。 */
    fun confirmLogin(op: String) {
        scope.launch {
            busy = true
            error = null
            val request = ProfileRequests.extDeviceLoginConfirm(
                op,
                loginURL,
                syncMsg = op == "ok" && syncMsg,
                enableAutoLogin = op == "ok" && autoLogin,
            )
            when (val r = ProfileResponses.loginConfirm(call(request))) {
                is ProfileResult.Ok -> {
                    val ok = r.value.ok
                    when {
                        op == "cancel" -> onResultHandled()
                        ok -> {
                            status = tr("已确认电脑/网页登录")
                            onResultHandled()
                        }
                        else -> error = info?.errorMessage ?: tr("确认登录失败")
                    }
                }
                is ProfileResult.Error -> error = profileErrorMessage(r.message)
            }
            busy = false
        }
    }

    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        PyInlineTopBar(title = tr("确认电脑/网页登录"), onBack = onBack)
        Column(Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding)) {
            status?.let { Text(it, style = PyTheme.type.body, color = colors.tintTeal, modifier = Modifier.padding(vertical = 6.dp)) }
            error?.let { PyErrorLine(it) }

            when {
                loading -> Row(
                    Modifier.fillMaxWidth().padding(vertical = 32.dp),
                    horizontalArrangement = androidx.compose.foundation.layout.Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.size(12.dp))
                    Text(tr("正在获取登录设备信息…"), style = PyTheme.type.body, color = colors.secondaryText)
                }
                info == null -> PyEmptyState(
                    icon = PyIcons.warning,
                    title = tr("未能读取登录设备信息"),
                    modifier = Modifier.padding(vertical = 24.dp),
                    description = error,
                )
                else -> {
                    val i = info!!
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(PyIcons.settings, contentDescription = null, tint = colors.secondaryText, modifier = Modifier.size(28.dp))
                        Spacer(Modifier.size(12.dp))
                        Column {
                            Text(i.title.ifBlank { tr("确认电脑/网页登录") }, style = PyTheme.type.body, color = colors.primaryText)
                            if (i.deviceName.isNotBlank()) {
                                Text(i.deviceName, style = PyTheme.type.footnote, color = colors.secondaryText)
                            }
                        }
                    }
                    if (i.content.isNotBlank()) {
                        Text(i.content, style = PyTheme.type.body, color = colors.primaryText, modifier = Modifier.padding(vertical = 6.dp))
                    }
                    if (i.warning.isNotBlank()) {
                        Text(i.warning, style = PyTheme.type.footnote, color = colors.warning, modifier = Modifier.padding(vertical = 4.dp))
                    }
                    if (i.expired) {
                        Text(tr("该登录二维码已过期，请刷新后重试。"), style = PyTheme.type.footnote, color = colors.destructive, modifier = Modifier.padding(vertical = 4.dp))
                    }
                    val spamUrl = i.spamVerifyUrl
                    if (!spamUrl.isNullOrBlank()) {
                        Text(
                            tr("前往安全验证"),
                            style = PyTheme.type.footnote,
                            color = colors.accent,
                            modifier = Modifier
                                .padding(vertical = 6.dp)
                                .clickable { openUrl(context, spamUrl) },
                        )
                    }
                    if (i.needShowSyncMsgButton) {
                        PyRowDivider()
                        Row(
                            Modifier.fillMaxWidth().padding(vertical = PyDim.rowVertical),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(tr("同步最近聊天消息"), style = PyTheme.type.body, color = colors.primaryText, modifier = Modifier.weight(1f))
                            PySwitch(checked = syncMsg, onCheckedChange = { syncMsg = it }, enabled = !busy)
                        }
                    }
                    if (i.autoLoginTip.isNotBlank()) {
                        Row(
                            Modifier.fillMaxWidth().padding(vertical = PyDim.rowVertical),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(i.autoLoginTip, style = PyTheme.type.body, color = colors.primaryText, modifier = Modifier.weight(1f))
                            PySwitch(checked = autoLogin, onCheckedChange = { autoLogin = it }, enabled = !busy)
                        }
                    }
                    if (!i.expired && status == null) {
                        Spacer(Modifier.size(12.dp))
                        PyPrimaryButton(
                            text = i.buttonOk.ifBlank { tr("确认登录") },
                            onClick = { confirmLogin("ok") },
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !busy,
                        )
                        Spacer(Modifier.size(8.dp))
                        PySecondaryButton(
                            text = i.buttonCancel.ifBlank { tr("取消登录") },
                            onClick = { confirmLogin("cancel") },
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !busy,
                        )
                    }
                }
            }
            Spacer(Modifier.size(24.dp))
        }
    }
}

/** 打开安全验证链接（仅尝试系统浏览器，不引入第三方依赖）。 */
private fun openUrl(context: android.content.Context, url: String) {
    runCatching {
        val intent = android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url))
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }
}
