package dev.agentwechat.litetalk.workspace

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import dev.agentwechat.litetalk.chat.ChatActionHost
import dev.agentwechat.litetalk.chat.ActionNotice
import dev.agentwechat.litetalk.chat.ChatScreen
import dev.agentwechat.litetalk.chat.ChatRow
import dev.agentwechat.litetalk.native.MediaNative
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyEmptyState
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyLargeTitle
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PySearchField
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PyTheme
import dev.agentwechat.litetalk.search.MessageSearchScreen
import kotlinx.coroutines.CompletableDeferred

/**
 * "消息"标签的内容：会话列表 → 消息搜索 → 聊天详情。
 *
 * 控制器由外壳 [WorkspaceShell] 持有（五个标签共享同一连接与账号）；这里不再创建、销毁或
 * 接收前后台生命周期事件，只使用传入的 [controller] 与 [active]（前台/解锁状态）。
 *
 * 列表本体来自 `controller.visibleThreads`（置顶优先 + 分类过滤后的投影，见
 * [InboxController.republishVisible]），行上的置顶 / 免打扰取 `controller.threadPreference`
 * 的有效值（在途尝试显示乐观预览）。下拉刷新复用控制器的同步循环，刷新中保留旧列表
 * （对齐 client-ui 的 mergeRefreshedPage 语义）。
 */
