package dev.agentwechat.litetalk.chat

import android.graphics.Bitmap
import android.net.Uri
import android.text.format.DateFormat
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.roundToInt
import dev.agentwechat.litetalk.contacts.GroupManagementDialog
import dev.agentwechat.litetalk.native.MediaReader
import dev.agentwechat.litetalk.favorites.local.ChatRecordFavoriteDialog
import dev.agentwechat.litetalk.native.MessageFileReader
import dev.agentwechat.litetalk.pyui.PyAvatar
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyEmptyState
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PyTheme
import dev.agentwechat.litetalk.pyui.accentContentColor
import dev.agentwechat.litetalk.pyui.tokenWhite
import dev.agentwechat.litetalk.payments.PaymentCards
import dev.agentwechat.litetalk.payments.PaymentCaller
import dev.agentwechat.litetalk.payments.PaymentDetailDialog
import dev.agentwechat.litetalk.payments.PaymentHost
import dev.agentwechat.litetalk.payments.PaymentJournal
import dev.agentwechat.litetalk.web.WebLinks
import dev.agentwechat.litetalk.workspace.conversationPeerFamily
import dev.agentwechat.litetalk.stickers.StickerHost
import dev.agentwechat.litetalk.stickers.StickerLibraryJournal
import dev.agentwechat.litetalk.stickers.StickerPanel
import dev.agentwechat.litetalk.channels.ChannelsPlayback
import dev.agentwechat.litetalk.channels.ChannelsPlaybackPanel
import dev.agentwechat.litetalk.channels.ChannelsPlaybackTransport
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.composer.AttachmentComposer
import dev.agentwechat.litetalk.composer.ComposerBatchResult
import dev.agentwechat.litetalk.composer.ComposerBatchStop
import dev.agentwechat.litetalk.composer.ComposerMediaQuote
import dev.agentwechat.litetalk.composer.ComposerPlanResult
import dev.agentwechat.litetalk.composer.ComposerSendPlan
import dev.agentwechat.litetalk.composer.ComposerSendPlanner
import dev.agentwechat.litetalk.composer.rememberComposerDraftState
import dev.agentwechat.litetalk.native.XmNative
import dev.agentwechat.litetalk.mentions.MemberPicker
import dev.agentwechat.litetalk.mentions.MentionChips
import dev.agentwechat.litetalk.mentions.MentionRoster
import dev.agentwechat.litetalk.mentions.MentionRules
import dev.agentwechat.litetalk.mentions.loadMentionCandidates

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
    senderNames: Map<String, String> = emptyMap(),
    mediaSending: Boolean = false,
    onSendPictures: ((List<Uri>) -> Unit)? = null,
    onSendVideo: ((Uri) -> Unit)? = null,
    onSendFile: ((Uri) -> Unit)? = null,
    onSendVoice: ((ByteArray) -> Unit)? = null,
    /** 直聊会话顶栏的「私密模式」入口；宿主注入后才显示。 */
    onPrivateMode: (() -> Unit)? = null,
    stickerHost: StickerHost? = null,
    stickerJournal: StickerLibraryJournal? = null,
    onStartCall: ((video: Boolean) -> Unit)? = null,
    /** 支付卡片详情的宿主与「只拆一次」台账；两者都注入后，红包/转账/群收款行才可点开。 */
    paymentHost: PaymentHost? = null,
    paymentJournal: PaymentJournal? = null,
    onOpenLink: ((url: String, title: String?) -> Unit)? = null,
    /** 加号菜单的「发送位置」；宿主注入后才显示。 */
    onSendLocation: (() -> Unit)? = null,
    /** 加号菜单的「共享实时位置」；宿主注入后才显示。 */
    onShareLiveLocation: (() -> Unit)? = null,
    /** 多附件草稿的发送通道（由 InboxController.sendComposerPlan 提供）；缺省时不显示附件草稿区。 */
    onSendComposerPlan: (suspend (ComposerSendPlan) -> ComposerBatchResult)? = null,
    /** 群聊 @ 提及发送通道（MentionRules.planSend 生成的正文 + 成员 ID 列表 + @所有人）。 */
    onSendMentions: ((String, List<String>, Boolean) -> Unit)? = null,
    /** 视频号视频播放通道（ChannelsPlaybackTransport）；缺省时视频号卡片不显示播放入口。 */
    channelsTransport: ChannelsPlaybackTransport? = null,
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
    val composerState = rememberComposerDraftState(account = actionHost?.account.orEmpty(), threadId = threadId)
    var mentionRoster by remember(threadId) { mutableStateOf<MentionRoster?>(null) }
    var mentionChosen by remember(threadId) { mutableStateOf<List<String>>(emptyList()) }
    var mentionEveryone by remember(threadId) { mutableStateOf(false) }
    var mentionPickerOpen by remember(threadId) { mutableStateOf(false) }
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
    var chatRecordDialogOpen by remember(threadId) { mutableStateOf(false) }
    val selecting = selection != null
    // 待发引用（网页端 PendingQuote）：发送成功后清空，取消时丢弃。
    var pendingQuote by remember(threadId) { mutableStateOf<QuoteTarget?>(null) }
    val composerFocus = remember(threadId) { FocusRequester() }
    LaunchedEffect(pendingQuote) {
        if (pendingQuote != null) {
            runCatching { composerFocus.requestFocus() }
        }
    }
    // 长按菜单当前指向的消息；菜单随会话切换自动关闭。
    var sheetRowID by remember(threadId) { mutableStateOf<String?>(null) }
    // 引用条跳转用的定位目标；与外部 targetMessageId 共用同一套定位逻辑。
    var quotedJumpID by remember(threadId) { mutableStateOf<String?>(null) }
    val locateID = quotedJumpID ?: targetMessageId
    // 跳转定位后的短暂脉冲高亮（1.5s 后自动消退）。
    var highlightedID by remember(threadId) { mutableStateOf<String?>(null) }
    // 不在底部时累计新到的消息条数，供「↓ N 条新消息」浮标展示。
    var unseenNewCount by remember(threadId) { mutableIntStateOf(0) }
    var lastSeenCount by remember(threadId) { mutableIntStateOf(messages.size) }
    // 即时反馈（复制/撤回/收藏结果），2.5s 后自动消失；不确定态保留到下一次操作。
    var notice by remember(threadId) { mutableStateOf<String?>(null) }
    val persistentNotice = notice?.let { it.contains("待确认") || it.contains("结果未知") } == true
    // 拍一拍无表单，直接发送；其余新增动作各自拥有独立的表单窗口。
    var groupNoteRowID by remember(threadId) { mutableStateOf<String?>(null) }
    var contactCardOpen by remember(threadId) { mutableStateOf(false) }
    var shareLinkOpen by remember(threadId) { mutableStateOf(false) }
    var musicCardOpen by remember(threadId) { mutableStateOf(false) }
    var groupManagementOpen by remember(threadId) { mutableStateOf(false) }
    var privateModeConfirm by remember(threadId) { mutableStateOf(false) }
    var stickerOpen by remember(threadId) { mutableStateOf(false) }
    var channelSource by remember(threadId) { mutableStateOf<ChannelsPlayback.Source?>(null) }
    var paymentRowID by remember(threadId) { mutableStateOf<String?>(null) }
    LaunchedEffect(notice) {
        val text = notice ?: return@LaunchedEffect
        if (text.contains("待确认") || text.contains("结果未知")) return@LaunchedEffect
        delay(NOTICE_MILLIS)
        notice = null
    }

    // —— 出站媒体入口：四类附件 + 语音录制，全部经宿主注入；缺省 null 时入口不出现，
    // 未接线的调用方行为保持不变（与 actionHost 的注入规则一致）。
    val voiceCapture = remember(threadId) { VoiceCapture() }
    var recording by remember(threadId) { mutableStateOf(false) }
    var recordingSeconds by remember(threadId) { mutableIntStateOf(0) }
    DisposableEffect(threadId) {
        // 离开会话或组件销毁时必须释放 AudioRecord：系统只给一条录音通道。
        onDispose { voiceCapture.cancel() }
    }
    val startVoice: () -> Unit = {
        val failure = voiceCapture.start()
        if (failure != null) {
            notice = failure
        } else {
            recording = true
            recordingSeconds = 0
        }
    }
    val finishVoice: (Boolean) -> Unit = { send ->
        val pcm = if (send) voiceCapture.stop() else voiceCapture.cancel()
        recording = false
        recordingSeconds = 0
        if (send && onSendVoice != null) {
            // 空采集本地直接拒绝；时长与长度校验在控制器侧（voiceBytesReason）。
            if (pcm.isEmpty()) notice = tr("录音太短，未发送。") else onSendVoice(pcm)
        }
    }
    val voicePermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) startVoice() else notice = tr("需要麦克风权限才能发送语音。")
    }
    val picturePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(9),
    ) { uris -> if (uris.isNotEmpty()) onSendPictures?.invoke(uris) }
    val videoPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia(),
    ) { uri -> uri?.let { onSendVideo?.invoke(it) } }
    val filePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri -> uri?.let { onSendFile?.invoke(it) } }
    // 到 60 秒上限自动收音并发送：继续录只会超限被拒，徒增一次失败提示。
    LaunchedEffect(recording) {
        while (recording) {
            delay(1_000)
            recordingSeconds += 1
            if (recordingSeconds >= MediaSendRequests.MAX_VOICE_MS / 1000) {
                finishVoice(true)
                break
            }
        }
    }
    LaunchedEffect(nearLatest) {
        if (nearLatest) unseenNewCount = 0
    }
    LaunchedEffect(threadId, messages.size, latestId) {
        val delta = messages.size - lastSeenCount
        lastSeenCount = messages.size
        if (delta > 0 && !nearLatest && !selecting && locateID == null) {
            unseenNewCount += delta
        }
        // 多选态下不做自动定位，避免把用户正在挑选的时间线拽走。
        if (latestId != null && nearLatest && !selecting && locateID == null) listState.scrollToItem(0)
    }
    LaunchedEffect(threadId, locateID, reversedMessages.any { it.id == locateID }) {
        val target = locateID ?: return@LaunchedEffect
        val index = reversedMessages.indexOfFirst { it.id == target }
        if (index >= 0) {
            listState.scrollToItem(index)
            highlightedID = target
            // 引用条的跳转是一次性定位：滚完就释放，恢复「回到最新」的自动跟随。
            if (quotedJumpID != null) quotedJumpID = null
            delay(HIGHLIGHT_MILLIS)
            if (highlightedID == target) highlightedID = null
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
    val isGroupThread = remember(threadId) { conversationPeerFamily(threadId) == 2 }
    val selectableIds = remember(messages) {
        messages.filter { MessageActionRules.canSelect(it).enabled }.map { it.id }
    }
    val allSelected = selectableIds.isNotEmpty() && selectableIds.all { selection?.contains(it) == true }
    val selectedRows = selection.rows(messages)
    val selectionCanForward = actionHost != null && selectedRows.isNotEmpty() &&
        selectedRows.all {
            MessageActionRules.canForward(it, threadId, actionHost.account, actionHost.forwardEligible).enabled
        }
    // 多选收藏走本机聊天记录快照（任意可选消息都可收藏，不再逐条要求云收藏能力）。
    val selectionCanFavorite = selectedRows.isNotEmpty() && actionHost != null
    val copyableSelected = selectedRows.filter { MessageActionRules.canCopy(it).enabled }
    val selectionCanCopy = copyableSelected.isNotEmpty()
    val haptic = LocalHapticFeedback.current
    val canSwipeQuote = actionHost?.sendQuote != null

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
                notice = tr("所选消息包含暂不支持转发的内容")
                return@launch
            }
            val outcome = runCatching { ChatRequests.forwardOutcome(host.call(plan.single())) }
                .getOrDefault(ChatSendOutcome.Unknown)
            notice = outcome.notice(if (rows.size == 1) tr("转发") else tr("合并转发"))
        }
    }

    // 表情面板独占整页；宿主未注入时入口与面板都不存在。
    val sticker = stickerHost
    val journal = stickerJournal
    if (stickerOpen && sticker != null && journal != null) {
        StickerPanel(
            host = sticker,
            journal = journal,
            onClose = { stickerOpen = false },
            modifier = modifier,
        )
        return
    }

    // 视频号视频播放器独占整页；从视频号卡片的播放入口打开，离开即删除暂存文件。
    val channel = channelSource
    val channels = channelsTransport
    if (channel != null && channels != null) {
        ChannelsPlaybackPanel(
            title = tr("视频号视频"),
            source = channel,
            transport = channels,
            onBack = { channelSource = null },
            modifier = modifier,
        )
        return
    }

    Column(modifier.fillMaxSize().background(colors.chatCanvas).imePadding()) {
        // PyInlineTopBar 自带左右 4dp 与 44dp 返回点击区；多选操作栏移到底部替代输入框。
        if (selecting) {
            PyInlineTopBar(
                title = tr("已选择 {0} 条", selection?.count ?: 0),
                onBack = { selection = null },
                actions = {
                    if (selectableIds.isNotEmpty()) {
                        Box(
                            modifier = Modifier
                                .heightIn(min = PyDim.minTouch)
                                .clip(RoundedCornerShape(percent = 50))
                                .clickable {
                                    selection = if (allSelected) {
                                        null
                                    } else {
                                        MessageSelection(threadId, selectableIds.take(MAX_SELECTED_MESSAGES))
                                    }
                                }
                                .padding(horizontal = 12.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = if (allSelected) tr("清空") else tr("全选"),
                                style = PyTheme.type.subheadline,
                                color = colors.accent,
                            )
                        }
                    }
                },
            )
        } else {
            PyInlineTopBar(
                title = threadTitle,
                subtitle = if (isGroupThread) tr("群聊") else null,
                onBack = onBack,
                onTitleClick = {
                    if (messages.isNotEmpty()) {
                        scope.launch { listState.animateScrollToItem(0) }
                    }
                },
                actions = {
                    if (isGroupThread && actionHost != null) {
                        Box(
                            modifier = Modifier
                                .heightIn(min = PyDim.minTouch)
                                .clip(RoundedCornerShape(percent = 50))
                                .clickable { groupManagementOpen = true }
                                .padding(horizontal = 12.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = tr("群管理"),
                                style = PyTheme.type.subheadline,
                                color = colors.accent,
                            )
                        }
                    }
                    if (!isGroupThread && onPrivateMode != null) {
                        Box(
                            modifier = Modifier
                                .heightIn(min = PyDim.minTouch)
                                .clip(RoundedCornerShape(percent = 50))
                                .clickable { privateModeConfirm = true }
                                .padding(horizontal = 12.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = tr("私密模式"),
                                style = PyTheme.type.subheadline,
                                color = colors.accent,
                            )
                        }
                    }
                },
            )
        }
        PyRowDivider()
        Box(Modifier.weight(1f).fillMaxWidth()) {
            LazyColumn(
                state = listState,
                reverseLayout = true,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = PyDim.pagePadding, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(0.dp),
            ) {
                itemsIndexed(reversedMessages, key = { _, item -> "message:${item.id}" }) { index, message ->
                    val selected = selection?.contains(message.id) == true
                    val selectable = MessageActionRules.canSelect(message).enabled
                    val noticeRow = remember(message.body, message.payload) { isCenteredNotice(message) }
                    val isMedia = remember(message.payload) { hasPreviewAttachment(message) }
                    val isFile = remember(message.payload) { hasFileAttachment(message) }
                    val paymentTarget = remember(message.payload) { PaymentCards.target(message.payload) }
                    val webLink = remember(message.payload) { WebLinks.of(message.payload) }
                    val canQuickQuote = !selecting && !noticeRow && canSwipeQuote &&
                        MessageActionRules.canReply(message, threadId, actionHost?.account).enabled
                    val highlighted = message.id == highlightedID || (highlightedID == null && message.id == locateID)
                    val older = reversedMessages.getOrNull(index + 1)
                    val newer = reversedMessages.getOrNull(index - 1)
                    val showDay = needsDaySeparator(older?.timestamp, message.timestamp)
                    val isClusterStart = showDay || noticeRow || !sameCluster(older, message)
                    val isClusterEnd = noticeRow || !sameCluster(message, newer)
                    val topGap = when {
                        showDay -> 0.dp
                        noticeRow -> 10.dp
                        isClusterStart -> 12.dp
                        else -> 3.dp
                    }
                    val quoteTargetID = remember(message.payload) { quoteTargetIdOf(message) }
                    val canJumpQuote = !selecting && quoteTargetID != null && messages.any { it.id == quoteTargetID }
                    val senderId = if (isGroupThread && !message.outgoing && !noticeRow) {
                        remember(message.payload) { messageSenderID(message) } ?: threadId
                    } else null
                    val senderLabel = senderId?.let { senderNames[it] ?: it }

                    Column(Modifier.fillMaxWidth()) {
                        if (showDay) {
                            DaySeparator(message.timestamp, Modifier.padding(top = 12.dp, bottom = 10.dp))
                        }
                        if (noticeRow) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = topGap),
                                contentAlignment = Alignment.Center,
                            ) {
                                SystemNoticePill(
                                    message = message,
                                    onLongClick = { if (!selecting) sheetRowID = message.id },
                                )
                            }
                        } else {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = topGap)
                                    .then(
                                        if (selecting && selectable) {
                                            Modifier.clickable {
                                                selection = selection.toggle(threadId, message.id)
                                            }
                                        } else {
                                            Modifier
                                        },
                                    )
                                    .then(
                                        if (highlighted) {
                                            Modifier
                                                .clip(RoundedCornerShape(PyDim.bubbleCorner))
                                                .background(colors.accent.copy(alpha = 0.14f))
                                                .padding(vertical = 4.dp)
                                        } else {
                                            Modifier
                                        },
                                    ),
                                verticalAlignment = Alignment.Top,
                            ) {
                                if (selecting) {
                                    SelectionCheckCircle(
                                        selected = selected,
                                        enabled = selectable,
                                        modifier = Modifier.padding(top = 10.dp, end = 10.dp),
                                    )
                                }
                                if (isGroupThread && !message.outgoing && senderId != null && senderLabel != null) {
                                    if (isClusterStart) {
                                        PyAvatar(
                                            id = senderId,
                                            label = senderLabel,
                                            size = 34.dp,
                                            room = if (threadId.endsWith("@chatroom")) threadId else null,
                                            modifier = Modifier.padding(end = 8.dp),
                                        )
                                    } else {
                                        Spacer(Modifier.width(42.dp))
                                    }
                                }
                                Column(
                                    modifier = Modifier.weight(1f),
                                    horizontalAlignment = if (message.outgoing) Alignment.End else Alignment.Start,
                                ) {
                                    if (isGroupThread && !message.outgoing && isClusterStart && senderLabel != null) {
                                        Text(
                                            text = senderLabel,
                                            style = PyTheme.type.caption,
                                            color = colors.secondaryText,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.padding(start = 2.dp, bottom = 3.dp),
                                        )
                                    }
                                    MessageBubble(
                                        message = message,
                                        selected = selected,
                                        isClusterStart = isClusterStart,
                                        isClusterEnd = isClusterEnd,
                                        mediaInteractive = (isMedia && readMedia != null && mediaLease != 0L) ||
                                            (isFile && readFile != null && mediaLease != 0L),
                                        onQuoteClick = if (canJumpQuote && quoteTargetID != null) {
                                            { quotedJumpID = quoteTargetID }
                                        } else null,
                                        onOpenForwardLink = if (!selecting && onOpenLink != null) {
                                            { url, title ->
                                                previewID = null
                                                fileID = null
                                                onOpenLink.invoke(url, title)
                                            }
                                        } else null,
                                        onOpenChannels = if (!selecting && channelsTransport != null) {
                                            { row ->
                                                val source = ChannelsPlayback.sourceForRow(
                                                    row.payload, threadId, MessageActionRules.serverID(row),
                                                )
                                                if (source != null) channelSource = source
                                                else notice = tr("视频号视频信息不完整，无法播放")
                                            }
                                        } else null,
                                        swipeToQuoteEnabled = canQuickQuote,
                                        onSwipeToQuote = {
                                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                            pendingQuote = quoteTargetOf(message, threadId, actionHost?.account)
                                            quotedJumpID = null
                                        },
                                        onClick = {
                                            when {
                                                selecting && selectable -> {
                                                    selection = selection.toggle(threadId, message.id)
                                                }
                                                !selecting && onOpenLink != null && webLink != null -> {
                                                    previewID = null
                                                    fileID = null
                                                    onOpenLink.invoke(webLink.url, webLink.title)
                                                }
                                                !selecting && isMedia && readMedia != null && mediaLease != 0L -> {
                                                    fileID = null
                                                    previewID = message.id
                                                }
                                                !selecting && isFile && readFile != null && mediaLease != 0L -> {
                                                    previewID = null
                                                    fileID = message.id
                                                }
                                                // 支付卡片（红包/转账/群收款）只读 Rust 投影，详情面板里再发起查询与操作。
                                                !selecting && paymentTarget != null && paymentHost != null &&
                                                    paymentJournal != null && actionHost != null -> {
                                                    previewID = null
                                                    fileID = null
                                                    paymentRowID = message.id
                                                }
                                            }
                                        },
                                        onLongClick = {
                                            // 多选态下不再弹长按菜单，避免与点选冲突。
                                            if (!selecting) sheetRowID = message.id
                                        },
                                    )
                                    // 多选态下隐藏异常重试提示，保持点选区域干净。
                                    if (!selecting && message.outgoing && message.id.startsWith("outbox:")) {
                                        if (message.delivery == "not_submitted" || message.delivery == "rejected") {
                                            MessageAction(text = tr("恢复为草稿"), onClick = { onRestoreDraft(message) })
                                        } else if (message.delivery == "needs_review") {
                                            Text(
                                                text = tr("发送结果待确认，请先核对聊天记录，不要重试。"),
                                                style = PyTheme.type.footnote,
                                                color = colors.secondaryText,
                                                modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                                            )
                                        }
                                    }
                                }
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
                                title = if (hasOlder) tr("暂无消息，可尝试加载历史记录。") else tr("暂无消息。"),
                            )
                        }
                    }
                }
            }
            if (!nearLatest && messages.isNotEmpty() && !selecting) {
                ReturnToLatestButton(
                    newCount = unseenNewCount,
                    onClick = {
                        unseenNewCount = 0
                        scope.launch { listState.animateScrollToItem(0) }
                    },
                    modifier = Modifier.align(Alignment.BottomEnd).padding(end = 14.dp, bottom = 6.dp),
                )
            }
            if (notice != null && !persistentNotice) {
                FloatingToast(
                    text = notice!!,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(horizontal = PyDim.pagePadding, vertical = 10.dp),
                )
            }
        }
        PyRowDivider()
        if (selecting) {
            SelectionBottomBar(
                canForward = selectionCanForward,
                canFavorite = selectionCanFavorite,
                canCopy = selectionCanCopy,
                copyCount = copyableSelected.size,
                onForward = { if (selectionCanForward) forwardRows(selectedRows) },
                onFavorite = {
                    if (selectionCanFavorite && selectedRows.isNotEmpty()) chatRecordDialogOpen = true
                },
                onCopy = {
                    val text = copyableSelected.map { it.body }
                    if (text.isNotEmpty()) {
                        clipboard.setText(AnnotatedString(text.joinToString("\n")))
                        notice = tr("已复制 {0} 条消息", text.size)
                        selection = null
                    }
                },
            )
        } else {
            Column(Modifier.fillMaxWidth().background(colors.cardBackground)) {
                if (persistentNotice && notice != null) {
                    ActionNotice(notice!!)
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
                if (recording) {
                    VoiceRecordingBar(
                        seconds = recordingSeconds,
                        maxSeconds = MediaSendRequests.MAX_VOICE_MS / 1000,
                        onCancel = { finishVoice(false) },
                        onSend = { finishVoice(true) },
                    )
                } else if (canSend && !mediaSending) {
                    // 四入口各自独立接线：宿主未注入哪项就少哪项，未注入全部则整行不出现。
                    AttachmentEntryRow(
                        onPicture = onSendPictures?.let {
                            { picturePicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
                        },
                        onVideo = onSendVideo?.let {
                            { videoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)) }
                        },
                        onFile = onSendFile?.let { { filePicker.launch(arrayOf("*/*")) } },
                        onVoice = onSendVoice?.let { { voicePermission.launch(android.Manifest.permission.RECORD_AUDIO) } },
                        onSticker = stickerHost?.let { { stickerOpen = true } },
                        onCall = onStartCall?.let { start -> { start(false) } },
                        onLocation = onSendLocation,
                        onLiveLocation = onShareLiveLocation,
                        onMention = if (isGroupThread && actionHost != null && onSendMentions != null) {
                            {
                                scope.launch {
                                    val loaded = loadMentionCandidates(actionHost.account, threadId, actionHost.call)
                                    loaded.onSuccess { roster ->
                                        mentionRoster = roster
                                        mentionPickerOpen = true
                                    }.onFailure {
                                        notice = it.message ?: tr("提及的成员已不在本群。")
                                    }
                                }
                            }
                        } else null,
                    )
                }
                if (onSendComposerPlan != null) {
                    AttachmentComposer(
                        state = composerState,
                        enabled = canSend && !sending && !mediaSending,
                        onPasteText = { text -> submitDraftChange(draft + text) },
                    )
                }
                if (isGroupThread && (mentionChosen.isNotEmpty() || mentionEveryone)) {
                    MentionChips(
                        chosen = mentionChosen,
                        everyone = mentionEveryone,
                        members = mentionRoster?.choices(actionHost?.account.orEmpty()).orEmpty(),
                        onRemove = { id -> mentionChosen = mentionChosen.filterNot { it == id } },
                        onRemoveEveryone = { mentionEveryone = false },
                        modifier = Modifier.padding(horizontal = 12.dp),
                    )
                }
                if (mentionPickerOpen && actionHost != null && mentionRoster != null) {
                    MemberPicker(
                        threadId = threadId,
                        account = actionHost.account,
                        chosen = mentionChosen,
                        everyone = mentionEveryone,
                        onConfirm = { ids, all -> mentionChosen = ids; mentionEveryone = all; mentionPickerOpen = false },
                        onDismiss = { mentionPickerOpen = false },
                        initialRoster = mentionRoster,
                        call = null,
                    )
                }
                ChatComposer(
                    draft = draft,
                    onDraftChange = submitDraftChange,
                    canSend = canSend,
                    sending = sending,
                    focusRequester = composerFocus,
                    canSendWithAttachments = onSendComposerPlan != null && composerState.draft.items.isNotEmpty(),
                    onSend = {
                        val hasAttachments = onSendComposerPlan != null && composerState.draft.items.isNotEmpty()
                        if (canSend && !sending && (draft.isNotBlank() || hasAttachments)) {
                            val quote = pendingQuote
                            val sendQuote = actionHost?.sendQuote
                            if (hasAttachments) {
                                val plan = onSendComposerPlan
                                if (plan == null) {
                                    notice = tr("当前版本未接入多附件发送。")
                                } else if (quote != null && sendQuote == null) {
                                    notice = tr("引用发送尚未接入宿主通道，消息未发送")
                                } else {
                                    val built = ComposerSendPlanner.build(
                                        account = actionHost?.account.orEmpty(),
                                        recipient = threadId,
                                        text = draft,
                                        draft = composerState.draft,
                                        clientIdFor = { op -> XmNative.textClientId(op.toByteArray(Charsets.UTF_8)) },
                                        textQuote = if (quote != null) ChatRequests.quoteObject(quote) else null,
                                        mediaQuote = quote?.let { ComposerMediaQuote(it.serverID, it.sentAt) },
                                    )
                                    when (built) {
                                        is ComposerPlanResult.Invalid -> notice = built.reason
                                        is ComposerPlanResult.Ready -> scope.launch {
                                            val result = plan(built.plan)
                                            composerState.applyBatchResult(result)
                                            if (result.textAccepted) {
                                                typing.onMessageSent(true)
                                                pendingQuote = null
                                                submitDraftChange("")
                                            }
                                            notice = when {
                                                result.complete -> tr("已发送 {0} 条消息", result.total)
                                                result.stop == ComposerBatchStop.Interrupted ->
                                                    tr("发送已中断，未确认的附件仍在草稿中。")
                                                else -> tr("发送结果待确认，请勿重复发送。")
                                            }
                                            scope.launch { listState.scrollToItem(0) }
                                        }
                                    }
                                }
                            } else {
                                var sent = true
                                val hasMention = mentionChosen.isNotEmpty() || mentionEveryone
                                val mentionPlan = if (hasMention) MentionRules.planSend(
                                    input = draft,
                                    room = threadId,
                                    account = actionHost?.account.orEmpty(),
                                    mentions = mentionChosen,
                                    everyone = mentionEveryone,
                                    roster = mentionRoster,
                                ) else null
                                if (mentionPlan != null && !mentionPlan.ok) {
                                    notice = mentionPlan.reason ?: tr("提及的成员已不在本群。")
                                    sent = false
                                } else if (mentionPlan != null) {
                                    val body = mentionPlan.body ?: draft
                                    val quoteMentions = actionHost?.sendQuoteMentions
                                    val sendMentions = onSendMentions
                                    when {
                                        quote != null && quoteMentions != null -> {
                                            quoteMentions.invoke(body, quote, mentionPlan.mentions, mentionPlan.everyone)
                                            sent = true
                                        }
                                        quote != null -> {
                                            notice = tr("引用发送尚未接入宿主通道，消息未发送")
                                            sent = false
                                        }
                                        sendMentions != null -> {
                                            sendMentions(body, mentionPlan.mentions, mentionPlan.everyone)
                                            sent = true
                                        }
                                        else -> {
                                            notice = tr("当前版本未接入多附件发送。")
                                            sent = false
                                        }
                                    }
                                    if (sent) {
                                        typing.onMessageSent(true)
                                        pendingQuote = null
                                        submitDraftChange("")
                                        mentionChosen = emptyList()
                                        mentionEveryone = false
                                    }
                                } else {
                                    when {
                                        quote != null && sendQuote != null -> {
                                            // 引用发送必须走宿主的出站队列（幂等键 + 持久化），不在 UI 层直连。
                                            sendQuote(draft, quote)
                                            typing.onMessageSent(true)
                                            pendingQuote = null
                                            submitDraftChange("")
                                            notice = tr("引用已加入发送队列")
                                        }
                                        quote != null -> {
                                            notice = tr("引用发送尚未接入宿主通道，消息未发送")
                                            sent = false
                                        }
                                        else -> {
                                            onSend(draft)
                                            typing.onMessageSent(true)
                                        }
                                    }
                                }
                                if (sent) scope.launch { listState.scrollToItem(0) }
                            }
                        }
                    },
                )
            }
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
                            notice = tr("已复制")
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
                                notice = runFavorite(host, threadId, sheetRow).notice(tr("收藏"))
                            }
                        }
                        sheetRowID = null
                    },
                    onRecall = {
                        actionHost?.let { host ->
                            scope.launch {
                                notice = runRecall(host, threadId, sheetRow).notice(tr("撤回"))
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
                    onPat = {
                        val host = actionHost
                        val target = patTargetID(sheetRow, threadId, host)
                        if (host != null && target != null) {
                            scope.launch {
                                notice = runCatching {
                                    ChatRequests.patOutcome(host.call(ChatRequests.sendPat(threadId, target)))
                                }.getOrDefault(ChatSendOutcome.Unknown).notice(tr("拍一拍"))
                            }
                        }
                        sheetRowID = null
                    },
                    onGroupNote = {
                        groupNoteRowID = sheetRow.id
                        sheetRowID = null
                    },
                    onContactCard = {
                        contactCardOpen = true
                        sheetRowID = null
                    },
                    onShareLink = {
                        shareLinkOpen = true
                        sheetRowID = null
                    },
                    onMusicCard = {
                        musicCardOpen = true
                        sheetRowID = null
                    },
                ),
            ),
            onDismiss = { sheetRowID = null },
        )
    }

    val groupNoteRow = groupNoteRowID?.let { id -> messages.firstOrNull { it.id == id } }
    val groupNoteNowSeconds = remember(groupNoteRowID) { System.currentTimeMillis() / 1_000 }
    if (groupNoteRow != null && actionHost != null) {
        GroupNoteDialog(
            threadID = threadId,
            seed = groupNoteSeed(groupNoteRow, actionHost.account, groupNoteNowSeconds),
            account = actionHost.account,
            nowSeconds = groupNoteNowSeconds,
            onDismiss = { groupNoteRowID = null },
            onSend = { request ->
                scope.launch {
                    notice = runCatching {
                        ChatRequests.groupNoteOutcome(actionHost.call(request))
                    }.getOrDefault(ChatSendOutcome.Unknown).notice(tr("接龙"))
                }
            },
        )
    }
    val loadContactChoices = actionHost?.loadContactChoices
    if (contactCardOpen && actionHost != null && loadContactChoices != null) {
        ContactCardPickerDialog(
            load = loadContactChoices,
            onDismiss = { contactCardOpen = false },
            onSend = { choice ->
                scope.launch {
                    val request = ChatRequests.sendContactCard(
                        recipient = threadId,
                        contactUsername = choice.username,
                        clientID = ChatRequests.newClientID(),
                        createdAt = System.currentTimeMillis() / 1_000,
                    )
                    notice = runCatching {
                        ChatRequests.contactCardOutcome(actionHost.call(request))
                    }.getOrDefault(ChatSendOutcome.Unknown).notice(tr("名片"))
                }
            },
        )
    }
    if (shareLinkOpen && actionHost != null) {
        ShareLinkDialog(
            recipient = threadId,
            onDismiss = { shareLinkOpen = false },
            onSend = { request ->
                scope.launch {
                    notice = runCatching {
                        ChatSendOutcome.of(actionHost.call(request).optString("kind"))
                    }.getOrDefault(ChatSendOutcome.Unknown).notice(tr("分享链接"))
                }
            },
        )
    }
    if (musicCardOpen && actionHost != null) {
        MusicCardDialog(
            recipient = threadId,
            onDismiss = { musicCardOpen = false },
            onSend = { request ->
                scope.launch {
                    notice = runCatching {
                        ChatSendOutcome.of(actionHost.call(request).optString("kind"))
                    }.getOrDefault(ChatSendOutcome.Unknown).notice(tr("分享音乐"))
                }
            },
        )
    }
    if (groupManagementOpen && isGroupThread && actionHost != null) {
        GroupManagementDialog(
            account = actionHost.account,
            room = threadId,
            call = actionHost.call,
            loadContactChoices = actionHost.loadContactChoices,
            onDismiss = { groupManagementOpen = false },
            onLeft = {
                groupManagementOpen = false
                onBack()
            },
        )
    }
    if (paymentRowID != null && paymentHost != null && paymentJournal != null && actionHost != null) {
        val target = messages.firstOrNull { it.id == paymentRowID }?.let { PaymentCards.target(it.payload) }
        if (target == null) {
            LaunchedEffect(paymentRowID) { paymentRowID = null }
        } else {
            androidx.compose.runtime.key(threadId, target.messageID) {
                PaymentDetailDialog(
                    target = target,
                    journal = paymentJournal,
                    caller = PaymentCaller { request -> actionHost.call(request) },
                    host = paymentHost,
                    onDismiss = { paymentRowID = null },
                )
            }
        }
    }
    if (chatRecordDialogOpen && actionHost != null) {
        ChatRecordFavoriteDialog(
            account = actionHost.account,
            threadId = threadId,
            threadTitle = threadTitle,
            messages = messages,
            selectedIds = selectedRows.map { it.id }.toSet(),
            onDismiss = { chatRecordDialogOpen = false },
            onSaved = { chatRecordDialogOpen = false; selection = null },
        )
    }
    if (privateModeConfirm && onPrivateMode != null) {
        AlertDialog(
            onDismissRequest = { privateModeConfirm = false },
            title = { Text(text = tr("开启私密模式？")) },
            text = {
                Text(
                    text = tr("开启后本会话改为私密会话页：需要先与对方交换公钥名片并核对指纹，之后才能收发加密内容；") +
                        tr("普通聊天入口在本会话隐藏。此开关只保存在本机。"),
                )
            },
            confirmButton = {
                TextButton(onClick = { privateModeConfirm = false; onPrivateMode() }) { Text(text = tr("开启")) }
            },
            dismissButton = {
                TextButton(onClick = { privateModeConfirm = false }) { Text(text = tr("取消")) }
            },
        )
    }
}

