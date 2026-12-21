package dev.agentwechat.litetalk.workspace

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import dev.agentwechat.litetalk.chat.ChatActionHost
import dev.agentwechat.litetalk.chat.ActionNotice
import dev.agentwechat.litetalk.chat.ChatScreen
import dev.agentwechat.litetalk.chat.ChatRow
import dev.agentwechat.litetalk.calls.CallScreen
import dev.agentwechat.litetalk.calls.IncomingCallBanner
import dev.agentwechat.litetalk.calls.video.CallVideoHost
import dev.agentwechat.litetalk.calls.video.VideoCallMode
import dev.agentwechat.litetalk.calls.video.rememberCallVideoPresentation
import dev.agentwechat.litetalk.native.MediaNative
import dev.agentwechat.litetalk.privatechat.PrivateConversationScreen
import dev.agentwechat.litetalk.pyui.PyAvatar
import dev.agentwechat.litetalk.pyui.PyDialog
import dev.agentwechat.litetalk.pyui.PyDialogSize
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyEmptyState
import dev.agentwechat.litetalk.pyui.PyFilterPill
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyLargeTitle
import dev.agentwechat.litetalk.pyui.PyPrimaryButton
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PySearchField
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PyTheme
import dev.agentwechat.litetalk.search.MessageSearchScreen
import dev.agentwechat.litetalk.web.WeChatWebScreen
import dev.agentwechat.litetalk.web.WebScene
import dev.agentwechat.litetalk.location.LocationPickerPanel
import dev.agentwechat.litetalk.location.LiveLocationPanel
import kotlinx.coroutines.CompletableDeferred
import dev.agentwechat.litetalk.i18n.tr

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
    unreadJumpTick: Int = 0,
) {
    var searching by remember(saved.account) { mutableStateOf(false) }
    var unreadOnly by rememberSaveable(saved.account) { mutableStateOf(false) }
    val state = controller.state
    val selected = controller.selectedThread
    val colors = PyTheme.colors
    val type = PyTheme.type
    val filter = controller.filter
    val listState = rememberLazyListState()
    var unreadCursor by remember(saved.account) { mutableIntStateOf(-1) }
    val totalUnread = controller.threads.sumOf { if (it.unreadCount > 0) it.unreadCount else 0 }
    val displayThreads = if (unreadOnly) controller.visibleThreads.filter { it.unreadCount > 0 } else controller.visibleThreads

    LaunchedEffect(unreadJumpTick) {
        if (unreadJumpTick <= 0 || selected != null) return@LaunchedEffect
        val unreadIndices = displayThreads.indices.filter { displayThreads[it].unreadCount > 0 }
        if (unreadIndices.isEmpty()) {
            if (listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 0) {
                listState.animateScrollToItem(0)
            }
            return@LaunchedEffect
        }
        val next = unreadIndices.firstOrNull { it > unreadCursor } ?: unreadIndices.first()
        unreadCursor = next
        listState.animateScrollToItem(next)
    }

    // 长按消息的「转发」需要一个目标会话：弹宿主自己的选择框，用一次性 Deferred 把结果交回
    // ChatScreen 的协程（取消/离开页面时协程被取消，finally 里把弹框状态一起清掉）。
    var forwardRequest by remember(saved.account) { mutableStateOf<ForwardRequest?>(null) }
    val paymentJournal = remember(saved.account) { controller.paymentJournal() }
    var webTarget by remember(saved.account) { mutableStateOf<WebLinkTarget?>(null) }
    var locationPicker by remember(saved.account) { mutableStateOf<String?>(null) }
    var liveLocation by remember(saved.account) { mutableStateOf<String?>(null) }
    val actionHost = remember(saved.account, controller) {
        ChatActionHost(
            account = saved.account,
            call = { input -> controller.featureCall(input) },
            sendQuote = { body, quote -> controller.sendQuote(body, quote) },
            sendQuoteMentions = { body, quote, ids, everyone -> controller.sendQuoteWithMentions(body, quote, ids, everyone) },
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
            loadContactChoices = { controller.contactCardChoices() },
        )
    }

    // 表情面板宿主与台账：随账号与控制器存活，写操作复用同一份台账。
    val stickerHost = remember(saved.account, controller) { controller.stickerHost() }

    if (searching) {
        MessageSearchScreen(
            account = saved.account,
            onBack = { searching = false },
            onOpenMessage = { thread, id ->
                searching = false
                controller.openThread(thread, id)
            },
            onOpenThread = { thread ->
                searching = false
                controller.openThread(thread)
            },
            conversations = remember(controller.threads) {
                controller.threads.map { it.id to it.title }
            },
            modifier = modifier,
        )
        return
    }

    if (selected != null) {
        webTarget?.let { target ->
            WeChatWebScreen(
                initialURL = target.url,
                account = saved.account,
                call = { input -> controller.featureCall(input) },
                onDismiss = { webTarget = null },
                modifier = modifier,
                initialTitle = target.title,
                scene = target.scene,
                peerID = target.peerID,
            )
            return
        }
        locationPicker?.let { recipient ->
            LocationPickerPanel(
                recipient = recipient,
                call = { input -> controller.featureCall(input) },
                onBack = { locationPicker = null },
                modifier = modifier,
                onSent = { locationPicker = null },
            )
            return
        }
        liveLocation?.let { chatName ->
            LiveLocationPanel(
                chatName = chatName,
                account = saved.account,
                call = { input -> controller.featureCall(input) },
                onBack = { liveLocation = null },
                modifier = modifier,
            )
            return
        }
        Column(modifier.fillMaxSize()) {
            controller.notice?.let { noticeText ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(colors.destructive.copy(alpha = 0.08f))
                        .padding(start = PyDim.pagePadding, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = noticeText,
                        style = type.footnote,
                        color = colors.destructive,
                        modifier = Modifier.weight(1f).padding(vertical = 8.dp),
                    )
                    IconButton(onClick = controller::dismissNotice) {
                        Icon(
                            imageVector = PyIcons.close,
                            contentDescription = tr("关闭提示"),
                            tint = colors.destructive,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }
            val activity = LocalContext.current as? FragmentActivity
            if (controller.privateMode && activity != null) {
                PrivateConversationScreen(
                    account = saved.account,
                    peer = selected,
                    title = controller.threads.firstOrNull { it.id == selected }?.title ?: selected,
                    activity = activity,
                    host = controller.privateHost(),
                    envelopes = { controller.privateEnvelopes() },
                    connected = state is InboxState.Connected && active,
                    onReturnToNormal = { controller.setPrivateMode(false) },
                    onBack = controller::closeThread,
                    modifier = Modifier.weight(1f),
                )
            } else {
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
                senderNames = controller.senderNames,
                mediaSending = controller.mediaSending,
                onSendPictures = { uris -> controller.sendPictureGroup(uris) },
                onSendVideo = controller::sendVideo,
                onSendFile = controller::sendFile,
                onSendVoice = controller::sendVoice,
                onSendComposerPlan = controller::sendComposerPlan,
                onSendMentions = controller::sendTextWithMentions,
                channelsTransport = controller.channelsPlaybackTransport(),
                stickerHost = stickerHost,
                stickerJournal = controller.stickerJournal(),
                paymentHost = controller.paymentHost(),
                paymentJournal = paymentJournal,
                onStartCall = { video ->
                    val peer = if (selected.endsWith("@chatroom") || selected.contains("@openim")) null else selected
                    if (peer != null) {
                        controller.callController.dial(peer, peer, controller.threads.firstOrNull { it.id == selected }?.title ?: peer, video)
                    }
                },
                onPrivateMode = { controller.setPrivateMode(true) },
                onSendLocation = { locationPicker = selected },
                onShareLiveLocation = { liveLocation = selected },
                onOpenLink = { url, title ->
                    val chatroom = selected.endsWith("@chatroom")
                    webTarget = WebLinkTarget(
                        url = url,
                        title = title,
                        scene = if (chatroom) WebScene.GroupChat else WebScene.DirectChat,
                        peerID = selected.takeUnless { chatroom },
                    )
                },
            )
            }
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

    val headerSubtitle = when (state) {
        is InboxState.Connected -> if (state.loading) tr("同步中…") else null
        is InboxState.Restoring -> tr("连接中…")
        is InboxState.Paused -> tr("已暂停")
        is InboxState.Failed -> tr("连接失败")
        InboxState.Idle -> tr("准备中…")
    }

    Column(modifier.fillMaxSize()) {
        // 通话中：整屏通话界面盖住会话列表；挂断由控制器结束通话后才收起。
        val calls = controller.callController
        val call = calls.call
        val nameOf: (String) -> String = { id -> controller.threads.firstOrNull { it.id == id }?.title ?: id }
        if (call != null) {
            val presentation = rememberCallVideoPresentation(call.id)
            val video = calls.videoSession
            val voice: @Composable () -> Unit = {
                CallScreen(
                    display = call,
                    candidates = emptyList(),
                    onHangup = { calls.end() },
                    onToggleMute = { calls.toggleMute() },
                    onToggleSpeaker = { calls.toggleSpeaker() },
                    onInvite = { list -> calls.inviteMembers(list) },
                    modifier = Modifier.fillMaxSize(),
                )
            }
            if (video != null) {
                CallVideoHost(
                    session = video,
                    display = call,
                    presentation = presentation.value,
                    onPresentationChange = { presentation.value = it },
                    candidates = emptyList(),
                    onHangup = { calls.end() },
                    onToggleMute = { calls.toggleMute() },
                    onToggleSpeaker = { calls.toggleSpeaker() },
                    onInvite = { list -> calls.inviteMembers(list) },
                    onReturnToChat = {
                        presentation.value = presentation.value.select(VideoCallMode.DOCKED, call.id, call.id)
                    },
                    notice = calls.actionNotice,
                    modifier = Modifier.fillMaxSize(),
                    voiceContent = voice,
                )
            } else {
                voice()
            }
            return
        }
        val notices = calls.noticeState
        if (notices.active != null) {
            val notice = notices.active!!
            IncomingCallBanner(
                notice = notice,
                conference = null,
                canAnswer = calls.canAnswer(notice),
                canDecline = notice.canDecline && calls.declining == null,
                onDecline = { calls.decline(notice) },
                onAnswer = { calls.answer(notice, nameOf(notice.caller)) },
                canJoin = false,
                declining = calls.declining == notice.id,
                onJoin = {},
                modifier = Modifier.padding(horizontal = PyDim.pagePadding),
            )
        } else if (notices.conferences.isNotEmpty()) {
            val conference = notices.conferences.first()
            IncomingCallBanner(
                notice = null,
                conference = conference,
                canAnswer = false,
                canDecline = false,
                onDecline = {},
                onAnswer = {},
                canJoin = calls.canJoin(conference),
                declining = false,
                onJoin = { calls.joinConference(conference, nameOf(conference.groupId)) },
                modifier = Modifier.padding(horizontal = PyDim.pagePadding),
            )
        }
        calls.actionNotice?.let { ActionNotice(text = it) }
        PyLargeTitle(
            title = tr("消息"),
            subtitle = headerSubtitle,
            actions = {
                if (totalUnread > 0) {
                    IconButton(onClick = controller::markAllVisibleRead) {
                        Icon(
                            imageVector = PyIcons.doneAll,
                            contentDescription = tr("全部标为已读"),
                            tint = colors.accent,
                        )
                    }
                }
                IconButton(onClick = { searching = true }) {
                    Icon(
                        imageVector = PyIcons.search,
                        contentDescription = tr("搜索"),
                        tint = colors.accent,
                    )
                }
                if (state is InboxState.Connected) {
                    IconButton(onClick = { controller.restore() }) {
                        Icon(
                            imageVector = PyIcons.refresh,
                            contentDescription = tr("刷新"),
                            tint = colors.accent,
                        )
                    }
                }
            },
        )

        // 纯展示搜索入口按钮：无底层不可编辑 BasicTextField，避免读屏/键盘焦点冲突。
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = PyDim.pagePadding)
                .heightIn(min = PyDim.minTouch)
                .clip(RoundedCornerShape(PyDim.composerCorner))
                .background(colors.cardBackground)
                .clickable { searching = true }
                .semantics {
                    role = Role.Button
                    contentDescription = tr("搜索联系人、群聊、消息")
                }
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = PyIcons.search,
                contentDescription = null,
                tint = colors.secondaryText,
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = tr("搜索联系人、群聊、消息"),
                style = type.body,
                color = colors.secondaryText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        // 分类筛选条（对齐 client-ui conversation-filter-bar：多选胶囊，空 = 全部）。
        // 只过滤显示，不改任何服务端或本机数据。
        Row(
            Modifier
                .fillMaxWidth()
                .padding(top = 8.dp, bottom = 4.dp)
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = PyDim.pagePadding),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            PyFilterPill(
                label = tr("全部"),
                selected = filter.isEmpty() && !unreadOnly,
                onClick = {
                    unreadOnly = false
                    controller.clearFilter()
                },
            )
            PyFilterPill(
                label = tr("未读"),
                selected = unreadOnly,
                badgeCount = totalUnread,
                onClick = { unreadOnly = !unreadOnly },
            )
            ConversationCategory.values().forEach { category ->
                PyFilterPill(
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
                is InboxState.Restoring, InboxState.Idle -> InboxSkeletonList()
                is InboxState.Paused -> Column(
                    Modifier.fillMaxWidth().padding(start = PyDim.pagePadding, top = 24.dp, end = PyDim.pagePadding),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        tr("已暂停：切到后台时连接被关闭，返回应用后自动恢复。"),
                        style = type.body,
                        color = colors.secondaryText,
                    )
                    PySecondaryButton(
                        text = tr("立即恢复"),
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
                            text = tr("重试"),
                            onClick = { controller.restore() },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                is InboxState.Connected -> {
                    val threads = displayThreads
                    when {
                        // 列表还没同步下来：加载中用骨架行，否则维持空态。
                        state.threads.isEmpty() -> if (state.loading) {
                            InboxSkeletonList()
                        } else {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                PyEmptyState(
                                    icon = PyIcons.messages,
                                    title = tr("暂无可显示的消息。"),
                                )
                            }
                        }
                        // 有会话但当前分类或未读筛选筛不进任何一条：筛选空态。
                        threads.isEmpty() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            PyEmptyState(
                                icon = PyIcons.messages,
                                title = if (unreadOnly) tr("暂无未读会话。") else tr("该分类下暂无会话。"),
                            )
                        }
                        else -> {
                            // 外层 Column 避免刷新失败行与 PullToRefreshBox 重叠。
                            Column(Modifier.fillMaxSize()) {
                                RefreshFailureRow(
                                    notice = controller.refreshNotice,
                                    onRetry = { controller.refresh() },
                                )
                                @OptIn(ExperimentalMaterial3Api::class)
                                PullToRefreshBox(
                                    isRefreshing = controller.refreshing,
                                    onRefresh = { controller.refresh() },
                                    modifier = Modifier.fillMaxWidth().weight(1f),
                                ) {
                                    LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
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
                                                    draftPreview = controller.draftPreviews[thread.id],
                                                    onMarkRead = { controller.markThreadRead(thread.id) },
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
                                                    // 行间分隔线（0.5dp / separator）：左侧与文字首列对齐，右侧贴边。
                                                    PyRowDivider(
                                                        Modifier
                                                            .background(colors.cardBackground)
                                                            .padding(start = PyDim.pagePadding + PyDim.avatar + PyDim.rowSpacing),
                                                    )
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
        }
    }
}

/** 首屏同步时的骨架占位行，避免单调的转圈+文字。 */
@Composable
private fun InboxSkeletonList() {
    val placeholder = PyTheme.colors.separator.copy(alpha = 0.45f)
    Column(
        Modifier
            .fillMaxSize()
            .padding(horizontal = PyDim.pagePadding, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        repeat(6) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(PyDim.rowSpacing),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier
                        .size(PyDim.avatar)
                        .clip(RoundedCornerShape(PyDim.avatar * PyDim.avatarCornerRatio))
                        .background(placeholder),
                )
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(
                        Modifier
                            .fillMaxWidth(0.45f)
                            .height(14.dp)
                            .clip(RoundedCornerShape(4.dp))
                            .background(placeholder),
                    )
                    Box(
                        Modifier
                            .fillMaxWidth(0.8f)
                            .height(12.dp)
                            .clip(RoundedCornerShape(4.dp))
                            .background(placeholder.copy(alpha = 0.35f)),
                    )
                }
            }
        }
    }
}

/** 一次待完成的「转发目标」选择：摘要只用于展示，结果通过 [gate] 交回发起方。 */
private class ForwardRequest(
    val rows: List<ChatRow>,
    val summary: String,
    val gate: CompletableDeferred<String?>,
)

/**
 * 转发目标选择框（基于 PyDialog，支持搜索过滤 + 头像展示 + 二次确认防误发）。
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
    var query by remember { mutableStateOf("") }
    var confirming by remember { mutableStateOf<Conversation?>(null) }
    val filtered = remember(threads, query) {
        val needle = query.trim().lowercase()
        if (needle.isEmpty()) threads
        else threads.filter { it.title.lowercase().contains(needle) || it.id.lowercase().contains(needle) }
    }

    PyDialog(
        title = if (confirming == null) tr("转发到") else tr("确认转发"),
        onDismiss = onCancel,
        size = PyDialogSize.Md,
        padded = false,
    ) {
        val target = confirming
        if (target != null) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(PyDim.pagePadding),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(PyDim.rowSpacing),
                ) {
                    PyAvatar(id = target.id, label = target.title, size = 40.dp)
                    Column(Modifier.weight(1f)) {
                        Text(target.title, style = type.headline, color = colors.primaryText, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(tr("发送给此会话"), style = type.caption, color = colors.secondaryText)
                    }
                }
                Box(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(PyDim.smallCorner))
                        .background(colors.groupedBackground)
                        .padding(12.dp),
                ) {
                    Text(
                        text = summary,
                        style = type.footnote,
                        color = colors.secondaryText,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    PySecondaryButton(
                        text = tr("重选"),
                        onClick = { confirming = null },
                        modifier = Modifier.weight(1f),
                    )
                    PyPrimaryButton(
                        text = tr("发送"),
                        onClick = { onPick(target.id) },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        } else {
            Column(Modifier.fillMaxWidth()) {
                Text(
                    text = summary,
                    style = type.footnote,
                    color = colors.secondaryText,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 4.dp),
                )
                PySearchField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = tr("搜索会话"),
                    modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 8.dp),
                )
                if (filtered.isEmpty()) {
                    Text(
                        text = if (threads.isEmpty()) tr("暂无可转发的会话。") else tr("没有匹配的会话。"),
                        style = type.body,
                        color = colors.secondaryText,
                        modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 16.dp),
                    )
                } else {
                    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 320.dp)) {
                        items(filtered, key = { it.id }) { thread ->
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clickable { confirming = thread }
                                    .padding(horizontal = PyDim.pagePadding, vertical = PyDim.rowVertical + 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(PyDim.rowSpacing),
                            ) {
                                PyAvatar(id = thread.id, label = thread.title, size = 36.dp)
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        thread.title,
                                        style = type.body,
                                        color = colors.primaryText,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (thread.preview.isNotEmpty()) {
                                        Text(
                                            text = thread.preview,
                                            style = type.footnote,
                                            color = colors.secondaryText,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                            PyRowDivider(Modifier.padding(start = PyDim.pagePadding + 36.dp + PyDim.rowSpacing))
                        }
                    }
                }
                Spacer(Modifier.height(4.dp))
                PySecondaryButton(
                    text = tr("取消"),
                    onClick = onCancel,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = PyDim.pagePadding, vertical = 8.dp),
                )
            }
        }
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
            .padding(start = PyDim.pagePadding, end = 4.dp, top = 4.dp, bottom = 4.dp),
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
        Box(
            modifier = Modifier
                .heightIn(min = PyDim.minTouch)
                .clip(RoundedCornerShape(percent = 50))
                .clickable(onClick = onRetry)
                .padding(horizontal = 12.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = tr("重试"),
                style = type.footnote,
                color = colors.accent,
            )
        }
    }
}

/** A chat link card opened in the in-app web viewer; the scene and peer ride along to the A8Key request. */
private data class WebLinkTarget(
    val url: String,
    val title: String?,
    val scene: WebScene,
    val peerID: String?,
)
