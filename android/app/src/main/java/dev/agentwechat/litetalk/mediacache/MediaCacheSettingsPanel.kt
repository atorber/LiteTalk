package dev.agentwechat.litetalk.mediacache

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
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
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.pyui.PyDialog
import dev.agentwechat.litetalk.pyui.PyDialogSize
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyGroupedCard
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyNotice
import dev.agentwechat.litetalk.pyui.PyNoticeTone
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PySectionHeader
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/** 「清理缓存」确认框的目标：kind == null 表示全部。 */
private data class MediaCacheClearTarget(val kind: MediaCacheKind?)

private val mediaCacheKindOrder = listOf(
    MediaCacheKind.IMAGE,
    MediaCacheKind.VIDEO,
    MediaCacheKind.VOICE,
    MediaCacheKind.FILE,
    MediaCacheKind.OTHER,
)

private const val MAX_CUSTOM_QUOTA_MB: Long = 1_048_576L

/**
 * 媒体缓存设置页（M06 / M02 本机部分）。由 lead 在设置页接入：
 * ```
 * MediaCacheSettingsPanel(account = account, onBack = { ... })
 * ```
 * 展示总用量 / 分类用量、配额选择（预设 + 自定义）、全部/分类清理与保留原件说明。
 */
@Composable
internal fun MediaCacheSettingsPanel(
    account: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember(account, context) { MediaCacheAndroid.shared(context, account) }
    var usage by remember(account) { mutableStateOf<MediaCacheUsage?>(null) }
    var busy by remember(account) { mutableStateOf(false) }
    var notice by remember(account) { mutableStateOf<Pair<String, PyNoticeTone>?>(null) }
    var refreshKey by remember(account) { mutableStateOf(0) }
    var showCustomQuota by remember(account) { mutableStateOf(false) }
    var customQuotaMb by remember(account) { mutableStateOf("") }
    var confirmClear by remember(account) { mutableStateOf<MediaCacheClearTarget?>(null) }

    LaunchedEffect(account, refreshKey) {
        usage = withContext(Dispatchers.IO) { runCatching { store.usage() }.getOrNull() } ?: usage
    }

    fun selectQuota(bytes: Long) {
        if (busy) return
        scope.launch {
            busy = true
            val result = withContext(Dispatchers.IO) { runCatching { store.setQuota(bytes); store.usage() } }
            result.onSuccess {
                usage = it
                notice = tr("缓存额度已更新。") to PyNoticeTone.Success
            }.onFailure {
                notice = tr("未能更新缓存额度。") to PyNoticeTone.Error
            }
            busy = false
        }
    }

    fun performClear(target: MediaCacheClearTarget) {
        if (busy) return
        scope.launch {
            busy = true
            val result = withContext(Dispatchers.IO) { runCatching { store.clear(target.kind) to store.usage() } }
            val cleared = result.getOrNull()
            if (cleared == null) {
                notice = tr("未能清理缓存，请稍后重试。") to PyNoticeTone.Error
            } else {
                usage = cleared.second
                notice = tr("已清理 {0} 项缓存，释放 {1}。", cleared.first.removedCount, formatCacheBytes(cleared.first.removedBytes)) to PyNoticeTone.Success
            }
            busy = false
        }
    }

    val colors = PyTheme.colors
    val type = PyTheme.type
    val current = usage

    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        PyInlineTopBar(
            title = tr("媒体缓存"),
            onBack = onBack,
            actions = {
                Icon(
                    imageVector = PyIcons.refresh,
                    contentDescription = tr("刷新"),
                    tint = colors.accent,
                    modifier = Modifier
                        .size(32.dp)
                        .clickable(enabled = !busy) { refreshKey += 1 }
                        .padding(6.dp),
                )
            },
        )
        Column(Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding)) {
            notice?.let { (text, tone) ->
                PyNotice(content = text, tone = tone, modifier = Modifier.padding(top = 6.dp))
            }
            if (current == null) {
                Text(
                    tr("正在读取缓存用量…"),
                    style = type.footnote,
                    color = colors.secondaryText,
                    modifier = Modifier.padding(vertical = 24.dp),
                )
            } else {
                MediaCacheUsageSection(current)
                MediaCacheQuotaSection(
                    usage = current,
                    busy = busy,
                    onSelectQuota = { bytes -> selectQuota(bytes) },
                    onOpenCustom = {
                        customQuotaMb = if (current.quotaBytes == 0L) "" else (current.quotaBytes / MediaCacheQuotas.MIB).toString()
                        showCustomQuota = true
                    },
                )
                MediaCacheClearSection(
                    usage = current,
                    busy = busy,
                    onRequestClear = { kind -> confirmClear = MediaCacheClearTarget(kind) },
                )
                MediaCacheRetainedSection(current)
            }
            Spacer(Modifier.size(24.dp))
        }
    }

    if (showCustomQuota) {
        val parsedMb = customQuotaMb.trim().toLongOrNull()
        val valid = parsedMb != null && parsedMb in 1L..MAX_CUSTOM_QUOTA_MB
        PyDialog(
            onDismiss = { showCustomQuota = false },
            title = tr("自定义缓存额度"),
            subtitle = tr("请输入普通媒体缓存允许占用的上限（MB）。"),
            size = PyDialogSize.Sm,
            actions = {
                TextButton(onClick = { showCustomQuota = false }) { Text(tr("取消")) }
                TextButton(
                    enabled = valid && !busy,
                    onClick = {
                        val mb = parsedMb ?: return@TextButton
                        showCustomQuota = false
                        selectQuota(mb * MediaCacheQuotas.MIB)
                    },
                ) { Text(tr("保存")) }
            },
        ) {
            OutlinedTextField(
                value = customQuotaMb,
                onValueChange = { next -> customQuotaMb = next.filter { it.isDigit() }.take(7) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                label = { Text(tr("额度（MB）")) },
                supportingText = {
                    Text(
                        if (parsedMb != null && !valid) tr("请输入 1 到 {0} 之间的整数。", MAX_CUSTOM_QUOTA_MB)
                        else tr("1 MB 起，最大 {0} MB。", MAX_CUSTOM_QUOTA_MB),
                    )
                },
            )
        }
    }

    confirmClear?.let { target ->
        val targetLabel = target.kind?.let { mediaCacheKindLabel(it) } ?: tr("全部缓存")
        PyDialog(
            onDismiss = { confirmClear = null },
            title = tr("清理{0}？", targetLabel),
            subtitle = tr("将清理普通缓存；手动保留的原件不受影响。"),
            size = PyDialogSize.Sm,
            actions = {
                TextButton(onClick = { confirmClear = null }) { Text(tr("取消")) }
                TextButton(onClick = { confirmClear = null; performClear(target) }) { Text(tr("清理")) }
            },
        ) {
            Text(
                tr("清理后，来源已过期的附件可能无法再次下载。"),
                style = type.footnote,
                color = colors.secondaryText,
            )
        }
    }
}

