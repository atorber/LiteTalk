package dev.agentwechat.litetalk.favorites

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.chat.FavoriteTarget
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyEmptyState
import dev.agentwechat.litetalk.pyui.PyGroupedCard
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyPrimaryButton
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject
import dev.agentwechat.litetalk.i18n.tr

internal fun favoritesOnline(context: Context): Boolean {
    val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
    val network = manager.activeNetwork ?: return false
    val capabilities = manager.getNetworkCapabilities(network) ?: return false
    return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
}

/**
 * Cloud tag catalog: read the revision, then rename / delete / bind / unbind / create against it.
 * A needs_review receipt or an unreadable reply locks editing until the catalog is read again.
 */
@Composable
internal fun FavoriteCatalogScreen(
    account: String,
    call: suspend (JSONObject) -> JSONObject,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val latestCall by rememberUpdatedState(call)
    val type = PyTheme.type
    var catalog by remember(account) { mutableStateOf<FavoriteCatalog?>(null) }
    var busy by remember(account) { mutableStateOf(false) }
    var locked by remember(account) { mutableStateOf(false) }
    var error by remember(account) { mutableStateOf<String?>(null) }
    var notice by remember(account) { mutableStateOf<String?>(null) }
    var newName by remember(account) { mutableStateOf("") }
    var renamingId by remember(account) { mutableStateOf<Long?>(null) }
    var renameText by remember(account) { mutableStateOf("") }
    var confirmingDelete by remember(account) { mutableStateOf<FavoriteCatalogRow?>(null) }

    suspend fun reload() {
        catalog = FavoriteCatalog.parse(latestCall(FavoriteCatalogRequests.read(account, null)), account)
    }

    fun refresh() {
        if (busy) return
        busy = true; error = null; notice = null
        scope.launch {
            try { reload(); locked = false }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { error = tr("标签目录读取失败，请稍后重试。") }
            finally { busy = false }
        }
    }

    LaunchedEffect(account) { refresh() }

    fun edit(build: (String, String) -> JSONObject) {
        val current = catalog ?: return
        if (busy || locked) return
        busy = true; error = null; notice = null
        scope.launch {
            try {
                val receipt = FavoriteWriteReceipt.parse(latestCall(build(newFavoriteOperation(), current.revision)), account)
                if (receipt.outcome == "needs_review") {
                    locked = true
                    notice = tr("标签目录操作结果待核对；请重新读取目录后再操作，禁止重发。")
                } else {
                    notice = if (receipt.accepted) tr("标签目录已更新。") else FavoriteWrites.outcomeLabel(receipt)
                    reload()
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                locked = true
                notice = tr("未取得可确认回执；请重新读取目录核对，禁止重发。")
            } finally { busy = false }
        }
    }

    Column(modifier.fillMaxSize()) {
        PyInlineTopBar(
            title = tr("标签目录"),
            onBack = onClose,
            actions = {
                IconButton(onClick = { refresh() }, enabled = !busy) {
                    Icon(imageVector = PyIcons.refresh, contentDescription = tr("重新读取"), tint = PyTheme.colors.accent)
                }
            },
        )
        error?.let { Text(text = it, style = type.footnote, modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 4.dp)) }
        notice?.let { Text(text = it, style = type.footnote, modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 4.dp)) }
        if (locked) {
            Text(
                text = tr("目录已锁定：重新读取后才能继续编辑。"),
                style = type.footnote,
                modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 4.dp),
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                value = newName,
                onValueChange = { newName = it },
                label = { Text(tr("新标签名")) },
                singleLine = true,
                modifier = Modifier.weight(1f),
            )
            PySecondaryButton(
                text = tr("新建"),
                onClick = { edit { operation, revision -> FavoriteCatalogRequests.create(account, operation, revision, newName.trim()) } },
                enabled = !busy && !locked && catalogNameProblem(newName.trim()) == null,
            )
        }
        val rows = catalog?.rows.orEmpty()
        if (rows.isEmpty()) {
            PyEmptyState(icon = PyIcons.tag, title = tr("还没有标签"))
        } else {
            LazyColumn(modifier = Modifier.weight(1f)) {
                items(rows, key = { it.id }) { row ->
                    Column(Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding, vertical = 6.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(text = row.name, style = type.body)
                                Text(text = if (row.bound) tr("已绑定到本账号") else tr("未绑定"), style = type.footnote)
                            }
                            TextButton(
                                onClick = { renamingId = if (renamingId == row.id) null else row.id; renameText = row.name },
                                enabled = !busy && !locked,
                            ) { Text(tr("改名")) }
                            TextButton(
                                onClick = {
                                    edit { operation, revision ->
                                        if (row.bound) FavoriteCatalogRequests.unbind(account, operation, revision, row.id)
                                        else FavoriteCatalogRequests.bind(account, operation, revision, row.id)
                                    }
                                },
                                enabled = !busy && !locked,
                            ) { Text(if (row.bound) tr("解绑") else tr("绑定")) }
                            TextButton(
                                onClick = { confirmingDelete = row },
                                enabled = !busy && !locked,
                            ) { Text(tr("删除")) }
                        }
                        if (renamingId == row.id) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedTextField(
                                    value = renameText,
                                    onValueChange = { renameText = it },
                                    singleLine = true,
                                    modifier = Modifier.weight(1f),
                                )
                                PySecondaryButton(
                                    text = tr("保存"),
                                    onClick = {
                                        edit { operation, revision ->
                                            FavoriteCatalogRequests.rename(account, operation, revision, row.id, renameText.trim())
                                        }
                                        renamingId = null
                                    },
                                    enabled = !busy && !locked && catalogNameProblem(renameText.trim()) == null,
                                )
                            }
                        }
                    }
                    PyRowDivider()
                }
            }
        }
    }

    val pendingDelete = confirmingDelete
    if (pendingDelete != null) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { confirmingDelete = null },
            title = { Text(tr("删除标签")) },
            text = { Text(tr("从微信标签目录中删除「{0}」？已使用该标签的收藏不受影响。", pendingDelete.name)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmingDelete = null
                    edit { operation, revision -> FavoriteCatalogRequests.delete(account, operation, revision, pendingDelete.id) }
                }) { Text(tr("删除")) }
            },
            dismissButton = { TextButton(onClick = { confirmingDelete = null }) { Text(tr("取消")) } },
        )
    }
}

