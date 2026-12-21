package dev.agentwechat.litetalk.moments

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.agentwechat.litetalk.pyui.PyAvatar
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyEmptyState
import dev.agentwechat.litetalk.pyui.PyGroupedCard
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyLargeTitle
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PyTheme
import dev.agentwechat.litetalk.pyui.PyUnreadBadge
import dev.agentwechat.litetalk.web.WebScene
import dev.agentwechat.litetalk.web.WeChatWebScreen
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import dev.agentwechat.litetalk.moments.retention.MomentsRetentionCopy
import dev.agentwechat.litetalk.moments.retention.MomentsRetentionPolicy
import dev.agentwechat.litetalk.moments.retention.MomentsRetentionStore
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date
import kotlin.coroutines.coroutineContext
import dev.agentwechat.litetalk.i18n.tr

/**
 * Host injects account/generation, checks the live session lease, and serializes native calls.
 * The host must key this composition by its session generation, including same-account reconnects.
 *
 * [onBack] is null when this page is a tab root: the feed then shows no back button and does not
 * intercept the system back key. Pushed pages (动态详情 / 作者朋友圈) always keep their own back.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MomentsScreen(
    account: String,
    call: suspend (JSONObject) -> JSONObject,
    onBack: (() -> Unit)? = null,
    interactions: MomentsInteractionsController? = null,
    publish: MomentsPublishTransport? = null,
    media: MomentsMediaTransport? = null,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val latestCall by rememberUpdatedState(call)
    val context = LocalContext.current
    val retention = remember(account) { MomentsRetentionStore(context.applicationContext) }
    val state = remember(account) { MomentsReadState(account, retention) }
    var author by remember(account) { mutableStateOf<MomentsAuthorState?>(null) }
    val latestAuthor by rememberUpdatedState(author)
    DisposableEffect(retention) { onDispose { retention.close() } }
    var composerOpen by remember(account) { mutableStateOf(false) }
    val ledger = remember(account) {
        MomentsPublishLedger(account, PreferencesMomentsPublishJournal(context, account))
    }
    val publisher = remember(account, publish) {
        publish?.let { transport ->
            MomentsPublisher(
                account = account,
                ledger = ledger,
                transport = transport,
                platformContext = { MomentsPlatformContext.build(context, System.currentTimeMillis() / 1000) },
            )
        }
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(state, lifecycle, interactions) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) state.cancel()
            if (event == Lifecycle.Event.ON_STOP) interactions?.cancel()
            if (event == Lifecycle.Event.ON_STOP) latestAuthor?.setActive(false)
            if (event == Lifecycle.Event.ON_START) latestAuthor?.setActive(true)
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); state.cancel(); interactions?.cancel(); latestAuthor?.setActive(false) }
    }
    LaunchedEffect(state) {
        val cached = withContext(Dispatchers.IO) { runCatching { retention.cachedSnapshot(account) }.getOrNull() }
        if (cached != null) state.restoreCached(cached)
        state.loadFeed(scope, { latestCall(it) }, "refresh")
    }
    val activePublisher = publisher
    if (composerOpen && activePublisher != null) {
        BackHandler(onBack = { if (!activePublisher.busy) { activePublisher.cancel(); composerOpen = false } })
        MomentsComposerScreen(
            ledger = ledger,
            publisher = activePublisher,
            onPublished = {
                composerOpen = false
                state.notePublished(tr("朋友圈已发布（本机缓存稍后将自动同步）。"))
                state.loadFeed(scope, { latestCall(it) }, "force_refresh")
            },
            onClose = { activePublisher.cancel(); composerOpen = false },
            modifier = modifier,
        )
        return
    }
    var webTarget by remember(account) { mutableStateOf<String?>(null) }
    val openWeb = webTarget
    if (openWeb != null) {
        WeChatWebScreen(
            initialURL = openWeb,
            account = account,
            call = { latestCall(it) },
            onDismiss = { webTarget = null },
            modifier = modifier,
            scene = WebScene.Moments,
        )
        return
    }
    val thumbnails = remember(account) { MomentThumbnailCache() }
    var viewer by remember(account) { mutableStateOf<Pair<List<MomentViewerItem>, Int>?>(null) }
    val openViewer = viewer
    val mediaTransport = media
    if (openViewer != null && mediaTransport != null) {
        MomentMediaViewer(items = openViewer.first, initial = openViewer.second, transport = mediaTransport, onDismiss = { viewer = null })
        return
    }
    val openMedia: ((MomentViewerItem) -> Unit)? = mediaTransport?.let { { item -> viewer = listOf(item) to 0 } }
    var inboxOpen by remember(account) { mutableStateOf(false) }
    if (inboxOpen && interactions != null) {
        BackHandler(onBack = { inboxOpen = false })
        MomentsInteractionsScreen(
            state = interactions.state,
            markingRead = interactions.markingRead,
            message = interactions.message,
            onBack = { inboxOpen = false },
            onMarkAllRead = interactions::markAllRead,
            onClear = interactions::clearLocal,
            onOpen = { interaction ->
                scope.launch {
                    // 先把已读写回台账，失败就不跳转。
                    if (interactions.markRead(interaction.id)) {
                        inboxOpen = false
                        state.openPostById(scope, { latestCall(it) }, interaction.postID)
                    }
                }
            },
            modifier = modifier,
        )
        return
    }
    fun openAuthor(post: MomentPost) {
        state.cancel()
        author?.setActive(false)
        author = MomentsAuthorState(account, post.publisher, post.author).also {
            it.setActive(lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
            it.load(scope, { payload -> latestCall(payload) })
        }
    }
    if (author != null) {
        val page = author!!
        MomentsAuthorPanel(
            state = page,
            onBack = { page.setActive(false); author = null },
            refresh = { page.load(scope, { latestCall(it) }) },
            more = { page.load(scope, { latestCall(it) }, append = true) },
            onOpenShare = { url -> webTarget = url },
            thumbnails = thumbnails,
            transport = mediaTransport,
            onOpenMedia = openMedia,
            modifier = modifier,
            autoLoad = { nearEnd -> page.autoLoadMore(nearEnd, scope) { latestCall(it) } },
        )
        return
    }
    fun back() {
        state.cancel()
        if (state.selected != null) state.closeDetail() else onBack?.invoke()
    }
    // 标签根页面（动态列表）不拦截系统返回；只有推入的动态详情才返回上一层。
    if (onBack != null || state.selected != null) BackHandler(onBack = ::back)

    val colors = PyTheme.colors
    val type = PyTheme.type
    val selected = state.selected
    var replyTo by remember { mutableStateOf<MomentComment?>(null) }
    var confirmDeletePost by remember { mutableStateOf(false) }
    var confirmLocalDelete by remember { mutableStateOf(false) }
    var confirmDeleteComment by remember { mutableStateOf<MomentComment?>(null) }
    // 详情换了动态或换了版本后，旧的回复目标不再可信。
    LaunchedEffect(state.selected?.id, state.detail?.version) { replyTo = null }
    Column(modifier.fillMaxSize()) {
        if (selected == null) {
            PyLargeTitle(
                title = tr("朋友圈"),
                actions = {
                    if (publish != null) {
                        IconButton(onClick = { composerOpen = true }) {
                            Icon(
                                imageVector = PyIcons.compose,
                                contentDescription = tr("发表朋友圈"),
                                tint = colors.accent,
                            )
                        }
                    }
                    if (interactions != null) {
                        BadgedBox(badge = { PyUnreadBadge(count = interactions.unreadCount) }) {
                            IconButton(onClick = { inboxOpen = true; interactions.sync() }) {
                                Icon(
                                    imageVector = PyIcons.messages,
                                    contentDescription = tr("互动消息"),
                                    tint = colors.accent,
                                )
                            }
                        }
                    }
                    if (state.busy) {
                        IconButton(onClick = state::cancel) {
                            Icon(
                                imageVector = PyIcons.close,
                                contentDescription = tr("停止读取"),
                                tint = colors.accent,
                            )
                        }
                    } else {
                        IconButton(onClick = { state.refresh(scope) { latestCall(it) } }) {
                            Icon(
                                imageVector = PyIcons.refresh,
                                contentDescription = tr("刷新"),
                                tint = colors.accent,
                            )
                        }
                    }
                },
            )
        } else {
            PyInlineTopBar(title = tr("动态详情"), onBack = ::back)
        }
        if (mediaTransport == null) {
            Text(
                tr("图片、视频与评论媒体尚未接入当前会话的下载通道。"),
                style = type.footnote,
                color = colors.secondaryText,
                modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 4.dp),
            )
        }
        state.error?.let { message ->
            if (state.failedMode == "more") {
                // 续页失败只在列表尾部给出一行可重试的错误行（对齐 client-ui 的哨兵错误行）。
            } else if (!state.busy) {
                MomentsErrorRow(
                    message = message,
                    onRetry = {
                        if (selected != null) state.loadDetail(scope, { latestCall(it) }, selected)
                        else state.retry(scope) { latestCall(it) }
                    },
                    modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 4.dp),
                )
            } else {
                Text(message, style = type.footnote, color = colors.destructive, modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 4.dp))
            }
        }
        state.notice?.let {
            Text(it, style = type.footnote, color = colors.secondaryText, modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 4.dp))
        }
        state.publishNotice?.let {
            Text(it, style = type.footnote, color = colors.secondaryText, modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 4.dp))
        }
        if (state.busy) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                CircularProgressIndicator(Modifier.size(20.dp))
                Text(tr("正在读取…"), style = type.footnote, color = colors.secondaryText)
            }
        }
        if (selected != null) {
            val post = state.detail ?: selected
            val canWrite = state.detail != null && !state.busy && !state.writing && !state.writeLocked
            LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f),
                contentPadding = PaddingValues(bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item {
                    PyGroupedCard(Modifier.padding(horizontal = PyDim.pagePadding)) {
                        MomentActionRow(
                            title = tr("重新读取详情"),
                            onClick = { state.loadDetail(scope, { latestCall(it) }, selected) },
                            enabled = !state.busy,
                            icon = PyIcons.refresh,
                        )
                        PyRowDivider()
                        MomentActionRow(
                            title = if (post.author.isBlank()) tr("查看作者朋友圈") else tr("查看 {0} 的朋友圈", post.author),
                            onClick = { openAuthor(post) },
                            enabled = !state.busy && post.publisher.isNotBlank(),
                            icon = PyIcons.moments,
                        )
                        PyRowDivider()
                        MomentActionRow(
                            title = MomentsRetentionCopy.deleteLocalAction(),
                            onClick = { confirmLocalDelete = true },
                            enabled = !state.busy,
                            icon = PyIcons.delete,
                        )
                        if (state.busy) {
                            PyRowDivider()
                            MomentActionRow(title = tr("停止读取"), onClick = state::cancel, icon = PyIcons.close, chevron = false)
                        }
                    }
                }
                item {
                    MomentsWritePanel(
                        account = account,
                        post = post,
                        canWrite = canWrite,
                        writing = state.writing,
                        locked = state.writeLocked,
                        message = state.writeMessage,
                        replyTo = replyTo,
                        onReplyTo = { replyTo = it },
                        onSubmit = { operation, request, onAccepted ->
                            state.submit(scope, { latestCall(it) }, post, operation, request, onAccepted)
                        },
                        onReload = { state.loadDetail(scope, { latestCall(it) }, selected) },
                        onDeletePost = { confirmDeletePost = true },
                        modifier = Modifier.padding(horizontal = PyDim.pagePadding),
                    )
                }
                item {
                    Text(
                        if (state.detail == null) tr("以下为列表中已读取的内容；详情尚未成功读取。") else tr("已读取服务端详情。"),
                        style = type.footnote,
                        color = colors.secondaryText,
                        modifier = Modifier.padding(horizontal = PyDim.pagePadding),
                    )
                }
                item {
                    MomentCard(modifier = Modifier.padding(horizontal = PyDim.pagePadding)) {
                        Column(
                            Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            MomentBody(
                                post, expanded = true, onOpenShare = { url -> webTarget = url },
                                thumbnails = thumbnails, transport = mediaTransport, onOpenMedia = openMedia,
                            )
                        }
                    }
                }
                item {
                    MomentCard(modifier = Modifier.padding(horizontal = PyDim.pagePadding)) {
                        Column(
                            Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding, vertical = PyDim.rowVertical),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(tr("点赞 {0}", post.likeCount?.toString() ?: "数量未知"), style = type.subheadline, color = colors.primaryText)
                            if (post.likes.isNotEmpty()) {
                                SelectionContainer {
                                    Text(post.likes.joinToString("、"), style = type.footnote, color = colors.secondaryText)
                                }
                            }
                        }
                    }
                }
                item {
                    Column(
                        Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(tr("评论 {0} · 已返回 {1} 条", post.commentCount?.toString() ?: "数量未知", post.comments.size), style = type.subheadline, color = colors.primaryText)
                        Text(tr("仅展示当前账号可读取、服务端本次返回的互动。"), style = type.footnote, color = colors.secondaryText)
                    }
                }
                itemsIndexed(post.comments) { index, comment ->
                    MomentCard(
                        isFirst = index == 0,
                        isLast = index == post.comments.lastIndex,
                        modifier = Modifier.padding(horizontal = PyDim.pagePadding),
                    ) {
                        CommentRow(
                            comment = comment,
                            post = post,
                            canReply = canWrite && MomentsWrites.replyProblem(post, comment) == null,
                            canDelete = canWrite && MomentsWrites.deleteCommentProblem(post, comment, account) == null,
                            onReply = { replyTo = comment },
                            onDelete = { confirmDeleteComment = comment },
                            commentIndex = index,
                            thumbnails = thumbnails,
                            transport = mediaTransport,
                            onOpenMedia = openMedia,
                        )
                    }
                }
                item {
                    SelectionContainer {
                        Text(tr("动态编号 {0}", post.id), style = type.caption, color = colors.secondaryText, modifier = Modifier.padding(horizontal = PyDim.pagePadding))
                    }
                }
            }
        } else {
            val snapshot = state.snapshot
            val listState = rememberLazyListState()
            // 滚到接近末尾时自动续页；判定本体是纯函数，Compose 只负责把「是否接近末尾」喂进去。
            LaunchedEffect(listState, state) {
                snapshotFlow { state.autoLoadGate(listState.nearListEnd()) }
                    .collect { gate ->
                        if (shouldTriggerAutoLoad(gate)) state.autoLoadMore(gate.nearEnd, scope) { latestCall(it) }
                    }
            }
            PullToRefreshBox(
                isRefreshing = state.refreshing,
                onRefresh = { state.refresh(scope) { latestCall(it) } },
                modifier = Modifier.fillMaxWidth().weight(1f),
            ) {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(bottom = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    item {
                        Column(
                            Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(tr("已读 {0} 条", snapshot?.posts?.size ?: 0), style = type.footnote, color = colors.secondaryText)
                            if (snapshot?.limited == true) Text(tr("已达本次显示上限（最多 500 条），可刷新读取最新动态。"), style = type.footnote, color = colors.secondaryText)
                            if (snapshot != null && !snapshot.more && !snapshot.limited) Text(tr("本次未返回更多动态，可刷新重试。"), style = type.footnote, color = colors.secondaryText)
                            if (state.needsRefresh && snapshot != null) Text(tr("读取中断或失败后，请先刷新以重新建立分页。"), style = type.footnote, color = colors.secondaryText)
                        }
                    }
                    if (snapshot?.posts.isNullOrEmpty()) item {
                        PyEmptyState(
                            icon = PyIcons.momentsAperture,
                            title = if (state.busy) tr("正在读取动态…") else tr("本次尚未返回动态。可刷新重试；空结果不代表朋友圈为空。"),
                        )
                    }
                    items(snapshot?.posts.orEmpty(), key = { it.id }) { post ->
                        MomentCard(modifier = Modifier.padding(horizontal = PyDim.pagePadding)) {
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clickable(enabled = !state.busy) { state.loadDetail(scope, { latestCall(it) }, post) }
                                    .padding(PyDim.pagePadding),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalAlignment = Alignment.Top,
                            ) {
                                PyAvatar(
                                    id = post.publisher,
                                    label = post.author,
                                    size = 40.dp,
                                    modifier = Modifier.clickable(enabled = !state.busy) { openAuthor(post) },
                                )
                                Column(
                                    Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(
                                        text = post.author,
                                        style = type.headline,
                                        color = colors.accent,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.clickable(enabled = !state.busy) { openAuthor(post) },
                                    )
                                    if (post.deleted) {
                                        Text(
                                            tr("该动态已被服务端标记删除，以下为已读取的内容。"),
                                            style = type.footnote,
                                            color = colors.destructive,
                                        )
                                    }
                                    if (post.content.isNotBlank()) {
                                        Text(
                                            post.content,
                                            style = type.body,
                                            color = colors.primaryText,
                                            maxLines = 6,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    val shareUrl = post.shareUrl
                                    if (post.shareTitle.isNotBlank() || post.mediaCount > 0) {
                                        Column(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clip(RoundedCornerShape(PyDim.smallCorner))
                                                .background(colors.groupedBackground)
                                                .then(if (shareUrl != null) Modifier.clickable { webTarget = shareUrl } else Modifier)
                                                .padding(10.dp),
                                            verticalArrangement = Arrangement.spacedBy(2.dp),
                                        ) {
                                            if (post.shareTitle.isNotBlank()) {
                                                Text(
                                                    text = tr("分享 · {0}", post.shareTitle),
                                                    style = type.subheadline,
                                                    color = colors.primaryText,
                                                    maxLines = 2,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                                if (post.shareSubtitle.isNotBlank()) {
                                                    Text(post.shareSubtitle, style = type.caption, color = colors.secondaryText, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                                }
                                                if (post.shareSource.isNotBlank()) {
                                                    Text(post.shareSource, style = type.caption, color = colors.secondaryText)
                                                }
                                            }
                                            MomentMediaGrid(
                                                post, expanded = false, thumbnails = thumbnails, transport = mediaTransport,
                                                onOpen = openMedia, modifier = Modifier.padding(top = 4.dp),
                                            )
                                        }
                                    }
                                    if (post.content.isBlank() && post.shareTitle.isBlank() && post.mediaCount == 0) {
                                        Text(tr("该动态没有可展示的文字或媒体。"), style = type.footnote, color = colors.secondaryText)
                                    }
                                    if (post.location.isNotBlank()) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                                        ) {
                                            Icon(
                                                imageVector = PyIcons.location,
                                                contentDescription = null,
                                                tint = colors.secondaryText,
                                                modifier = Modifier.size(13.dp),
                                            )
                                            Text(post.location, style = type.caption, color = colors.secondaryText)
                                        }
                                    }
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Text(
                                            momentDate(post.createdAt),
                                            style = type.caption,
                                            color = colors.tertiaryText,
                                            modifier = Modifier.weight(1f),
                                        )
                                        Text(
                                            tr("{0} 赞 · {1} 评", post.likeCount?.toString() ?: "?", post.commentCount?.toString() ?: "?"),
                                            style = type.caption2,
                                            color = colors.secondaryText,
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(percent = 50))
                                                .background(colors.groupedBackground)
                                                .padding(horizontal = 8.dp, vertical = 3.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                    item {
                        Column(
                            Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (state.loadingMore) MomentsLoadingRow(tr("正在加载更多…"))
                            state.error?.takeIf { state.failedMode == "more" && !state.busy && snapshot != null }?.let { message ->
                                MomentsErrorRow(message, onRetry = { state.retry(scope) { latestCall(it) } })
                            }
                            // 手动按钮保留为兜底：自动加载与它共用 busy 保护，不会重复触发。
                            PySecondaryButton(
                                text = tr("加载更多"),
                                onClick = { state.loadFeed(scope, { latestCall(it) }, "more") },
                                modifier = Modifier.fillMaxWidth(),
                                enabled = !state.busy && snapshot?.more == true && !state.needsRefresh,
                            )
                        }
                    }
                }
            }
        }
    }
    if (confirmLocalDelete && selected != null) {
        val target = state.detail ?: selected
        AlertDialog(
            onDismissRequest = { confirmLocalDelete = false },
            title = { Text(MomentsRetentionCopy.deleteLocalTitle()) },
            text = { Text(MomentsRetentionCopy.deleteLocalConfirmation()) },
            confirmButton = {
                TextButton(onClick = {
                    confirmLocalDelete = false
                    scope.launch {
                        val hidden = withContext(Dispatchers.IO) {
                            runCatching { retention.hide(account, target.id) }.getOrDefault(false)
                        }
                        if (hidden) state.localRemove(target.id) else state.localRemoveFailed()
                    }
                }) { Text(MomentsRetentionCopy.deleteLocalAction()) }
            },
            dismissButton = { TextButton(onClick = { confirmLocalDelete = false }) { Text(tr("取消")) } },
        )
    }
    val pendingComment = confirmDeleteComment
    if (selected != null && (confirmDeletePost || pendingComment != null)) {
        val post = state.detail ?: selected
        if (pendingComment != null) {
            AlertDialog(
                onDismissRequest = { confirmDeleteComment = null },
                title = { Text(tr("删除这条评论？")) },
                text = { Text(tr("删除后无法恢复。")) },
                confirmButton = {
                    TextButton(onClick = {
                        confirmDeleteComment = null
                        val operation = MomentsWrites.newOperation()
                        state.submit(scope, { latestCall(it) }, post, operation, MomentsWrites.deleteComment(account, operation, post, pendingComment))
                    }) { Text(tr("删除")) }
                },
                dismissButton = { TextButton(onClick = { confirmDeleteComment = null }) { Text(tr("取消")) } },
            )
        } else {
            AlertDialog(
                onDismissRequest = { confirmDeletePost = false },
                title = { Text(tr("删除这条动态？")) },
                text = { Text(tr("删除后无法恢复，列表中也会移除这条动态。")) },
                confirmButton = {
                    TextButton(onClick = {
                        confirmDeletePost = false
                        val operation = MomentsWrites.newOperation()
                        state.submit(scope, { latestCall(it) }, post, operation, MomentsWrites.deletePost(account, operation, post))
                    }) { Text(tr("删除")) }
                },
                dismissButton = { TextButton(onClick = { confirmDeletePost = false }) { Text(tr("取消")) } },
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MomentsAuthorPanel(
    state: MomentsAuthorState,
    onBack: () -> Unit,
    refresh: () -> Unit,
    more: () -> Unit,
    onOpenShare: ((String) -> Unit)? = null,
    thumbnails: MomentThumbnailCache,
    transport: MomentsMediaTransport?,
    onOpenMedia: ((MomentViewerItem) -> Unit)?,
    modifier: Modifier,
    autoLoad: (Boolean) -> Unit = {},
) {
    BackHandler(onBack = onBack)
    val colors = PyTheme.colors
    val type = PyTheme.type
    val listState = rememberLazyListState()
    LaunchedEffect(listState, state) {
        snapshotFlow { state.autoLoadGate(listState.nearListEnd()) }
            .collect { gate -> if (shouldTriggerAutoLoad(gate)) autoLoad(gate.nearEnd) }
    }
    Column(modifier.fillMaxSize()) {
        PyInlineTopBar(title = tr("{0} 的朋友圈", state.title), onBack = onBack)
        Text(state.username, style = type.footnote, color = colors.secondaryText, modifier = Modifier.padding(horizontal = PyDim.pagePadding))
        if (transport == null) {
            Text(
                tr("图片、视频与评论媒体尚未接入当前会话的下载通道。"),
                style = type.footnote,
                color = colors.secondaryText,
                modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 4.dp),
            )
        }
        state.error?.let { message ->
            if (!state.busy && state.failedMode != "more") {
                MomentsErrorRow(
                    message = message,
                    onRetry = refresh,
                    modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 4.dp),
                )
            } else {
                Text(message, style = type.footnote, color = colors.destructive, modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 4.dp))
            }
        }
        if (state.tips.isNotBlank()) {
            Text(state.tips, style = type.footnote, color = colors.secondaryText, modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 4.dp))
        }
        PullToRefreshBox(
            isRefreshing = state.refreshing,
            onRefresh = refresh,
            modifier = Modifier.fillMaxWidth().weight(1f),
        ) {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item {
                    PyGroupedCard(Modifier.padding(horizontal = PyDim.pagePadding)) {
                        MomentActionRow(title = tr("刷新作者朋友圈"), onClick = refresh, enabled = !state.busy, icon = PyIcons.refresh)
                        if (state.busy) {
                            PyRowDivider()
                            MomentActionRow(title = tr("停止读取"), onClick = state::cancel, icon = PyIcons.close, chevron = false)
                        }
                    }
                }
                if (state.posts.isEmpty()) item {
                    PyEmptyState(icon = PyIcons.moments, title = if (state.busy) tr("正在读取…") else tr("本次未返回可见动态；不代表该作者没有朋友圈。"))
                }
                items(state.posts, key = { it.id }) { post ->
                    MomentCard(modifier = Modifier.padding(horizontal = PyDim.pagePadding)) {
                        Column(
                            Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            MomentBody(
                                post, expanded = true, onOpenShare = onOpenShare,
                                thumbnails = thumbnails, transport = transport, onOpenMedia = onOpenMedia,
                            )
                            if (post.likes.isNotEmpty()) Text(tr("赞：{0}", post.likes.joinToString("、")), style = type.footnote, color = colors.secondaryText)
                            Text(tr("{0} 赞 · {1} 评论", post.likeCount?.toString() ?: "未知", post.commentCount?.toString() ?: "未知"), style = type.footnote, color = colors.secondaryText)
                        }
                        post.comments.forEachIndexed { index, comment ->
                            PyRowDivider()
                            CommentRow(comment, post, commentIndex = index, thumbnails = thumbnails, transport = transport, onOpenMedia = onOpenMedia)
                        }
                    }
                }
                item {
                    Column(
                        Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (state.loadingMore) MomentsLoadingRow(tr("正在加载更多…"))
                        state.error?.takeIf { state.failedMode == "more" && !state.busy && state.posts.isNotEmpty() }?.let { message ->
                            MomentsErrorRow(message, onRetry = refresh)
                        }
                        if (state.limited) Text(tr("已达 500 条显示上限，请刷新查看最新动态。"), style = type.footnote, color = colors.secondaryText)
                        else if (!state.more && state.posts.isNotEmpty()) Text(tr("本次未返回更多可见动态。"), style = type.footnote, color = colors.secondaryText)
                        // 手动按钮保留为兜底：自动加载与它共用 busy/游标保护，不会重复触发。
                        PySecondaryButton(
                            text = tr("加载更多"),
                            onClick = more,
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !state.busy && state.more && !state.blocked && !state.limited,
                        )
                    }
                }
            }
        }
    }
}

/** 分组卡片里的一行操作：accent 文字 + 可选图标 + 右侧 chevron；禁用时变灰。 */
@Composable
internal fun MomentActionRow(
    title: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    icon: ImageVector? = null,
    chevron: Boolean = true,
) {
    val colors = PyTheme.colors
    val tint = if (enabled) colors.accent else colors.tertiaryText
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = PyDim.pagePadding, vertical = PyDim.rowVertical),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(8.dp))
        }
        Text(
            text = title,
            style = PyTheme.type.body,
            color = tint,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (chevron) Icon(PyIcons.chevronRight, contentDescription = null, tint = colors.tertiaryText, modifier = Modifier.size(16.dp))
    }
}