@Composable
private fun MediaCacheSection(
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
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
            )
        }
    }
}

@Composable
private fun MediaCacheUsageSection(usage: MediaCacheUsage) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    val quota = usage.quotaBytes
    MediaCacheSection(
        title = tr("缓存用量"),
        footer = tr("额度只约束普通媒体缓存。手动保留的原件不计入额度，也不会被自动清理。"),
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
            Text(tr("总用量"), style = type.footnote, color = colors.secondaryText)
            Text(formatCacheBytes(usage.totalBytes), style = type.largeTitle, color = colors.primaryText)
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    tr("普通缓存 {0}", formatCacheBytes(usage.evictableBytes)),
                    style = type.footnote,
                    color = colors.secondaryText,
                )
                Text(
                    tr("保留原件 {0}", formatCacheBytes(usage.retainedBytes)),
                    style = type.footnote,
                    color = colors.secondaryText,
                )
            }
            if (quota > 0L) {
                val fraction = (usage.evictableBytes.toFloat() / quota.toFloat()).coerceIn(0f, 1f)
                LinearProgressIndicator(
                    progress = { fraction },
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    color = if (fraction >= 1f) colors.warning else colors.accent,
                    trackColor = colors.separator,
                )
                Text(
                    tr("已用 {0} / {1}", formatCacheBytes(usage.evictableBytes), formatCacheBytes(quota)),
                    style = type.caption,
                    color = colors.secondaryText,
                    modifier = Modifier.padding(top = 4.dp),
                )
            } else {
                Text(
                    tr("无限制"),
                    style = type.footnote,
                    color = colors.secondaryText,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        }
        for (kind in mediaCacheKindOrder) {
            PyRowDivider()
            MediaCacheKindUsageRow(kind, usage)
        }
    }
}

@Composable
private fun MediaCacheKindUsageRow(kind: MediaCacheKind, usage: MediaCacheUsage) {
    val colors = PyTheme.colors
    val retained = usage.retainedBytesFor(kind)
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(mediaCacheKindLabel(kind), style = PyTheme.type.body, color = colors.primaryText)
            if (retained > 0L) {
                Text(
                    tr("含保留原件 {0}", formatCacheBytes(retained)),
                    style = PyTheme.type.caption,
                    color = colors.secondaryText,
                )
            }
        }
        Text(formatCacheBytes(usage.bytesFor(kind)), style = PyTheme.type.body, color = colors.primaryText)
    }
}

