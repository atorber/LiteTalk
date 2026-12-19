package dev.agentwechat.litetalk.chat

import android.graphics.Bitmap
import android.text.format.DateFormat
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.native.MediaReader
import dev.agentwechat.litetalk.native.MessageFileReader
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyEmptyState
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PyTheme
import dev.agentwechat.litetalk.pyui.accentContentColor
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal data class ChatRow(
    val id: String,
    val body: String,
    val outgoing: Boolean,
    val timestamp: Long,
    val delivery: String? = null,
    val payload: String = "{}",
)

/**
 * Messages arrive in chronological order; the reversed list starts at the latest row.
 *
 * 长按菜单、会话内多选、引用回复与「滚到顶部自动加载更早」的行为对齐网页端
 * `packages/client-ui/src`，视觉令牌仍只用 PyTheme 与现有 pyui 组件。
 * 新增能力全部经 [ChatActionHost] 注入，缺省为 null 时相应菜单项置灰并写明原因，
 * 因此既有调用方（`workspace/InboxScreen.kt`）无需改动即可保持原有行为。
 */
@Composable
internal fun ChatScreen(
    threadId: String,
    title: String,
    messages: List<ChatRow>,
    sending: Boolean,
    canSend: Boolean,
    onBack: () -> Unit,
    onSend: (String) -> Unit,
    onLoadOlder: () -> Unit,
    modifier: Modifier = Modifier,
    initialDraft: String = "",
    onDraftChange: (String) -> Unit = {},
    hasOlder: Boolean = true,
    targetMessageId: String? = null,
    readMedia: (suspend (ChatRow) -> MediaReader.Result)? = null,
    readFile: (suspend (ChatRow) -> MessageFileReader.Result)? = null,
    mediaLease: Long = 0,
    onRestoreDraft: (ChatRow) -> Unit = {},
    actionHost: ChatActionHost? = null,
    typingEnabled: Boolean = true,
    readVideo: (suspend (ChatRow) -> MediaReader.Result)? = null,
    readThumbnail: (suspend (ChatRow) -> Bitmap?)? = null,
    readFileWithProgress: (suspend (ChatRow, (Float) -> Unit) -> MessageFileReader.Result)? = null,
) {
    val colors = PyTheme.colors
    val clipboard = LocalClipboardManager.current
    // Never retain a row snapshot: sync may redact or replace its media projection.
    var previewID by remember(threadId, mediaLease) { mutableStateOf<String?>(null) }
    val previewRow = messages.firstOrNull { it.id == previewID }?.takeIf(::hasPreviewAttachment)
    LaunchedEffect(previewID, previewRow, mediaLease, readMedia != null) {
        if (previewRow == null || mediaLease == 0L || readMedia == null) previewID = null
    }
    if (previewRow != null && readMedia != null && mediaLease != 0L) {
        androidx.compose.runtime.key(threadId, mediaLease, previewID, previewRow.payload) {
            // 同会话里其它可预览的媒体行交给查看器，用于左右翻页与胶片条。
            // messages 是「旧 → 新」，与查看器「左滑到更晚」的约定一致。
            MediaPreviewDialog(
                previewRow,
                readMedia,
                onDismiss = { previewID = null },
                siblings = messages.filter(::hasPreviewAttachment),
                readVideo = readVideo,
                readThumbnail = readThumbnail,
            )
        }
    }
    // The file dialog owns its own foreground/picker lifecycle. Do not clear it
    // merely because the system file picker temporarily pauses the activity.
    var fileID by remember(threadId) { mutableStateOf<String?>(null) }
    val fileRow = messages.firstOrNull { it.id == fileID }?.takeIf(::hasFileAttachment)
    LaunchedEffect(fileID, fileRow, readFile != null) {
        if (fileRow == null || readFile == null) fileID = null
    }
    if (fileRow != null && readFile != null) {
        androidx.compose.runtime.key(threadId, fileID, fileRow.payload) {
            MessageFileDialog(
                fileRow,
                readFile,
                onDismiss = { fileID = null },
                readWithProgress = readFileWithProgress,
            )
        }
    }
    // The controller owns the draft and clears it only after outbox enqueue succeeds.
    // A rejected send must leave the current text available for editing or retry.
    val draft = initialDraft
    // A separate list state per conversation prevents one chat's scroll position leaking.
    val listState = androidx.compose.runtime.key(threadId) { rememberLazyListState() }
    val scope = rememberCoroutineScope()
    val typing = remember(threadId, actionHost) {
        TypingIndicatorController(
            send = { thread, active -> actionHost?.sendTyping?.invoke(thread, active) },
            schedule = ::scheduleTypingOnMain,
        )
    }
    SideEffect {
        typing.updateContext(
            account = actionHost?.account.orEmpty(),
            threadId = threadId,
            ownAccount = actionHost?.account,
            enabled = typingEnabled && actionHost?.canSendTyping == true,
        )
    }
    DisposableEffect(typing) { onDispose { typing.dispose() } }
    val submitDraftChange: (String) -> Unit = { text ->
        onDraftChange(text)
        typing.onDraftInput(text)
    }
    val nearLatest by remember(listState) {
        derivedStateOf { listState.firstVisibleItemIndex == 0 }
    }
    val reversedMessages = remember(messages) { messages.asReversed() }
    val latestId = messages.lastOrNull()?.id

    // 会话内多选：选中集只属于当前会话，切换会话或离开页面即清空（网页端 message-selection.ts）。
    var selection by remember(threadId) { mutableStateOf<MessageSelection?>(null) }
    val selecting = selection != null
    // 待发引用（网页端 PendingQuote）：发送成功后清空，取消时丢弃。
    var pendingQuote by remember(threadId) { mutableStateOf<QuoteTarget?>(null) }
    // 长按菜单当前指向的消息；菜单随会话切换自动关闭。
    var sheetRowID by remember(threadId) { mutableStateOf<String?>(null) }
    // 引用条跳转用的定位目标；与外部 targetMessageId 共用同一套定位逻辑。
    var quotedJumpID by remember(threadId) { mutableStateOf<String?>(null) }
    val locateID = quotedJumpID ?: targetMessageId
    // 即时反馈（复制/撤回/收藏结果），2.5s 后自动消失；不确定态保留到下一次操作。
    var notice by remember(threadId) { mutableStateOf<String?>(null) }
    LaunchedEffect(notice) {
        val text = notice ?: return@LaunchedEffect
        if (text.contains("待确认") || text.contains("结果未知")) return@LaunchedEffect
        delay(NOTICE_MILLIS)
        notice = null
    }

    LaunchedEffect(threadId, latestId) {
        // 多选态下不做自动定位，避免把用户正在挑选的时间线拽走。
        if (latestId != null && nearLatest && !selecting && locateID == null) listState.scrollToItem(0)
    }
    LaunchedEffect(threadId, locateID, reversedMessages.any { it.id == locateID }) {
        val index = reversedMessages.indexOfFirst { it.id == locateID }
        if (index >= 0) {
            listState.scrollToItem(index)
            // 引用条的跳转是一次性定位：滚完就释放，恢复「回到最新」的自动跟随。
            if (quotedJumpID != null) quotedJumpID = null
        }
    }

    // 滚到顶部自动加载更早：与手动按钮共用同一个 onLoadOlder，三重保护见 HistoryAutoLoad。
    val oldestCursor = HistoryAutoLoad.cursor(messages)
    val atOldest by remember(listState) {
        derivedStateOf {
            val info = listState.layoutInfo
            val lastVisible = info.visibleItemsInfo.lastOrNull()?.index ?: -1
            // 打开会话停在最新一端（index 0），必须先真的朝更早滚过，才允许自动加载：
            // 否则首页历史装不满屏幕时会立刻连续触发，一路拉到底。
            val movedFromLatest = listState.firstVisibleItemIndex > 0 ||
                listState.firstVisibleItemScrollOffset > 0
            movedFromLatest && lastVisible >= 0 && lastVisible >= info.totalItemsCount - 1
        }
    }
    var autoLoading by remember(threadId) { mutableStateOf(false) }
    var autoFailed by remember(threadId) { mutableStateOf(false) }
    // 每次自动触发后解除装填，用户离开最旧一端再回来才重新允许（避免一页接一页连发）。
    var autoArmed by remember(threadId) { mutableStateOf(true) }
    var lastAutoCursor by remember(threadId) { mutableStateOf<String?>(null) }
    LaunchedEffect(atOldest) {
        if (!atOldest) autoArmed = true
    }
    LaunchedEffect(threadId, atOldest, oldestCursor, autoLoading, autoFailed, hasOlder, autoArmed) {
        val trigger = HistoryAutoLoad.shouldTrigger(
            hasOlder = hasOlder,
            cursor = oldestCursor,
            lastAutoCursor = lastAutoCursor,
            atOldest = atOldest,
            inFlight = autoLoading,
            failed = autoFailed,
            armed = autoArmed,
        )
        if (trigger) {
            lastAutoCursor = oldestCursor
            autoLoading = true
            autoArmed = false
            onLoadOlder()
        }
    }
    LaunchedEffect(autoLoading, oldestCursor, hasOlder) {
        if (!autoLoading) return@LaunchedEffect
        // 让宿主的加载先落地，再按游标是否前移结算；不重复发请求。
        delay(AUTO_LOAD_SETTLE_MILLIS)
        when (autoLoadOutcome(lastAutoCursor, oldestCursor, hasOlder)) {
            AutoLoadOutcome.Advanced -> {
                autoFailed = false
                autoLoading = false
            }
            AutoLoadOutcome.Stalled -> {
                // 本次自动加载没有进展：保留手动「加载更早的消息」按钮可重试。
                autoFailed = true
                autoLoading = false
            }
            AutoLoadOutcome.Pending -> Unit
        }
    }

    // 返回键：先退出多选，再退出会话（菜单自己处理返回）。
    BackHandler(enabled = selecting) { selection = null }
    BackHandler(onBack = onBack)

    val threadTitle = title.ifBlank { threadId }
    val selectedRows = selection.rows(messages)
    val selectionCanForward = actionHost != null && selectedRows.isNotEmpty() &&
        selectedRows.all {
            MessageActionRules.canForward(it, threadId, actionHost.account, actionHost.forwardEligible).enabled
        }
    val selectionCanFavorite = selectedRows.isNotEmpty() &&
        actionHost != null &&
        selectedRows.all { MessageActionRules.canFavorite(it, threadId).enabled }
    val selectionCanCopy = selectedRows.any { MessageActionRules.canCopy(it).enabled }

    /** 转发：选目标 → 纯函数生成请求体 → 经宿主 call 派发；结果按回执词提示。 */
    fun forwardRows(rows: List<ChatRow>) {
        val host = actionHost
        val picker = host?.chooseForwardTarget
        if (host == null || picker == null || rows.isEmpty()) return
        selection = null
        scope.launch {
            val recipient = picker(rows, threadTitle) ?: return@launch
            val plan = ChatRequests.forwardPlan(
                rows = rows,
                ownAccount = host.account,
                sourceThread = threadId,
                recipient = recipient,
                threadTitle = threadTitle,
            )
            if (plan == null) {
                notice = "所选消息包含暂不支持转发的内容"
                return@launch
            }
            val outcome = runCatching { ChatRequests.forwardOutcome(host.call(plan.single())) }
                .getOrDefault(ChatSendOutcome.Unknown)
            notice = outcome.notice(if (rows.size == 1) "转发" else "合并转发")
        }
    }

    Column(modifier.fillMaxSize().background(colors.chatCanvas).imePadding()) {
        // PyInlineTopBar 自带左右 4dp 与 44dp 返回点击区，调用方不再加横向留白。
        if (selecting) {
            PyInlineTopBar(
                title = "已选择 ${selection?.count ?: 0} 条",
                onBack = { selection = null },
                actions = {
                    SelectionTopBarActions(
                        canForward = selectionCanForward,
                        canFavorite = selectionCanFavorite,
                        canCopy = selectionCanCopy,
                        onForward = { if (selectionCanForward) forwardRows(selectedRows) },
                        onFavorite = {
                            val rows = selectedRows
                            actionHost?.let { host ->
                                if (selectionCanFavorite) {
                                    scope.launch {
                                        val outcomes = rows.map { runFavorite(host, threadId, it) }
                                        selection = null
                                        notice = favoriteSummary(outcomes)
                                    }
                                }
                            }
                        },
                        onCopy = {
                            val text = selectedRows.filter { MessageActionRules.canCopy(it).enabled }
                                .map { it.body }
                            if (text.isNotEmpty()) {
                                clipboard.setText(AnnotatedString(text.joinToString("\n")))
                                notice = "已复制 ${text.size} 条消息"
                            }
                        },
                        onCancel = { selection = null },
                    )
                },
            )
        } else {
            PyInlineTopBar(title = threadTitle, onBack = onBack)
        }
        PyRowDivider()
        Box(Modifier.weight(1f).fillMaxWidth()) {
            LazyColumn(
                state = listState,
                reverseLayout = true,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = PyDim.pagePadding, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(PyDim.messageSpacing),
            ) {
                itemsIndexed(reversedMessages, key = { _, item -> "message:${item.id}" }) { index, message ->
                    val selected = selection?.contains(message.id) == true
                    val selectable = MessageActionRules.canSelect(message).enabled
                    Column(Modifier.fillMaxWidth()) {
                        // 时间线最旧一条必显示；其余在与「更早一条」不在同一自然日时显示。
                        val older = reversedMessages.getOrNull(index + 1)
                        if (needsDaySeparator(older?.timestamp, message.timestamp)) {
                            DaySeparator(message.timestamp)
                        }
                        if (message.id == locateID) {
                            Text(
                                text = "搜索定位",
                                style = PyTheme.type.caption,
                                color = colors.accent,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 2.dp),
                            )
                        }
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalAlignment = if (message.outgoing) Alignment.End else Alignment.Start,
                        ) {
                            MessageBubble(
                                message = message,
                                selected = selected,
                                onClick = {
                                    if (selecting && selectable) {
                                        selection = selection.toggle(threadId, message.id)
                                    }
                                },
                                onLongClick = {
                                    // 多选态下不再弹长按菜单，避免与点选冲突。
                                    if (!selecting) sheetRowID = message.id
                                },
                            )
                            // 多选态下隐藏行内动作，让点选区域保持干净。
                            if (!selecting && message.outgoing && message.id.startsWith("outbox:")) {
                                if (message.delivery == "not_submitted" || message.delivery == "rejected") {
                                    MessageAction(text = "恢复为草稿", onClick = { onRestoreDraft(message) })
                                } else if (message.delivery == "needs_review") {
                                    Text(
                                        text = "发送结果待确认，请先核对聊天记录，不要重试。",
                                        style = PyTheme.type.footnote,
                                        color = colors.secondaryText,
                                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                                    )
                                }
                            }
                            val media = remember(message.payload) {
                                hasPreviewAttachment(message)
                            }
                            if (!selecting && media && readMedia != null) {
                                MessageAction(
                                    text = "查看图片 / 语音",
                                    icon = PyIcons.image,
                                    enabled = mediaLease != 0L,
                                    onClick = {
                                        if (mediaLease != 0L) { fileID = null; previewID = message.id }
                                    },
                                )
                            }
                            if (!selecting && hasFileAttachment(message) && readFile != null) {
                                MessageAction(
                                    text = "下载文件",
                                    icon = PyIcons.download,
                                    enabled = mediaLease != 0L,
                                    onClick = {
                                        if (mediaLease != 0L) { previewID = null; fileID = message.id }
                                    },
                                )
                            }
                        }
                    }
                }
                item(key = "history-control") {
                    Column(
                        Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        if (hasOlder) {
                            LoadOlderButton(
                                onClick = {
                                    // 手动重试同时解除自动加载的失败锁定。
                                    autoFailed = false
                                    onLoadOlder()
                                },
                            )
                        }
                        if (messages.isEmpty()) {
                            // PyEmptyState 自带 pagePadding 与上下 32dp，外层不再加留白。
                            PyEmptyState(
                                icon = PyIcons.messages,
                                title = if (hasOlder) "暂无消息，可尝试加载历史记录。" else "暂无消息。",
                            )
                        }
                    }
                }
            }
            if (!nearLatest && messages.isNotEmpty() && !selecting) {
                ReturnToLatestButton(
                    onClick = { scope.launch { listState.animateScrollToItem(0) } },
                    modifier = Modifier.align(Alignment.BottomEnd).padding(end = 14.dp, bottom = 6.dp),
                )
            }
        }
        PyRowDivider()
        Column(Modifier.fillMaxWidth().background(colors.cardBackground)) {
            notice?.let { text ->
                ActionNotice(text)
                PyRowDivider()
            }
            pendingQuote?.let { quote ->
                PendingQuoteBar(
                    target = quote,
                    threadTitle = threadTitle,
                    // 多选态下点击气泡是选中/取消选中，引用条不抢定位（与长按菜单同一约束）。
                    onJump = { if (!selecting) quotedJumpID = quote.messageID },
                    onCancel = { pendingQuote = null },
                )
                PyRowDivider()
            }
            ChatComposer(
                draft = draft,
                onDraftChange = submitDraftChange,
                canSend = canSend,
                sending = sending,
                onSend = {
                    if (canSend && !sending && draft.isNotBlank()) {
                        val quote = pendingQuote
                        val sendQuote = actionHost?.sendQuote
                        var sent = true
                        when {
                            quote != null && sendQuote != null -> {
                                // 引用发送必须走宿主的出站队列（幂等键 + 持久化），不在 UI 层直连。
                                sendQuote(draft, quote)
                                typing.onMessageSent(true)
                                pendingQuote = null
                                submitDraftChange("")
                                notice = "引用已加入发送队列"
                            }
                            quote != null -> {
                                // 协议支持引用（send_text 的 quote 字段），但宿主还没接出站通道：
                                // 宁可拦住也不把引用悄悄丢掉，待发引用条与草稿都保留。
                                notice = "引用发送尚未接入宿主通道，消息未发送"
                                sent = false
                            }
                            else -> {
                                onSend(draft)
                                typing.onMessageSent(true)
                            }
                        }
                        if (sent) scope.launch { listState.scrollToItem(0) }
                    }
                },
            )
        }
    }

    val sheetRow = sheetRowID?.let { id -> messages.firstOrNull { it.id == id } }
    if (sheetRow != null) {
        val nowSeconds = remember(sheetRow.id) { System.currentTimeMillis() / 1_000 }
        MessageActionSheet(
            summary = sheetSummary(sheetRow, threadTitle),
            items = buildActionSheetItems(
                row = sheetRow,
                threadID = threadId,
                nowSeconds = nowSeconds,
                host = actionHost,
                mediaLease = mediaLease,
                canReadMedia = readMedia != null,
                canReadFile = readFile != null,
                callbacks = ActionSheetCallbacks(
                    onCopy = {
                        if (MessageActionRules.canCopy(sheetRow).enabled) {
                            clipboard.setText(AnnotatedString(sheetRow.body))
                            notice = "已复制"
                        }
                        sheetRowID = null
                    },
                    onForward = {
                        forwardRows(listOf(sheetRow))
                        sheetRowID = null
                    },
                    onReply = {
                        pendingQuote = quoteTargetOf(sheetRow, threadId, actionHost?.account)
                        quotedJumpID = null
                        sheetRowID = null
                    },
                    onFavorite = {
                        actionHost?.let { host ->
                            scope.launch {
                                notice = runFavorite(host, threadId, sheetRow).notice("收藏")
                            }
                        }
                        sheetRowID = null
                    },
                    onRecall = {
                        actionHost?.let { host ->
                            scope.launch {
                                notice = runRecall(host, threadId, sheetRow).notice("撤回")
                            }
                        }
                        sheetRowID = null
                    },
                    onOpenMedia = {
                        if (mediaLease != 0L) { fileID = null; previewID = sheetRow.id }
                        sheetRowID = null
                    },
                    onOpenFile = {
                        if (mediaLease != 0L) { previewID = null; fileID = sheetRow.id }
                        sheetRowID = null
                    },
                    onSelect = {
                        selection = selection.toggle(threadId, sheetRow.id)
                        sheetRowID = null
                    },
                ),
            ),
            onDismiss = { sheetRowID = null },
        )
    }
}