@Composable
internal fun InboxScreen(
    saved: SavedAccount,
    controller: InboxController,
    active: Boolean,
    modifier: Modifier = Modifier,
    onSwitchAccount: () -> Unit = {},
) {
    var searching by remember(saved.account) { mutableStateOf(false) }
    val state = controller.state
    val selected = controller.selectedThread
    val colors = PyTheme.colors
    val type = PyTheme.type
    val filter = controller.filter

    // 长按消息的「转发」需要一个目标会话：弹宿主自己的选择框，用一次性 Deferred 把结果交回
    // ChatScreen 的协程（取消/离开页面时协程被取消，finally 里把弹框状态一起清掉）。
    var forwardRequest by remember(saved.account) { mutableStateOf<ForwardRequest?>(null) }
    val actionHost = remember(saved.account, controller) {
        ChatActionHost(
            account = saved.account,
            call = { input -> controller.featureCall(input) },
            sendQuote = { body, quote -> controller.sendQuote(body, quote) },
            chooseForwardTarget = { rows, text ->
                val gate = CompletableDeferred<String?>()
                forwardRequest = ForwardRequest(rows, text, gate)
                try {
                    gate.await()
                } finally {
                    forwardRequest = null
                }
            },
            forwardEligible = { lookup ->
                runCatching {
                    MediaNative.forwardSourceEligible(lookup.toByteArray(Charsets.UTF_8))
                }.getOrDefault(false)
            },
            sendTyping = controller::sendTyping,
        )
    }

    if (searching) {
        MessageSearchScreen(
            account = saved.account,
            onBack = { searching = false },
            onOpenMessage = { thread, id ->
                searching = false
                controller.openThread(thread, id)
            },
            modifier = modifier,
        )
        return
    }

    if (selected != null) {
        Column(modifier.fillMaxSize()) {
            controller.notice?.let { Text(it, Modifier.padding(12.dp), color = colors.destructive) }
            ChatScreen(
                threadId = selected,
                title = controller.threads.firstOrNull { it.id == selected }?.title ?: selected,
                messages = controller.messages,
                sending = controller.sending,
                canSend = controller.canSend,
                onBack = controller::closeThread,
                onSend = controller::sendText,
                onLoadOlder = controller::loadOlder,
                modifier = Modifier.weight(1f),
                initialDraft = controller.draft,
                onDraftChange = controller::updateDraft,
                hasOlder = controller.hasOlder,
                targetMessageId = controller.targetMessageID,
                readMedia = controller::readMedia,
                readFile = controller::readFile,
                readVideo = controller::readMedia,
                readThumbnail = controller::readThumbnail,
                readFileWithProgress = controller::readFileWithProgress,
                onRestoreDraft = controller::restoreDraft,
                mediaLease = if (state is InboxState.Connected && active) controller.connectionLease else 0L,
                actionHost = actionHost,
                typingEnabled = active,
            )
        }
        forwardRequest?.let { request ->
            ForwardTargetDialog(
                threads = controller.threads.filter { it.id != selected && it.id != saved.account },
                summary = request.summary,
                onPick = { target -> request.gate.complete(target) },
                onCancel = { request.gate.complete(null) },
            )
        }
        return
    }

    // 消息标签的根页面：系统返回键不做任何事（不退出应用）。
    BackHandler { }

    Column(modifier.fillMaxSize()) {
        PyLargeTitle(
            title = "消息",
            actions = {
                if (state is InboxState.Connected) {
                    IconButton(onClick = { controller.restore() }) {
                        Icon(
                            imageVector = PyIcons.refresh,
                            contentDescription = "刷新",
                            tint = colors.accent,
                        )
                    }
                }
            },
        )

        Column(
            Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            // 只读的搜索入口：点击或提交后进入现有的 MessageSearchScreen（真正的输入在那里）。
            Box(Modifier.fillMaxWidth()) {
                PySearchField(
                    value = "",
                    onValueChange = {},
                    placeholder = "搜索联系人、群聊、消息",
                    modifier = Modifier.fillMaxWidth(),
                    onSubmit = { searching = true },
                )
                Box(
                    Modifier
                        .matchParentSize()
                        .clickable { searching = true }
                        .semantics { contentDescription = "搜索联系人、群聊、消息" },
                )
            }
            Text(saved.account, style = type.subheadline, color = colors.secondaryText)
            Text(
                "已保存账号 · " + when (state) {
                    is InboxState.Connected -> if (state.loading) "同步中" else "本次同步完成"
                    is InboxState.Restoring -> "连接中"
                    is InboxState.Paused -> "已暂停"
                    is InboxState.Failed -> "连接失败"
                    InboxState.Idle -> "准备中"
                },
                style = type.footnote,
                color = colors.tertiaryText,
            )
        }

        // 分类筛选条（对齐 client-ui conversation-filter-bar：多选胶囊，空 = 全部）。
        // 只过滤显示，不改任何服务端或本机数据。
        Row(
            Modifier
                .fillMaxWidth()
                .padding(top = 4.dp)
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = PyDim.pagePadding),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FilterPill(
                label = "全部",
                selected = filter.isEmpty(),
                onClick = { controller.clearFilter() },
            )
            ConversationCategory.values().forEach { category ->
                FilterPill(
                    label = category.label,
                    selected = category in filter,
                    onClick = { controller.toggleFilter(category) },
                )
            }
        }

        // 置顶 / 免打扰操作结果（复用 chat 包里现成的 ActionNotice 样式）。
        controller.preferenceNotice?.let { notice ->
            ActionNotice(text = notice)
        }

        Box(Modifier.fillMaxWidth().weight(1f)) {
            when (state) {
                is InboxState.Restoring, InboxState.Idle -> Row(
                    Modifier.fillMaxWidth().padding(start = PyDim.pagePadding, top = 24.dp, end = PyDim.pagePadding),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircularProgressIndicator(Modifier.size(24.dp), color = colors.accent)
                    Text("正在恢复会话并同步消息…", style = type.body, color = colors.secondaryText)
                }
                is InboxState.Paused -> Column(
                    Modifier.fillMaxWidth().padding(start = PyDim.pagePadding, top = 24.dp, end = PyDim.pagePadding),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        "已暂停：切到后台时连接被关闭，返回应用后自动恢复。",
                        style = type.body,
                        color = colors.secondaryText,
                    )
                    PySecondaryButton(
                        text = "立即恢复",
                        onClick = { controller.resumeNow() },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                is InboxState.Failed -> Column(
                    Modifier.fillMaxWidth().padding(start = PyDim.pagePadding, top = 8.dp, end = PyDim.pagePadding),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(state.message, style = type.body, color = colors.destructive)
                    if (state.retryable) {
                        PySecondaryButton(
                            text = "重试",
                            onClick = { controller.restore() },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                is InboxState.Connected -> {
                    val threads = controller.visibleThreads
                    when {
                        // 列表还没同步下来：维持原有的同步空态。
                        state.threads.isEmpty() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            // PyEmptyState 自带左右留白（PyDim.pagePadding）。
                            PyEmptyState(
                                icon = PyIcons.messages,
                                title = if (state.loading) "正在同步…" else "暂无可显示的消息。",
                            )
                        }
                        // 有会话但当前分类筛不进任何一条：筛选空态（清掉筛选即恢复）。
                        threads.isEmpty() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            PyEmptyState(
                                icon = PyIcons.messages,
                                title = "该分类下暂无会话。",
                            )
                        }
                        else -> {
                            // 下拉刷新：复用 controller.refresh()（内部走既有同步循环，不新建请求）；
                            // 刷新中保留旧列表，失败显示可重试的错误行而不清空。
                            RefreshFailureRow(
                                notice = controller.refreshNotice,
                                onRetry = { controller.refresh() },
                            )
                            @OptIn(ExperimentalMaterial3Api::class)
                            PullToRefreshBox(
                                isRefreshing = controller.refreshing,
                                onRefresh = { controller.refresh() },
                                modifier = Modifier.fillMaxSize(),
                            ) {
                                LazyColumn(Modifier.fillMaxSize()) {
                                    itemsIndexed(threads, key = { _, thread -> thread.id }) { index, thread ->
                                        val entry = controller.threadPreference(thread.id)
                                        Column(Modifier.fillMaxWidth()) {
                                            ConversationRow(
                                                thread = thread,
                                                onClick = { controller.openThread(thread.id) },
                                                pinned = entry?.effectivePinned == true,
                                                muted = entry?.effectiveMuted == true,
                                                canPin = entry?.canPin ?: true,
                                                canMute = entry?.canMute ?: true,
                                                onTogglePin = {
                                                    val current = controller.threadPreference(thread.id)
                                                    val next = !(current?.effectivePinned ?: false)
                                                    controller.setThreadPreference(thread.id, ThreadPreferenceKind.PIN, next)
                                                },
                                                onToggleMute = {
                                                    val current = controller.threadPreference(thread.id)
                                                    val next = !(current?.effectiveMuted ?: false)
                                                    controller.setThreadPreference(thread.id, ThreadPreferenceKind.MUTE, next)
                                                },
                                            )
                                            if (index < threads.lastIndex) {
                                                // 行间分隔线（0.5dp / separator）：左侧与行内容对齐，右侧贴边。
                                                PyRowDivider(Modifier.padding(start = PyDim.pagePadding))
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        PySecondaryButton(
            text = "切换账号",
            onClick = onSwitchAccount,
            modifier = Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding, vertical = 8.dp),
        )
    }
}

/** 一次待完成的「转发目标」选择：摘要只用于展示，结果通过 [gate] 交回发起方。 */
private class ForwardRequest(
    val rows: List<ChatRow>,
    val summary: String,
    val gate: CompletableDeferred<String?>,
)

/**
 * 转发目标选择框（仅宿主提供「选谁」；请求体与派发由 chat 包的 ChatRequests 完成）。
 * 样式沿用 PyTheme 令牌，不引入新的硬编码色值。
 */
@Composable
private fun ForwardTargetDialog(
    threads: List<Conversation>,
    summary: String,
    onPick: (String) -> Unit,
    onCancel: () -> Unit,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    Dialog(onDismissRequest = onCancel) {
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(PyDim.cardCorner))
                .background(colors.cardBackground)
                .padding(vertical = 12.dp),
        ) {
            Text(
                text = "转发到",
                style = type.headline,
                color = colors.primaryText,
                modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 4.dp),
            )
            Text(
                text = summary,
                style = type.footnote,
                color = colors.secondaryText,
                modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 4.dp),
            )
            if (threads.isEmpty()) {
                Text(
                    text = "暂无可转发的会话。",
                    style = type.body,
                    color = colors.secondaryText,
                    modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 16.dp),
                )
            } else {
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 360.dp)) {
                    items(threads, key = { it.id }) { thread ->
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .clickable { onPick(thread.id) }
                                .padding(horizontal = PyDim.pagePadding, vertical = PyDim.rowVertical + 4.dp),
                        ) {
                            Text(thread.title, style = type.body, color = colors.primaryText)
                            if (thread.preview.isNotEmpty()) {
                                Text(
                                    text = thread.preview,
                                    style = type.footnote,
                                    color = colors.secondaryText,
                                    maxLines = 1,
                                )
                            }
                        }
                        PyRowDivider(Modifier.padding(start = PyDim.pagePadding))
                    }
                }
            }
            Text(
                text = "取消",
                style = type.body,
                color = colors.accent,
                modifier = Modifier
                    .align(Alignment.End)
                    .clickable(onClick = onCancel)
                    .padding(horizontal = PyDim.pagePadding, vertical = 10.dp),
            )
        }
    }
}

/**
 * 筛选胶囊（对齐 client-ui conversation-filter-bar 的 aria-pressed 多选语义：
 * Compose 的 [Modifier.toggleable] 会把 [Role.Checkbox] 状态映射到 selected 语义）。
 * 颜色全部取 [PyTheme.colors]（选中态用 accent 派生的浅色底，与 PyComponents 的
 * 做法 `tint.copy(alpha = 0.14f)` 一致），不引入任何新的硬编码色值。
 */
@Composable
private fun FilterPill(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = PyTheme.colors
    val shape = RoundedCornerShape(percent = 50)
    Row(
        modifier
            .clip(shape)
            .background(
                if (selected) colors.accent.copy(alpha = 0.14f) else colors.cardBackground,
            )
            .border(1.dp, if (selected) colors.accent else colors.separator, shape)
            .toggleable(
                value = selected,
                role = Role.Checkbox,
                onValueChange = { onClick() },
            )
            .padding(horizontal = 12.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (selected) {
            Icon(
                imageVector = PyIcons.check,
                contentDescription = null,
                tint = colors.accent,
                modifier = Modifier.size(14.dp),
            )
        }
        Text(
            text = label,
            style = PyTheme.type.footnote,
            color = if (selected) colors.accent else colors.secondaryText,
        )
    }
}

/**
 * 下拉刷新失败行（对齐 client-ui：刷新失败时保留旧列表，在列表上方显示一条可重试的
 * 错误提示而不是清空数据）。样式沿用页面里已有的错误处理（destructive + footnote）。
 */
@Composable
private fun RefreshFailureRow(
    notice: String?,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (notice == null) return
    val colors = PyTheme.colors
    val type = PyTheme.type
    Row(
        modifier
            .fillMaxWidth()
            .padding(horizontal = PyDim.pagePadding, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = PyIcons.warning,
            contentDescription = null,
            tint = colors.destructive,
            modifier = Modifier.size(14.dp),
        )
        Text(
            text = notice,
            style = type.footnote,
            color = colors.destructive,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = "重试",
            style = type.footnote,
            color = colors.accent,
            modifier = Modifier
                .clickable(onClick = onRetry)
                .padding(horizontal = 8.dp, vertical = 4.dp),
        )
    }
}