@Composable
private fun MediaCacheQuotaSection(
    usage: MediaCacheUsage,
    busy: Boolean,
    onSelectQuota: (Long) -> Unit,
    onOpenCustom: () -> Unit,
) {
    val quota = usage.quotaBytes
    val isCustom = quota != MediaCacheQuotas.UNLIMITED && quota !in MediaCacheQuotas.PRESETS
    MediaCacheSection(
        title = tr("缓存额度"),
        footer = tr("超过额度时，会按最近使用时间自动清理最旧的普通缓存。"),
    ) {
        for ((index, preset) in MediaCacheQuotas.PRESETS.withIndex()) {
            if (index > 0) PyRowDivider()
            MediaCacheChoiceRow(
                label = mediaCacheQuotaLabel(preset),
                selected = quota == preset,
                enabled = !busy,
                onClick = { onSelectQuota(preset) },
            )
        }
        PyRowDivider()
        MediaCacheChoiceRow(
            label = if (isCustom) tr("自定义：{0}", formatCacheBytes(quota)) else tr("自定义额度…"),
            selected = isCustom,
            enabled = !busy,
            onClick = onOpenCustom,
        )
    }
}

@Composable
private fun MediaCacheChoiceRow(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val colors = PyTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            style = PyTheme.type.body,
            color = if (enabled) colors.primaryText else colors.tertiaryText,
            modifier = Modifier.weight(1f),
        )
        if (selected) {
            Icon(
                imageVector = PyIcons.check,
                contentDescription = tr("已选择"),
                tint = colors.accent,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

@Composable
private fun MediaCacheClearSection(
    usage: MediaCacheUsage,
    busy: Boolean,
    onRequestClear: (MediaCacheKind?) -> Unit,
) {
    val colors = PyTheme.colors
    MediaCacheSection(
        title = tr("清理缓存"),
        footer = tr("保留在本机的原件不会被清理；分类清理只影响该分类的普通缓存。"),
    ) {
        MediaCacheActionRow(
            label = tr("清理全部缓存"),
            enabled = !busy && usage.evictableBytes > 0L,
            onClick = { onRequestClear(null) },
        )
        for (kind in mediaCacheKindOrder) {
            PyRowDivider()
            val evictable = usage.bytesFor(kind) - usage.retainedBytesFor(kind)
            MediaCacheActionRow(
                label = tr("清理{0}缓存", mediaCacheKindLabel(kind)),
                enabled = !busy && evictable > 0L,
                onClick = { onRequestClear(kind) },
            )
        }
    }
}

@Composable
private fun MediaCacheActionRow(
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val colors = PyTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            style = PyTheme.type.body,
            color = if (enabled) colors.destructive else colors.tertiaryText,
        )
    }
}

@Composable
private fun MediaCacheRetainedSection(usage: MediaCacheUsage) {
    val colors = PyTheme.colors
    MediaCacheSection(
        title = tr("保留在本机"),
        footer = tr("在预览中选择保留的原件（原图、原始视频和文件）不计入普通缓存额度，也不会随缓存清理移除。"),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(tr("已保留原件"), style = PyTheme.type.body, color = colors.primaryText)
                Text(
                    tr("{0} 项", usage.retainedCount),
                    style = PyTheme.type.footnote,
                    color = colors.secondaryText,
                )
            }
            Text(formatCacheBytes(usage.retainedBytes), style = PyTheme.type.body, color = colors.primaryText)
        }
    }
}

private fun mediaCacheKindLabel(kind: MediaCacheKind): String = when (kind) {
    MediaCacheKind.IMAGE -> tr("图片")
    MediaCacheKind.VIDEO -> tr("视频")
    MediaCacheKind.VOICE -> tr("语音")
    MediaCacheKind.FILE -> tr("文件")
    MediaCacheKind.OTHER -> tr("其他")
}

private fun mediaCacheQuotaLabel(bytes: Long): String = when {
    bytes == MediaCacheQuotas.UNLIMITED -> tr("无限制")
    bytes % MediaCacheQuotas.MIB == 0L -> {
        val mb = bytes / MediaCacheQuotas.MIB
        if (mb >= 1024L && mb % 1024L == 0L) tr("{0} GB", mb / 1024L) else tr("{0} MB", mb)
    }
    else -> formatCacheBytes(bytes)
}

private fun formatCacheBytes(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format(Locale.US, "%.0f KB", kb)
    val mb = kb / 1024.0
    if (mb < 1024.0) return String.format(Locale.US, "%.1f MB", mb)
    return String.format(Locale.US, "%.2f GB", mb / 1024.0)
}