private const val NOTICE_MILLIS = 2_500L

/** 自动加载的结算等待：宿主从本地库读一页远快于这个时间，避免把「还没回来」误判为失败。 */
private const val AUTO_LOAD_SETTLE_MILLIS = 800L

private class ActionSheetCallbacks(
    val onCopy: () -> Unit,
    val onForward: () -> Unit,
    val onReply: () -> Unit,
    val onFavorite: () -> Unit,
    val onRecall: () -> Unit,
    val onOpenMedia: () -> Unit,
    val onOpenFile: () -> Unit,
    val onSelect: () -> Unit,
)

/** 菜单摘要：发送者 + 单行内容预览。 */
private fun sheetSummary(row: ChatRow, threadTitle: String): String {
    val who = if (row.outgoing) "我" else threadTitle
    if (MessageActionRules.isRecalled(row)) return "$who · 已撤回的消息"
    return "$who：${quoteSummary(row.body, 40)}"
}

/**
 * 组装长按菜单：顺序对齐网页端 message-actions.tsx（复制/转发/回复/收藏/撤回/更多），
 * 每一项的可用性都由 [MessageActionRules] 判定，缺少宿主通道时置灰并写明原因。
 */
private fun buildActionSheetItems(
    row: ChatRow,
    threadID: String,
    nowSeconds: Long,
    host: ChatActionHost?,
    mediaLease: Long,
    canReadMedia: Boolean,
    canReadFile: Boolean,
    callbacks: ActionSheetCallbacks,
): List<MessageActionMenuItem> {
    fun item(
        label: String,
        availability: ActionAvailability,
        icon: ImageVector? = null,
        onClick: () -> Unit,
    ) = MessageActionMenuItem(label = label, availability = availability, icon = icon, onClick = onClick)

    val copy = MessageActionRules.canCopy(row)
    val forward = MessageActionRules.canForward(row, threadID, host?.account, host?.forwardEligible).let { rule ->
        if (rule.enabled && host?.canForward != true) {
            ActionAvailability.unavailable("未接入转发目标选择，暂时无法转发")
        } else rule
    }
    val reply = MessageActionRules.canReply(row, threadID, host?.account).let { rule ->
        // 引用回复的可用性只看协议/消息本身：待发引用条与本地状态始终可用；
        // 宿主没接 sendQuote 时由发送处的守卫拦截并提示，不在这里置灰。
        rule
    }
    val favorite = MessageActionRules.canFavorite(row, threadID).let { rule ->
        if (rule.enabled && host == null) ActionAvailability.unavailable("未接入收藏通道，暂时无法收藏") else rule
    }
    val recall = MessageActionRules.canRecall(row, nowSeconds).let { rule ->
        if (rule.enabled && host == null) ActionAvailability.unavailable("未接入撤回通道，暂时无法撤回") else rule
    }
    val select = MessageActionRules.canSelect(row)

    val items = mutableListOf<MessageActionMenuItem>()
    items += item("复制", copy, onClick = callbacks.onCopy)
    items += item("转发", forward, onClick = callbacks.onForward)
    items += item("引用回复", reply, onClick = callbacks.onReply)
    items += item("收藏", favorite, onClick = callbacks.onFavorite)
    if (row.outgoing) items += item("撤回", recall, onClick = callbacks.onRecall)
    if (hasPreviewAttachment(row)) {
        val availability = when {
            !canReadMedia -> ActionAvailability.unavailable("当前版本不支持查看媒体")
            mediaLease == 0L -> ActionAvailability.unavailable("媒体会话未就绪")
            else -> MessageActionRules.canDownload(row)
        }
        items += item("查看图片 / 语音", availability, icon = PyIcons.image, onClick = callbacks.onOpenMedia)
    }
    if (hasFileAttachment(row)) {
        val availability = when {
            !canReadFile -> ActionAvailability.unavailable("当前版本不支持下载文件")
            mediaLease == 0L -> ActionAvailability.unavailable("媒体会话未就绪")
            else -> MessageActionRules.canDownload(row)
        }
        items += item("下载文件", availability, icon = PyIcons.download, onClick = callbacks.onOpenFile)
    }
    items += item("多选", select, onClick = callbacks.onSelect)
    return items
}

