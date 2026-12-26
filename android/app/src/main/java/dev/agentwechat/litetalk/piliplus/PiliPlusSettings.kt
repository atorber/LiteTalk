package dev.agentwechat.litetalk.piliplus

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyFilterPill
import dev.agentwechat.litetalk.pyui.PyGroupedCard
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyPrimaryButton
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PySectionHeader
import dev.agentwechat.litetalk.pyui.PyTheme

/**
 * PiliPlus 设置页，对应 iOS `PiliPlusSettingsView` 首批范围：
 * Cookie 管理（导入 / 清除 / 显示当前账号）、视频清晰度偏好（durl qn）、清除缓存。
 * 其他 iOS 设置项（播放器手势、弹幕过滤、代理、暗色规则等）列入未实现清单。
 */

/**
 * 设置页入口。
 *
 * - [modifier]：外层修饰；
 * - [onBack]：返回上一页。
 */
@Composable
internal fun PiliPlusSettings(
    modifier: Modifier = Modifier,
    onBack: () -> Unit,
) {
    BackHandler(onBack = onBack)
    val context = LocalContext.current
    val client = rememberPiliClient(context)
    val (defaultQn, setDefaultQn) = rememberPiliDefaultQn(context)
    val (playerSettings, setPlayerSettings) = rememberPiliPlayerSettings(context)
    var keywordText by rememberSaveable { mutableStateOf(playerSettings.filterKeywords.joinToString("\n")) }
    var credentials by remember { mutableStateOf(client.credentials) }
    var cookieOpen by remember { mutableStateOf(false) }
    var qrOpen by remember { mutableStateOf(false) }
    var accountInfo by remember { mutableStateOf<PiliAccountSession?>(null) }
    var accountLoading by remember { mutableStateOf(false) }
    var cacheBytes by remember { mutableStateOf(0L) }
    var cacheCleared by remember { mutableStateOf(false) }

    LaunchedEffect(credentials.sessdata, credentials.biliJct) {
        cacheBytes = PiliDanmakuDiskCache.sizeBytes(context)
        accountInfo = null
        if (!credentials.isLoggedIn) return@LaunchedEffect
        accountLoading = true
        runCatching { client.fetchAccountInfo() }.onSuccess { accountInfo = it }
        accountLoading = false
    }

    Column(modifier.fillMaxSize()) {
        PyInlineTopBar(title = tr("PiliPlus 设置"), onBack = onBack)
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = PyDim.pagePadding, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                PySectionHeader(tr("账号"))
                PyGroupedCard(Modifier.fillMaxWidth()) {
                    if (!credentials.isLoggedIn) {
                        Text(tr("尚未登录"), style = PyTheme.type.body, color = PyTheme.colors.primaryText)
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = tr("导入 Cookie 或扫码登录后可查看账号信息。"),
                            style = PyTheme.type.footnote,
                            color = PyTheme.colors.secondaryText,
                        )
                        Spacer(Modifier.height(12.dp))
                        PyPrimaryButton(
                            text = tr("导入 Cookie"),
                            onClick = { cookieOpen = true },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(Modifier.height(8.dp))
                        PySecondaryButton(
                            text = tr("扫码登录"),
                            onClick = { qrOpen = true },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        val info = accountInfo
                        when {
                            accountLoading -> PiliHint(tr("正在加载…"))
                            info != null -> {
                                Text(info.uname, style = PyTheme.type.headline, color = PyTheme.colors.primaryText)
                                Text(
                                    text = tr("UID {0} · LV{1}", info.mid, info.level),
                                    style = PyTheme.type.footnote,
                                    color = PyTheme.colors.secondaryText,
                                )
                                if (info.vipStatus > 0) {
                                    Text(tr("大会员"), style = PyTheme.type.caption, color = PyTheme.colors.accent)
                                }
                                PiliStatRow(
                                    items = listOf(
                                        tr("硬币") to info.coinCount.toString(),
                                        tr("等级") to info.level.toString(),
                                    ),
                                )
                            }
                            else -> PiliHint(tr("账号信息加载失败，可重新导入 Cookie。"))
                        }
                        Spacer(Modifier.height(12.dp))
                        Text(
                            text = tr("SESSDATA 已保存，仅保存在本机偏好设置中。"),
                            style = PyTheme.type.caption,
                            color = PyTheme.colors.tertiaryText,
                        )
                        Spacer(Modifier.height(8.dp))
                        PySecondaryButton(
                            text = tr("重新导入 Cookie"),
                            onClick = { cookieOpen = true },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(Modifier.height(8.dp))
                        PySecondaryButton(
                            text = tr("清除登录"),
                            onClick = {
                                PiliSession.reset(context)
                                client.reloadCredentials()
                                credentials = client.credentials
                                accountInfo = null
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
            item {
                PySectionHeader(tr("播放清晰度"))
                PyGroupedCard(Modifier.fillMaxWidth()) {
                    Text(
                        text = tr("默认清晰度（仅 720P 与 480P 需要登录，未登录时由服务端降级）"),
                        style = PyTheme.type.footnote,
                        color = PyTheme.colors.secondaryText,
                    )
                    Spacer(Modifier.height(8.dp))
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(piliQualityChoices) { qn ->
                            PyFilterPill(
                                label = piliQualityLabel(PiliParsers.qualityFallbackLabel(qn), qn),
                                selected = defaultQn == qn,
                                onClick = { setDefaultQn(qn) },
                            )
                        }
                    }
                }
            }
            item {
                PySectionHeader("播放器与弹幕")
                PyGroupedCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(PyDim.pagePadding), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("播放器手势开关", style = PyTheme.type.body, color = PyTheme.colors.primaryText)
                            Switch(
                                checked = playerSettings.gestureEnabled,
                                onCheckedChange = { setPlayerSettings(playerSettings.copy(gestureEnabled = it)) },
                            )
                        }
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("省流偏好（优先低码率）", style = PyTheme.type.body, color = PyTheme.colors.primaryText)
                            Switch(
                                checked = playerSettings.dataSaver,
                                onCheckedChange = { setPlayerSettings(playerSettings.copy(dataSaver = it)) },
                            )
                        }
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("默认开启弹幕", style = PyTheme.type.body, color = PyTheme.colors.primaryText)
                            Switch(
                                checked = playerSettings.danmakuEnabled,
                                onCheckedChange = { setPlayerSettings(playerSettings.copy(danmakuEnabled = it)) },
                            )
                        }
                        Column {
                            Text("弹幕透明度：" + (playerSettings.danmakuOpacity * 100).toInt() + "%", style = PyTheme.type.caption, color = PyTheme.colors.secondaryText)
                            Slider(
                                value = playerSettings.danmakuOpacity,
                                onValueChange = { setPlayerSettings(playerSettings.copy(danmakuOpacity = it)) },
                                valueRange = 0.25f..1.0f,
                            )
                        }
                        Column {
                            Text("弹幕字号倍率：" + String.format(java.util.Locale.US, "%.1fx", playerSettings.danmakuFontScale), style = PyTheme.type.caption, color = PyTheme.colors.secondaryText)
                            Slider(
                                value = playerSettings.danmakuFontScale,
                                onValueChange = { setPlayerSettings(playerSettings.copy(danmakuFontScale = it)) },
                                valueRange = 0.75f..1.4f,
                            )
                        }
                        Column {
                            Text("弹幕速度：" + String.format(java.util.Locale.US, "%.1fs", playerSettings.danmakuSpeed), style = PyTheme.type.caption, color = PyTheme.colors.secondaryText)
                            Slider(
                                value = playerSettings.danmakuSpeed,
                                onValueChange = { setPlayerSettings(playerSettings.copy(danmakuSpeed = it)) },
                                valueRange = 3.0f..10.0f,
                            )
                        }
                        Text("弹幕类型屏蔽", style = PyTheme.type.caption, color = PyTheme.colors.secondaryText)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(
                                "滚动" to playerSettings.blockScroll,
                                "顶部" to playerSettings.blockTop,
                                "底部" to playerSettings.blockBottom,
                                "高级" to playerSettings.blockAdvanced,
                            ).forEach { (label, blocked) ->
                                PyFilterPill(
                                    label = label,
                                    selected = blocked,
                                    onClick = {
                                        val next = when (label) {
                                            "滚动" -> playerSettings.copy(blockScroll = !blocked)
                                            "顶部" -> playerSettings.copy(blockTop = !blocked)
                                            "底部" -> playerSettings.copy(blockBottom = !blocked)
                                            else -> playerSettings.copy(blockAdvanced = !blocked)
                                        }
                                        setPlayerSettings(next)
                                    },
                                )
                            }
                        }
                        OutlinedTextField(
                            value = keywordText,
                            onValueChange = { keywordText = it },
                            label = { Text("弹幕关键词屏蔽（每行一个）") },
                            modifier = Modifier.fillMaxWidth(),
                            minLines = 2,
                        )
                        PySecondaryButton(
                            text = "保存关键词屏蔽",
                            onClick = {
                                setPlayerSettings(
                                    playerSettings.copy(
                                        filterKeywords = keywordText.split('\n').map { it.trim() }.filter { it.isNotEmpty() },
                                    ),
                                )
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
            item {
                PySectionHeader(tr("缓存"))
                PyGroupedCard(Modifier.fillMaxWidth()) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = tr("弹幕缓存"),
                            style = PyTheme.type.body,
                            color = PyTheme.colors.primaryText,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = piliByteSizeText(cacheBytes),
                            style = PyTheme.type.footnote,
                            color = PyTheme.colors.secondaryText,
                        )
                    }
                    PyRowDivider()
                    if (cacheCleared) {
                        Text(
                            text = tr("已清除缓存"),
                            style = PyTheme.type.caption,
                            color = PyTheme.colors.secondaryText,
                        )
                        Spacer(Modifier.height(8.dp))
                    }
                    PySecondaryButton(
                        text = tr("清除缓存"),
                        onClick = {
                            PiliDanmakuDiskCache.clear(context)
                            cacheBytes = PiliDanmakuDiskCache.sizeBytes(context)
                            cacheCleared = true
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            item {
                PySectionHeader(tr("关于"))
                PyGroupedCard(Modifier.fillMaxWidth()) {
                    Text(
                        text = tr("本页内容来自 Bilibili 公开接口，仅供学习与研究使用。"),
                        style = PyTheme.type.footnote,
                        color = PyTheme.colors.secondaryText,
                    )
                }
            }
        }
    }

    if (accountInfo == null && credentials.isLoggedIn && !accountLoading) {
        // 首次进入但账号信息为空时由 LaunchedEffect 触发，这里不再重复请求
    }

    if (cookieOpen) {
        PiliCookieImportDialog(
            onImport = { raw ->
                val session = client.importCookieString(raw)
                credentials = client.credentials
                accountInfo = session
                session
            },
            onDismiss = { cookieOpen = false },
        )
    }
    if (qrOpen) {
        PiliQrLoginDialog(
            client = client,
            onSuccess = {
                credentials = client.credentials
                qrOpen = false
            },
            onDismiss = { qrOpen = false },
        )
    }
}

/** 把字节数格式化为便于阅读的文案（B / KB / MB）。 */
internal fun piliByteSizeText(bytes: Long): String {
    if (bytes <= 0L) return tr("0 B")
    if (bytes < 1024L) return tr("{0} B", bytes)
    val kb = bytes / 1024.0
    if (kb < 1024.0) return tr("{0} KB", String.format(java.util.Locale.US, "%.1f", kb))
    val mb = kb / 1024.0
    return tr("{0} MB", String.format(java.util.Locale.US, "%.1f", mb))
}