private const val NOTICE_MILLIS = 2_500L
private const val HIGHLIGHT_MILLIS = 1_500L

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
    val onPat: () -> Unit,
    val onGroupNote: () -> Unit,
    val onContactCard: () -> Unit,
    val onShareLink: () -> Unit,
    val onMusicCard: () -> Unit,
)

/** 菜单摘要：发送者 + 单行内容预览。 */
private fun sheetSummary(row: ChatRow, threadTitle: String): String {
    val who = if (row.outgoing) tr("我") else threadTitle
    if (MessageActionRules.isRecalled(row)) return tr("{0} · 已撤回的消息", who)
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
            ActionAvailability.unavailable(tr("未接入转发目标选择，暂时无法转发"))
        } else rule
    }
    val reply = MessageActionRules.canReply(row, threadID, host?.account).let { rule ->
        if (rule.enabled && host?.sendQuote == null) {
            ActionAvailability.unavailable(tr("未接入引用发送通道，暂时无法引用"))
        } else rule
    }
    val favorite = MessageActionRules.canFavorite(row, threadID).let { rule ->
        if (rule.enabled && host == null) ActionAvailability.unavailable(tr("未接入收藏通道，暂时无法收藏")) else rule
    }
    val recall = MessageActionRules.canRecall(row, nowSeconds).let { rule ->
        if (rule.enabled && host == null) ActionAvailability.unavailable(tr("未接入撤回通道，暂时无法撤回")) else rule
    }
    val select = MessageActionRules.canSelect(row)
    val patTarget = patTargetID(row, threadID, host)
    val pat = when {
        host == null -> ActionAvailability.unavailable(tr("未接入拍一拍通道，暂时无法拍一拍"))
        patTarget == null -> ActionAvailability.unavailable(tr("无法确定拍一拍的目标成员"))
        else -> ActionAvailability.available
    }
    val inGroup = isGroupThread(threadID)
    val attachedGroupNote = if (inGroup) {
        runCatching { row.payloadObject().optJSONObject("attachedGroupNote") }.getOrNull()
    } else {
        null
    }
    val noteSeed = if (inGroup) {
        runCatching { groupNoteSeed(row, host?.account.orEmpty(), nowSeconds) }.getOrNull()
    } else {
        null
    }
    val groupNoteAvailability = when {
        host == null -> ActionAvailability.unavailable(tr("未接入群接龙通道，暂时无法发起"))
        MessageActionRules.isRecalled(row) -> ActionAvailability.unavailable(tr("已撤回的消息不能发起接龙"))
        attachedGroupNote != null && noteSeed == null -> ActionAvailability.unavailable(tr("接龙数据不完整，暂时无法续写"))
        else -> ActionAvailability.available
    }
    val contactCard = if (host?.canShareContactCard == true) {
        ActionAvailability.available
    } else {
        ActionAvailability.unavailable(tr("未接入通讯录名片通道，暂时无法分享"))
    }
    val shareCard = if (host == null) {
        ActionAvailability.unavailable(tr("未接入分享通道，暂时无法分享"))
    } else {
        ActionAvailability.available
    }

    val items = mutableListOf<MessageActionMenuItem>()
    items += item(tr("复制"), copy, icon = PyIcons.copy, onClick = callbacks.onCopy)
    items += item(tr("转发"), forward, icon = PyIcons.forward, onClick = callbacks.onForward)
    items += item(tr("引用回复"), reply, icon = PyIcons.reply, onClick = callbacks.onReply)
    items += item(tr("收藏"), favorite, icon = PyIcons.favorites, onClick = callbacks.onFavorite)
    if (row.outgoing) items += item(tr("撤回"), recall, icon = PyIcons.undo, onClick = callbacks.onRecall)
    if (hasPreviewAttachment(row)) {
        val availability = when {
            !canReadMedia -> ActionAvailability.unavailable(tr("当前版本不支持查看媒体"))
            mediaLease == 0L -> ActionAvailability.unavailable(tr("媒体会话未就绪"))
            else -> MessageActionRules.canDownload(row)
        }
        items += item(tr("查看图片 / 语音"), availability, icon = PyIcons.image, onClick = callbacks.onOpenMedia)
    }
    if (hasFileAttachment(row)) {
        val availability = when {
            !canReadFile -> ActionAvailability.unavailable(tr("当前版本不支持下载文件"))
            mediaLease == 0L -> ActionAvailability.unavailable(tr("媒体会话未就绪"))
            else -> MessageActionRules.canDownload(row)
        }
        items += item(tr("下载文件"), availability, icon = PyIcons.download, onClick = callbacks.onOpenFile)
    }
    items += item(tr("多选"), select, icon = PyIcons.select, onClick = callbacks.onSelect)
    if (host != null) items += item(tr("拍一拍"), pat, onClick = callbacks.onPat)
    if (inGroup) {
        items += item(if (noteSeed != null) tr("参与接龙") else tr("发起接龙"), groupNoteAvailability, onClick = callbacks.onGroupNote)
    }
    items += item(tr("分享名片"), contactCard, onClick = callbacks.onContactCard)
    items += item(tr("分享链接"), shareCard, onClick = callbacks.onShareLink)
    items += item(tr("分享音乐"), shareCard, onClick = callbacks.onMusicCard)
    return items
}