/** 卡片容器：cardBackground 底 + 15dp 圆角；[isFirst] / [isLast] 为 false 时该侧不裁圆角（连续卡片）。 */
@Composable
internal fun MomentCard(
    modifier: Modifier = Modifier,
    isFirst: Boolean = true,
    isLast: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    val shape = RoundedCornerShape(
        topStart = if (isFirst) PyDim.cardCorner else 0.dp,
        topEnd = if (isFirst) PyDim.cardCorner else 0.dp,
        bottomStart = if (isLast) PyDim.cardCorner else 0.dp,
        bottomEnd = if (isLast) PyDim.cardCorner else 0.dp,
    )
    Column(modifier.fillMaxWidth().clip(shape).background(PyTheme.colors.cardBackground), content = content)
}

@Composable
private fun MomentBody(
    post: MomentPost,
    expanded: Boolean,
    onOpenShare: ((String) -> Unit)? = null,
    thumbnails: MomentThumbnailCache,
    transport: MomentsMediaTransport?,
    onOpenMedia: ((MomentViewerItem) -> Unit)?,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    Text(post.author, style = type.headline, color = colors.accent)
    Text(momentDate(post.createdAt), style = type.caption, color = colors.secondaryText)
    if (expanded && post.author != post.publisher) Text(post.publisher, style = type.caption, color = colors.secondaryText)
    if (post.deleted) Text(tr("该动态已被服务端标记删除，以下为已读取的内容。"), style = type.footnote, color = colors.destructive)
    if (post.content.isNotBlank()) {
        if (expanded) SelectionContainer { Text(post.content, style = type.body, color = colors.primaryText) }
        else Text(post.content, style = type.body, color = colors.primaryText, maxLines = 6, overflow = TextOverflow.Ellipsis)
    }
    if (post.shareTitle.isNotBlank()) {
        val shareUrl = post.shareUrl
        Column(
            modifier = if (shareUrl != null && onOpenShare != null) Modifier.clickable { onOpenShare(shareUrl) } else Modifier,
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(tr("分享 · {0}", post.shareTitle), style = type.subheadline, color = colors.primaryText)
            if (post.shareSubtitle.isNotBlank()) Text(post.shareSubtitle, style = type.footnote, color = colors.secondaryText)
            if (post.shareSource.isNotBlank()) Text(post.shareSource, style = type.footnote, color = colors.secondaryText)
        }
    }
    MomentMediaGrid(post, expanded, thumbnails, transport, onOpenMedia)
    if (post.content.isBlank() && post.shareTitle.isBlank() && post.mediaCount == 0) Text(tr("该动态没有可展示的文字或媒体。"), style = type.footnote, color = colors.secondaryText)
    if (post.location.isNotBlank()) Text(post.location, style = type.footnote, color = colors.secondaryText)
}

