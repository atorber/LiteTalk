package dev.agentwechat.litetalk.profile

import android.graphics.BitmapFactory
import android.util.Base64
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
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
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyDialog
import dev.agentwechat.litetalk.pyui.PyDialogSize
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PySegmentedControl
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** 二维码样式索引：0 经典、1 炫彩（默认炫彩，与 iOS 一致）。 */
private const val STYLE_CLASSIC = 0
private const val STYLE_COLORFUL = 1

/**
 * 个人二维码面板（对应 iOS PersonalQRCodeSheet）。
 *
 * personal_qrcode 返回 imageBase64 / footerWording / qrcodeUrl；Android 直接解码 imageBase64 展示，
 * 不复刻 iOS 的本地 CIQRCodeGenerator 重绘。炫彩请求 style=994，经典请求 style=1（Rust 非 0/994 即 Classic）。
 * 重置成功后提示；Colorful 无数据时 Rust 会自动回退 Classic。
 */
@Composable
internal fun PersonalQrPanel(
    account: String,
    call: suspend (JSONObject) -> JSONObject,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val colors = PyTheme.colors
    var styleIndex by rememberSaveable { mutableStateOf(STYLE_COLORFUL) }
    var qr by remember { mutableStateOf<PersonalQrCode?>(null) }
    var bitmap by remember { mutableStateOf<ImageBitmap?>(null) }
    var loading by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var revision by remember { mutableStateOf(0) }
    var confirmReset by remember { mutableStateOf(false) }

    /** 请求二维码；[reset] 为真时带上重置标记与上次的 qrcodeUrl。 */
    suspend fun loadQr(reset: Boolean) {
        loading = true
        error = null
        val request = ProfileRequests.personalQrcode(
            style = ProfileRequests.qrStyle(styleIndex == STYLE_COLORFUL),
            reset = reset,
            currentUrl = if (reset) qr?.qrcodeUrl else null,
        )
        when (val r = ProfileResponses.personalQrCode(call(request))) {
            is ProfileResult.Ok -> {
                qr = r.value
                notice = if (reset) tr("已重置并更新个人二维码。") else null
            }
            is ProfileResult.Error -> {
                error = profileErrorMessage(r.message)
                if (reset) notice = null
            }
        }
        loading = false
    }

    LaunchedEffect(account, revision, styleIndex) { loadQr(reset = false) }

    val currentQr = qr
    val currentBitmap = bitmap
    LaunchedEffect(currentQr?.imageBase64) {
        bitmap = currentQr?.imageBase64?.takeIf { it.isNotBlank() }?.let { encoded ->
            withContext(Dispatchers.Default) {
                runCatching { val bytes = Base64.decode(encoded, Base64.DEFAULT); BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }
                    .getOrNull()
                    ?.asImageBitmap()
            }
        }
    }

    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        PyInlineTopBar(
            title = tr("我的二维码"),
            onBack = onBack,
            actions = {
                Icon(
                    PyIcons.refresh,
                    contentDescription = tr("刷新二维码"),
                    tint = colors.accent,
                    modifier = Modifier
                        .size(32.dp)
                        .padding(6.dp)
                        .clickableNoRipple(enabled = !loading && !busy) { scope.launch { loadQr(reset = false) } },
                )
            },
        )
        Column(Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding)) {
            notice?.let { Text(it, style = PyTheme.type.footnote, color = colors.secondaryText, modifier = Modifier.padding(vertical = 6.dp)) }
            error?.let { PyErrorLine(it) }

            Row(
                Modifier.fillMaxWidth().padding(vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OwnAvatar(account = account, name = account, url = null, size = 44.dp)
                Spacer(Modifier.size(12.dp))
                Column {
                    Text(account.ifBlank { tr("小而美演示账号") }, style = PyTheme.type.body, color = colors.primaryText)
                    Text(tr("扫一扫上面的二维码图案，加我为朋友。"), style = PyTheme.type.footnote, color = colors.secondaryText)
                }
            }

            Text(tr("二维码样式"), style = PyTheme.type.footnote, color = colors.secondaryText)
            PySegmentedControl(
                options = listOf(tr("经典"), tr("炫彩")),
                selectedIndex = styleIndex,
                onSelect = { styleIndex = it },
                modifier = Modifier.padding(vertical = 8.dp),
            )

            Box(
                Modifier
                    .fillMaxWidth()
                    .padding(vertical = 12.dp),
                contentAlignment = Alignment.Center,
            ) {
                when {
                    loading -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator(modifier = Modifier.size(28.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.size(10.dp))
                        Text(tr("正在获取个人二维码…"), style = PyTheme.type.footnote, color = colors.secondaryText)
                    }
                    currentBitmap != null -> Image(
                        bitmap = currentBitmap,
                        contentDescription = tr("我的二维码"),
                        modifier = Modifier.size(220.dp),
                    )
                    else -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(tr("暂无二维码"), style = PyTheme.type.body, color = colors.secondaryText)
                        Spacer(Modifier.size(6.dp))
                        Text(
                            error ?: tr("连接微信账号后可获取个人二维码。"),
                            style = PyTheme.type.footnote,
                            color = colors.secondaryText,
                        )
                    }
                }
            }
            currentQr?.footerWording?.takeIf { it.isNotBlank() }?.let {
                Text(it, style = PyTheme.type.footnote, color = colors.secondaryText, modifier = Modifier.padding(vertical = 4.dp))
            }

            Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(12.dp)) {
                PySecondaryButton(text = tr("刷新二维码"), onClick = { scope.launch { loadQr(reset = false) } }, modifier = Modifier.weight(1f), enabled = !loading && !busy)
                PySecondaryButton(text = tr("重置二维码"), onClick = { confirmReset = true }, modifier = Modifier.weight(1f), enabled = !loading && !busy)
            }
            Spacer(Modifier.size(24.dp))
        }
    }

    if (confirmReset) {
        PyDialog(
            onDismiss = { confirmReset = false },
            title = tr("重置个人二维码"),
            size = PyDialogSize.Sm,
            actions = {
                TextButton(onClick = { confirmReset = false }) { Text(tr("取消")) }
                TextButton(
                    onClick = {
                        confirmReset = false
                        scope.launch { loadQr(reset = true) }
                    },
                    enabled = !busy,
                ) { Text(tr("重置"), color = PyTheme.colors.destructive) }
            },
        ) {
            Text(tr("重置后，旧的个人二维码将立即失效，仅保留新二维码可用。"), style = PyTheme.type.body, color = PyTheme.colors.secondaryText)
        }
    }
}

/** 无涟漪点击（图标按钮用）。 */
private fun Modifier.clickableNoRipple(enabled: Boolean, onClick: () -> Unit): Modifier =
    this.clickable(enabled = enabled, onClick = onClick)