/** iOS patTargetID：出站拍自己，群聊入站拍发送者，私聊入站拍对话方。 */
private fun patTargetID(row: ChatRow, threadID: String, host: ChatActionHost?): String? {
    if (host == null || MessageActionRules.isRecalled(row)) return null
    val target = when {
        row.outgoing -> host.account
        isGroupThread(threadID) -> forwardSender(row)
        else -> threadID
    } ?: return null
    return target.takeIf { isMemberIdentity(it) }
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
        outcomes.isEmpty() -> tr("没有可收藏的消息")
        uncertain > 0 -> tr("收藏：{0} 条已受理，{1} 条结果待确认，请先核对，不要重试", accepted, uncertain)
        accepted == outcomes.size -> tr("已收藏 {0} 条消息", accepted)
        else -> tr("收藏：{0} 条已受理，{1} 条未成功", accepted, outcomes.size - accepted)
    }
}

/**
 * 居中系统通知 / 拍一拍 / 已撤回消息胶囊（不再塞进左侧聊天气泡）。
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun SystemNoticePill(
    message: ChatRow,
    onLongClick: () -> Unit,
) {
    val colors = PyTheme.colors
    val text = message.body.ifBlank { tr("系统通知") }
    Text(
        text = text,
        style = PyTheme.type.caption,
        color = colors.secondaryText,
        textAlign = TextAlign.Center,
        modifier = Modifier
            .widthIn(max = 300.dp)
            .clip(RoundedCornerShape(percent = 50))
            .background(colors.secondaryText.copy(alpha = 0.10f))
            .combinedClickable(onClick = {}, onLongClick = onLongClick)
            .padding(horizontal = 12.dp, vertical = 4.dp),
    )
}

/**
 * 多选态行首圆形复选框指示器。
 */