/** 撤回：读取出站队列落盘的 operation / client_id，交给宿主的 featureCall 通道。 */
private suspend fun runRecall(host: ChatActionHost, threadID: String, row: ChatRow): ChatSendOutcome {
    val tokens = recallTokens(row) ?: return ChatSendOutcome.NotSubmitted
    return runCatching {
        ChatRequests.recallOutcome(
            host.call(ChatRequests.recall(host.account, threadID, tokens, row.timestamp)),
        )
    }.getOrDefault(ChatSendOutcome.Unknown)
}

/** 收藏：按 [favoriteDecision] 的分类构造对应的 cloud_favorite_write 命令。 */
private suspend fun runFavorite(host: ChatActionHost, threadID: String, row: ChatRow): ChatSendOutcome {
    val kind = favoriteDecision(row, threadID).kind ?: return ChatSendOutcome.NotSubmitted
    val operation = ChatRequests.newFavoriteOperation()
    val request = when (kind) {
        FavoriteKind.Text -> ChatRequests.saveFavoriteText(operation, row.body)
        FavoriteKind.Link -> {
            val link = row.payloadObject().optJSONObject("attachedLink") ?: return ChatSendOutcome.NotSubmitted
            val title = jsonString(link, "title") ?: return ChatSendOutcome.NotSubmitted
            val url = jsonString(link, "url") ?: return ChatSendOutcome.NotSubmitted
            ChatRequests.saveFavoriteLink(operation, title, url)
        }
        FavoriteKind.Location ->
            ChatRequests.saveFavoriteLocation(operation, row, threadID, host.account) ?: return ChatSendOutcome.NotSubmitted
        FavoriteKind.Image, FavoriteKind.Video ->
            ChatRequests.saveFavoriteChatMedia(operation, row, threadID, host.account, kind)
                ?: return ChatSendOutcome.NotSubmitted
    }
    return runCatching {
        ChatRequests.favoriteOutcome(host.call(request))
    }.getOrDefault(ChatSendOutcome.Unknown)
}