@Composable
private fun CommentRow(
    comment: MomentComment,
    post: MomentPost,
    canReply: Boolean = false,
    canDelete: Boolean = false,
    onReply: () -> Unit = {},
    onDelete: () -> Unit = {},
    commentIndex: Int = 0,
    thumbnails: MomentThumbnailCache,
    transport: MomentsMediaTransport?,
    onOpenMedia: ((MomentViewerItem) -> Unit)?,
) {
    val target = comment.replyUsername.takeIf(String::isNotBlank)?.let { username ->
        post.comments.firstOrNull { it.username == username }?.author
            ?: if (post.publisher == username) post.author else username
    }
    val colors = PyTheme.colors
    val type = PyTheme.type
    Column(
        Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding, vertical = PyDim.rowVertical),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(comment.author + (target?.let { tr(" 回复 {0}", it) } ?: ""), style = type.subheadline, color = colors.secondaryText)
        if (comment.content.isNotBlank()) SelectionContainer { Text(comment.content, style = type.body, color = colors.primaryText) }
        if (transport == null && comment.imageCount > 0) Text(tr("{0} 张评论图片（暂不可查看）", comment.imageCount), style = type.footnote, color = colors.secondaryText)
        if (transport == null && comment.emojiDescriptions.isNotEmpty()) Text(tr("表情：{0}（暂不可查看）", comment.emojiDescriptions.joinToString("、")), style = type.footnote, color = colors.secondaryText)
        if (transport != null) MomentCommentMedia(post, commentIndex, comment, thumbnails, transport, onOpenMedia)
        Text(momentDate(comment.createdAt), style = type.caption, color = colors.tertiaryText)
        if (canReply || canDelete) {
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                if (canReply) {
                    Text(tr("回复"), style = type.footnote, color = colors.accent, modifier = Modifier.clickable(onClick = onReply))
                }
                if (canDelete) {
                    Text(tr("删除"), style = type.footnote, color = colors.destructive, modifier = Modifier.clickable(onClick = onDelete))
                }
            }
        }
    }
}