@Composable
private fun SelectionCheckCircle(
    selected: Boolean,
    enabled: Boolean,
    modifier: Modifier = Modifier,
) {
    val colors = PyTheme.colors
    Box(
        modifier = modifier
            .size(22.dp)
            .clip(CircleShape)
            .background(
                when {
                    selected -> colors.accent
                    else -> colors.cardBackground.copy(alpha = if (enabled) 0.9f else 0.4f)
                },
            )
            .border(
                width = if (selected) 0.dp else 1.5.dp,
                color = when {
                    selected -> colors.accent
                    enabled -> colors.separator
                    else -> colors.tertiaryText
                },
                shape = CircleShape,
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (selected) {
            Icon(
                imageVector = PyIcons.check,
                contentDescription = tr("已选中"),
                tint = colors.accentContentColor(),
                modifier = Modifier.size(14.dp),
            )
        }
    }
}

/**
 * iOS 气泡：簇首带方向性尾角（4dp / 17dp），簇内去重时间戳，
 * 横滑快捷引用带平滑回弹与侧边 reply 图标徽标。
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun MessageBubble(
    message: ChatRow,
    selected: Boolean = false,
    isClusterStart: Boolean = true,
    isClusterEnd: Boolean = true,
    mediaInteractive: Boolean = false,
    onQuoteClick: (() -> Unit)? = null,
    onOpenForwardLink: ((String, String?) -> Unit)? = null,
    onOpenChannels: ((ChatRow) -> Unit)? = null,
    swipeToQuoteEnabled: Boolean = false,
    onSwipeToQuote: (() -> Unit)? = null,
    onClick: (() -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
) {
    val colors = PyTheme.colors
    val haptic = LocalHapticFeedback.current
    val bubbleColor = if (message.outgoing) colors.outgoingBubble else colors.incomingBubble
    val ink = if (message.outgoing) colors.onOutgoingBubble else colors.onIncomingBubble
    val shape = when {
        isClusterStart && message.outgoing -> RoundedCornerShape(
            topStart = PyDim.bubbleCorner,
            topEnd = 4.dp,
            bottomEnd = PyDim.bubbleCorner,
            bottomStart = PyDim.bubbleCorner,
        )
        isClusterStart && !message.outgoing -> RoundedCornerShape(
            topStart = 4.dp,
            topEnd = PyDim.bubbleCorner,
            bottomEnd = PyDim.bubbleCorner,
            bottomStart = PyDim.bubbleCorner,
        )
        else -> RoundedCornerShape(PyDim.bubbleCorner)
    }
    val density = LocalDensity.current
    val swipeThresholdPx = with(density) { 48.dp.toPx() }
    val swipeMaxPx = with(density) { 64.dp.toPx() }
    val swipeHintStartPx = with(density) { 4.dp.toPx() }
    var rawSwipeOffsetX by remember(message.id) { mutableFloatStateOf(0f) }
    var swiping by remember(message.id) { mutableStateOf(false) }
    var hapticFired by remember(message.id) { mutableStateOf(false) }
    val animatedSwipeX by animateFloatAsState(
        targetValue = rawSwipeOffsetX,
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
        label = "bubbleSwipe",
    )
    val displaySwipeX = if (swiping) rawSwipeOffsetX else animatedSwipeX
    val swipeDirection = if (message.outgoing) -1f else 1f
    val swipeProgress = (abs(displaySwipeX) / swipeThresholdPx).coerceIn(0f, 1f)
    val thresholdReached = abs(displaySwipeX) >= swipeThresholdPx

    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val bubbleWidth = maxWidth * PyDim.bubbleMaxWidth
        Box(modifier = Modifier.fillMaxWidth()) {
            if (abs(displaySwipeX) > swipeHintStartPx) {
                Box(
                    modifier = Modifier
                        .align(if (message.outgoing) Alignment.CenterEnd else Alignment.CenterStart)
                        .padding(horizontal = 4.dp)
                        .size(28.dp)
                        .scale(0.6f + 0.4f * swipeProgress)
                        .alpha(swipeProgress)
                        .clip(CircleShape)
                        .background(if (thresholdReached) colors.accent else colors.cardBackground)
                        .border(0.5.dp, if (thresholdReached) colors.accent else colors.separator, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = PyIcons.reply,
                        contentDescription = null,
                        tint = if (thresholdReached) colors.accentContentColor() else colors.secondaryText,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .offset { IntOffset(displaySwipeX.roundToInt(), 0) }
                    .draggable(
                        enabled = swipeToQuoteEnabled && onSwipeToQuote != null,
                        orientation = Orientation.Horizontal,
                        state = rememberDraggableState { delta ->
                            val next = rawSwipeOffsetX + delta
                            rawSwipeOffsetX = if (swipeDirection < 0f) {
                                next.coerceIn(-swipeMaxPx, 0f)
                            } else {
                                next.coerceIn(0f, swipeMaxPx)
                            }
                            if (!hapticFired && abs(rawSwipeOffsetX) >= swipeThresholdPx) {
                                hapticFired = true
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            } else if (hapticFired && abs(rawSwipeOffsetX) < swipeThresholdPx * 0.8f) {
                                hapticFired = false
                            }
                        },
                        onDragStarted = {
                            swiping = true
                            hapticFired = false
                        },
                        onDragStopped = {
                            val triggered = abs(rawSwipeOffsetX) >= swipeThresholdPx
                            swiping = false
                            hapticFired = false
                            rawSwipeOffsetX = 0f
                            if (triggered) onSwipeToQuote?.invoke()
                        },
                    ),
                horizontalAlignment = if (message.outgoing) Alignment.End else Alignment.Start,
            ) {
                Box(
                    modifier = Modifier
                        .widthIn(max = bubbleWidth)
                        .clip(shape)
                        .background(bubbleColor)
                        .border(
                            width = if (selected) 1.5.dp else 0.5.dp,
                            color = if (selected) colors.accent else colors.primaryText.copy(alpha = 0.08f),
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
                    MessageContent(
                        message = message,
                        ink = ink,
                        selectable = false,
                        mediaInteractive = mediaInteractive,
                        onQuoteClick = onQuoteClick,
                        onOpenForwardLink = onOpenForwardLink,
                        onOpenChannels = onOpenChannels,
                    )
                }
                val delivery = message.delivery?.takeIf { message.outgoing && it.isNotBlank() }
                val abnormalDelivery = delivery != null && delivery != "accepted"
                val showMeta = isClusterEnd || selected || abnormalDelivery
                val timestamp = if (showMeta) remember(message.timestamp) { formatMessageTime(message.timestamp) } else ""
                if (showMeta && (timestamp.isNotEmpty() || selected || abnormalDelivery)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                    ) {
                        if (selected) {
                            Icon(
                                imageVector = PyIcons.check,
                                contentDescription = tr("已选中"),
                                tint = colors.accent,
                                modifier = Modifier.size(12.dp),
                            )
                        }
                        if (delivery == "queued" || delivery == "submitting") {
                            CircularProgressIndicator(
                                modifier = Modifier.size(10.dp),
                                strokeWidth = 1.5.dp,
                                color = colors.secondaryText,
                            )
                        } else if (delivery == "rejected" || delivery == "not_submitted") {
                            Icon(
                                imageVector = PyIcons.warning,
                                contentDescription = deliveryLabel(delivery),
                                tint = colors.destructive,
                                modifier = Modifier.size(12.dp),
                            )
                        } else if (delivery == "needs_review") {
                            Text(
                                text = tr("待确认"),
                                style = PyTheme.type.caption2,
                                color = colors.warning,
                            )
                        }
                        if (timestamp.isNotEmpty()) {
                            Text(
                                text = timestamp,
                                style = PyTheme.type.caption2.copy(fontFeatureSettings = "tnum"),
                                color = colors.secondaryText,
                            )
                        }
                    }
                }
            }
        }
    }
}

/** 居中日期分隔：caption Medium + secondaryText，10% 胶囊底，无描边（iOS 723-729）。 */
@Composable
private fun DaySeparator(timestamp: Long, modifier: Modifier = Modifier) {
    val colors = PyTheme.colors
    val label = remember(timestamp) { formatDayHeader(timestamp) }
    if (label.isEmpty()) return
    Box(modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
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
        Text(text = tr("加载更早的消息"), style = PyTheme.type.footnote, color = colors.accent)
    }
}

/** 「回到最新」浮标：有新消息时显示「N 条新消息」，否则显示「回到最新」。 */
@Composable
private fun ReturnToLatestButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    newCount: Int = 0,
) {
    val colors = PyTheme.colors
    val shape = RoundedCornerShape(percent = 50)
    val label = if (newCount > 0) tr("{0} 条新消息", newCount) else tr("回到最新")
    val tint = if (newCount > 0) colors.accentContentColor() else colors.tintTeal
    Row(
        modifier = modifier
            .shadow(3.dp, shape)
            .heightIn(min = PyDim.minTouch)
            .clip(shape)
            .background(if (newCount > 0) colors.accent else colors.cardBackground)
            .border(0.5.dp, if (newCount > 0) colors.accent else colors.separator, shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(
            imageVector = PyIcons.arrowDown,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(16.dp),
        )
        Text(
            text = label,
            style = PyTheme.type.footnote.copy(fontWeight = FontWeight.SemiBold),
            color = tint,
        )
    }
}

/** 四类媒体入口一行；宿主只注入了哪几项就只显示哪几项。 */
@Composable
private fun AttachmentEntryRow(
    onPicture: (() -> Unit)?,
    onVideo: (() -> Unit)?,
    onFile: (() -> Unit)?,
    onVoice: (() -> Unit)?,
    onSticker: (() -> Unit)? = null,
    onCall: (() -> Unit)? = null,
    onLocation: (() -> Unit)? = null,
    onLiveLocation: (() -> Unit)? = null,
    onMention: (() -> Unit)? = null,
) {
    val colors = PyTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        onPicture?.let { AttachmentEntry(tr("图片"), PyIcons.image, it) }
        onVideo?.let { AttachmentEntry(tr("视频"), PyIcons.video, it) }
        onFile?.let { AttachmentEntry(tr("文件"), PyIcons.file, it) }
        onVoice?.let { AttachmentEntry(tr("语音"), PyIcons.voice, it) }
        onSticker?.let { AttachmentEntry(tr("表情"), PyIcons.sticker, it) }
        onCall?.let { AttachmentEntry(tr("通话"), PyIcons.call, it) }
        onLocation?.let { AttachmentEntry(tr("发送位置"), PyIcons.location, it) }
        onLiveLocation?.let { AttachmentEntry(tr("共享实时位置"), PyIcons.myLocation, it) }
        onMention?.let { AttachmentEntry(tr("提及成员"), PyIcons.mention, it) }
    }
}