/** 在 Compose 主线程上排定正在输入的空闲停止定时器，避免后台 Timer 线程直接触碰宿主状态。 */
private fun scheduleTypingOnMain(delayMs: Long, task: () -> Unit): Cancellable {
    val handler = android.os.Handler(android.os.Looper.getMainLooper())
    val runnable = Runnable { task() }
    handler.postDelayed(runnable, delayMs)
    return Cancellable { handler.removeCallbacks(runnable) }
}

private fun favoriteSummary(outcomes: List<ChatSendOutcome>): String {
    val accepted = outcomes.count { it == ChatSendOutcome.Accepted }
    val uncertain = outcomes.count { it == ChatSendOutcome.NeedsReview || it == ChatSendOutcome.Unknown }
    return when {
        outcomes.isEmpty() -> "没有可收藏的消息"
        uncertain > 0 -> "收藏：$accepted 条已受理，$uncertain 条结果待确认，请先核对，不要重试"
        accepted == outcomes.size -> "已收藏 $accepted 条消息"
        else -> "收藏：$accepted 条已受理，${outcomes.size - accepted} 条未成功"
    }
}

/**
 * iOS 气泡：圆角 17、内边距 14 / 10、最大宽度 = 行宽 × 0.82，时间戳在气泡下方。
 *
 * 长按由气泡自身的手势承载（多选态下只响应点选），选中态用 accent 描边 + 勾标，
 * 不改气泡几何，因此进入多选时文字不会重排。
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun MessageBubble(
    message: ChatRow,
    selected: Boolean = false,
    onClick: (() -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
) {
    val colors = PyTheme.colors
    val bubbleColor = if (message.outgoing) colors.outgoingBubble else colors.incomingBubble
    val ink = if (message.outgoing) colors.onOutgoingBubble else colors.onIncomingBubble
    val shape = RoundedCornerShape(PyDim.bubbleCorner)
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val bubbleWidth = maxWidth * PyDim.bubbleMaxWidth
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = if (message.outgoing) Alignment.End else Alignment.Start,
        ) {
            Box(
                modifier = Modifier
                    .widthIn(max = bubbleWidth)
                    .clip(shape)
                    .background(bubbleColor)
                    .border(
                        width = if (selected) 1.5.dp else 1.dp,
                        color = if (selected) colors.accent else colors.primaryText.copy(alpha = 0.07f),
                        shape = shape,
                    )
                    .then(
                        if (onClick != null || onLongClick != null) {
                            Modifier.combinedClickable(
                                onClick = { onClick?.invoke() },
                                onLongClick = onLongClick,
                            )
                        } else {
                            Modifier
                        },
                    )
                    .padding(
                        horizontal = PyDim.bubblePaddingHorizontal,
                        vertical = PyDim.bubblePaddingVertical,
                    ),
            ) {
                MessageContent(message, ink = ink)
            }
            val timestamp = remember(message.timestamp) { formatMessageTime(message.timestamp) }
            val status = message.delivery?.takeIf { message.outgoing && it.isNotBlank() }?.let(::deliveryLabel)
            val caption = listOfNotNull(timestamp.takeIf { it.isNotEmpty() }, status).joinToString(" · ")
            if (caption.isNotEmpty() || selected) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                ) {
                    if (selected) {
                        Icon(
                            imageVector = PyIcons.check,
                            contentDescription = "已选中",
                            tint = colors.accent,
                            modifier = Modifier.size(12.dp),
                        )
                    }
                    if (caption.isNotEmpty()) {
                        Text(
                            text = caption,
                            style = PyTheme.type.caption2.copy(fontFeatureSettings = "tnum"),
                            color = colors.secondaryText,
                        )
                    }
                }
            }
        }
    }
}

/** 居中日期分隔：caption Medium + secondaryText，10% 胶囊底，无描边（iOS 723-729）。 */
@Composable
private fun DaySeparator(timestamp: Long) {
    val colors = PyTheme.colors
    val label = remember(timestamp) { formatDayHeader(timestamp) }
    if (label.isEmpty()) return
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Text(
            text = label,
            style = PyTheme.type.caption.copy(fontWeight = FontWeight.Medium),
            color = colors.secondaryText,
            modifier = Modifier
                .clip(RoundedCornerShape(percent = 50))
                .background(colors.secondaryText.copy(alpha = 0.10f))
                .padding(horizontal = 10.dp, vertical = 4.dp),
        )
    }
}

