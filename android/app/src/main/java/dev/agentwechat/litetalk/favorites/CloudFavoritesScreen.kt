package dev.agentwechat.litetalk.favorites

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import dev.agentwechat.litetalk.chat.FavoriteTarget
import dev.agentwechat.litetalk.native.FavoriteAssetReader
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.agentwechat.litetalk.pyui.PyDialog
import dev.agentwechat.litetalk.pyui.PyDialogSize
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyEmptyState
import dev.agentwechat.litetalk.pyui.PyFilterPill
import dev.agentwechat.litetalk.pyui.PyGroupedCard
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyLargeTitle
import dev.agentwechat.litetalk.pyui.PyPrimaryButton
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PySearchField
import dev.agentwechat.litetalk.pyui.PyTheme
import dev.agentwechat.litetalk.web.WebPolicy
import dev.agentwechat.litetalk.web.WebScene
import dev.agentwechat.litetalk.web.WeChatWebScreen
import org.json.JSONArray
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date
import java.util.UUID
import kotlin.coroutines.coroutineContext
import dev.agentwechat.litetalk.i18n.tr

/**
 * The injected caller owns the live session, its generation and serialized native access.
 *
 * [onBack] is null when this page is a tab root: the root list then shows no back button and does
 * not intercept the system back key. The pushed states (收藏详情 / 新建文字收藏) always keep a back.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CloudFavoritesScreen(
    account: String,
    call: suspend (JSONObject) -> JSONObject,
    onBack: (() -> Unit)? = null,
    uploadNote: (suspend (JSONObject) -> JSONObject?)? = null,
    readAsset: (suspend (JSONObject, FavoriteAsset, (Float) -> Unit) -> FavoriteAssetReader.Result)? = null,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val latestCall by rememberUpdatedState(call)
    val state = remember(account) { FavoritesReadState(account) }
    val context = LocalContext.current
    val creator = remember(account) { FavoriteCreator(account, PreferencesFavoriteCreateJournal(context, account)) }
    var creating by remember(account) { mutableStateOf(false) }
    var draft by remember(account) { mutableStateOf(if (creator.phase == "accepted") "" else creator.entry?.optJSONObject("payload")?.optString("text").orEmpty()) }
    var query by remember(account) { mutableStateOf("") }
    var tag by remember(account) { mutableStateOf("") }
    var selectedType by remember(account) { mutableStateOf<Int?>(null) }
    var showJson by remember(account, state.selectedId) { mutableStateOf(false) }
    // 管理动作（修改文字 / 编辑标签 / 删除）的表单与确认状态；随收藏编号切换重置。
    var editingText by remember(account, state.selectedId) { mutableStateOf(false) }
    var editingTags by remember(account, state.selectedId) { mutableStateOf(false) }
    var confirmingDelete by remember(account, state.selectedId) { mutableStateOf(false) }
    var editText by remember(account, state.selectedId) { mutableStateOf("") }
    var editTags by remember(account, state.selectedId) { mutableStateOf("") }
    // 二级面板与管理动作的附加状态；随收藏编号切换重置。
    var catalogOpen by remember(account) { mutableStateOf(false) }
    var batchOpen by remember(account) { mutableStateOf(false) }
    var linkOpen by remember(account) { mutableStateOf(false) }
    var noteDraft by remember(account, state.selectedId) { mutableStateOf<FavoriteNoteDraft?>(null) }
    var noteLoading by remember(account, state.selectedId) { mutableStateOf(false) }
    var noteReadError by remember(account, state.selectedId) { mutableStateOf<String?>(null) }
    var editingLink by remember(account, state.selectedId) { mutableStateOf(false) }
    var editLinkTitle by remember(account, state.selectedId) { mutableStateOf("") }
    var editLinkAddress by remember(account, state.selectedId) { mutableStateOf("") }
    var pendingExport by remember(account, state.selectedId) { mutableStateOf<FavoriteAsset?>(null) }
    var exporting by remember(account, state.selectedId) { mutableStateOf(false) }
    var exportNotice by remember(account, state.selectedId) { mutableStateOf<String?>(null) }
    var tagIndex by remember(account) { mutableStateOf<Map<Long, List<String>>>(emptyMap()) }
    // 收藏详情里的网页链接在内置网页查看器中打开；随收藏编号切换关闭。
    var webLink by remember(account, state.selectedId) { mutableStateOf<String?>(null) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(state, creator, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) { state.setForeground(false); creator.setForeground(false) }
            if (event == Lifecycle.Event.ON_START) {
                state.setForeground(true)
                creator.setForeground(true)
                if (state.pages.isEmpty() && state.selectedId == null) state.loadPage(scope, { latestCall(it) }, reset = true)
            }
        }
        state.setForeground(lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
        creator.setForeground(lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); state.cancel(); creator.setForeground(false) }
    }
    LaunchedEffect(state) { state.loadPage(scope, { latestCall(it) }, reset = true) }
    val resolver = context.contentResolver
    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { destination ->
        val asset = pendingExport
        val reader = readAsset
        val record = state.detail?.record
        pendingExport = null
        if (destination == null || asset == null || reader == null || record == null) return@rememberLauncherForActivityResult
        scope.launch {
            exporting = true
            exportNotice = null
            var downloaded: FavoriteAssetReader.Result? = null
            try {
                val ready = reader(record, asset) { }
                downloaded = ready
                withContext(Dispatchers.IO) {
                    val output = resolver.openOutputStream(destination, "w") ?: throw IllegalStateException(tr("无法写入所选位置"))
                    output.use { stream -> ready.file.inputStream().use { input -> input.copyTo(stream, 64 * 1024) } }
                }
                exportNotice = tr("已导出 ") + asset.suggestedName + "（" + ready.bytes + tr(" 字节）。")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                runCatching { android.provider.DocumentsContract.deleteDocument(resolver, destination) }
                exportNotice = tr("导出失败：") + (error.message ?: tr("未知错误"))
            } finally {
                downloaded?.close()
                exporting = false
            }
        }
    }
    // 标签索引补全：只为尚未带标签的未删行请求，每批最多 20 条；命中后参与筛选与搜索。
    LaunchedEffect(state.rows.size, state.pages.size) {
        val pendingRows = state.rows.values.filter { it.tags == null && !it.deleted }
        for (chunk in pendingRows.chunked(FavoriteTagIndex.MAX_TARGETS)) {
            try {
                val reply = latestCall(FavoriteTagIndex.request(account, chunk.map { FavoriteTarget(it.id, it.sequence) }))
                val parsed = FavoriteTagIndex.parse(reply, account)
                val merged = tagIndex.toMutableMap()
                parsed.forEach { (id, tags) -> if (tags != null) merged[id] = tags }
                tagIndex = merged
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                break
            }
        }
    }
    fun startNoteEdit() {
        val detail = state.detail ?: return
        val reader = readAsset ?: run { noteReadError = tr("当前宿主未提供附件读取通道，无法编辑笔记。"); return }
        val assets = runCatching { FavoriteAsset.parse(detail.record.optJSONObject("rich")) }.getOrDefault(emptyList())
        val body = assets.firstOrNull { it.kind == "body" }
        if (body == null) { noteReadError = tr("这条收藏没有可编辑的笔记正文。"); return }
        val anchors = assets.filter { it.kind != "body" }.mapNotNull { it.anchor }.toSet()
        noteLoading = true
        noteReadError = null
        scope.launch {
            try {
                val ready = reader(detail.record, body) { }
                val html = try {
                    withContext(Dispatchers.IO) { String(ready.file.readBytes(), Charsets.UTF_8) }
                } finally {
                    ready.close()
                }
                val blocks = FavoriteNoteReader.read(html, anchors)
                if (blocks == null) {
                    noteReadError = tr("笔记正文格式无法识别，只能只读查看。")
                } else {
                    noteDraft = FavoriteNoteDraft(
                        FavoriteNoteRules.plainText(blocks),
                        FavoriteNoteVersion.of(detail.record),
                        FavoriteNoteRules.anchors(blocks),
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                noteReadError = tr("读取笔记正文失败：") + (error.message ?: tr("未知错误"))
            } finally {
                noteLoading = false
            }
        }
    }
    fun back() {
        if (noteDraft != null) { noteDraft = null; return }
        if (linkOpen) { linkOpen = false; return }
        if (catalogOpen) { catalogOpen = false; return }
        if (batchOpen) { batchOpen = false; return }
        if (creating) { creator.cancel(); creating = false; return }
        state.cancel()
        if (state.selectedId != null) state.closeDetail() else onBack?.invoke()
    }
    // 标签根页面（列表）不拦截系统返回；只有推入的二级状态（详情 / 新建表单）才返回上一层。
    if (onBack != null || creating || state.selectedId != null || noteDraft != null || linkOpen || catalogOpen || batchOpen) BackHandler(onBack = ::back)
    if (confirmingDelete) {
        PyDialog(
            onDismiss = { if (!state.busy) confirmingDelete = false },
            title = tr("删除此收藏？"),
            size = PyDialogSize.Sm,
            closeDisabled = state.busy,
            actions = {
                TextButton(onClick = { confirmingDelete = false }, enabled = !state.busy) { Text(tr("取消")) }
                TextButton(
                    onClick = {
                        confirmingDelete = false
                        val detail = state.detail ?: return@TextButton
                        val command = JSONObject()
                            .put("kind", "delete")
                            .put("id", detail.id)
                            .put("sequence", detail.record.getLong("sequence"))
                        state.mutate(scope, command, { latestCall(it) }) {
                        }
                    },
                    enabled = !state.busy,
                ) { Text(tr("删除"), color = PyTheme.colors.destructive) }
            },
        ) {
            Text(
                text = tr("将从云端删除「{0}」。此操作不可撤销。", state.detail?.title?.ifBlank { "收藏 ${state.selectedId}" }),
                style = PyTheme.type.body,
                color = PyTheme.colors.secondaryText,
            )
        }
    }

    // 二级面板优先于列表与详情：任一面板打开时整页替换。
    val openWebLink = webLink
    if (openWebLink != null) {
        WeChatWebScreen(
            initialURL = openWebLink,
            account = account,
            call = { input -> latestCall(input) },
            onDismiss = { webLink = null },
            modifier = modifier,
            scene = WebScene.Favorites,
        )
        return
    }
    val activeNote = noteDraft
    if (activeNote != null && uploadNote != null) {
        FavoriteNoteScreen(
            creator = creator,
            draft = activeNote,
            online = favoritesOnline(context),
            sessionReady = state.sessionReady,
            upload = { request -> uploadNote(request) },
            onClose = { noteDraft = null },
            onSaved = { noteDraft = null; state.loadPage(scope, { latestCall(it) }, reset = true) },
            modifier = modifier,
        )
        return
    }
    if (linkOpen) {
        FavoriteLinkScreen(
            creator = creator,
            online = favoritesOnline(context),
            sessionReady = state.sessionReady,
            send = { payload -> latestCall(JSONObject().put("action", "cloud_favorite_write").put("command", payload)) },
            onClose = { linkOpen = false },
            onSaved = { linkOpen = false; state.loadPage(scope, { latestCall(it) }, reset = true) },
            modifier = modifier,
        )
        return
    }
    if (catalogOpen) {
        FavoriteCatalogScreen(account = account, call = { latestCall(it) }, onClose = { catalogOpen = false }, modifier = modifier)
        return
    }
    if (batchOpen) {
        FavoriteBatchScreen(
            account = account,
            call = { latestCall(it) },
            rows = state.rows.values.toList(),
            onClose = { batchOpen = false },
            onDone = { batchOpen = false; state.loadPage(scope, { latestCall(it) }, reset = true) },
            modifier = modifier,
        )
        return
    }
    val colors = PyTheme.colors
    val type = PyTheme.type
    val selectedId = state.selectedId
    val listState = rememberLazyListState()
    val listing = selectedId == null && !creating
    // 尾部自动加载：滚到接近末尾时请求下一页；三重保护在纯函数 shouldTriggerAutoLoad 里。
    LaunchedEffect(listState, state, listing) {
        snapshotFlow { state.autoLoadGate(listing && listState.nearListEnd()) }
            .collect { gate -> if (shouldTriggerAutoLoad(gate)) state.autoLoadMore(gate.nearEnd, scope) { latestCall(it) } }
    }
    Column(modifier.fillMaxSize()) {
        if (selectedId == null && !creating) {
            PyLargeTitle(
                title = tr("收藏"),
                actions = {
                    IconButton(
                        enabled = !state.busy && !creator.busy,
                        onClick = { creating = !creating },
                    ) {
                        Icon(
                            imageVector = PyIcons.add,
                            contentDescription = tr("新建文字收藏"),
                            tint = if (!state.busy && !creator.busy) colors.accent else colors.tertiaryText,
                        )
                    }
                    IconButton(
                        enabled = !state.busy,
                        onClick = { state.refresh(scope) { latestCall(it) } },
                    ) {
                        Icon(
                            imageVector = PyIcons.refresh,
                            contentDescription = tr("刷新"),
                            tint = if (!state.busy) colors.accent else colors.tertiaryText,
                        )
                    }
                },
            )
        } else {
            PyInlineTopBar(title = if (selectedId != null) tr("收藏详情") else tr("新建文字收藏"), onBack = ::back)
        }
        state.error?.let { message ->
            if (state.failedMode == "more") {
                // 续页失败只在列表尾部给出一行可重试的错误行（对齐 client-ui 的哨兵错误行）。
            } else if (!state.busy) {
                FavoritesErrorRow(
                    message = message,
                    onRetry = {
                        if (selectedId != null) state.loadDetail(scope, { latestCall(it) }, selectedId)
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
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                CircularProgressIndicator(Modifier.size(20.dp))
                Text(tr("正在读取…"), style = type.footnote, color = colors.secondaryText)
            }
        }
        if (selectedId != null) {
            LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f),
                contentPadding = PaddingValues(bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item {
                    PyGroupedCard(Modifier.padding(horizontal = PyDim.pagePadding)) {
                        FavoriteActionRow(
                            title = if (state.detail == null) tr("重试读取") else tr("重新读取详情"),
                            onClick = { state.loadDetail(scope, { latestCall(it) }, selectedId) },
                            enabled = !state.busy,
                            icon = PyIcons.refresh,
                        )
                        if (state.detail != null) {
                            PyRowDivider()
                            FavoriteActionRow(
                                title = if (showJson) tr("显示正文") else tr("完整 JSON"),
                                onClick = { showJson = !showJson },
                                icon = PyIcons.file,
                            )
                            val detail = state.detail
                            val canEditText = detail != null && detail.record.optBoolean("editableText") && !detail.deleted
                            val canEditTags = detail != null && !detail.deleted
                            PyRowDivider()
                            FavoriteActionRow(
                                title = if (editingText) tr("收起修改文字") else tr("修改文字"),
                                onClick = {
                                    editText = detail?.body.orEmpty()
                                    editingText = !editingText
                                    editingTags = false
                                },
                                enabled = canEditText && !state.busy,
                                icon = if (editingText) PyIcons.close else PyIcons.compose,
                            )
                            PyRowDivider()
                            FavoriteActionRow(
                                title = if (editingTags) tr("收起编辑标签") else tr("编辑标签"),
                                onClick = {
                                    editTags = detail?.record?.optJSONArray("tags")
                                        ?.let { array -> List(array.length()) { array.getString(it) } }
                                        ?.joinToString("，").orEmpty()
                                    editingTags = !editingTags
                                    editingText = false
                                },
                                enabled = canEditTags && !state.busy,
                                icon = if (editingTags) PyIcons.close else PyIcons.tag,
                            )
                            PyRowDivider()
                            FavoriteActionRow(
                                title = tr("删除此收藏"),
                                onClick = { confirmingDelete = true },
                                enabled = detail != null && !detail.deleted && !state.busy,
                                icon = PyIcons.delete,
                                chevron = false,
                            )
                            PyRowDivider()
                            FavoriteActionRow(
                                title = if (editingLink) tr("收起编辑链接") else tr("编辑链接"),
                                onClick = {
                                    val link = detail?.record?.optJSONObject("rich")?.optString("link").orEmpty()
                                    editLinkTitle = detail?.title.orEmpty()
                                    editLinkAddress = if (link == "null") "" else link
                                    editingLink = !editingLink
                                    editingText = false
                                    editingTags = false
                                },
                                enabled = detail != null && !detail.deleted && detail.record.optBoolean("editableLink") && !state.busy,
                                icon = if (editingLink) PyIcons.close else PyIcons.link,
                            )
                            if (detail != null && !detail.deleted && detail.record.optJSONObject("rich")?.optBoolean("editableNote") == true && uploadNote != null) {
                                PyRowDivider()
                                FavoriteActionRow(
                                    title = if (noteLoading) tr("正在读取笔记正文…") else tr("编辑笔记"),
                                    onClick = { startNoteEdit() },
                                    enabled = !state.busy && !noteLoading,
                                    icon = PyIcons.compose,
                                )
                            }
                        }
                        if (state.busy) {
                            PyRowDivider()
                            FavoriteActionRow(title = tr("停止读取"), onClick = state::cancel, icon = PyIcons.close, chevron = false)
                        }
                    }
                }
                item {
                    Text(tr("编号 {0}", selectedId), style = type.footnote, color = colors.secondaryText, modifier = Modifier.padding(horizontal = PyDim.pagePadding))
                }
                val detail = state.detail
                if (detail != null) {
                    if (showJson) item {
                        SelectionContainer {
                            Text(detail.reply.toString(2), style = type.footnote, color = colors.primaryText, modifier = Modifier.padding(horizontal = PyDim.pagePadding))
                        }
                    } else {
                        item {
                            Text(
                                if (detail.deleted) tr("云端详情显示此收藏已删除。") else detail.title.ifBlank { tr("收藏 {0}", selectedId) },
                                style = type.headline,
                                color = colors.primaryText,
                                modifier = Modifier.padding(horizontal = PyDim.pagePadding),
                            )
                        }
                        item {
                            SelectionContainer {
                                Text(
                                    detail.body.ifBlank { if (detail.deleted) "" else tr("此类型没有可读正文，可查看完整 JSON。") },
                                    style = type.body,
                                    color = colors.primaryText,
                                    modifier = Modifier.padding(horizontal = PyDim.pagePadding),
                                )
                            }
                        }
                        item {
                            val tags = detail.record.optJSONArray("tags")
                            Text(
                                if (tags == null) tr("标签：未读取或未知") else tr("标签：") + List(tags.length()) { tags.getString(it) }.joinToString("、").ifBlank { tr("无") },
                                style = type.subheadline,
                                color = colors.secondaryText,
                                modifier = Modifier.padding(horizontal = PyDim.pagePadding),
                            )
                        }
                        detail.record.optJSONObject("rich")?.optString("link")?.takeIf { it.isNotBlank() && it != "null" }?.let { link ->
                            item {
                                SelectionContainer {
                                    Text(tr("链接：{0}", link), style = type.subheadline, color = colors.accent, modifier = Modifier.padding(horizontal = PyDim.pagePadding))
                                }
                                if (WebPolicy.isHttpUrl(link)) {
                                    TextButton(
                                        onClick = { webLink = link },
                                        modifier = Modifier.padding(horizontal = PyDim.pagePadding),
                                    ) { Text(tr("在应用内打开网页")) }
                                }
                            }
                        }
                        item {
                            Text(
                                tr("版本 {0} · 完整响应可通过「完整 JSON」查看并选择复制。", detail.record.getLong("sequence")),
                                style = type.footnote,
                                color = colors.secondaryText,
                                modifier = Modifier.padding(horizontal = PyDim.pagePadding),
                            )
                        }
                        if (editingText && detail.record.optBoolean("editableText") && !detail.deleted) {
                            item {
                                Column(
                                    Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding, vertical = 8.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    OutlinedTextField(
                                        value = editText,
                                        onValueChange = { editText = it },
                                        modifier = Modifier.fillMaxWidth(),
                                        label = { Text(tr("收藏文字（最多8192字节）")) },
                                        minLines = 3,
                                        maxLines = 8,
                                        enabled = !state.busy,
                                    )
                                    PyPrimaryButton(
                                        text = tr("保存修改"),
                                        enabled = !state.busy && validFavoriteText(editText) && editText != detail.body,
                                        onClick = {
                                            val command = JSONObject()
                                                .put("kind", "edit_text")
                                                .put("id", detail.id)
                                                .put("sequence", detail.record.getLong("sequence"))
                                                .put("text", editText)
                                            state.mutate(scope, command, { latestCall(it) }) {
                                                editingText = false
                                            }
                                        },
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                    Text(
                                        tr("修改会覆盖云端原文字，并以当前版本号 {0} 提交；版本冲突时微信会拒绝。", detail.record.getLong("sequence")),
                                        style = type.footnote,
                                        color = colors.secondaryText,
                                    )
                                }
                            }
                        }
                        if (editingTags && !detail.deleted) {
                            item {
                                Column(
                                    Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding, vertical = 8.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    OutlinedTextField(
                                        value = editTags,
                                        onValueChange = { editTags = it },
                                        modifier = Modifier.fillMaxWidth(),
                                        label = { Text(tr("标签（用中文逗号分隔，最多 12 个，每个最多 80 字节）")) },
                                        maxLines = 3,
                                        enabled = !state.busy,
                                    )
                                    PyPrimaryButton(
                                        text = tr("保存标签"),
                                        enabled = !state.busy && validFavoriteTags(editTags),
                                        onClick = {
                                            val command = JSONObject()
                                                .put("kind", "tags")
                                                .put("id", detail.id)
                                                .put("sequence", detail.record.getLong("sequence"))
                                                .put("tags", JSONArray(validFavoriteTagList(editTags)))
                                            state.mutate(scope, command, { latestCall(it) }) {
                                                editingTags = false
                                            }
                                        },
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                    Text(
                                        tr("标签会整体替换云端标签；留空表示清空全部标签。"),
                                        style = type.footnote,
                                        color = colors.secondaryText,
                                    )
                                }
                            }
                        }
                    noteReadError?.let { message ->
                        item {
                            Text(message, style = type.footnote, color = colors.destructive, modifier = Modifier.padding(horizontal = PyDim.pagePadding))
                        }
                    }
                    if (editingLink && !detail.deleted) {
                        item {
                            Column(
                                Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding, vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                OutlinedTextField(
                                    value = editLinkTitle,
                                    onValueChange = { editLinkTitle = it },
                                    modifier = Modifier.fillMaxWidth(),
                                    label = { Text(tr("标题")) },
                                    enabled = !state.busy,
                                )
                                OutlinedTextField(
                                    value = editLinkAddress,
                                    onValueChange = { editLinkAddress = it },
                                    modifier = Modifier.fillMaxWidth(),
                                    label = { Text(tr("链接地址（需含 ://）")) },
                                    enabled = !state.busy,
                                )
                                PyPrimaryButton(
                                    text = tr("保存链接"),
                                    enabled = !state.busy && FavoriteWrites.linkProblem(editLinkTitle, editLinkAddress) == null,
                                    onClick = {
                                        val command = FavoriteWrites.editLink(
                                            account,
                                            newFavoriteOperation(),
                                            detail.id,
                                            detail.record.getLong("sequence"),
                                            editLinkTitle.trim(),
                                            editLinkAddress.trim(),
                                        ).getJSONObject("command")
                                        state.mutate(scope, command, { latestCall(it) }) { editingLink = false }
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                Text(tr("链接会整体替换云端标题与地址。"), style = type.footnote, color = colors.secondaryText)
                            }
                        }
                    }
                    val assets = runCatching { FavoriteAsset.parse(detail.record.optJSONObject("rich")) }.getOrDefault(emptyList())
                        .filter { it.exportable }
                    if (assets.isNotEmpty() || exportNotice != null || exporting) {
                        item {
                            Column(Modifier.padding(horizontal = PyDim.pagePadding)) {
                                if (assets.isNotEmpty()) {
                                    PyGroupedCard {
                                        assets.forEachIndexed { index, asset ->
                                            if (index > 0) PyRowDivider()
                                            FavoriteActionRow(
                                                title = asset.title.ifBlank { tr("附件") } + " · " + asset.bytes + tr(" 字节"),
                                                onClick = {
                                                    if (readAsset == null) {
                                                        exportNotice = tr("当前宿主未提供附件读取通道。")
                                                    } else if (!exporting) {
                                                        pendingExport = asset
                                                        exportLauncher.launch(asset.suggestedName)
                                                    }
                                                },
                                                enabled = !exporting,
                                                icon = PyIcons.download,
                                            )
                                        }
                                    }
                                }
                                if (exporting) Text(tr("正在下载并导出…"), style = type.footnote, color = colors.secondaryText, modifier = Modifier.padding(vertical = 4.dp))
                                exportNotice?.let { Text(it, style = type.footnote, color = colors.secondaryText, modifier = Modifier.padding(vertical = 4.dp)) }
                            }
                        }
                    }
                    }
                }
            }
        } else {
            val indexed = state.rows.values.map { row ->
                val tags = row.tags ?: tagIndex[row.id]
                if (row.tags == null && tags != null) {
                    val raw = JSONObject(row.raw.toString()).put("tagIndexed", true).put("tags", JSONArray(tags))
                    runCatching { CloudFavorite(raw) }.getOrDefault(row)
                } else {
                    row
                }
            }
            val visible = indexed.filter { it.matches(query, selectedType, tag) }
                .sortedWith(compareByDescending<CloudFavorite> { it.date ?: it.updated }.thenByDescending { it.id })
            PullToRefreshBox(
                isRefreshing = state.refreshing,
                onRefresh = { state.refresh(scope) { latestCall(it) } },
                modifier = Modifier.fillMaxWidth().weight(1f),
            ) {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(bottom = 16.dp),
                ) {
                    if (state.busy) {
                        item {
                            PyGroupedCard(Modifier.padding(horizontal = PyDim.pagePadding, vertical = 8.dp)) {
                                FavoriteActionRow(title = tr("停止读取"), onClick = state::cancel, icon = PyIcons.close, chevron = false)
                            }
                        }
                    }
                    creator.phase?.let { phase ->
                        item {
                            Text(
                                when (phase) {
                                    "accepted" -> tr("云端已确认保存，编号 {0}。", creator.entry?.optJSONObject("receipt")?.optLong("id"))
                                    "rejected" -> tr("微信明确拒绝了保存请求。")
                                    "not_submitted", "prepared" -> tr("已知尚未提交；可检查文字后手动保存。")
                                    "submitting" -> tr("正在提交，请等待确认。")
                                    else -> tr("保存结果待核对：请在微信检查，禁止自动或手动重发此操作。")
                                },
                                style = type.footnote,
                                color = colors.secondaryText,
                                modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 4.dp),
                            )
                        }
                    }
                    creator.error?.let {
                        item {
                            Text(it, style = type.footnote, color = colors.destructive, modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 4.dp))
                        }
                    }
                    if (creating) {
                        item {
                            Column(
                                Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding, vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                OutlinedTextField(draft, { draft = it }, Modifier.fillMaxWidth(), label = { Text(tr("收藏文字（最多8192字节）")) }, minLines = 3, maxLines = 6, enabled = creator.canCreate)
                                PyPrimaryButton(
                                    text = tr("保存到云端"),
                                    enabled = creator.canCreate && !state.busy && validFavoriteText(draft),
                                    onClick = {
                                        val online = try {
                                            val connectivity = context.getSystemService(ConnectivityManager::class.java)
                                            connectivity?.getNetworkCapabilities(connectivity.activeNetwork)
                                                ?.let { it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) && it.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) } == true
                                        } catch (_: SecurityException) { false }
                                        creator.submit(
                                            scope,
                                            FavoriteTextDraft(draft),
                                            favoritesOnline(context),
                                            state.sessionReady,
                                            { payload -> latestCall(JSONObject().put("action", "cloud_favorite_write").put("command", payload)) },
                                        ) {
                                            creating = false; draft = ""
                                            state.loadPage(scope, { latestCall(it) }, reset = true)
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                Text(tr("只有点击保存才会提交；中断或无法确认的请求保留日志，不会重发。"), style = type.footnote, color = colors.secondaryText)
                            }
                        }
                    }
                    item {
                        PyGroupedCard(Modifier.padding(horizontal = PyDim.pagePadding)) {
                            FavoriteActionRow(title = tr("标签目录"), onClick = { catalogOpen = true }, enabled = !state.busy, icon = PyIcons.tag)
                            PyRowDivider()
                            FavoriteActionRow(title = tr("批量管理（删除 / 追加标签）"), onClick = { batchOpen = true }, enabled = !state.busy && state.rows.isNotEmpty(), icon = PyIcons.select)
                            PyRowDivider()
                            FavoriteActionRow(title = tr("新建链接收藏"), onClick = { linkOpen = true }, enabled = creator.canCreate, icon = PyIcons.link)
                            if (uploadNote != null) {
                                PyRowDivider()
                                FavoriteActionRow(title = tr("新建云笔记"), onClick = { noteDraft = FavoriteNoteDraft("", null) }, enabled = creator.canCreate, icon = PyIcons.compose)
                            }
                        }
                    }
                    item {
                        PySearchField(
                            value = query,
                            onValueChange = { query = it },
                            placeholder = tr("搜索标题、摘要、类型或标签"),
                            modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 8.dp),
                        )
                    }
                    if (tag.isNotBlank()) {
                        item {
                            Row(
                                modifier = Modifier
                                    .padding(horizontal = PyDim.pagePadding, vertical = 2.dp)
                                    .clip(RoundedCornerShape(percent = 50))
                                    .background(colors.accent.copy(alpha = 0.14f))
                                    .clickable { tag = "" }
                                    .padding(horizontal = 12.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = tr("标签：{0}", tag),
                                    style = type.footnote,
                                    color = colors.accent,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Icon(
                                    imageVector = PyIcons.close,
                                    contentDescription = tr("清除标签筛选"),
                                    tint = colors.accent,
                                    modifier = Modifier.size(14.dp),
                                )
                            }
                        }
                    }
                    item {
                        val types = state.rows.values.filterNot { it.deleted }.map { if (it.type == 16) 4 else it.type }.distinct().sorted()
                        Row(
                            Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = PyDim.pagePadding, vertical = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            PyFilterPill(
                                label = tr("全部类型"),
                                selected = selectedType == null,
                                onClick = { selectedType = null },
                                role = androidx.compose.ui.semantics.Role.RadioButton,
                            )
                            types.forEach { type ->
                                PyFilterPill(
                                    label = favoriteTypeTitle(type),
                                    selected = selectedType == type,
                                    onClick = { selectedType = type },
                                    role = androidx.compose.ui.semantics.Role.RadioButton,
                                )
                            }
                        }
                    }
                    item {
                        Column(
                            Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding, vertical = 4.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                tr("已读 {0} 页 · 当前 {1} 条 · 匹配 {2} 条", state.pages.size, state.rows.values.count { !it.deleted }, visible.size),
                                style = type.footnote,
                                color = colors.secondaryText,
                            )
                            Text(tr("筛选仅覆盖已读取页；继续加载可扩展范围。日期未知时按更新时间排列。"), style = type.footnote, color = colors.secondaryText)
                        }
                    }
                    if (visible.isEmpty()) item {
                        PyEmptyState(icon = PyIcons.favorites, title = if (state.busy) tr("正在读取收藏…") else tr("当前读取范围内没有匹配收藏。"))
                    }
                    itemsIndexed(visible, key = { _, row -> row.id }) { index, row ->
                        FavoriteCardRow(
                            title = row.title.ifBlank { row.typeTitle },
                            preview = row.preview,
                            meta = "${row.typeTitle} · ${favoriteDate(row.date ?: row.updated)}",
                            typeIcon = favoriteTypeIcon(row.type),
                            rawTags = row.tags?.takeIf { it.isNotEmpty() },
                            onTagClick = { clicked -> tag = if (tag == clicked) "" else clicked },
                            isFirst = index == 0,
                            isLast = index == visible.lastIndex,
                            modifier = Modifier.padding(horizontal = PyDim.pagePadding),
                            onClick = { if (!state.busy) state.loadDetail(scope, { latestCall(it) }, row.id) },
                        )
                    }
                    item {
                        if (state.loadingMore) {
                            FavoritesLoadingRow(tr("正在加载更多…"), Modifier.padding(horizontal = PyDim.pagePadding, vertical = 8.dp))
                        }
                        if (state.failedMode == "more" && !state.busy) {
                            state.error?.let { message ->
                                FavoritesErrorRow(
                                    message = message,
                                    onRetry = { state.retry(scope) { latestCall(it) } },
                                    modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 8.dp),
                                )
                            }
                        }
                        PyGroupedCard(Modifier.padding(horizontal = PyDim.pagePadding, vertical = 8.dp)) {
                            FavoriteActionRow(
                                title = tr("从头刷新"),
                                onClick = { state.loadPage(scope, { latestCall(it) }, reset = true) },
                                enabled = !state.busy,
                                icon = PyIcons.refresh,
                            )
                            PyRowDivider()
                            // 手动按钮保留为兜底：与自动加载共用 busy/游标保护，不会重复触发。
                            FavoriteActionRow(
                                title = tr("加载下一页"),
                                onClick = { state.loadPage(scope, { latestCall(it) }) },
                                enabled = !state.busy && state.more && !state.blocked,
                                icon = PyIcons.download,
                            )
                            if (state.pages.isNotEmpty()) {
                                PyRowDivider()
                                FavoriteActionRow(
                                    title = if (showJson) tr("收起页 JSON") else tr("完整页 JSON"),
                                    onClick = { showJson = !showJson },
                                    icon = PyIcons.file,
                                )
                            }
                        }
                        if (!state.more && state.pages.isNotEmpty()) {
                            Text(
                                tr("已读取本轮全部页面。"),
                                style = type.footnote,
                                color = colors.secondaryText,
                                modifier = Modifier.padding(horizontal = PyDim.pagePadding),
                            )
                        }
                    }
                    if (showJson) state.pages.forEachIndexed { index, page ->
                        item {
                            Column(Modifier.padding(horizontal = PyDim.pagePadding, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(tr("第 {0} 页", index + 1), style = type.footnote, color = colors.secondaryText)
                                SelectionContainer { Text(page.toString(2), style = type.footnote, color = colors.primaryText) }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 分组卡片里的一行操作：accent 文字 + 可选图标 + 右侧 chevron；禁用时变灰。 */
