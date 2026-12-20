package dev.agentwechat.litetalk.stickers

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.pyui.PyEmptyState
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import dev.agentwechat.litetalk.i18n.tr

private enum class StickerTab(val label: String) {
    Saved(tr("收藏")),
    Added(tr("已添加")),
    Discover(tr("发现")),
}

/** 一个表情格子的原图字节与可显示静帧（静帧只用于显示，发送永远用原图）。 */
private class StickerTileAsset(val bytes: ByteArray, val bitmap: android.graphics.Bitmap?)

/**
 * 表情面板：收藏 / 已添加 / 发现三栏 + 表情包详情 + 本地制作。
 *
 * 写操作一律经 [StickerLibraryJournal] 登记，同一对象同时只允许一条未决操作；
 * 结果未知时保留记录并提示刷新，绝不自动重试。
 */
@Composable
internal fun StickerPanel(
    host: StickerHost,
    journal: StickerLibraryJournal,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var tab by remember { mutableStateOf(StickerTab.Saved) }
    var data by remember { mutableStateOf<StickerLibraryResult?>(null) }
    var detail by remember { mutableStateOf<StickerLibraryResult?>(null) }
    var busy by remember { mutableStateOf(false) }
    var sending by remember { mutableStateOf(false) }
    var making by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var manageId by remember { mutableStateOf<String?>(null) }
    var confirmRemoval by remember { mutableStateOf<String?>(null) }
    var makerEdge by remember { mutableStateOf(240) }
    var reconciled by remember { mutableStateOf(false) }
    val assets = remember { mutableStateMapOf<String, StickerTileAsset>() }
    val failed = remember { mutableStateListOf<String>() }

    suspend fun load(useReconcile: Boolean) {
        busy = true
        message = null
        val reconcile = useReconcile && tab == StickerTab.Saved
        val query = when (tab) {
            StickerTab.Saved -> if (reconcile) StickerLibrary.reconcile() else StickerLibrary.saved()
            StickerTab.Added -> StickerLibrary.packs(added = true)
            StickerTab.Discover -> StickerLibrary.packs(added = false)
        }
        when (val reply = host.library(query, reconcile)) {
            is StickerLibraryReply.Ok -> {
                data = reply.result
                if (reconcile) journal.reconcile(reply.result)
            }
            else -> message = StickerLibraryReplies.message(reply)
        }
        if (useReconcile) reconciled = true
        busy = false
    }

    suspend fun loadMore() {
        val current = data ?: return
        busy = true
        when (val reply = host.library(StickerLibrary.packs(added = false, more = true), false)) {
            is StickerLibraryReply.Ok -> {
                val existing = current.packs.orEmpty()
                val merged = existing + reply.result.packs.orEmpty().filter { row -> existing.none { it.id == row.id } }
                data = reply.result.copy(packs = merged)
            }
            else -> message = StickerLibraryReplies.message(reply)
        }
        busy = false
    }

    fun mutate(edit: StickerEdit, query: (String) -> JSONObject) {
        if (busy) return
        if (!edit.isValid()) {
            message = tr("这个操作无效。")
            return
        }
        if (journal.hasPending(edit)) {
            message = tr("上一个操作仍未确认，请先刷新列表。")
            return
        }
        val operation = journal.begin(edit)
        if (operation == null) {
            message = journal.error ?: tr("无法记录这次操作，未提交。")
            return
        }
        scope.launch {
            busy = true
            val reply = host.library(query(operation), false)
            val result = (reply as? StickerLibraryReply.Ok)?.result
            val outcome = when (reply) {
                is StickerLibraryReply.Ok -> reply.result.mutation ?: "needs_review"
                else -> if (StickerLibraryReplies.guaranteesNotSubmitted(reply)) "not_submitted" else "needs_review"
            }
            message = if (journal.finish(operation, outcome, result)) {
                StickerLibraryReplies.message(reply)
            } else {
                tr("未能保存本机操作记录；请刷新后核对，勿重复操作。")
            }
            manageId = null
            val openPack = detail?.detail?.id
            busy = false
            if (openPack != null) {
                busy = true
                when (val again = host.library(StickerLibrary.detail(openPack), false)) {
                    is StickerLibraryReply.Ok -> detail = again.result
                    else -> message = StickerLibraryReplies.message(again)
                }
                busy = false
            } else {
                load(false)
            }
        }
    }

    fun sendTile(key: String) {
        if (sending || busy) return
        val asset = assets[key] ?: return
        scope.launch {
            sending = true
            if (!host.canSend(asset.bytes)) {
                sending = false
                message = tr("这个表情不能发送（格式或大小不受支持）。")
                return@launch
            }
            val sent = host.send(asset.bytes)
            sending = false
            if (sent) onClose() else message = tr("表情未发送。")
        }
    }

    fun makeSticker(uri: Uri) {
        if (making || busy) return
        scope.launch {
            making = true
            message = null
            val source = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openInputStream(uri)?.use { stream ->
                        val out = java.io.ByteArrayOutputStream()
                        val buffer = ByteArray(64 * 1024)
                        var total = 0
                        while (true) {
                            val read = stream.read(buffer)
                            if (read <= 0) break
                            total += read
                            if (total > StickerMedia.MAX_SOURCE_BYTES) return@runCatching null
                            out.write(buffer, 0, read)
                        }
                        out.toByteArray()
                    }
                }.getOrNull()
            }
            if (source == null || source.isEmpty()) {
                making = false
                message = tr("无法读取这张图片（或图片超过 12 MiB）。")
                return@launch
            }
            val gif = host.make(source, makerEdge)
            if (gif == null) {
                making = false
                message = tr("制作失败：这张图片无法转成表情。")
                return@launch
            }
            val id = StickerMedia.digest(gif)
            val edit = StickerEdit.Save(id)
            if (journal.hasPending(edit)) {
                making = false
                message = tr("这个表情的上一次保存仍未确认，请先刷新列表。")
                return@launch
            }
            val operation = journal.begin(edit)
            if (operation == null) {
                making = false
                message = journal.error ?: tr("无法记录这次保存，未提交。")
                return@launch
            }
            val reply = host.savePrepared(operation, id, gif)
            val result = (reply as? StickerLibraryReply.Ok)?.result
            val outcome = when (reply) {
                is StickerLibraryReply.Ok -> when {
                    reply.result.mutation != null -> reply.result.mutation
                    edit.verified(reply.result) -> "accepted"
                    else -> "needs_review"
                }
                else -> if (StickerLibraryReplies.guaranteesNotSubmitted(reply)) "not_submitted" else "needs_review"
            }
            message = if (journal.finish(operation, outcome, result)) {
                StickerLibraryReplies.message(reply)
            } else {
                tr("未能保存本机操作记录；请刷新后核对，勿重复操作。")
            }
            making = false
            tab = StickerTab.Saved
            load(false)
        }
    }

    val imagePicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) makeSticker(uri)
    }

    LaunchedEffect(tab) {
        data = null
        detail = null
        manageId = null
        load(!reconciled)
    }

    BackHandler {
        if (detail != null) detail = null else onClose()
    }

    val open = detail
    Column(modifier.fillMaxSize()) {
        if (open != null) {
            val pack = open.detail
            PyInlineTopBar(
                title = pack?.name?.ifEmpty { tr("表情包") } ?: tr("表情包"),
                onBack = { detail = null },
                actions = {
                    if (pack != null) {
                        val added = open.isAdded == true
                        TextButton(
                            onClick = { mutate(StickerEdit.Pack(pack.id, !added)) { operation ->
                                StickerLibrary.setPack(operation, pack.id, !added)
                            } },
                            enabled = !busy,
                        ) {
                            Text(if (added) tr("移除") else tr("添加"), color = if (added) colors.destructive else colors.accent)
                        }
                    }
                },
            )
            message?.let {
                Text(it, style = type.footnote, color = colors.secondaryText, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
            }
            val entries = open.entries.orEmpty()
            if (entries.isEmpty()) {
                PyEmptyState(
                    icon = PyIcons.sticker,
                    title = if (busy) tr("正在读取…") else tr("这个表情包没有可用表情"),
                )
            } else {
                LazyColumn(
                    contentPadding = PaddingValues(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(entries.chunked(4)) { row ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            row.forEach { entry ->
                                StickerTile(
                                    id = entry.id,
                                    pack = pack?.id,
                                    enabled = entry.isLoadable,
                                    host = host,
                                    assets = assets,
                                    failed = failed,
                                    selected = false,
                                    onTap = { sendTile((pack?.id ?: "") + "/" + entry.id) },
                                    onLongPress = {},
                                )
                            }
                        }
                    }
                }
            }
        } else {
            PyInlineTopBar(
                title = tr("表情"),
                onBack = onClose,
                actions = {
                    IconButton(onClick = { scope.launch { load(false) } }, enabled = !busy) {
                        Icon(imageVector = PyIcons.refresh, contentDescription = tr("刷新"), tint = colors.accent)
                    }
                },
            )
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                StickerTab.values().forEach { entry ->
                    TextButton(onClick = { if (!busy) tab = entry }, enabled = !busy) {
                        Text(
                            entry.label,
                            style = type.subheadline,
                            color = if (tab == entry) colors.accent else colors.secondaryText,
                        )
                    }
                }
            }
            message?.let {
                Text(it, style = type.footnote, color = colors.secondaryText, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
            }
            if (busy || sending) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    Text(if (sending) tr("正在发送…") else tr("正在读取…"), style = type.footnote, color = colors.secondaryText)
                }
            }
            when (tab) {
                StickerTab.Saved -> {
                    val saved = data?.saved.orEmpty()
                    if (saved.isEmpty()) {
                        PyEmptyState(
                            icon = PyIcons.sticker,
                            title = if (busy) tr("正在读取…") else tr("还没有收藏表情"),
                            description = tr("在微信里收藏的表情会出现在这里。"),
                        )
                    } else {
                        val managing = manageId
                        if (managing != null) {
                            SavedManageBar(
                                id = managing,
                                order = saved,
                                enabled = !busy,
                                onMove = { anchor ->
                                    mutate(StickerEdit.Move(managing, anchor)) { operation ->
                                        StickerLibrary.moveSaved(operation, managing, anchor, saved)
                                    }
                                },
                                onRemove = { confirmRemoval = managing },
                                onCancel = { manageId = null },
                            )
                        }
                        LazyColumn(
                            contentPadding = PaddingValues(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            items(saved.chunked(4)) { row ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    row.forEach { id ->
                                        StickerTile(
                                            id = id,
                                            pack = null,
                                            enabled = true,
                                            host = host,
                                            assets = assets,
                                            failed = failed,
                                            selected = manageId == id,
                                            onTap = { sendTile("/" + id) },
                                            onLongPress = { manageId = id },
                                        )
                                    }
                                }
                            }
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(tr("制作"), style = type.footnote, color = colors.secondaryText)
                        StickerMedia.EDGES.forEach { edge ->
                            TextButton(onClick = { makerEdge = edge }, enabled = !making) {
                                Text(
                                    edge.toString(),
                                    style = type.footnote,
                                    color = if (makerEdge == edge) colors.accent else colors.secondaryText,
                                )
                            }
                        }
                        Spacer(Modifier.weight(1f))
                        TextButton(
                            onClick = {
                                imagePicker.launch(
                                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                                )
                            },
                            enabled = !making && !busy,
                        ) {
                            Text(if (making) tr("制作中…") else tr("从相册制作"))
                        }
                    }
                }
                StickerTab.Added, StickerTab.Discover -> {
                    val packs = data?.packs.orEmpty()
                    if (packs.isEmpty()) {
                        PyEmptyState(
                            icon = PyIcons.sticker,
                            title = if (busy) tr("正在读取…") else tr("没有可显示的表情包"),
                        )
                    } else {
                        LazyColumn(
                            contentPadding = PaddingValues(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            items(packs) { row ->
                                PackRow(
                                    row = row,
                                    actionLabel = if (tab == StickerTab.Added) tr("移除") else tr("添加"),
                                    destructive = tab == StickerTab.Added,
                                    enabled = !busy,
                                    onOpen = {
                                        scope.launch {
                                            busy = true
                                            when (val reply = host.library(StickerLibrary.detail(row.id), false)) {
                                                is StickerLibraryReply.Ok -> detail = reply.result
                                                else -> message = StickerLibraryReplies.message(reply)
                                            }
                                            busy = false
                                        }
                                    },
                                    onAction = {
                                        val added = tab == StickerTab.Added
                                        mutate(StickerEdit.Pack(row.id, !added)) { operation ->
                                            StickerLibrary.setPack(operation, row.id, !added)
                                        }
                                    },
                                )
                            }
                            if (tab == StickerTab.Discover && data?.complete == false) {
                                item {
                                    TextButton(
                                        onClick = { scope.launch { loadMore() } },
                                        enabled = !busy,
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Text(tr("加载更多"))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    val pendingRemoval = confirmRemoval
    if (pendingRemoval != null) {
        val order = data?.saved.orEmpty()
        AlertDialog(
            onDismissRequest = { confirmRemoval = null },
            title = { Text(tr("从微信收藏中移除此表情？")) },
            text = { Text(tr("移除后其他设备也会同步删除。")) },
            confirmButton = {
                TextButton(onClick = {
                    confirmRemoval = null
                    mutate(StickerEdit.Remove(pendingRemoval)) { operation ->
                        StickerLibrary.removeSaved(operation, pendingRemoval, order)
                    }
                }) {
                    Text(tr("移除"), color = colors.destructive)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmRemoval = null }) { Text(tr("取消")) }
            },
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun StickerTile(
    id: String,
    pack: String?,
    enabled: Boolean,
    host: StickerHost,
    assets: MutableMap<String, StickerTileAsset>,
    failed: MutableList<String>,
    selected: Boolean,
    onTap: () -> Unit,
    onLongPress: () -> Unit,
) {
    val colors = PyTheme.colors
    val key = (pack ?: "") + "/" + id
    val asset = assets[key]
    LaunchedEffect(key) {
        if (!enabled || assets.containsKey(key) || failed.contains(key)) return@LaunchedEffect
        val bytes = host.asset(id, pack)
        if (bytes == null) {
            failed.add(key)
            return@LaunchedEffect
        }
        val bitmap = withContext(Dispatchers.IO) { StickerMedia.stillBitmap(bytes) }
        assets[key] = StickerTileAsset(bytes, bitmap)
    }
    val shape = RoundedCornerShape(10.dp)
    Box(
        modifier = Modifier
            .size(72.dp)
            .clip(shape)
            .background(colors.groupedBackground)
            .then(if (selected) Modifier.border(2.dp, colors.accent, shape) else Modifier)
            .combinedClickable(enabled = enabled && asset != null, onClick = onTap, onLongClick = onLongPress),
        contentAlignment = Alignment.Center,
    ) {
        val bitmap = asset?.bitmap
        when {
            bitmap != null -> Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = tr("表情"),
                modifier = Modifier.size(56.dp),
            )
            failed.contains(key) || !enabled -> Text(
                tr("不可用"),
                style = PyTheme.type.caption2,
                color = colors.tertiaryText,
            )
            else -> CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
        }
    }
}

@Composable
private fun SavedManageBar(
    id: String,
    order: List<String>,
    enabled: Boolean,
    onMove: (String?) -> Unit,
    onRemove: () -> Unit,
    onCancel: () -> Unit,
) {
    val colors = PyTheme.colors
    val index = order.indexOf(id)
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (index > 0) {
            TextButton(onClick = { onMove(null) }, enabled = enabled) { Text(tr("移至首位")) }
        }
        if (index > 1) {
            TextButton(onClick = { onMove(order[index - 2]) }, enabled = enabled) { Text(tr("上移")) }
        }
        if (index >= 0 && index + 1 < order.size) {
            TextButton(onClick = { onMove(order[index + 1]) }, enabled = enabled) { Text(tr("下移")) }
        }
        TextButton(onClick = onRemove, enabled = enabled) { Text(tr("移除"), color = colors.destructive) }
        Spacer(Modifier.weight(1f))
        TextButton(onClick = onCancel) { Text(tr("取消")) }
    }
}

@Composable
private fun PackRow(
    row: StickerPackRow,
    actionLabel: String,
    destructive: Boolean,
    enabled: Boolean,
    onOpen: () -> Unit,
    onAction: () -> Unit,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(colors.cardBackground)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                row.name.ifEmpty { row.id },
                style = type.subheadline,
                color = colors.primaryText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (row.caption.isNotEmpty()) {
                Text(
                    row.caption,
                    style = type.footnote,
                    color = colors.secondaryText,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        TextButton(onClick = onOpen, enabled = enabled) { Text(tr("查看")) }
        TextButton(onClick = onAction, enabled = enabled) {
            Text(actionLabel, color = if (destructive) colors.destructive else colors.accent)
        }
    }
}