/** 气泡下方的次级操作：accent 文字 + 可选图标，点击区不小于 44dp。 */
@Composable
private fun MessageAction(
    text: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    icon: ImageVector? = null,
) {
    val colors = PyTheme.colors
    val tint = if (enabled) colors.accent else colors.tertiaryText
    Row(
        modifier = Modifier
            .heightIn(min = PyDim.minTouch)
            .clip(RoundedCornerShape(percent = 50))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (icon != null) {
            Icon(imageVector = icon, contentDescription = null, tint = tint, modifier = Modifier.size(15.dp))
        }
        Text(text = text, style = PyTheme.type.footnote, color = tint)
    }
}

/** 「加载更早的消息」：iOS bordered capsule（footnote + accent 描边）。 */
@Composable
private fun LoadOlderButton(onClick: () -> Unit) {
    val colors = PyTheme.colors
    val shape = RoundedCornerShape(percent = 50)
    Box(
        modifier = Modifier
            .heightIn(min = PyDim.minTouch)
            .clip(shape)
            .border(1.dp, colors.accent, shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text = "加载更早的消息", style = PyTheme.type.footnote, color = colors.accent)
    }
}

/** 「回到最新」浮标：胶囊、footnote 半粗、teal 前景（iOS ReturnToLatestOverlay）。 */
@Composable
private fun ReturnToLatestButton(onClick: () -> Unit, modifier: Modifier = Modifier) {
    val colors = PyTheme.colors
    val shape = RoundedCornerShape(percent = 50)
    Box(
        modifier = modifier
            .heightIn(min = PyDim.minTouch)
            .clip(shape)
            .background(colors.cardBackground)
            .border(0.5.dp, colors.separator, shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 13.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = "回到最新 ↓",
            style = PyTheme.type.footnote.copy(fontWeight = FontWeight.SemiBold),
            color = colors.tintTeal,
        )
    }
}