private fun momentDate(seconds: Long): String = if (seconds == 0L) tr("时间未知") else
    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(seconds * 1000))

/** 列表尾部是否进入预取范围；判定本体是纯函数 [isNearListEnd]，这里只负责从 Compose 读出可见项。 */
private fun LazyListState.nearListEnd(): Boolean {
    val info = layoutInfo
    return isNearListEnd(info.visibleItemsInfo.lastOrNull()?.index ?: -1, info.totalItemsCount)
}

/** 失败后的可重试错误行：保留已读内容，只在原位给出错误与重试入口（对应 client-ui 的 role=alert 行）。 */
@Composable
private fun MomentsErrorRow(message: String, onRetry: () -> Unit, modifier: Modifier = Modifier) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    Row(
        modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(PyIcons.warning, contentDescription = null, tint = colors.destructive, modifier = Modifier.size(18.dp))
        Text(message, style = type.footnote, color = colors.destructive, modifier = Modifier.weight(1f))
        Text(
            text = tr("重试"),
            style = type.footnote,
            color = colors.accent,
            modifier = Modifier
                .clickable(onClick = onRetry)
                .padding(horizontal = 12.dp, vertical = PyDim.rowVertical),
        )
    }
}

/** 尾部加载指示：与顶部「正在读取…」同一个 Material 组件，配色来自 PyTheme 注入的 MaterialTheme。 */
@Composable
private fun MomentsLoadingRow(label: String, modifier: Modifier = Modifier) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    Row(
        modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        CircularProgressIndicator(Modifier.size(20.dp))
        Spacer(Modifier.width(8.dp))
        Text(label, style = type.footnote, color = colors.secondaryText)
    }
}