@Composable
private fun AttachmentEntry(label: String, icon: ImageVector, onClick: () -> Unit) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .size(PyDim.minTouch)
            .clip(RoundedCornerShape(PyDim.cardCorner))
            .clickable(onClick = onClick),
    ) {
        Box(
            modifier = Modifier.size(32.dp).clip(RoundedCornerShape(PyDim.cardCorner))
                .background(colors.groupedBackground),
            contentAlignment = Alignment.Center,
        ) {
            Icon(imageVector = icon, contentDescription = label, tint = colors.primaryText,
                modifier = Modifier.size(18.dp))
        }
        Text(text = label, style = type.caption, color = colors.secondaryText,
            modifier = Modifier.padding(top = 2.dp))
    }
}

/** 录音条：计秒 + 取消 / 发送；到达上限由调用方（LaunchedEffect）自动收音。 */
@Composable
private fun VoiceRecordingBar(seconds: Int, maxSeconds: Int, onCancel: () -> Unit, onSend: () -> Unit) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = tr("录音中 ") + seconds + "″ / " + maxSeconds + "″",
            style = type.footnote,
            color = colors.secondaryText,
            modifier = Modifier.weight(1f),
        )
        Box(
            modifier = Modifier.heightIn(min = 32.dp).clip(RoundedCornerShape(PyDim.composerCorner))
                .background(colors.groupedBackground).clickable(onClick = onCancel)
                .padding(horizontal = 12.dp, vertical = 6.dp),
            contentAlignment = Alignment.Center,
        ) { Text(tr("取消"), style = type.footnote, color = colors.primaryText) }
        Box(
            modifier = Modifier.heightIn(min = 32.dp).clip(RoundedCornerShape(PyDim.composerCorner))
                .background(colors.accent).clickable(onClick = onSend)
                .padding(horizontal = 12.dp, vertical = 6.dp),
            contentAlignment = Alignment.Center,
        ) { Text(tr("发送"), style = type.footnote, color = colors.accentContentColor()) }
    }
}