/** 胶囊输入器：草稿、禁用、发送中与发送按钮的行为与改造前一致。 */
@Composable
private fun ChatComposer(
    draft: String,
    onDraftChange: (String) -> Unit,
    canSend: Boolean,
    sending: Boolean,
    onSend: () -> Unit,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    Column(Modifier.fillMaxWidth().background(colors.cardBackground)) {
        if (!canSend) {
            Text(
                text = "当前无法发送，未发送的草稿会保留。",
                style = type.footnote,
                color = colors.secondaryText,
                modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 4.dp),
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.Bottom,
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = PyDim.minTouch)
                    .clip(RoundedCornerShape(PyDim.composerCorner))
                    .background(colors.groupedBackground)
                    .padding(horizontal = PyDim.bubblePaddingHorizontal, vertical = 10.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                BasicTextField(
                    value = draft,
                    onValueChange = onDraftChange,
                    modifier = Modifier.fillMaxWidth(),
                    enabled = canSend,
                    textStyle = type.body.copy(color = if (canSend) colors.primaryText else colors.secondaryText),
                    minLines = 1,
                    maxLines = 5,
                    singleLine = false,
                    // Enter inserts a newline; sending is always an explicit button click.
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Default),
                    cursorBrush = SolidColor(colors.accent),
                    decorationBox = { innerTextField ->
                        Box(Modifier.fillMaxWidth()) {
                            if (draft.isEmpty()) {
                                Text(
                                    text = "输入消息",
                                    style = type.body,
                                    color = colors.secondaryText,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            innerTextField()
                        }
                    },
                )
            }
            SendButton(
                sending = sending,
                enabled = canSend && !sending && draft.isNotBlank(),
                onClick = onSend,
            )
        }
    }
}