internal class MomentsReadState(private val account: String, private val retention: MomentsRetentionStore? = null) {
    var snapshot by mutableStateOf<MomentsSnapshot?>(null); private set

    /** 离线首屏：只有当前还没有任何快照时才用本机留存填充。 */
    fun restoreCached(value: MomentsSnapshot) {
        if (snapshot == null) snapshot = value
    }

    private fun retained(feed: MomentsSnapshot): MomentsSnapshot =
        retention?.let { store -> runCatching { store.rememberFeed(account, feed).snapshot }.getOrNull() } ?: feed

    /** 从本机隐藏一条动态：只影响本机快照与留存库，不发起任何请求。 */
    fun localRemove(postId: String) {
        snapshot = snapshot?.let { MomentsRetentionPolicy.withoutPost(it, postId) }
        closeDetail()
        notice = MomentsRetentionCopy.deleteLocalNotice()
    }

    fun localRemoveFailed() {
        notice = MomentsRetentionCopy.deleteLocalFailedNotice()
    }
    var selected by mutableStateOf<MomentPost?>(null); private set
    var detail by mutableStateOf<MomentPost?>(null); private set
    var busy by mutableStateOf(false); private set
    var refreshing by mutableStateOf(false); private set
    var loadingMore by mutableStateOf(false); private set
    var needsRefresh by mutableStateOf(false); private set
    var error by mutableStateOf<String?>(null); private set
    var notice by mutableStateOf<String?>(null); private set
    /** 发表成功后的提示：独立于读取流程的 notice，避免被下一次读取清空。 */
    var publishNotice by mutableStateOf<String?>(null); private set
    /** 最近一次失败的读取类型："refresh"（含 force_refresh）、"more" 或 "detail"。 */
    var failedMode by mutableStateOf<String?>(null); private set
    var lastAutoCursor by mutableStateOf<String?>(null); private set
    /** 互动写入进行中；写入期间禁止读取与第二次写入。 */
    var writing by mutableStateOf(false); private set
    /** 上一次写入未确认生效：编辑入口锁定，直到重新读取详情成功。 */
    var writeLocked by mutableStateOf(false); private set
    var writeMessage by mutableStateOf<String?>(null); private set
    private var job: Job? = null
    private var token = 0L
    private var writeJob: Job? = null
    private var writeToken = 0L