/** 胶囊输入器：草稿、禁用、发送中与发送按钮的行为与改造前一致。 */
@Composable
private fun ChatComposer(
    draft: String,
    onDraftChange: (String) -> Unit,
    canSend: Boolean,
    sending: Boolean,
    focusRequester: FocusRequester,
    onSend: () -> Unit,
    canSendWithAttachments: Boolean = false,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    Column(Modifier.fillMaxWidth().background(colors.cardBackground)) {
        if (!canSend) {
            Text(
                text = tr("当前无法发送，未发送的草稿会保留。"),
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
                    modifier = Modifier.fillMaxWidth().focusRequester(focusRequester),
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
                                    text = tr("输入消息"),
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
                enabled = canSend && !sending && (draft.isNotBlank() || canSendWithAttachments),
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
                text = if (sending) tr("发送中") else tr("发送"),
                style = PyTheme.type.headline,
                color = ink,
            )
        }
    }
}

private fun deliveryLabel(delivery: String): String = when (delivery) {
    "queued" -> tr("排队")
    "submitting" -> tr("提交中")
    "accepted" -> tr("已受理")
    "rejected" -> tr("已拒绝")
    "not_submitted" -> tr("未提交")
    "needs_review" -> tr("结果待确认")
    else -> tr("状态待确认")
}