/** 发送按钮：accent 胶囊；禁用态沿用 PyPrimaryButton 的 35% 底 / 70% 字。 */
@Composable
private fun SendButton(sending: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val colors = PyTheme.colors
    val content = colors.accentContentColor()
    val container = if (enabled) colors.accent else colors.accent.copy(alpha = 0.35f)
    val ink = if (enabled) content else content.copy(alpha = 0.70f)
    Box(
        modifier = Modifier
            .heightIn(min = PyDim.minTouch)
            .clip(RoundedCornerShape(PyDim.composerCorner))
            .background(container)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (sending) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp,
                    color = ink,
                )
            }
            Text(
                text = if (sending) "发送中" else "发送",
                style = PyTheme.type.headline,
                color = ink,
            )
        }
    }
}

private fun deliveryLabel(delivery: String): String = when (delivery) {
    "queued" -> "排队"
    "submitting" -> "提交中"
    "accepted" -> "已受理"
    "rejected" -> "已拒绝"
    "not_submitted" -> "未提交"
    "needs_review" -> "结果待确认"
    else -> "状态待确认"
}

private fun formatMessageTime(timestamp: Long): String {
    if (timestamp <= 0) return ""
    // iOS ConversationTimestamp：yyyy-MM-dd HH:mm:ss + en_US_POSIX（公历），数字用等宽。
    return SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(normalizeMillis(timestamp)))
}

