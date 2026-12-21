package dev.agentwechat.litetalk.workspace

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.contacts.FriendDiscovery
import dev.agentwechat.litetalk.contacts.FriendRequests
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyGroupedCard
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PyTheme
import dev.agentwechat.litetalk.scanner.QrScanResult
import dev.agentwechat.litetalk.web.WebA8Key
import dev.agentwechat.litetalk.web.WebResolution
import dev.agentwechat.litetalk.web.WebScene
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import java.net.URI
import java.net.URISyntaxException

/**
 * 扫码结果的纯路由规则，对齐 iOS `QRScannerAndPersonalQR.swift` 的
 * `PersonalContactQRResultSection` / `GroupOrBizQRResultSection`。宿主单测直接覆盖。
 */
internal object QrResultRouting {
    private const val GROUP_PATH_PREFIX = "/g/"
    private const val OFFICIAL_PREFIX = "gh_"

    /** iOS `isGroupPath`：URL path 小写以 `/g/` 开头。非 http(s) 地址返回 false。 */
    fun isGroupPath(url: String): Boolean = loweredPath(url).startsWith(GROUP_PATH_PREFIX)

    /** iOS：`username` 去空白后非空且以 `gh_` 开头 → 按公众号打开。 */
    fun officialUsername(username: String?): String? {
        val name = username?.trim().orEmpty()
        return name.takeIf { it.startsWith(OFFICIAL_PREFIX) && it.length > OFFICIAL_PREFIX.length }
    }

    /**
     * iOS：个人名片 / 群或公众号码解析出的 `username` 能否用作 `discover_friend` 的查询。
     * 必须非 `gh_`；群聊结果还排除 `@chatroom` 与 `@im.chatroom`（它们不能按好友查询）。
     */
    fun friendQuery(username: String?, group: Boolean): String? {
        val name = username?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (name.startsWith(OFFICIAL_PREFIX)) return null
        if (group && (name.endsWith("@chatroom") || name.endsWith("@im.chatroom"))) return null
        return name.takeIf { FriendRequests.validQuery(it) }
    }

    private fun loweredPath(url: String): String = try {
        URI(url).path?.lowercase().orEmpty()
    } catch (_: URISyntaxException) {
        ""
    }
}

