package dev.agentwechat.litetalk.topstory

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.contacts.ContactCategory
import dev.agentwechat.litetalk.contacts.ContactDirectoryStore
import dev.agentwechat.litetalk.contacts.ContactRow
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.pyui.PyDialog
import dev.agentwechat.litetalk.pyui.PyDialogSize
import dev.agentwechat.litetalk.pyui.PyEmptyState
import dev.agentwechat.litetalk.pyui.PyErrorNotice
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyNoticeAction
import dev.agentwechat.litetalk.pyui.PyPrimaryButton
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PySearchField
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PySegmentedControl
import dev.agentwechat.litetalk.pyui.PySpinner
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 「稍后看」面板（对应 iOS TopStoryWatchLaterSheet）。
 * 列表完全由主面板的本地收藏驱动，点击条目回主面板打开。
 */
@Composable
internal fun TopStoryWatchLaterSheet(
    watchLater: List<TopStoryItem>,
    onOpen: (TopStoryItem) -> Unit,
    onRemove: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    PyDialog(
        onDismiss = onDismiss,
        title = tr("稍后看"),
        size = PyDialogSize.Lg,
        actions = { PyPrimaryButton(text = tr("完成"), onClick = onDismiss) },
        body = {
            if (watchLater.isEmpty()) {
                TopStorySheetEmpty(
                    icon = PyIcons.favorites,
                    title = tr("暂无稍后看内容"),
                    description = tr("在看一看卡片底部点击「稍后看」可收藏到此处。"),
                )
            } else {
                watchLater.forEachIndexed { index, item ->
                    TopStorySavedRow(
                        item = item,
                        actionLabel = tr("移除"),
                        onOpen = { onOpen(item) },
                        onAction = { onRemove(item.id) },
                    )
                    if (index != watchLater.lastIndex) PyRowDivider()
                }
            }
        },
    )
}

/**
 * 「看一看个人中心」（对应 iOS TopStoryProfileCenterSheet）：
 * 四段 — 我的在看 / 稍后看 / 不看他 / 不让他看。打开时拉两份隐私名单；
 * 好友选择在 [TopStoryFriendPickerDialog] 里完成。
 */