/** Batch delete (2..10) and batch tag append (2..20) against the rows already loaded. */
@Composable
internal fun FavoriteBatchScreen(
    account: String,
    call: suspend (JSONObject) -> JSONObject,
    rows: List<CloudFavorite>,
    onClose: () -> Unit,
    onDone: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val latestCall by rememberUpdatedState(call)
    val type = PyTheme.type
    val candidates = remember(rows) { rows.filter { !it.deleted }.sortedBy { it.id } }
    var selected by remember(account) { mutableStateOf(setOf<Long>()) }
    var deleting by remember(account) { mutableStateOf(true) }
    var tagText by remember(account) { mutableStateOf("") }
    var busy by remember(account) { mutableStateOf(false) }
    var notice by remember(account) { mutableStateOf<String?>(null) }
    var error by remember(account) { mutableStateOf<String?>(null) }
    val targets = candidates.filter { it.id in selected }.map { FavoriteTarget(it.id, it.sequence) }
    val tags = runCatching { validFavoriteTagList(tagText) }.getOrDefault(emptyList())
    val limit = if (deleting) FavoriteWrites.MAX_BATCH_DELETE else FavoriteWrites.MAX_BATCH_TAGS
    val problem = FavoriteWrites.batchProblem(targets, limit)
        ?: if (deleting) null else FavoriteWrites.tagsProblem(tags)

    Column(modifier.fillMaxSize()) {
        PyInlineTopBar(title = tr("批量管理"), onBack = onClose)
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            PySecondaryButton(text = tr("批量删除"), onClick = { deleting = true }, enabled = !busy, modifier = Modifier.weight(1f))
            PySecondaryButton(text = tr("追加标签"), onClick = { deleting = false }, enabled = !busy, modifier = Modifier.weight(1f))
        }
        if (!deleting) {
            OutlinedTextField(
                value = tagText,
                onValueChange = { tagText = it },
                label = { Text(tr("要追加的标签（逗号分隔）")) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding),
            )
        }
        error?.let { Text(text = it, style = type.footnote, modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 4.dp)) }
        notice?.let { Text(text = it, style = type.footnote, modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 4.dp)) }
        if (candidates.isEmpty()) {
            PyEmptyState(icon = PyIcons.favorites, title = tr("没有可批量管理的收藏"))
        } else {
            LazyColumn(modifier = Modifier.weight(1f)) {
                items(candidates, key = { it.id }) { row ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                selected = if (row.id in selected) selected - row.id else selected + row.id
                            }
                            .padding(horizontal = PyDim.pagePadding, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(text = if (row.id in selected) "✓" else "○", style = type.headline)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(text = row.title.ifBlank { row.typeTitle }, style = type.body, maxLines = 1)
                            Text(text = "#${row.id} · ${row.typeTitle}", style = type.footnote)
                        }
                    }
                    PyRowDivider()
                }
            }
        }
        PyPrimaryButton(
            text = if (busy) tr("正在提交…") else if (deleting) tr("删除所选 {0} 条", targets.size) else tr("为所选 {0} 条追加标签", targets.size),
            onClick = {
                if (busy || problem != null) return@PyPrimaryButton
                val operation = newFavoriteOperation()
                busy = true; error = null; notice = null
                scope.launch {
                    try {
                        val request = if (deleting) FavoriteWrites.deleteBatch(account, operation, targets)
                        else FavoriteWrites.addTagsBatch(account, operation, targets, tags)
                        val receipt = FavoriteWriteReceipt.parse(latestCall(request), account)
                        notice = when (receipt.outcome) {
                            "accepted" -> if (deleting) {
                                receipt.deleteResults.joinToString("，") { "${it.id}:" + if (it.deleted) tr("已删除") else tr("未删除") }
                            } else {
                                receipt.tagResults.joinToString("，") { "${it.id}:${it.status}" }
                            }
                            else -> FavoriteWrites.outcomeLabel(receipt)
                        }
                        if (receipt.accepted) onDone()
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { error = tr("批量操作未取得可确认回执；请刷新后核对，禁止重发。") }
                    finally { busy = false }
                }
            },
            enabled = !busy && problem == null,
            modifier = Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding, vertical = 8.dp),
        )
        problem?.let { Text(text = it, style = type.footnote, modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 4.dp)) }
    }
}