/** iOS `setLocalizedDateFormatFromTemplate("MMMdEEEE")` 的安卓等价写法，不写死语言。 */
private fun formatDayHeader(timestamp: Long): String {
    if (timestamp <= 0) return ""
    val pattern = DateFormat.getBestDateTimePattern(Locale.getDefault(), "MMMdEEEE")
    return SimpleDateFormat(pattern, Locale.getDefault()).format(Date(normalizeMillis(timestamp)))
}

/** 最旧一条必显示；其余在与「更早一条」不在同一本地自然日时显示（iOS 3442）。 */
private fun needsDaySeparator(olderTimestamp: Long?, timestamp: Long): Boolean {
    if (olderTimestamp == null) return true
    return dayKey(olderTimestamp) != dayKey(timestamp)
}

private fun dayKey(timestamp: Long): Long {
    val calendar = Calendar.getInstance()
    calendar.timeInMillis = normalizeMillis(timestamp)
    return calendar.get(Calendar.YEAR) * 1_000L + calendar.get(Calendar.DAY_OF_YEAR)
}

/** Rows may carry seconds or milliseconds; the threshold matches the previous formatting. */
private fun normalizeMillis(timestamp: Long): Long =
    if (timestamp < 10_000_000_000L) timestamp * 1_000 else timestamp