@Composable
private fun FavoriteActionRow(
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

/** 收藏列表的一行：左侧类型图标徽标 + 标题摘要 + 可点选 `#标签` 芯片，行间 [PyRowDivider]。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FavoriteCardRow(
    title: String,
    preview: String,
    meta: String,
    typeIcon: ImageVector,
    rawTags: List<String>?,
    onTagClick: (String) -> Unit,
    isFirst: Boolean,
    isLast: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    val shape = RoundedCornerShape(
        topStart = if (isFirst) PyDim.cardCorner else 0.dp,
        topEnd = if (isFirst) PyDim.cardCorner else 0.dp,
        bottomStart = if (isLast) PyDim.cardCorner else 0.dp,
        bottomEnd = if (isLast) PyDim.cardCorner else 0.dp,
    )
    Column(modifier.fillMaxWidth().clip(shape).background(colors.cardBackground)) {
        Row(
            Modifier
                .fillMaxWidth()
                .clickable(onClick = onClick)
                .padding(horizontal = PyDim.pagePadding, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(PyDim.rowSpacing),
            verticalAlignment = Alignment.Top,
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(9.dp))
                    .background(colors.accent.copy(alpha = 0.12f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = typeIcon,
                    contentDescription = null,
                    tint = colors.accent,
                    modifier = Modifier.size(20.dp),
                )
            }
            Column(
                Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(title, style = type.headline, color = colors.primaryText, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (preview.isNotBlank()) {
                    Text(preview, style = type.subheadline, color = colors.secondaryText, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                Text(meta, style = type.caption, color = colors.tertiaryText)
                if (!rawTags.isNullOrEmpty()) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        rawTags.forEach { tagText ->
                            Text(
                                text = "#$tagText",
                                style = type.caption2,
                                color = colors.accent,
                                maxLines = 1,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(percent = 50))
                                    .background(colors.accent.copy(alpha = 0.10f))
                                    .clickable { onTagClick(tagText) }
                                    .padding(horizontal = 8.dp, vertical = 3.dp),
                            )
                        }
                    }
                }
            }
        }
        if (!isLast) PyRowDivider(Modifier.padding(start = PyDim.pagePadding + 40.dp + PyDim.rowSpacing))
    }
}

private fun favoriteTypeIcon(type: Int): ImageVector = when (type) {
    2 -> PyIcons.image
    3 -> PyIcons.voice
    4, 16, 20, 21 -> PyIcons.video
    5, 19, 24 -> PyIcons.link
    6 -> PyIcons.location
    7, 32, 33 -> PyIcons.music
    8 -> PyIcons.file
    13, 17 -> PyIcons.contacts
    14 -> PyIcons.messages
    else -> PyIcons.favorites
}

private fun favoriteDate(seconds: Long): String = if (seconds > 0) DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(seconds * 1000)) else tr("日期未知")

/** 列表尾部是否进入预取范围；判定本体是纯函数 [isNearListEnd]，这里只负责从 Compose 读出可见项。 */
private fun LazyListState.nearListEnd(): Boolean {
    val info = layoutInfo
    return isNearListEnd(info.visibleItemsInfo.lastOrNull()?.index ?: -1, info.totalItemsCount)
}

/** 失败后的可重试错误行：保留已读内容，只在原位给出错误与重试入口（对应 client-ui 的 role=alert 行）。 */
@Composable
private fun FavoritesErrorRow(message: String, onRetry: () -> Unit, modifier: Modifier = Modifier) {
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
private fun FavoritesLoadingRow(label: String, modifier: Modifier = Modifier) {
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

internal class FavoritesReadState(private val account: String) {
    var sessionReady by mutableStateOf(false); private set
    var rows by mutableStateOf<Map<Long, CloudFavorite>>(emptyMap()); private set
    var pages by mutableStateOf<List<JSONObject>>(emptyList()); private set
    var more by mutableStateOf(true); private set
    var blocked by mutableStateOf(false); private set
    var busy by mutableStateOf(false); private set
    var refreshing by mutableStateOf(false); private set
    var loadingMore by mutableStateOf(false); private set
    var error by mutableStateOf<String?>(null); private set
    var notice by mutableStateOf<String?>(null); private set
    /** 最近一次失败的读取类型："refresh"、"reset"、"more" 或 "detail"。 */
    var failedMode by mutableStateOf<String?>(null); private set
    var lastAutoCursor by mutableStateOf<String?>(null); private set
    /** 下一次续页要用的游标（跟随 inventory，供自动加载判定与 Compose 观察）。 */
    var nextCursor by mutableStateOf(""); private set
    var selectedId by mutableStateOf<Long?>(null); private set
    var detail by mutableStateOf<CloudFavoriteDetail?>(null); private set
    private val inventory = CloudFavoritesInventory()
    private var job: Job? = null
    private var token = 0L
    private var foreground = true
    /** 写入完成后要重新读取详情的编号与调用器；[run] 收尾时 busy 已清零，此时才能真正重读。 */
    private var reloadId: Long? = null
    private var reloadCall: (suspend (JSONObject) -> JSONObject)? = null
    /** 写入的结果要跨过随后自动重读详情的那一次 [run]，否则会被重读开头的清空抹掉。 */
    private var pendingNotice: String? = null
    private var pendingError: String? = null

    fun setForeground(value: Boolean) {
        foreground = value
        if (!value) { sessionReady = false; cancel() }
    }

    fun cancel() {
        token++
        job?.cancel()
        job = null
        reloadId = null
        reloadCall = null
        pendingNotice = null
        pendingError = null
        if (busy) notice = tr("已停止读取；尚未完成的响应不会应用。可重试当前页。")
        busy = false; refreshing = false; loadingMore = false
    }

    fun closeDetail() { selectedId = null; detail = null; error = null; notice = null }

    private fun run(scope: CoroutineScope, mode: String, block: suspend () -> Unit): Boolean {
        if (busy || !foreground) return false
        val requestToken = ++token
        // 写入之后的重读必须保留写入的结论（成功提示或失败原因），只在没有结论时才清空。
        val carriedNotice = pendingNotice
        val carriedError = pendingError
        pendingNotice = null
        pendingError = null
        busy = true
        error = carriedError
        notice = carriedNotice
        failedMode = if (carriedError != null) mode else null
        refreshing = mode == "refresh" && rows.isNotEmpty()
        loadingMore = mode == "more"
        job = scope.launch {
            try { block() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                if (token == requestToken) {
                    sessionReady = false
                    error = failure.message ?: tr("收藏读取失败，请重试。")
                    failedMode = mode
                }
            }
            finally {
                if (token == requestToken) {
                    busy = false; refreshing = false; loadingMore = false; job = null
                    // 写入（无论结果）之后都必须让用户看到服务端的真实状态：版本号、标签与删除标记。
                    val pendingId = reloadId
                    val pendingCall = reloadCall
                    reloadId = null
                    reloadCall = null
                    if (pendingId != null && pendingCall != null) loadDetail(scope, pendingCall, pendingId)
                }
            }
        }
        return true
    }

    fun loadPage(scope: CoroutineScope, call: suspend (JSONObject) -> JSONObject, reset: Boolean = false): Boolean {
        if (busy || !foreground || (!reset && (!more || blocked))) return false
        if (reset) lastAutoCursor = null
        return run(scope, if (reset) "reset" else "more") {
            val requestedCursor = if (reset) "" else inventory.cursor
            val reply = call(JSONObject().put("action", "cloud_favorites_page").put("account", account).put("cursor", requestedCursor))
            coroutineContext.ensureActive()
            val page = CloudFavoritesPage.parse(reply, account)
            sessionReady = true
            inventory.accept(page, requestedCursor, reset)
            rows = inventory.rows
            pages = inventory.pages
            more = inventory.more
            blocked = inventory.blocked
            nextCursor = inventory.cursor
            if (blocked) error = tr("续页已停止：游标未前进、重复或已达 500 页读取上限。可从头刷新。")
        }
    }

    /**
     * 下拉刷新：从头读第一页，但不清空已读内容。
     * 刷新页覆盖头部并保留已加载的旧页与旧游标；只有服务端表示整份列表都在这一页时才整体替换。
     */
    fun refresh(scope: CoroutineScope, call: suspend (JSONObject) -> JSONObject): Boolean {
        if (busy || !foreground) return false
        lastAutoCursor = null
        return run(scope, "refresh") {
            val reply = call(JSONObject().put("action", "cloud_favorites_page").put("account", account).put("cursor", ""))
            coroutineContext.ensureActive()
            val page = CloudFavoritesPage.parse(reply, account)
            sessionReady = true
            if (refreshedWindowReplaces(rows.keys, page.changes.map { it.id }, page.more)) {
                inventory.accept(page, "", reset = true)
                rows = inventory.rows
                pages = inventory.pages
                more = inventory.more
                blocked = inventory.blocked
                nextCursor = inventory.cursor
                if (blocked) error = tr("续页已停止：游标未前进、重复或已达 500 页读取上限。可从头刷新。")
            } else {
                // 保留旧游标与续页状态：已加载的尾部仍然可以继续滚动到达。
                inventory.overlay(page.changes)
                rows = inventory.rows
            }
        }
    }

    /** 失败后的重试入口：续页失败重试同一游标，续页被阻断或刷新失败则重新读第一页。 */
    fun retry(scope: CoroutineScope, call: suspend (JSONObject) -> JSONObject): Boolean = when {
        blocked -> loadPage(scope, call, reset = true)
        failedMode == "more" -> loadPage(scope, call)
        else -> refresh(scope, call)
    }

    fun autoLoadGate(nearEnd: Boolean): AutoLoadGate = AutoLoadGate(
        hasMore = more && !blocked,
        cursor = nextCursor,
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
        return loadPage(scope, call)
    }

    fun loadDetail(scope: CoroutineScope, call: suspend (JSONObject) -> JSONObject, id: Long) {
        if (busy || !foreground) return
        selectedId = id
        detail = null
        run(scope, "detail") {
            val reply = call(JSONObject().put("action", "cloud_favorite_detail").put("account", account).put("id", id))
            coroutineContext.ensureActive()
            detail = CloudFavoriteDetail.parse(reply, account, id)
            sessionReady = true
        }
    }

    /**
     * 管理动作（修改文字 / 编辑标签 / 删除）的统一提交入口。
     *
     * 与读取不同：写入类请求携带 `sequence` 作为乐观并发控制，提交后无论结果如何都必须
     * 重新读取详情，让用户看到服务端的真实状态。回执为 `cloudFavoriteWrite.outcome`：
     * `accepted` 表示服务端已接受；`rejected` 表示明确拒绝（含版本冲突）；其余按既有
     * 「结果未知」处理，绝不自动重发。
     */
    fun mutate(
        scope: CoroutineScope,
        command: JSONObject,
        call: suspend (JSONObject) -> JSONObject,
        onDone: (() -> Unit)? = null,
    ) {
        if (busy || !foreground) return
        val id = selectedId ?: return
        // Rust 要求每次写入都带一个全新的 32 位小写十六进制 operation（幂等键，最多 512 个），
        // 缺失或重复都会被判为 not_submitted，所以这里统一补齐，调用方不需要自己生成。
        command.put("operation", UUID.randomUUID().toString().replace("-", ""))
        reloadCall = call
        reloadId = id
        run(scope, "detail") {
            try {
                val reply = call(JSONObject().put("action", "cloud_favorite_write").put("account", account).put("command", command))
                coroutineContext.ensureActive()
                require(reply.optString("kind") == "cloud_favorite_write" && reply.optString("account") == account) {
                    tr("收藏写入回执无效，请下拉刷新后核对。")
                }
                val result = reply.getJSONObject("cloudFavoriteWrite")
                require(result.isNull("deleteResults") && result.isNull("tagResults") && result.isNull("inlineSaveIssue"))
                val outcome = result.getString("outcome")
                require(outcome in listOf("accepted", "rejected", "not_submitted", "needs_review"))
                val text = when (outcome) {
                    "accepted" -> tr("云端已确认保存。")
                    "rejected" -> tr("微信明确拒绝了本次修改，请刷新后核对。")
                    "not_submitted" -> tr("已知尚未提交：内容未变化、版本已过期或已被删除，请刷新后重试。")
                    else -> tr("结果待核对：请在微信检查，禁止重发此操作。")
                }
                notice = text
                pendingNotice = text
                onDone?.invoke()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                // 回执不合法同样属于「结果未知」：记录原因并仍然重读，绝不自动重发。
                pendingError = failure.message ?: tr("收藏写入失败，请刷新后核对。")
                throw failure
            }
        }
    }
}