    /**
     * 下一次续页游标的身份：当前窗口里最旧的一条动态。
     * Rust 的 `more` 就是从这个位置继续往前翻，窗口变化时它必然变化。
     */
    val autoCursor: String get() = snapshot?.posts?.lastOrNull()?.id.orEmpty()

    fun cancel() {
        token++
        job?.cancel(); job = null
        if (busy) { notice = tr("已停止读取，未完成响应不会应用。"); needsRefresh = true }
        busy = false; refreshing = false; loadingMore = false
        if (writing) {
            // 写入可能已在服务端生效；结果未知时只能锁定编辑，等待重新读取详情，绝不自动重试。
            writeToken++
            writeJob?.cancel(); writeJob = null
            writing = false
            writeLocked = true
            writeMessage = tr("写入已中断，结果未知；请重新读取详情确认，勿重复发送。")
        }
    }

    /** 发表成功后：记录提示并要求列表重新读取（服务端快照可能尚未同步）。 */
    fun notePublished(message: String) {
        publishNotice = message
        needsRefresh = true
    }

    fun closeDetail() {
        selected = null; detail = null; error = null; notice = null
        // 在途写入的回执不再应用到任何详情；它可能已在服务端生效，下次打开会重新读取详情。
        writeToken++
        writing = false
        writeLocked = false
        writeMessage = null
    }