/** 扫码结果页：按 iOS `scannedResultSheet` 的九类分别给出动作。 */
@Composable
internal fun QrResultPage(
    result: QrScanResult,
    account: String,
    call: suspend (JSONObject) -> JSONObject,
    connected: Boolean,
    onBack: () -> Unit,
    onOpenWeb: (String, String?) -> Unit,
    onOpenOfficial: (String, String) -> Unit,
    onOpenFriend: (String) -> Unit,
    onOpenMiniProgram: ((String) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    var notice by remember(result) { mutableStateOf<String?>(null) }
    val needsResolve = result is QrScanResult.PersonalContact || result is QrScanResult.GroupOrBiz
    val scanUrl = when (result) {
        is QrScanResult.PersonalContact -> result.url
        is QrScanResult.GroupOrBiz -> result.url
        else -> null
    }
    val group = result is QrScanResult.GroupOrBiz && QrResultRouting.isGroupPath(result.url)
    var resolving by remember(result) { mutableStateOf(false) }
    var resolution by remember(result) { mutableStateOf<WebResolution?>(null) }
    var discovery by remember(result) { mutableStateOf<FriendDiscovery?>(null) }
    var lookupFailed by remember(result) { mutableStateOf(false) }

    LaunchedEffect(result, connected) {
        if (!needsResolve || scanUrl == null || !connected) return@LaunchedEffect
        resolving = true
        lookupFailed = false
        try {
            val reply = call(WebA8Key.request(scanUrl, WebScene.QrCode))
            val resolved = WebA8Key.resolve(reply)
            resolution = resolved
            val query = QrResultRouting.friendQuery(resolved?.username, group)
            if (query != null) {
                discovery = try {
                    FriendRequests.parseDiscovery(call(FriendRequests.discover(query)))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            lookupFailed = true
        } finally {
            resolving = false
        }
    }

    val copy: (String) -> Unit = { value ->
        try {
            clipboard.setText(AnnotatedString(value))
            notice = tr("已复制")
        } catch (_: Exception) {
            notice = tr("复制失败")
        }
    }

    Column(modifier.fillMaxSize()) {
        PyInlineTopBar(title = tr("识别结果"), onBack = onBack)
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = PyDim.pagePadding)
                .padding(bottom = 24.dp),
        ) {
            Spacer(Modifier.height(8.dp))
            PyGroupedCard {
                Column(Modifier.padding(horizontal = PyDim.pagePadding, vertical = 12.dp)) {
                    Text(result.label, style = type.headline, color = colors.primaryText)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = result.raw,
                        style = type.footnote.copy(fontFamily = FontFamily.Monospace),
                        color = colors.secondaryText,
                    )
                    if (resolving) {
                        Spacer(Modifier.height(8.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = if (group) tr("正在解析二维码目标…") else tr("正在查询联系人信息…"),
                                style = type.footnote,
                                color = colors.secondaryText,
                            )
                        }
                    }
                    val found = discovery?.candidates?.firstOrNull()
                    if (found != null) {
                        Spacer(Modifier.height(8.dp))
                        Text(found.displayName, style = type.headline, color = colors.primaryText)
                        val detail = listOfNotNull(found.region, found.signature).filter { it.isNotBlank() }.joinToString(" · ")
                        if (detail.isNotEmpty()) {
                            Text(detail, style = type.footnote, color = colors.secondaryText)
                        }
                    } else if (resolution?.title?.isNotBlank() == true) {
                        Spacer(Modifier.height(8.dp))
                        Text(resolution?.title.orEmpty(), style = type.subheadline, color = colors.primaryText)
                    }
                    if (lookupFailed) {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = tr("可通过下方内置页面继续查看名片"),
                            style = type.footnote,
                            color = colors.secondaryText,
                        )
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            when (result) {
                is QrScanResult.Payment -> {
                    Text(
                        text = tr("小而美当前为副设备会话，不采集支付密码或直接扣款，请在官方微信客户端完成支付。"),
                        style = type.subheadline,
                        color = colors.secondaryText,
                    )
                    Spacer(Modifier.height(8.dp))
                    QrActionButton(tr("复制收款码内容")) { copy(result.raw) }
                    if (canOpenWeChat(context)) {
                        QrActionButton(tr("打开官方微信")) { openWeChat(context) }
                    }
                }
                is QrScanResult.PersonalContact -> {
                    val query = QrResultRouting.friendQuery(resolution?.username, group = false)
                    val official = QrResultRouting.officialUsername(resolution?.username)
                    if (query != null && !discovery?.candidates.isNullOrEmpty()) {
                        QrActionButton(tr("查看详细资料 / 添加好友")) { onOpenFriend(query) }
                    } else if (official != null) {
                        QrActionButton(tr("打开公众号主页")) {
                            onOpenOfficial(official, resolution?.title?.takeIf { it.isNotBlank() } ?: official)
                        }
                    }
                    if (connected) {
                        QrActionButton(tr("在内置页面查看名片 / 添加好友")) {
                            onOpenWeb(resolution?.resolvedURL?.takeIf { it.isNotBlank() } ?: result.url, resolution?.title)
                        }
                    }
                    QrActionButton(tr("复制二维码链接")) { copy(result.url) }
                }
                is QrScanResult.GroupOrBiz -> {
                    val query = QrResultRouting.friendQuery(resolution?.username, group)
                    val official = QrResultRouting.officialUsername(resolution?.username)
                    if (query != null && !discovery?.candidates.isNullOrEmpty()) {
                        QrActionButton(tr("查看详细资料 / 添加")) { onOpenFriend(query) }
                    } else if (official != null) {
                        QrActionButton(tr("打开公众号主页")) {
                            onOpenOfficial(official, resolution?.title?.takeIf { it.isNotBlank() } ?: official)
                        }
                    }
                    if (connected) {
                        QrActionButton(tr(if (group) "进入群聊确认页" else "使用内置鉴权浏览器打开")) {
                            onOpenWeb(resolution?.resolvedURL?.takeIf { it.isNotBlank() } ?: result.url, resolution?.title)
                        }
                    }
                    QrActionButton(tr("复制链接")) { copy(result.url) }
                }
                is QrScanResult.WeChatLink -> {
                    if (connected) QrActionButton(tr("使用内置鉴权浏览器打开")) { onOpenWeb(result.url, null) }
                    QrActionButton(tr("复制链接")) { copy(result.url) }
                }
                is QrScanResult.WebUrl -> {
                    if (connected) QrActionButton(tr("使用内置鉴权浏览器打开")) { onOpenWeb(result.url, null) }
                    QrActionButton(tr("复制链接")) { copy(result.url) }
                }
                is QrScanResult.MiniProgram -> {
                    Text(
                        text = tr("可直接通过当前微信账号解析并打开该小程序。"),
                        style = type.subheadline,
                        color = colors.secondaryText,
                    )
                    Spacer(Modifier.height(8.dp))
                    if (onOpenMiniProgram != null && connected) {
                        QrActionButton(tr("直接打开小程序")) { onOpenMiniProgram(result.raw) }
                    }
                    QrActionButton(tr("复制小程序链接")) { copy(result.raw) }
                }
                is QrScanResult.Migration -> {
                    Text(
                        text = tr("请确保本机与原手机连接同一 Wi-Fi 后开始导入。"),
                        style = type.subheadline,
                        color = colors.secondaryText,
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = tr("当前版本尚未接入聊天记录迁移。"),
                        style = type.footnote,
                        color = colors.secondaryText,
                    )
                }
                is QrScanResult.PlainText -> QrActionButton(tr("复制文本")) { copy(result.raw) }
                is QrScanResult.DesktopLogin -> Unit
            }
            notice?.let {
                Spacer(Modifier.height(8.dp))
                Text(it, style = type.footnote, color = colors.secondaryText)
            }
        }
    }
}

@Composable
private fun QrActionButton(title: String, onClick: () -> Unit) {
    PySecondaryButton(
        text = title,
        onClick = onClick,
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
    )
}

private fun canOpenWeChat(context: Context): Boolean {
    val intent = Intent(Intent.ACTION_VIEW, Uri.parse("weixin://"))
    return runCatching { context.packageManager.resolveActivity(intent, 0) }.getOrNull() != null
}

private fun openWeChat(context: Context) {
    val intent = Intent(Intent.ACTION_VIEW, Uri.parse("weixin://")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    try {
        context.startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        // 调用方已用 canOpenWeChat 过滤；这里只兜底竞态。
    }
}