/** Text-only cloud note create/edit through the host's favorite upload channel. */
@Composable
internal fun FavoriteNoteScreen(
    creator: FavoriteCreator,
    draft: FavoriteNoteDraft,
    online: Boolean,
    sessionReady: Boolean,
    upload: suspend (JSONObject) -> JSONObject?,
    onClose: () -> Unit,
    onSaved: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val type = PyTheme.type
    var text by remember(draft) { mutableStateOf(draft.text) }
    val problem = FavoriteNoteRules.blocksProblem(FavoriteNoteRules.blocks(text, draft.keptAnchors))
    Column(modifier.fillMaxSize()) {
        PyInlineTopBar(title = if (draft.version == null) tr("新建云笔记") else tr("编辑云笔记"), onBack = onClose)
        Column(
            modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = if (draft.version == null) tr("纯文字笔记：每行一段。")
                else tr("编辑会保留原有媒体（{0} 项），正文每行一段。", draft.keptAnchors.size),
                style = type.footnote,
            )
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                label = { Text(tr("笔记正文")) },
                minLines = 6,
                modifier = Modifier.fillMaxWidth(),
            )
            problem?.let { Text(text = it, style = type.footnote) }
            creator.error?.let { Text(text = it, style = type.footnote) }
            creator.phase?.let { Text(text = tr("提交状态：{0}", it), style = type.footnote) }
            PyPrimaryButton(
                text = if (creator.busy) tr("正在提交…") else tr("保存到云端"),
                onClick = { creator.submit(scope, draft.copy(text = text), online, sessionReady, upload, onSaved) },
                enabled = !creator.busy && problem == null,
            )
        }
    }
}

/** New link favorite (save_link). Editing an existing link goes through the detail form. */
@Composable
internal fun FavoriteLinkScreen(
    creator: FavoriteCreator,
    online: Boolean,
    sessionReady: Boolean,
    send: suspend (JSONObject) -> JSONObject?,
    onClose: () -> Unit,
    onSaved: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val type = PyTheme.type
    var title by remember { mutableStateOf("") }
    var address by remember { mutableStateOf("") }
    val problem = FavoriteWrites.linkProblem(title, address)
    Column(modifier.fillMaxSize()) {
        PyInlineTopBar(title = tr("新建链接收藏"), onBack = onClose)
        Column(
            modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                value = title,
                onValueChange = { title = it },
                label = { Text(tr("标题")) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = address,
                onValueChange = { address = it },
                label = { Text(tr("网址")) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            problem?.let { Text(text = it, style = type.footnote) }
            creator.error?.let { Text(text = it, style = type.footnote) }
            creator.phase?.let { Text(text = tr("提交状态：{0}", it), style = type.footnote) }
            PyPrimaryButton(
                text = if (creator.busy) tr("正在提交…") else tr("保存到云端"),
                onClick = {
                    creator.submit(scope, FavoriteLinkDraft(title, address), online, sessionReady, send, onSaved)
                },
                enabled = !creator.busy && problem == null,
            )
        }
    }
}