    /**
     * 从互动收件箱跳到详情：此时只知道动态编号，其余字段等详情回包后再渲染。
     * 编号不是规范非 0 u64 时直接放弃（服务端一定拒绝）。
     */
    fun openPostById(scope: CoroutineScope, call: suspend (JSONObject) -> JSONObject, postID: String): Boolean {
        val canonical = postID.toULongOrNull()?.let { it != 0uL && it.toString() == postID } == true
        if (!canonical) { notice = tr("该互动指向的动态编号无效，无法打开。"); return false }
        cancel()
        loadDetail(scope, call, MomentPost(
            id = postID, publisher = "", author = "", createdAt = 0, content = "", location = "",
            mediaCount = 0, shareTitle = "", shareSource = "", likeCount = null, commentCount = null,
            likes = emptyList(), comments = emptyList(), deleted = false, version = "", liked = null,
        ))
        return true
    }

    private fun read(scope: CoroutineScope, mode: String, block: suspend (Long) -> Unit): Boolean {
        if (busy || writing || account.isBlank()) return false
        val request = ++token
        busy = true; error = null; notice = null; failedMode = null
        refreshing = mode != "more" && mode != "detail" && snapshot != null
        loadingMore = mode == "more"
        job = scope.launch {
            try { block(request) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                if (token == request) {
                    error = failure.message ?: tr("朋友圈读取失败，请重试。")
                    needsRefresh = true
                    failedMode = mode
                }
            } finally {
                if (token == request) { busy = false; refreshing = false; loadingMore = false; job = null }
            }
        }
        return true
    }

    fun loadFeed(scope: CoroutineScope, call: suspend (JSONObject) -> JSONObject, mode: String): Boolean {
        if (busy || (mode == "more" && (needsRefresh || snapshot?.more != true))) return false
        return read(scope, mode) { request ->
            val reply = call(JSONObject().put("action", "moments_feed").put("mode", mode))
            coroutineContext.ensureActive()
            if (token != request) return@read
            checkMomentsReply(reply, account, "moments_snapshot")
            val incoming = MomentsSnapshot.parse(reply.getJSONObject("moments"), account)
            snapshot = retained(incoming) // Rust returns the full accumulated window, not a single page.
            needsRefresh = false
        }
    }

    /**
     * 用户主动刷新（下拉或重试）：复用既有的 force_refresh 入口。
     * 读取期间旧窗口原样保留，失败时只给出可重试的错误行，不清空列表。
     */
    fun refresh(scope: CoroutineScope, call: suspend (JSONObject) -> JSONObject): Boolean {
        lastAutoCursor = null
        return loadFeed(scope, call, "force_refresh")
    }

