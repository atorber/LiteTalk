package dev.agentwechat.litetalk.miniprogram

/*
 * 小程序目录面板的行 / 卡片组件（Compose）。
 *
 * 只做展示与回调，不直接发请求：请求构造在 MiniProgramRequests，回执解析在 MiniProgramReplies，
 * 状态机在 MiniProgramState。图标下载交给宿主媒体通道（见 [miniProgramAssetRequest]），
 * 这里一律用首字占位。
 */

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyNotice
import dev.agentwechat.litetalk.pyui.PyNoticeAction
import dev.agentwechat.litetalk.pyui.PyNoticeTone
import dev.agentwechat.litetalk.pyui.PyPrimaryButton
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PySpinner
import dev.agentwechat.litetalk.pyui.PyTheme
import dev.agentwechat.litetalk.pyui.avatarInitial
import dev.agentwechat.litetalk.pyui.avatarTint
import java.util.Locale
import org.json.JSONObject

/** 宫格列数（iOS `gridColumns` = 4）。 */
private const val MINI_PROGRAM_GRID_COLUMNS = 4

/** 宫格默认展示条数（iOS：超过 8 条才出现「更多 / 收起」）。 */
private const val MINI_PROGRAM_GRID_LIMIT = 8

/**
 * 图标 / 页面资源的请求描述：面板只画首字占位，真正的下载与缓存交给宿主媒体通道。
 *
 * 宿主媒体通道用法：`call(miniProgramAssetRequest(session.sessionId, session.bootAssetPath))`
 * 拿到 `{"kind":"miniprogram_asset","mime","bodyBase64"}`，再用
 * [MiniProgramReplies.parseAsset] 解析。
 */
internal fun miniProgramAssetRequest(sessionId: String, path: String): JSONObject =
    MiniProgramRequests.asset(sessionId, path)

/** 字节数格式化（仅用于进度文案，非中文，不需要 tr）。 */
private fun formatMiniProgramBytes(bytes: Long): String = when {
    bytes >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
    bytes >= 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
    else -> "$bytes B"
}

/**
 * 小程序图标占位：首字 + 四色 tint（与联系人头像同一套配色）。
 *
 * 不下载远程图标：目录图标走 [miniProgramAssetRequest] 交给宿主媒体通道。
 */
@Composable
internal fun MiniProgramAppIcon(
    name: String,
    size: Dp,
    modifier: Modifier = Modifier,
) {
    val tint = PyTheme.colors.avatarTint(name)
    Box(
        modifier = modifier
            .size(size)
            .clip(RoundedCornerShape(size * 0.28f))
            .background(tint.copy(alpha = 0.16f)),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = avatarInitial(name),
            style = PyTheme.type.headline,
            color = tint,
            maxLines = 1,
        )
    }
}

/** 卡片容器：cardBackground + 圆角 + 内边距（PyGroupedCard 内边距为 0，自定义卡片用这个）。 */
@Composable
internal fun MiniProgramSurfaceCard(
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(14.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(PyDim.cardCorner))
            .background(PyTheme.colors.cardBackground)
            .padding(contentPadding),
        content = content,
    )
}

/** 卡片标题行：左侧小标题，右侧可选文字按钮。 */
@Composable
internal fun MiniProgramCardHeader(
    title: String,
    actionText: String? = null,
    onAction: (() -> Unit)? = null,
) {
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = title,
            style = PyTheme.type.footnote,
            color = PyTheme.colors.secondaryText,
            modifier = Modifier.weight(1f),
        )
        if (actionText != null && onAction != null) {
            TextButton(onClick = onAction) {
                Text(text = actionText, style = PyTheme.type.footnote, color = PyTheme.colors.accent)
            }
        }
    }
}

/** 小胶囊标签（搜索结果的分类 / 来源）。 */
@Composable
internal fun MiniProgramBadge(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = PyTheme.type.caption2,
        color = PyTheme.colors.accent,
        maxLines = 1,
        modifier = modifier
            .clip(RoundedCornerShape(6.dp))
            .background(PyTheme.colors.accent.copy(alpha = 0.12f))
            .padding(horizontal = 6.dp, vertical = 2.dp),
    )
}

