package dev.agentwechat.litetalk.piliplus

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.platform.LocalClipboardManager
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.pyui.PyDialog
import dev.agentwechat.litetalk.pyui.PyPrimaryButton
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 登录相关对话框：Cookie 导入、扫码登录（无二维码图片，显示登录链接 + 复制 + 轮询）。
 * 对应 iOS `PiliPlusAccountAndManagementViews` 中的登录部分。
 */

/** 当前登录态，由 [PiliPlusTab] 持有并在登录/退出后刷新。 */
internal data class PiliLoginState(
    val account: PiliAccountSession? = null,
    val loggedIn: Boolean = false,
)

/**
 * Cookie 导入对话框。
 *
 * - [onImport]：执行导入，成功返回账号信息，失败抛异常；
 * - [onDismiss]：关闭对话框（提交中不可关闭）。
 */
@Composable
internal fun PiliCookieImportDialog(
    onImport: suspend (String) -> PiliAccountSession,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    var text by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    PyDialog(
        onDismiss = onDismiss,
        title = tr("导入 Bilibili Cookie"),
        subtitle = tr("从浏览器登录 B 站后复制 Cookie 粘贴到此处，需包含 SESSDATA 与 bili_jct。"),
        closeDisabled = busy,
        onBack = { if (!busy) onDismiss() },
        modifier = modifier,
        actions = {
            TextButton(onClick = onDismiss, enabled = !busy) { Text(tr("取消")) }
            PyPrimaryButton(
                text = if (busy) tr("导入中…") else tr("导入"),
                onClick = {
                    if (text.isBlank() || busy) return@PyPrimaryButton
                    busy = true
                    error = null
                    scope.launch {
                        runCatching { onImport(text) }
                            .onFailure { error = piliErrorMessage(it) }
                            .also { busy = false }
                    }
                },
                enabled = !busy && text.isNotBlank(),
            )
        },
    ) {
        OutlinedTextField(
            value = text,
            onValueChange = { text = it },
            modifier = Modifier.fillMaxWidth(),
            label = { Text(tr("Cookie 字符串")) },
            placeholder = { Text("SESSDATA=…; bili_jct=…; DedeUserID=…") },
            isError = error != null,
            minLines = 3,
            maxLines = 5,
        )
        val errorText = error
        if (errorText != null) {
            PiliHint(text = errorText, modifier = Modifier.padding(top = 4.dp))
        }
    }
}

/** 扫码登录的状态。 */
internal sealed interface PiliQrUiState {
    data object Loading : PiliQrUiState
    data class Ready(val session: PiliQrLoginSession) : PiliQrUiState
    data class Failed(val message: String) : PiliQrUiState
}

/**
 * 扫码登录对话框。
 *
 * 没有二维码渲染库：展示 [PiliQrLoginSession.url] 文本 + 「复制链接」按钮，由用户在浏览器打开后扫码；
 * 对话框打开期间每 2 秒轮询一次，直到成功（回调 [onSuccess]）、过期（显示刷新）或失败。
 */
@Composable
internal fun PiliQrLoginDialog(
    client: PiliPlusClient,
    onSuccess: (PiliAccountSession) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    var state by remember { mutableStateOf<PiliQrUiState>(PiliQrUiState.Loading) }
    var copied by remember { mutableStateOf(false) }
    var refreshTick by remember { mutableStateOf(0) }

    LaunchedEffect(refreshTick) {
        state = PiliQrUiState.Loading
        val session = runCatching { client.generateWebQRCode() }.getOrElse {
            state = PiliQrUiState.Failed(piliErrorMessage(it))
            return@LaunchedEffect
        }
        state = PiliQrUiState.Ready(session)
        while (isActive) {
            delay(2_000)
            val poll = runCatching { client.pollWebQRCode(session.qrcodeKey) }.getOrElse { error ->
                state = PiliQrUiState.Failed(piliErrorMessage(error))
                return@LaunchedEffect
            }
            when (poll) {
                PiliQrPollState.WaitingScan -> Unit
                PiliQrPollState.ScannedNeedConfirm -> Unit
                PiliQrPollState.Expired -> {
                    state = PiliQrUiState.Failed(tr("二维码已过期，请刷新后重试"))
                    return@LaunchedEffect
                }
                is PiliQrPollState.Succeeded -> {
                    onSuccess(poll.session)
                    return@LaunchedEffect
                }
            }
        }
    }

    val ready = state as? PiliQrUiState.Ready
    PyDialog(
        onDismiss = onDismiss,
        title = tr("扫码登录 Bilibili"),
        subtitle = tr("复制下方链接到浏览器打开并扫码，确认后自动完成登录。"),
        modifier = modifier,
        actions = {
            TextButton(onClick = { refreshTick++ }) { Text(tr("刷新二维码")) }
            TextButton(onClick = onDismiss) { Text(tr("关闭")) }
        },
    ) {
        when (state) {
            PiliQrUiState.Loading -> PiliHint(tr("正在生成二维码…"))
            is PiliQrUiState.Failed -> {
                PiliHint(text = (state as PiliQrUiState.Failed).message)
                PyPrimaryButton(
                    text = tr("重新生成"),
                    onClick = { refreshTick++ },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            is PiliQrUiState.Ready -> {
                val session = ready!!.session
                Text(
                    text = session.url,
                    style = PyTheme.type.footnote,
                    color = PyTheme.colors.secondaryText,
                    modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(vertical = 8.dp),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PySecondaryButton(
                        text = if (copied) tr("已复制") else tr("复制链接"),
                        onClick = {
                            clipboard.setText(androidx.compose.ui.text.AnnotatedString(session.url))
                            copied = true
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
                PiliHint(tr("等待扫码确认…"))
            }
        }
    }
}