    fun retry(scope: CoroutineScope, call: suspend (JSONObject) -> JSONObject): Boolean = refresh(scope, call)

    fun autoLoadGate(nearEnd: Boolean): AutoLoadGate = AutoLoadGate(
        hasMore = snapshot?.more == true && !needsRefresh,
        cursor = autoCursor,
        loading = busy,
        error = error,
        nearEnd = nearEnd,
        inFlight = busy,
        lastAutoCursor = lastAutoCursor,
    )

    /** 滚到接近末尾时自动续页；同一个游标只会自动请求一次，失败后交给人工重试。 */
    fun autoLoadMore(nearEnd: Boolean, scope: CoroutineScope, call: suspend (JSONObject) -> JSONObject): Boolean {
        val gate = autoLoadGate(nearEnd)
        if (!shouldTriggerAutoLoad(gate)) return false
        lastAutoCursor = gate.cursor
        return loadFeed(scope, call, "more")
    }

    fun loadDetail(scope: CoroutineScope, call: suspend (JSONObject) -> JSONObject, post: MomentPost) {
        if (busy || writing) return
        selected = post; detail = null
        read(scope, "detail") { request ->
            val reply = call(JSONObject().put("action", "moments_detail").put("post", post.id))
            coroutineContext.ensureActive()
            if (token != request || selected?.id != post.id) return@read
            require(reply.getString("account") == account) { tr("朋友圈响应账号不匹配。") }
            // A deletion reply may also carry a revised feed with the own post removed.
            val incomingFeed = reply.optJSONObject("moments")?.let { retained(MomentsSnapshot.parse(it, account)) }
            if (reply.optBoolean("momentDeleted", false)) {
                require(reply.optString("kind") in listOf("moments_detail", "moments_error")) { tr("未取得有效的朋友圈详情。") }
                val incomingPost = reply.optJSONObject("momentPost")?.let(::parseMoment)?.also { require(it.id == post.id) }?.copy(deleted = true)
                    ?: post.copy(deleted = true)
                if (incomingFeed != null) snapshot = incomingFeed
                detail = incomingPost
                retention?.let { runCatching { it.rememberPost(account, incomingPost) } }
                notice = tr("服务端已将此动态标记为删除。")
                writeLocked = false
                writeMessage = null
                return@read
            }
            checkMomentsReply(reply, account, "moments_detail")
            val incomingPost = parseMoment(reply.getJSONObject("momentPost")).also { require(it.id == post.id) { tr("朋友圈详情编号不匹配。") } }
            if (incomingFeed != null) snapshot = incomingFeed
            detail = incomingPost
            retention?.let { runCatching { it.rememberPost(account, incomingPost) } }
            // 重新读取成功即解除写入锁定：这份详情就是后续写入的 version 来源。
            writeLocked = false
            writeMessage = null
        }
    }

    /**
     * 提交一次互动写入。只有刚读取成功的详情才能作为 version 来源；写入期间与锁定期间都拒绝。
     * [onAccepted] 只在服务端回读确认后调用，用于清理草稿等本地状态。
     */
    fun submit(
        scope: CoroutineScope,
        call: suspend (JSONObject) -> JSONObject,
        post: MomentPost,
        operation: String,
        request: JSONObject,
        onAccepted: () -> Unit = {},
    ): Boolean {
        val fresh = detail ?: return false
        if (busy || writing || writeLocked || account.isBlank()) return false
        if (fresh.id != post.id || fresh.version != post.version) return false
        val ticket = ++writeToken
        writing = true; writeMessage = null
        writeJob = scope.launch {
            try {
                val reply = call(request)
                coroutineContext.ensureActive()
                if (writeToken != ticket || selected?.id != post.id) return@launch
                applyWriteReply(reply, post, operation, onAccepted)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (writeToken == ticket) {
                    writeLocked = true
                    writeMessage = failure.message ?: tr("朋友圈写入失败，请重新读取详情确认，勿重复发送。")
                }
            } finally {
                if (writeToken == ticket) { writing = false; writeJob = null }
            }
        }
        return true
    }

    private fun applyWriteReply(
        reply: JSONObject,
        post: MomentPost,
        operation: String,
        onAccepted: () -> Unit,
    ) {
        MomentsWrites.problemCode(reply)?.let { code ->
            writeLocked = true
            writeMessage = MomentsWrites.problemLabel(code)
            return
        }
        val outcome = MomentsWrites.outcome(reply, account, operation, post.id)
            ?: throw IllegalStateException(tr("未取得有效的写入回执，请重新读取详情确认。"))
        val incomingFeed = outcome.moments?.let { retained(MomentsSnapshot.parse(it, account)) }
        val incomingPost = outcome.momentPost?.let { value ->
            parseMoment(value).also { require(it.id == post.id) { tr("朋友圈详情编号不匹配。") } }
        }
        if (incomingFeed != null) snapshot = incomingFeed
        if (outcome.deleted) {
            if (incomingFeed == null) {
                snapshot = snapshot?.let { current -> current.copy(posts = current.posts.filterNot { it.id == post.id }) }
            }
            selected = null; detail = null; error = null
            writeLocked = false
            writeMessage = null
            notice = tr("已删除这条动态。")
            onAccepted()
            return
        }
        if (incomingPost != null) detail = incomingPost
        if (incomingPost != null) retention?.let { runCatching { it.rememberPost(account, incomingPost) } }
        writeMessage = MomentsWrites.statusLabel(outcome)
        if (outcome.accepted) {
            writeLocked = false
            onAccepted()
        } else {
            // 未确认的写入一律锁定编辑：结果可能已生效，也可能没有，只能重新读取详情。
            writeLocked = true
        }
    }
}