/** 键值行（详情弹窗里的 AppID / 原始 ID / 页面路径 / 会话 ID）。 */
@Composable
internal fun MiniProgramKeyValueRow(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.fillMaxWidth().padding(vertical = 3.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            text = label,
            style = PyTheme.type.footnote,
            color = PyTheme.colors.secondaryText,
            modifier = Modifier.width(76.dp),
        )
        Text(
            text = value,
            style = PyTheme.type.footnote,
            color = PyTheme.colors.primaryText,
            modifier = Modifier.weight(1f),
        )
    }
}

/**
 * 「最近使用 / 我的小程序」宫格卡片。
 *
 * 用 Column + chunked 排版（LazyColumn 里不能再嵌 LazyVerticalGrid）。
 */
@Composable
internal fun MiniProgramUsageGridCard(
    title: String,
    items: List<MiniProgramUsageItem>,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    emptyText: String,
    onOpen: (MiniProgramUsageItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    MiniProgramSurfaceCard(modifier = modifier) {
        MiniProgramCardHeader(
            title = title,
            actionText = when {
                items.size <= MINI_PROGRAM_GRID_LIMIT -> null
                expanded -> tr("收起")
                else -> tr("更多")
            },
            onAction = onToggleExpanded,
        )
        if (items.isEmpty()) {
            Text(
                text = emptyText,
                style = PyTheme.type.footnote,
                color = PyTheme.colors.tertiaryText,
                modifier = Modifier.padding(top = 6.dp),
            )
            return@MiniProgramSurfaceCard
        }
        val visible = if (expanded) items else items.take(MINI_PROGRAM_GRID_LIMIT)
        Column(
            modifier = Modifier.padding(top = 10.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            visible.chunked(MINI_PROGRAM_GRID_COLUMNS).forEach { rowItems ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    rowItems.forEach { item ->
                        MiniProgramUsageGridCell(
                            item = item,
                            onClick = { onOpen(item) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                    repeat(MINI_PROGRAM_GRID_COLUMNS - rowItems.size) {
                        Spacer(modifier = Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

/** 宫格单元：52dp 图标 + 单行标题。 */
@Composable
private fun MiniProgramUsageGridCell(
    item: MiniProgramUsageItem,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.clickable(onClick = onClick).padding(vertical = 2.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        MiniProgramAppIcon(name = item.displayName, size = 52.dp)
        Text(
            text = item.displayName.ifEmpty { tr("微信小程序") },
            style = PyTheme.type.caption,
            color = PyTheme.colors.primaryText,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 6.dp),
        )
    }
}

/** 在线搜索结果行：46dp 图标 + 名称 + 分类胶囊 + 描述 / AppID + 箭头。 */
@Composable
internal fun MiniProgramSearchResultRow(
    item: MiniProgramSearchItem,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        MiniProgramAppIcon(name = item.displayName, size = 46.dp)
        Column(modifier = Modifier.weight(1f).padding(start = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = item.displayName.ifEmpty { tr("微信小程序") },
                    style = PyTheme.type.body,
                    color = PyTheme.colors.primaryText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (item.badge.isNotEmpty()) {
                    MiniProgramBadge(text = item.badge, modifier = Modifier.padding(start = 6.dp))
                }
            }
            if (item.subtitle.isNotEmpty()) {
                Text(
                    text = item.subtitle,
                    style = PyTheme.type.footnote,
                    color = PyTheme.colors.secondaryText,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Icon(
            imageVector = PyIcons.chevronRight,
            contentDescription = null,
            tint = PyTheme.colors.tertiaryText,
            modifier = Modifier.size(16.dp),
        )
    }
}

/**
 * 在线搜索结果卡片：加载中 / 失败重试 / 空结果 / 结果列表 + 「加载更多」。
 */
@Composable
internal fun MiniProgramOnlineSearchCard(
    phase: MiniProgramSearchPhase,
    items: List<MiniProgramSearchItem>,
    failure: MiniProgramFailure?,
    hasMore: Boolean,
    onRetry: () -> Unit,
    onLoadMore: () -> Unit,
    onOpen: (MiniProgramSearchItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    MiniProgramSurfaceCard(modifier = modifier) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Text(
                text = tr("在线搜索结果"),
                style = PyTheme.type.footnote,
                color = PyTheme.colors.secondaryText,
            )
            Text(
                text = tr("微信实时搜索"),
                style = PyTheme.type.caption2,
                color = PyTheme.colors.tertiaryText,
            )
        }
        Spacer(modifier = Modifier.size(6.dp))
        when {
            phase == MiniProgramSearchPhase.SEARCHING && items.isEmpty() -> {
                Row(
                    modifier = Modifier.padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    PySpinner()
                    Text(
                        text = tr("正在联网搜索小程序..."),
                        style = PyTheme.type.footnote,
                        color = PyTheme.colors.secondaryText,
                    )
                }
            }
            phase == MiniProgramSearchPhase.FAILED && items.isEmpty() -> {
                PyNotice(
                    title = tr("搜索失败"),
                    content = failure?.displayCode.orEmpty().ifEmpty { tr("未知错误") },
                    tone = PyNoticeTone.Error,
                    action = PyNoticeAction(text = tr("重试"), onClick = onRetry),
                )
            }
            items.isEmpty() -> {
                Text(
                    text = tr("未在微信搜索中找到相关小程序"),
                    style = PyTheme.type.footnote,
                    color = PyTheme.colors.secondaryText,
                    modifier = Modifier.padding(vertical = 8.dp),
                )
            }
            else -> {
                items.forEachIndexed { index, item ->
                    if (index > 0) PyRowDivider()
                    MiniProgramSearchResultRow(item = item, onClick = { onOpen(item) })
                }
                if (hasMore) {
                    Spacer(modifier = Modifier.size(6.dp))
                    PySecondaryButton(
                        text = tr("加载更多"),
                        onClick = onLoadMore,
                        modifier = Modifier.fillMaxWidth(),
                        enabled = phase != MiniProgramSearchPhase.LOADING_MORE,
                    )
                }
            }
        }
    }
}

/** 内置小程序行：图标 + 标题 + 副标题 + 箭头。 */
@Composable
internal fun MiniProgramBuiltInRow(
    title: String,
    subtitle: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        MiniProgramAppIcon(name = title, size = 46.dp)
        Column(modifier = Modifier.weight(1f).padding(start = 12.dp)) {
            Text(
                text = title,
                style = PyTheme.type.body,
                color = PyTheme.colors.primaryText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (subtitle.isNotEmpty()) {
                Text(
                    text = subtitle,
                    style = PyTheme.type.footnote,
                    color = PyTheme.colors.secondaryText,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Icon(
            imageVector = PyIcons.chevronRight,
            contentDescription = null,
            tint = PyTheme.colors.tertiaryText,
            modifier = Modifier.size(16.dp),
        )
    }
}

/** 内置小程序卡片：标题 + 若干 [MiniProgramBuiltInRow]。 */
@Composable
internal fun MiniProgramBuiltInCard(
    title: String,
    apps: List<MiniProgramBuiltInApp>,
    labelOf: (MiniProgramBuiltInApp) -> Pair<String, String>,
    onOpen: (MiniProgramBuiltInApp) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (apps.isEmpty()) return
    MiniProgramSurfaceCard(modifier = modifier) {
        MiniProgramCardHeader(title = title)
        apps.forEachIndexed { index, app ->
            if (index > 0) PyRowDivider()
            val (appTitle, appSubtitle) = labelOf(app)
            MiniProgramBuiltInRow(
                title = appTitle,
                subtitle = appSubtitle,
                onClick = { onOpen(app) },
            )
        }
    }
}

/** 搜索历史卡片：标题 + 「清除」+ 横向胶囊（点击回填搜索框）。 */
@Composable
internal fun MiniProgramSearchHistoryCard(
    terms: List<String>,
    onPick: (String) -> Unit,
    onClear: () -> Unit,
    modifier: Modifier = Modifier,
) {
    MiniProgramSurfaceCard(modifier = modifier) {
        MiniProgramCardHeader(title = tr("搜索历史"), actionText = tr("清除"), onAction = onClear)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(top = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            terms.forEach { term ->
                Text(
                    text = term,
                    style = PyTheme.type.footnote,
                    color = PyTheme.colors.primaryText,
                    maxLines = 1,
                    modifier = Modifier
                        .clip(RoundedCornerShape(14.dp))
                        .background(PyTheme.colors.groupedBackground)
                        .clickable { onPick(term) }
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                )
            }
        }
    }
}

/**
 * 手动启动卡（对应 iOS 手动启动折叠卡）：AppID / 原始 ID / 页面路径 + 「携带当前账号信息启动」。
 */
@Composable
internal fun MiniProgramManualLauncherCard(
    expanded: Boolean,
    onToggle: () -> Unit,
    appId: String,
    onAppIdChange: (String) -> Unit,
    username: String,
    onUsernameChange: (String) -> Unit,
    pagePath: String,
    onPagePathChange: (String) -> Unit,
    onLaunch: () -> Unit,
    modifier: Modifier = Modifier,
) {
    MiniProgramSurfaceCard(modifier = modifier) {
        Row(
            modifier = Modifier.fillMaxWidth().clickable(onClick = onToggle),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = tr("手动打开指定小程序"),
                style = PyTheme.type.body,
                color = PyTheme.colors.primaryText,
                modifier = Modifier.weight(1f),
            )
            Icon(
                imageVector = PyIcons.chevronRight,
                contentDescription = null,
                tint = PyTheme.colors.tertiaryText,
                modifier = Modifier.size(16.dp).rotate(if (expanded) 90f else 0f),
            )
        }
        if (!expanded) return@MiniProgramSurfaceCard
        Spacer(modifier = Modifier.size(10.dp))
        OutlinedTextField(
            value = appId,
            onValueChange = onAppIdChange,
            label = { Text(tr("AppID（如 wx...，可选）")) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(modifier = Modifier.size(8.dp))
        OutlinedTextField(
            value = username,
            onValueChange = onUsernameChange,
            label = { Text(tr("原始 ID（如 gh_xxx@app，可选）")) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(modifier = Modifier.size(8.dp))
        OutlinedTextField(
            value = pagePath,
            onValueChange = onPagePathChange,
            label = { Text(tr("页面路径（可选，如 pages/index/index?id=1）")) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(modifier = Modifier.size(10.dp))
        PyPrimaryButton(
            text = tr("携带当前账号信息启动"),
            onClick = onLaunch,
            modifier = Modifier.fillMaxWidth(),
            enabled = appId.isNotBlank() || username.isNotBlank(),
        )
    }
}

/**
 * 启动进度块：转圈 + 文案 + 百分比 + 已下载 / 总量 + 包名 + 最近日志。
 */
@Composable
internal fun MiniProgramProgressBlock(
    progress: MiniProgramLaunchProgress,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            PySpinner()
            Text(
                text = progress.message.ifEmpty { tr("正在启动") },
                style = PyTheme.type.body,
                color = PyTheme.colors.primaryText,
            )
        }
        progress.fraction?.let { fraction ->
            val percent = (fraction.coerceIn(0.0, 1.0) * 100).toInt()
            Text(
                text = tr("已完成 {0}%", percent),
                style = PyTheme.type.footnote,
                color = PyTheme.colors.secondaryText,
            )
        }
        val total = progress.totalBytes
        if (total != null && total > 0L) {
            Text(
                text = tr(
                    "已下载 {0} / {1}",
                    formatMiniProgramBytes(progress.downloadedBytes),
                    formatMiniProgramBytes(total),
                ),
                style = PyTheme.type.footnote,
                color = PyTheme.colors.secondaryText,
            )
        }
        if (progress.packageLabel.isNotEmpty()) {
            Text(
                text = progress.packageLabel,
                style = PyTheme.type.caption,
                color = PyTheme.colors.tertiaryText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        progress.logs.takeLast(4).forEach { log ->
            Text(
                text = log,
                style = PyTheme.type.caption2,
                color = PyTheme.colors.tertiaryText,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
