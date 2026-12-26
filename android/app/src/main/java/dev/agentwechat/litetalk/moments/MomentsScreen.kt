package dev.agentwechat.litetalk.moments

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.widget.MediaController
import android.widget.VideoView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.text.DateFormat
import java.util.Date
import kotlin.coroutines.coroutineContext

/**
 * Host injects account/generation, checks the live session lease, and serializes native calls.
 * The host must key this composition by its session generation, including same-account reconnects.
 *
 * [onBack] is null when this page is a tab root: the feed then shows no back button and does not
 * intercept the system back key. Pushed pages (动态详情 / 作者朋友圈) always keep their own back.
 */
internal typealias MomentMediaFetcher =
    suspend (postId: String, version: String, index: Int, preview: Boolean, commentIndex: Int?, commentKind: String?) -> Pair<File, String>?

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MomentsScreen(
    account: String,
    call: suspend (JSONObject) -> JSONObject,
    onBack: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    publishMoment: (suspend (intent: JSONObject, mediaBlobs: List<ByteArray>) -> JSONObject)? = null,
    fetchMedia: MomentMediaFetcher? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val latestCall by rememberUpdatedState(call)
    val state = remember(account) { MomentsReadState(account) }
    var author by remember(account) { mutableStateOf<MomentsAuthorState?>(null) }
    var composing by remember(account) { mutableStateOf(false) }
    var showingInbox by remember(account) { mutableStateOf(false) }
    var showingArchive by remember(account) { mutableStateOf(false) }
    var commentingPost by remember(account) { mutableStateOf<MomentPost?>(null) }
    var interactionNotice by remember(account) { mutableStateOf<String?>(null) }
    var viewingMedia by remember(account) { mutableStateOf<MomentViewerRequest?>(null) }
    val latestAuthor by rememberUpdatedState(author)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(state, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) state.cancel()
            if (event == Lifecycle.Event.ON_STOP) latestAuthor?.setActive(false)
            if (event == Lifecycle.Event.ON_START) latestAuthor?.setActive(true)
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); state.cancel(); latestAuthor?.setActive(false) }
    }
    LaunchedEffect(state) { state.loadFeed(scope, { latestCall(it) }, "refresh") }
    LaunchedEffect(state.snapshot) {
        val posts = state.snapshot?.posts.orEmpty()
        if (posts.isNotEmpty()) {
            withContext(Dispatchers.IO) {
                MomentsSealedArchive.retainPosts(context, account, posts)
            }
        }
    }
    fun openAuthor(post: MomentPost) {
        state.cancel()
        author?.setActive(false)
        author = MomentsAuthorState(account, post.publisher, post.author).also {
            it.setActive(lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
            it.load(scope, { payload -> latestCall(payload) })
        }
    }
    if (composing && publishMoment != null) {
        MomentsComposerScreen(
            ownAccount = account,
            publishMoment = publishMoment,
            onPublished = {
                composing = false
                state.refresh(scope) { latestCall(it) }
            },
            onBack = { composing = false },
            modifier = modifier,
        )
        return
    }
    if (showingArchive) {
        MomentsArchiveScreen(
            account = account,
            onBack = { showingArchive = false },
            modifier = modifier,
        )
        return
    }
    if (showingInbox) {
        MomentsInteractionsInboxScreen(
            callFeature = { latestCall(it) },
            onBack = { showingInbox = false },
            modifier = modifier,
        )
        return
    }
    if (author != null) {
        val page = author!!
        MomentsAuthorPanel(
            state = page,
            onBack = { page.setActive(false); author = null },
            refresh = { page.load(scope, { latestCall(it) }) },
            more = { page.load(scope, { latestCall(it) }, append = true) },
            modifier = modifier,
            autoLoad = { nearEnd -> page.autoLoadMore(nearEnd, scope) { latestCall(it) } },
            fetchMedia = fetchMedia,
            onOpenMedia = { viewingMedia = it },
        )
        viewingMedia?.let { req ->
            if (fetchMedia != null) {
                MomentMediaViewerDialog(
                    request = req,
                    fetchMedia = fetchMedia,
                    onDismiss = { viewingMedia = null },
                )
            }
        }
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
    Column(modifier.fillMaxSize()) {
        if (selected == null) {
            PyLargeTitle(
                title = "朋友圈",
                actions = {
                    if (publishMoment != null) {
                        IconButton(onClick = { composing = true }) {
                            Icon(
                                imageVector = PyIcons.camera,
                                contentDescription = "发表朋友圈",
                                tint = colors.accent,
                            )
                        }
                    }
                    IconButton(onClick = { showingArchive = true }) {
                        Icon(
                            imageVector = PyIcons.lock,
                            contentDescription = "本机留存归档",
                            tint = colors.accent,
                        )
                    }
                    IconButton(onClick = { showingInbox = true }) {
                        Icon(
                            imageVector = PyIcons.notifications,
                            contentDescription = "互动消息",
                            tint = colors.accent,
                        )
                    }
                    if (state.busy) {
                        IconButton(onClick = state::cancel) {
                            Icon(
                                imageVector = PyIcons.close,
                                contentDescription = "停止读取",
                                tint = colors.accent,
                            )
                        }
                    } else {
                        IconButton(onClick = { state.refresh(scope) { latestCall(it) } }) {
                            Icon(
                                imageVector = PyIcons.refresh,
                                contentDescription = "刷新",
                                tint = colors.accent,
                            )
                        }
                    }
                },
            )
        } else {
            PyInlineTopBar(title = "动态详情", onBack = ::back)
        }
        interactionNotice?.let { msg ->
            Text(
                msg,
                style = type.footnote,
                color = colors.accent,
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
        if (state.busy) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                CircularProgressIndicator(Modifier.size(20.dp))
                Text("正在读取…", style = type.footnote, color = colors.secondaryText)
            }
        }
        if (selected != null) {
            val post = state.detail ?: selected
            LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f),
                contentPadding = PaddingValues(bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item {
                    PyGroupedCard(Modifier.padding(horizontal = PyDim.pagePadding)) {
                        MomentActionRow(
                            title = "点赞这条动态",
                            onClick = {
                                scope.launch {
                                    interactionNotice = null
                                    runCatching {
                                        latestCall(
                                            MomentsWriteRequests.submitIntent(
                                                account = account,
                                                postId = post.id,
                                                version = post.version,
                                                kind = "like",
                                            ),
                                        )
                                    }.onSuccess { r ->
                                        interactionNotice = r.optString("error").ifBlank { "已提交点赞，正在刷新详情…" }
                                        state.loadDetail(scope, { latestCall(it) }, selected)
                                    }.onFailure { interactionNotice = "点赞失败，请稍后重试。" }
                                }
                            },
                            enabled = !state.busy && post.version.length == 64,
                            icon = PyIcons.thumbUp,
                            chevron = false,
                        )
                        PyRowDivider()
                        MomentActionRow(
                            title = "发表评论",
                            onClick = { commentingPost = post },
                            enabled = !state.busy && post.version.length == 64,
                            icon = PyIcons.messages,
                            chevron = false,
                        )
                        if (post.publisher == account && post.version.length == 64) {
                            PyRowDivider()
                            MomentActionRow(
                                title = "删除我的这条动态",
                                onClick = {
                                    scope.launch {
                                        interactionNotice = null
                                        runCatching {
                                            latestCall(
                                                MomentsWriteRequests.submitIntent(
                                                    account = account,
                                                    postId = post.id,
                                                    version = post.version,
                                                    kind = "delete",
                                                ),
                                            )
                                        }.onSuccess { r ->
                                            val err = r.optString("error")
                                            if (err.isBlank()) {
                                                runCatching { latestCall(MomentsWriteRequests.forgetPost(post.id)) }
                                                state.closeDetail()
                                                state.refresh(scope) { latestCall(it) }
                                            } else {
                                                interactionNotice = "删除失败（$err）。"
                                            }
                                        }.onFailure { interactionNotice = "删除动态失败。" }
                                    }
                                },
                                enabled = !state.busy,
                                icon = PyIcons.delete,
                                chevron = false,
                            )
                        }
                        PyRowDivider()
                        MomentActionRow(
                            title = "重新读取详情",
                            onClick = { state.loadDetail(scope, { latestCall(it) }, selected) },
                            enabled = !state.busy,
                            icon = PyIcons.refresh,
                        )
                        PyRowDivider()
                        MomentActionRow(
                            title = "查看 ${post.author} 的朋友圈",
                            onClick = { openAuthor(post) },
                            enabled = !state.busy,
                            icon = PyIcons.moments,
                        )
                        if (state.busy) {
                            PyRowDivider()
                            MomentActionRow(title = "停止读取", onClick = state::cancel, icon = PyIcons.close, chevron = false)
                        }
                    }
                }
                item {
                    Text(
                        if (state.detail == null) "以下为列表中已读取的内容；详情尚未成功读取。" else "已读取服务端详情。",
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
                                post = post,
                                expanded = true,
                                fetchMedia = fetchMedia,
                                onOpenMedia = { viewingMedia = it },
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
                            Text("点赞 ${post.likeCount?.toString() ?: "数量未知"}", style = type.subheadline, color = colors.primaryText)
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
                        Text("评论 ${post.commentCount?.toString() ?: "数量未知"} · 已返回 ${post.comments.size} 条", style = type.subheadline, color = colors.primaryText)
                        Text("仅展示当前账号可读取、服务端本次返回的互动。", style = type.footnote, color = colors.secondaryText)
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
                            commentIndex = index,
                            post = post,
                            fetchMedia = fetchMedia,
                            onOpenMedia = { viewingMedia = it },
                        )
                    }
                }
                item {
                    SelectionContainer {
                        Text("动态编号 ${post.id}", style = type.caption, color = colors.secondaryText, modifier = Modifier.padding(horizontal = PyDim.pagePadding))
                    }
                }
            }
            val commentTarget = commentingPost
            if (commentTarget != null) {
                MomentCommentDialog(
                    authorName = commentTarget.author,
                    replyToName = null,
                    onDismiss = { commentingPost = null },
                    onSubmit = { body ->
                        commentingPost = null
                        scope.launch {
                            interactionNotice = null
                            runCatching {
                                latestCall(
                                    MomentsWriteRequests.submitIntent(
                                        account = account,
                                        postId = commentTarget.id,
                                        version = commentTarget.version,
                                        kind = "comment",
                                        content = body,
                                    ),
                                )
                            }.onSuccess { r ->
                                interactionNotice = r.optString("error").ifBlank { "评论已发送。" }
                                state.loadDetail(scope, { latestCall(it) }, selected)
                            }.onFailure { interactionNotice = "评论发送失败。" }
                        }
                    },
                )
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
                            Text("已读 ${snapshot?.posts?.size ?: 0} 条", style = type.footnote, color = colors.secondaryText)
                            if (snapshot?.limited == true) Text("已达本次显示上限（最多 500 条），可刷新读取最新动态。", style = type.footnote, color = colors.secondaryText)
                            if (snapshot != null && !snapshot.more && !snapshot.limited) Text("本次未返回更多动态，可刷新重试。", style = type.footnote, color = colors.secondaryText)
                            if (state.needsRefresh && snapshot != null) Text("读取中断或失败后，请先刷新以重新建立分页。", style = type.footnote, color = colors.secondaryText)
                        }
                    }
                    if (snapshot?.posts.isNullOrEmpty()) item {
                        PyEmptyState(
                            icon = PyIcons.momentsAperture,
                            title = if (state.busy) "正在读取动态…" else "本次尚未返回动态。可刷新重试；空结果不代表朋友圈为空。",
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
                                            "该动态已被服务端标记删除，以下为已读取的内容。",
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
                                    if (post.shareTitle.isNotBlank()) {
                                        Column(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clip(RoundedCornerShape(PyDim.smallCorner))
                                                .background(colors.groupedBackground)
                                                .padding(10.dp),
                                            verticalArrangement = Arrangement.spacedBy(2.dp),
                                        ) {
                                            Text(
                                                text = "分享 · ${post.shareTitle}",
                                                style = type.subheadline,
                                                color = colors.primaryText,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            if (post.shareSource.isNotBlank()) {
                                                Text(post.shareSource, style = type.caption, color = colors.secondaryText)
                                            }
                                        }
                                    }
                                    if (post.media.isNotEmpty() && fetchMedia != null) {
                                        MomentMediaGrid(
                                            post = post,
                                            fetchMedia = fetchMedia,
                                            onOpenMedia = { viewingMedia = it },
                                        )
                                    } else if (post.mediaCount > 0) {
                                        Text(
                                            "包含 ${post.mediaCount} 项媒体",
                                            style = type.caption,
                                            color = colors.secondaryText,
                                        )
                                    }
                                    if (post.content.isBlank() && post.shareTitle.isBlank() && post.mediaCount == 0) {
                                        Text("该动态没有可展示的文字或媒体。", style = type.footnote, color = colors.secondaryText)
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
                                            "${post.likeCount?.toString() ?: "?"} 赞 · ${post.commentCount?.toString() ?: "?"} 评",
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
                            if (state.loadingMore) MomentsLoadingRow("正在加载更多…")
                            state.error?.takeIf { state.failedMode == "more" && !state.busy && snapshot != null }?.let { message ->
                                MomentsErrorRow(message, onRetry = { state.retry(scope) { latestCall(it) } })
                            }
                            // 手动按钮保留为兜底：自动加载与它共用 busy 保护，不会重复触发。
                            PySecondaryButton(
                                text = "加载更多",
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
    viewingMedia?.let { req ->
        if (fetchMedia != null) {
            MomentMediaViewerDialog(
                request = req,
                fetchMedia = fetchMedia,
                onDismiss = { viewingMedia = null },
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
    modifier: Modifier,
    autoLoad: (Boolean) -> Unit = {},
    fetchMedia: MomentMediaFetcher? = null,
    onOpenMedia: (MomentViewerRequest) -> Unit = {},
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
        PyInlineTopBar(title = "${state.title} 的朋友圈", onBack = onBack)
        Text(state.username, style = type.footnote, color = colors.secondaryText, modifier = Modifier.padding(horizontal = PyDim.pagePadding))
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
                        MomentActionRow(title = "刷新作者朋友圈", onClick = refresh, enabled = !state.busy, icon = PyIcons.refresh)
                        if (state.busy) {
                            PyRowDivider()
                            MomentActionRow(title = "停止读取", onClick = state::cancel, icon = PyIcons.close, chevron = false)
                        }
                    }
                }
                if (state.posts.isEmpty()) item {
                    PyEmptyState(icon = PyIcons.moments, title = if (state.busy) "正在读取…" else "本次未返回可见动态；不代表该作者没有朋友圈。")
                }
                items(state.posts, key = { it.id }) { post ->
                    MomentCard(modifier = Modifier.padding(horizontal = PyDim.pagePadding)) {
                        Column(
                            Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            MomentBody(
                                post = post,
                                expanded = true,
                                fetchMedia = fetchMedia,
                                onOpenMedia = onOpenMedia,
                            )
                            if (post.likes.isNotEmpty()) Text("赞：${post.likes.joinToString("、")}", style = type.footnote, color = colors.secondaryText)
                            Text("${post.likeCount?.toString() ?: "未知"} 赞 · ${post.commentCount?.toString() ?: "未知"} 评论", style = type.footnote, color = colors.secondaryText)
                        }
                        post.comments.forEachIndexed { commentIdx, comment ->
                            PyRowDivider()
                            CommentRow(
                                comment = comment,
                                commentIndex = commentIdx,
                                post = post,
                                fetchMedia = fetchMedia,
                                onOpenMedia = onOpenMedia,
                            )
                        }
                    }
                }
                item {
                    Column(
                        Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (state.loadingMore) MomentsLoadingRow("正在加载更多…")
                        state.error?.takeIf { state.failedMode == "more" && !state.busy && state.posts.isNotEmpty() }?.let { message ->
                            MomentsErrorRow(message, onRetry = refresh)
                        }
                        if (state.limited) Text("已达 500 条显示上限，请刷新查看最新动态。", style = type.footnote, color = colors.secondaryText)
                        else if (!state.more && state.posts.isNotEmpty()) Text("本次未返回更多可见动态。", style = type.footnote, color = colors.secondaryText)
                        // 手动按钮保留为兜底：自动加载与它共用 busy/游标保护，不会重复触发。
                        PySecondaryButton(
                            text = "加载更多",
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
private fun MomentCard(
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

internal data class MomentViewerRequest(
    val postId: String,
    val version: String,
    val index: Int,
    val isVideo: Boolean = false,
    val commentIndex: Int? = null,
    val commentKind: String? = null,
)

@Composable
private fun MomentMediaGrid(
    post: MomentPost,
    fetchMedia: MomentMediaFetcher,
    onOpenMedia: (MomentViewerRequest) -> Unit,
) {
    val items = post.media.take(9)
    if (items.isEmpty()) return
    val columns = when (items.size) {
        1 -> 1
        2, 4 -> 2
        else -> 3
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        items.chunked(columns).forEach { rowItems ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                rowItems.forEach { item ->
                    val tileModifier = if (columns == 1) {
                        Modifier
                            .fillMaxWidth(0.72f)
                            .height(190.dp)
                    } else {
                        Modifier
                            .weight(1f)
                            .aspectRatio(1f)
                    }
                    MomentMediaTile(
                        postId = post.id,
                        version = post.version,
                        item = item,
                        fetchMedia = fetchMedia,
                        onClick = {
                            onOpenMedia(
                                MomentViewerRequest(
                                    postId = post.id,
                                    version = post.version,
                                    index = item.index,
                                    isVideo = item.isVideo,
                                ),
                            )
                        },
                        modifier = tileModifier,
                    )
                }
                if (columns > 1 && rowItems.size < columns) {
                    repeat(columns - rowItems.size) {
                        Spacer(Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

@Composable
private fun MomentMediaTile(
    postId: String,
    version: String,
    item: MomentMediaItem,
    fetchMedia: MomentMediaFetcher,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = PyTheme.colors
    var bitmap by remember(postId, version, item.index) { mutableStateOf<Bitmap?>(null) }
    var loading by remember(postId, version, item.index) { mutableStateOf(true) }
    LaunchedEffect(postId, version, item.index) {
        loading = true
        val downloaded = runCatching {
            fetchMedia(postId, version, item.index, true, null, null)
        }.getOrNull()
        bitmap = downloaded?.first?.let { file ->
            withContext(Dispatchers.IO) { decodeSampledBitmap(file, 480) }
        }
        loading = false
    }
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .background(colors.groupedBackground)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        val bmp = bitmap
        if (bmp != null) {
            Image(
                bitmap = bmp.asImageBitmap(),
                contentDescription = if (item.isVideo) "动态视频封面" else "动态图片",
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else if (loading) {
            CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
        } else {
            Icon(
                imageVector = if (item.isVideo) PyIcons.video else PyIcons.image,
                contentDescription = null,
                tint = colors.tertiaryText,
                modifier = Modifier.size(26.dp),
            )
        }
        if (item.isVideo) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.55f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = PyIcons.play,
                    contentDescription = "播放视频",
                    tint = Color.White,
                    modifier = Modifier.size(22.dp),
                )
            }
        }
    }
}

@Composable
private fun MomentMediaViewerDialog(
    request: MomentViewerRequest,
    fetchMedia: MomentMediaFetcher,
    onDismiss: () -> Unit,
) {
    var mediaFile by remember(request) { mutableStateOf<File?>(null) }
    var mediaKind by remember(request) { mutableStateOf(if (request.isVideo) "video" else "image") }
    var bitmap by remember(request) { mutableStateOf<Bitmap?>(null) }
    var loading by remember(request) { mutableStateOf(true) }
    var failed by remember(request) { mutableStateOf(false) }

    LaunchedEffect(request) {
        loading = true
        failed = false
        val result = runCatching {
            fetchMedia(
                request.postId,
                request.version,
                request.index,
                false,
                request.commentIndex,
                request.commentKind,
            )
        }.getOrNull() ?: runCatching {
            fetchMedia(
                request.postId,
                request.version,
                request.index,
                true,
                request.commentIndex,
                request.commentKind,
            )
        }.getOrNull()
        if (result == null) {
            failed = true
        } else {
            mediaFile = result.first
            mediaKind = result.second
            if (mediaKind != "video") {
                bitmap = withContext(Dispatchers.IO) { decodeSampledBitmap(result.first, 2048) }
                if (bitmap == null) failed = true
            }
        }
        loading = false
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black),
            contentAlignment = Alignment.Center,
        ) {
            when {
                loading -> CircularProgressIndicator(color = Color.White)
                failed -> Text("媒体加载失败，请稍后重试。", color = Color.White, style = PyTheme.type.body)
                mediaKind == "video" && mediaFile != null -> {
                    val file = mediaFile!!
                    AndroidView(
                        factory = { ctx ->
                            VideoView(ctx).apply {
                                val controller = MediaController(ctx)
                                controller.setAnchorView(this)
                                setMediaController(controller)
                                setVideoURI(Uri.fromFile(file))
                                setOnPreparedListener { mp ->
                                    mp.isLooping = true
                                    start()
                                }
                            }
                        },
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                bitmap != null -> {
                    Image(
                        bitmap = bitmap!!.asImageBitmap(),
                        contentDescription = "动态原图",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxSize()
                            .clickable(onClick = onDismiss),
                    )
                }
            }
            IconButton(
                onClick = onDismiss,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(16.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.55f)),
            ) {
                Icon(PyIcons.close, contentDescription = "关闭预览", tint = Color.White)
            }
        }
    }
}

private fun decodeSampledBitmap(file: File, maxEdge: Int): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.path, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    var sample = 1
    while (bounds.outWidth / (sample * 2) >= maxEdge || bounds.outHeight / (sample * 2) >= maxEdge) {
        sample *= 2
    }
    val opts = BitmapFactory.Options().apply { inSampleSize = sample }
    return runCatching { BitmapFactory.decodeFile(file.path, opts) }.getOrNull()
}

@Composable
private fun MomentBody(
    post: MomentPost,
    expanded: Boolean,
    fetchMedia: MomentMediaFetcher? = null,
    onOpenMedia: (MomentViewerRequest) -> Unit = {},
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    Text(post.author, style = type.headline, color = colors.accent)
    Text(momentDate(post.createdAt), style = type.caption, color = colors.secondaryText)
    if (expanded && post.author != post.publisher) Text(post.publisher, style = type.caption, color = colors.secondaryText)
    if (post.deleted) Text("该动态已被服务端标记删除，以下为已读取的内容。", style = type.footnote, color = colors.destructive)
    if (post.content.isNotBlank()) {
        if (expanded) SelectionContainer { Text(post.content, style = type.body, color = colors.primaryText) }
        else Text(post.content, style = type.body, color = colors.primaryText, maxLines = 6, overflow = TextOverflow.Ellipsis)
    }
    if (post.shareTitle.isNotBlank()) {
        Text("分享 · ${post.shareTitle}", style = type.subheadline, color = colors.primaryText)
        if (post.shareSource.isNotBlank()) Text(post.shareSource, style = type.footnote, color = colors.secondaryText)
    }
    if (post.media.isNotEmpty() && fetchMedia != null) {
        MomentMediaGrid(
            post = post,
            fetchMedia = fetchMedia,
            onOpenMedia = onOpenMedia,
        )
    } else if (post.mediaCount > 0) {
        Text("包含 ${post.mediaCount} 项媒体", style = type.footnote, color = colors.secondaryText)
    }
    if (post.content.isBlank() && post.shareTitle.isBlank() && post.mediaCount == 0) Text("该动态没有可展示的文字或媒体。", style = type.footnote, color = colors.secondaryText)
    if (post.location.isNotBlank()) Text(post.location, style = type.footnote, color = colors.secondaryText)
}

@Composable
private fun CommentRow(
    comment: MomentComment,
    commentIndex: Int,
    post: MomentPost,
    fetchMedia: MomentMediaFetcher? = null,
    onOpenMedia: (MomentViewerRequest) -> Unit = {},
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
        Text(comment.author + (target?.let { " 回复 $it" } ?: ""), style = type.subheadline, color = colors.secondaryText)
        if (comment.content.isNotBlank()) SelectionContainer { Text(comment.content, style = type.body, color = colors.primaryText) }
        if (comment.imageCount > 0) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                repeat(comment.imageCount.coerceAtMost(4)) { imgIdx ->
                    CommentMediaChip(
                        label = "评论图 ${imgIdx + 1}",
                        postId = post.id,
                        version = post.version,
                        commentIndex = commentIndex,
                        mediaIndex = imgIdx,
                        kind = "image",
                        fetchMedia = fetchMedia,
                        onOpen = {
                            onOpenMedia(
                                MomentViewerRequest(
                                    postId = post.id,
                                    version = post.version,
                                    index = imgIdx,
                                    commentIndex = commentIndex,
                                    commentKind = "image",
                                ),
                            )
                        },
                    )
                }
            }
        }
        if (comment.emojiDescriptions.isNotEmpty()) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                comment.emojiDescriptions.take(4).forEachIndexed { emojiIdx, desc ->
                    CommentMediaChip(
                        label = desc,
                        postId = post.id,
                        version = post.version,
                        commentIndex = commentIndex,
                        mediaIndex = emojiIdx,
                        kind = "emoji",
                        fetchMedia = fetchMedia,
                        onOpen = {
                            onOpenMedia(
                                MomentViewerRequest(
                                    postId = post.id,
                                    version = post.version,
                                    index = emojiIdx,
                                    commentIndex = commentIndex,
                                    commentKind = "emoji",
                                ),
                            )
                        },
                    )
                }
            }
        }
        Text(momentDate(comment.createdAt), style = type.caption, color = colors.tertiaryText)
    }
}

@Composable
private fun CommentMediaChip(
    label: String,
    postId: String,
    version: String,
    commentIndex: Int,
    mediaIndex: Int,
    kind: String,
    fetchMedia: MomentMediaFetcher?,
    onOpen: () -> Unit,
) {
    val colors = PyTheme.colors
    var bmp by remember(postId, version, commentIndex, mediaIndex, kind) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(postId, version, commentIndex, mediaIndex, kind, fetchMedia) {
        if (fetchMedia == null) return@LaunchedEffect
        val loaded = runCatching {
            fetchMedia(postId, version, mediaIndex, true, commentIndex, kind)
        }.getOrNull()
        bmp = loaded?.first?.let { f -> withContext(Dispatchers.IO) { decodeSampledBitmap(f, 160) } }
    }
    Box(
        modifier = Modifier
            .size(52.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(colors.groupedBackground)
            .clickable(onClick = onOpen),
        contentAlignment = Alignment.Center,
    ) {
        val b = bmp
        if (b != null) {
            Image(
                bitmap = b.asImageBitmap(),
                contentDescription = label,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Text(label.take(4), style = PyTheme.type.caption2, color = colors.secondaryText, maxLines = 1)
        }
    }
}

private fun momentDate(seconds: Long): String = if (seconds == 0L) "时间未知" else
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
            text = "重试",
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

internal class MomentsReadState(private val account: String) {
    var snapshot by mutableStateOf<MomentsSnapshot?>(null); private set
    var selected by mutableStateOf<MomentPost?>(null); private set
    var detail by mutableStateOf<MomentPost?>(null); private set
    var busy by mutableStateOf(false); private set
    var refreshing by mutableStateOf(false); private set
    var loadingMore by mutableStateOf(false); private set
    var needsRefresh by mutableStateOf(false); private set
    var error by mutableStateOf<String?>(null); private set
    var notice by mutableStateOf<String?>(null); private set
    /** 最近一次失败的读取类型："refresh"（含 force_refresh）、"more" 或 "detail"。 */
    var failedMode by mutableStateOf<String?>(null); private set
    var lastAutoCursor by mutableStateOf<String?>(null); private set
    private var job: Job? = null
    private var token = 0L

    /**
     * 下一次续页游标的身份：当前窗口里最旧的一条动态。
     * Rust 的 `more` 就是从这个位置继续往前翻，窗口变化时它必然变化。
     */
    val autoCursor: String get() = snapshot?.posts?.lastOrNull()?.id.orEmpty()

    fun cancel() {
        token++
        job?.cancel(); job = null
        if (busy) { notice = "已停止读取，未完成响应不会应用。"; needsRefresh = true }
        busy = false; refreshing = false; loadingMore = false
    }

    fun closeDetail() { selected = null; detail = null; error = null; notice = null }

    private fun read(scope: CoroutineScope, mode: String, block: suspend (Long) -> Unit): Boolean {
        if (busy || account.isBlank()) return false
        val request = ++token
        busy = true; error = null; notice = null; failedMode = null
        refreshing = mode != "more" && mode != "detail" && snapshot != null
        loadingMore = mode == "more"
        job = scope.launch {
            try { block(request) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                if (token == request) {
                    error = failure.message ?: "朋友圈读取失败，请重试。"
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
            snapshot = incoming // Rust returns the full accumulated window, not a single page.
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
        if (busy) return
        selected = post; detail = null
        read(scope, "detail") { request ->
            val reply = call(MomentsWriteRequests.detail(post.id))
            coroutineContext.ensureActive()
            if (token != request || selected?.id != post.id) return@read
            require(reply.getString("account") == account) { "朋友圈响应账号不匹配。" }
            // A deletion reply may also carry a revised feed with the own post removed.
            val incomingFeed = reply.optJSONObject("moments")?.let { MomentsSnapshot.parse(it, account) }
            if (reply.optBoolean("momentDeleted", false)) {
                require(reply.optString("kind") in listOf("moments_detail", "moments_error")) { "未取得有效的朋友圈详情。" }
                val incomingPost = reply.optJSONObject("momentPost")?.let(::parseMoment)?.also { require(it.id == post.id) }?.copy(deleted = true)
                    ?: post.copy(deleted = true)
                if (incomingFeed != null) snapshot = incomingFeed
                detail = incomingPost
                notice = "服务端已将此动态标记为删除。"
                return@read
            }
            checkMomentsReply(reply, account, "moments_detail")
            val incomingPost = parseMoment(reply.getJSONObject("momentPost")).also { require(it.id == post.id) { "朋友圈详情编号不匹配。" } }
            if (incomingFeed != null) snapshot = incomingFeed
            detail = incomingPost
        }
    }
}