private fun formatMessageTime(timestamp: Long): String {
    if (timestamp <= 0) return ""
    // 日期已在 DaySeparator 展示，气泡下仅保留紧凑的 HH:mm（等宽数字）。
    return SimpleDateFormat("HH:mm", Locale.US).format(Date(normalizeMillis(timestamp)))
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

private fun isCenteredNotice(message: ChatRow): Boolean {
    if (message.body == "消息已撤回") return true
    val payload = message.payloadObject()
    return (payload.has("systemNoticeType") && !payload.isNull("systemNoticeType")) ||
        (payload.has("patNotice") && !payload.isNull("patNotice"))
}

private fun messageSenderID(message: ChatRow): String? {
    if (message.outgoing) return null
    val payload = message.payloadObject()
    return if (payload.isNull("groupSenderID")) null
    else payload.optString("groupSenderID").takeIf { it.isNotBlank() }
}

private fun quoteTargetIdOf(message: ChatRow): String? {
    val payload = message.payloadObject()
    return if (payload.isNull("quoteServerID")) null
    else payload.optString("quoteServerID").takeIf { it.isNotBlank() }
}

private fun sameCluster(older: ChatRow?, current: ChatRow?): Boolean {
    if (older == null || current == null) return false
    if (isCenteredNotice(older) || isCenteredNotice(current)) return false
    if (older.outgoing != current.outgoing) return false
    if (messageSenderID(older) != messageSenderID(current)) return false
    if (dayKey(older.timestamp) != dayKey(current.timestamp)) return false
    return abs(normalizeMillis(current.timestamp) - normalizeMillis(older.timestamp)) <= 180_000L
}