@Composable
internal fun TopStoryProfileCenterSheet(
    state: TopStoryUiState,
    account: String,
    onOpenItem: (TopStoryItem) -> Unit,
    onRemoveMyWow: (String) -> Unit,
    onRemoveWatchLater: (String) -> Unit,
    onLoadBlockList: (TopStoryBlockKind) -> Unit,
    onSetBlock: (TopStoryBlockKind, Boolean, String) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    val context = LocalContext.current
    var section by remember { mutableStateOf(0) }
    var pickerKind by remember { mutableStateOf<TopStoryBlockKind?>(null) }
    var contacts by remember { mutableStateOf<List<ContactRow>>(emptyList()) }
    var contactsLoaded by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        onLoadBlockList(TopStoryBlockKind.Hide)
        onLoadBlockList(TopStoryBlockKind.Block)
    }

    LaunchedEffect(account) {
        val rows = withContext(Dispatchers.IO) {
            runCatching {
                val store = ContactDirectoryStore(context.applicationContext, account)
                try {
                    store.snapshot().rows
                } finally {
                    store.close()
                }
            }.getOrNull()
        }.orEmpty()
        contacts = rows
        contactsLoaded = true
    }

    PyDialog(
        onDismiss = onDismiss,
        title = tr("看一看个人中心"),
        size = PyDialogSize.Lg,
        actions = { PyPrimaryButton(text = tr("完成"), onClick = onDismiss) },
        body = {
            PySegmentedControl(
                options = listOf(tr("我的在看"), tr("稍后看"), tr("不看他"), tr("不让他看")),
                selectedIndex = section,
                onSelect = { section = it },
            )
            Spacer(Modifier.height(10.dp))
            when (section) {
                0 -> {
                    if (state.myWow.isEmpty()) {
                        TopStorySheetEmpty(
                            icon = PyIcons.mood,
                            title = tr("暂无我的在看"),
                            description = tr("在文章或视频底部点击「在看」后会记录在此处。"),
                        )
                    } else {
                        state.myWow.forEachIndexed { index, item ->
                            TopStorySavedRow(
                                item = item,
                                actionLabel = tr("移除"),
                                onOpen = { onOpenItem(item) },
                                onAction = { onRemoveMyWow(item.id) },
                            )
                            if (index != state.myWow.lastIndex) PyRowDivider()
                        }
                    }
                }
                1 -> {
                    if (state.watchLater.isEmpty()) {
                        TopStorySheetEmpty(
                            icon = PyIcons.favorites,
                            title = tr("暂无稍后看"),
                            description = tr("在看一看卡片底部点击「稍后看」可收藏到此处。"),
                        )
                    } else {
                        state.watchLater.forEachIndexed { index, item ->
                            TopStorySavedRow(
                                item = item,
                                actionLabel = tr("移除"),
                                onOpen = { onOpenItem(item) },
                                onAction = { onRemoveWatchLater(item.id) },
                            )
                            if (index != state.watchLater.lastIndex) PyRowDivider()
                        }
                    }
                }
                else -> {
                    val kind = if (section == 2) TopStoryBlockKind.Hide else TopStoryBlockKind.Block
                    val bucket = TopStoryBlockTransitions.bucket(state, kind)
                    Column(Modifier.fillMaxWidth()) {
                        bucket.error?.let { message ->
                            PyErrorNotice(
                                text = message,
                                action = PyNoticeAction(text = tr("重试"), onClick = { onLoadBlockList(kind) }),
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Spacer(Modifier.height(6.dp))
                        }
                        if (bucket.loading && bucket.usernames.isEmpty()) {
                            Box(
                                modifier = Modifier.fillMaxWidth().padding(vertical = 20.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                PySpinner(label = tr("正在同步名单…"))
                            }
                        } else if (bucket.usernames.isEmpty()) {
                            Text(
                                text = tr("暂未设置名单"),
                                style = type.subheadline,
                                color = colors.secondaryText,
                                modifier = Modifier.fillMaxWidth().padding(vertical = 18.dp),
                            )
                        } else {
                            bucket.usernames.forEachIndexed { index, username ->
                                val row = contacts.firstOrNull { it.id == username }
                                val label = topStoryContactLabel(username, row?.profile)
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(Modifier.weight(1f).padding(end = 8.dp)) {
                                        Text(
                                            text = label.displayName,
                                            style = type.headline,
                                            color = colors.primaryText,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        label.subtitle?.let { subtitle ->
                                            Text(
                                                text = subtitle,
                                                style = type.caption,
                                                color = colors.secondaryText,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                    TopStorySheetAction(
                                        text = tr("移出"),
                                        color = colors.destructive,
                                        onClick = { onSetBlock(kind, false, username) },
                                    )
                                }
                                if (index != bucket.usernames.lastIndex) PyRowDivider()
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                        PySecondaryButton(
                            text = if (section == 2) tr("添加不看他的看一看") else tr("添加不让他看我的看一看"),
                            onClick = { pickerKind = kind },
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !bucket.loading,
                        )
                    }
                }
            }
        },
    )

    pickerKind?.let { kind ->
        TopStoryFriendPickerDialog(
            kind = kind,
            contacts = contacts,
            contactsLoaded = contactsLoaded,
            existing = TopStoryBlockTransitions.bucket(state, kind).usernames,
            onPick = { username ->
                pickerKind = null
                onSetBlock(kind, true, username)
            },
            onDismiss = { pickerKind = null },
        )
    }
}

/** 选择不看谁的看一看 / 选择不让谁看我的看一看 的好友选择器。 */
@Composable
internal fun TopStoryFriendPickerDialog(
    kind: TopStoryBlockKind,
    contacts: List<ContactRow>,
    contactsLoaded: Boolean,
    existing: List<String>,
    onPick: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    var query by remember { mutableStateOf("") }
    val existingSet = remember(existing) { existing.toSet() }
    val candidates = if (query.isBlank()) {
        contacts.filter { it.id !in existingSet }
    } else {
        contacts.filter { it.id !in existingSet && it.matches(query) }
    }.filter {
        it.category == ContactCategory.DIRECT && it.id != "filehelper" && it.id != "weixin"
    }.take(200)

    PyDialog(
        onDismiss = onDismiss,
        title = if (kind == TopStoryBlockKind.Hide) tr("选择不看谁的看一看") else tr("选择不让谁看我的看一看"),
        size = PyDialogSize.Lg,
        actions = { PySecondaryButton(text = tr("取消"), onClick = onDismiss) },
        body = {
            PySearchField(
                value = query,
                onValueChange = { query = it },
                placeholder = tr("搜索好友"),
            )
            Spacer(Modifier.height(8.dp))
            when {
                !contactsLoaded -> {
                    Box(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        PySpinner(label = tr("正在加载好友…"))
                    }
                }
                candidates.isEmpty() -> {
                    Text(
                        text = tr("没有可选的好友"),
                        style = type.subheadline,
                        color = colors.secondaryText,
                        modifier = Modifier.fillMaxWidth().padding(vertical = 20.dp),
                    )
                }
                else -> {
                    candidates.forEachIndexed { index, row ->
                        val label = topStoryContactLabel(row.id, row.profile)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onPick(row.id) }
                                .padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            TopStoryAvatar(id = row.id, url = null, size = 36.dp, label = label.displayName)
                            Column(Modifier.weight(1f).padding(start = 10.dp)) {
                                Text(
                                    text = label.displayName,
                                    style = type.headline,
                                    color = colors.primaryText,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                label.subtitle?.let { subtitle ->
                                    Text(
                                        text = subtitle,
                                        style = type.caption,
                                        color = colors.secondaryText,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            Icon(
                                imageVector = PyIcons.add,
                                contentDescription = null,
                                tint = colors.secondaryText,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                        if (index != candidates.lastIndex) PyRowDivider()
                    }
                }
            }
        },
    )
}

@Composable
private fun TopStorySheetEmpty(icon: ImageVector, title: String, description: String?) {
    PyEmptyState(
        icon = icon,
        title = title,
        description = description,
        modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp),
    )
}

@Composable
private fun TopStorySavedRow(
    item: TopStoryItem,
    actionLabel: String,
    onOpen: () -> Unit,
    onAction: () -> Unit,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier.weight(1f).clickable(onClick = onOpen).padding(end = 8.dp),
        ) {
            Text(
                text = item.title.ifBlank { item.summary },
                style = type.headline,
                color = colors.primaryText,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = item.source,
                style = type.caption,
                color = colors.secondaryText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        TopStorySheetAction(text = actionLabel, color = colors.destructive, onClick = onAction)
    }
}

@Composable
private fun TopStorySheetAction(text: String, color: Color, onClick: () -> Unit) {
    Text(
        text = text,
        style = PyTheme.type.footnote,
        color = color,
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 8.dp),
    )
}
