package dev.agentwechat.litetalk.favorites.local

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.favorites.CloudFavoritesPage
import dev.agentwechat.litetalk.favorites.favoritesOnline
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.pyui.PyDialog
import dev.agentwechat.litetalk.pyui.PyDialogSize
import dev.agentwechat.litetalk.pyui.PyFilterPill
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyPrimaryButton
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject

/** Lets a chat-record dialog refresh any already-mounted local favorites screen. */
internal object LocalFavoritesInvalidation {
    private val state = mutableIntStateOf(0)
    val version: Int get() = state.intValue
    fun bump() { state.intValue += 1 }
}

private enum class LocalFavoritesTab { Favorites, Notes }

private sealed interface LocalFavoritesEditor {
    data class TextForm(val favoriteId: String?) : LocalFavoritesEditor
    data class LinkForm(val favoriteId: String?) : LocalFavoritesEditor
    data class NoteForm(val noteId: String?) : LocalFavoritesEditor
    data class RenameForm(val favoriteId: String) : LocalFavoritesEditor
}

/**
 * Account-scoped, on-device favorites + note drafts, plus the only cloud-publish gate.
 *
 * Entry point for F09. Give it the same account and the same cloud call/uploadNote that
 * CloudFavoritesScreen uses. The screen never writes to the cloud until the user opens the
 * preflight preview and presses its explicit "确认发布" button.
 */
@Composable
internal fun LocalFavoritesScreen(
    account: String,
    call: suspend (JSONObject) -> JSONObject,
    uploadNote: (suspend (JSONObject) -> JSONObject?)? = null,
    onBack: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember(account) {
        LocalFavoritesStore(account, SharedPreferencesLocalFavoritesPersistence(context))
    }
    val publisher = remember(account) {
        LocalFavoritesPublisher(account, SharedPreferencesLocalPublishJournal(context))
    }

    val invalidation = LocalFavoritesInvalidation.version
    var favorites by remember(account) { mutableStateOf(store.favorites) }
    var notes by remember(account) { mutableStateOf(store.notes) }
    var loadProblem by remember(account) { mutableStateOf(store.loadProblem) }
    var notice by remember(account) { mutableStateOf<String?>(null) }
    var tab by remember(account) { mutableStateOf(LocalFavoritesTab.Favorites) }
    var editor by remember(account) { mutableStateOf<LocalFavoritesEditor?>(null) }
    var detailId by remember(account) { mutableStateOf<String?>(null) }
    var deleteFavoriteBy by remember(account) { mutableStateOf<String?>(null) }
    var deleteNoteBy by remember(account) { mutableStateOf<String?>(null) }
    var reviewLocked by remember(account) { mutableStateOf(publisher.reviewLocked) }
    var confirmClearLock by remember(account) { mutableStateOf(false) }
    var preview by remember(account) { mutableStateOf<LocalPublishPreview?>(null) }
    var previewChecking by remember(account) { mutableStateOf(false) }
    var previewGeneration by remember(account) { mutableStateOf(0) }
    var previewResult by remember(account) { mutableStateOf<LocalPublishResult?>(null) }
    var publishing by remember(account) { mutableStateOf(false) }

    fun syncFromStore() {
        favorites = store.favorites
        notes = store.notes
        loadProblem = store.loadProblem
        reviewLocked = publisher.reviewLocked
    }

    LaunchedEffect(account, invalidation) {
        store.reload()
        syncFromStore()
    }

    fun closePreview() {
        previewGeneration += 1
        preview = null
        previewChecking = false
        previewResult = null
    }

    fun startPreviewFavorite(favorite: LocalFavorite) {
        if (!LocalFavoritesPublish.isCloudPublishable(favorite.kind)) return
        previewResult = null
        previewGeneration += 1
        val generation = previewGeneration
        val online = favoritesOnline(context)
        preview = LocalFavoritesPublish.previewFavorite(account, favorite, online, sessionReady = false)
        previewChecking = online
        if (!online) return
        scope.launch {
            val ready = try {
                val reply = call(
                    JSONObject()
                        .put("action", "cloud_favorites_page")
                        .put("account", account)
                        .put("cursor", ""),
                )
                CloudFavoritesPage.parse(reply, account)
                true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
            if (generation != previewGeneration) return@launch
            val current = preview
            if (current != null && current.sourceId == favorite.id && current.sourceRevision == favorite.revision) {
                preview = LocalFavoritesPublish.previewFavorite(
                    account,
                    favorite,
                    favoritesOnline(context),
                    sessionReady = ready,
                )
            }
            previewChecking = false
        }
    }

    fun startPreviewNote(draft: LocalNoteDraft) {
        previewResult = null
        previewGeneration += 1
        val generation = previewGeneration
        val online = favoritesOnline(context)
        preview = LocalFavoritesPublish.previewNote(account, draft, online, sessionReady = false, uploadAvailable = uploadNote != null)
        previewChecking = online
        if (!online) return
        scope.launch {
            val ready = try {
                val reply = call(
                    JSONObject()
                        .put("action", "cloud_favorites_page")
                        .put("account", account)
                        .put("cursor", ""),
                )
                CloudFavoritesPage.parse(reply, account)
                true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
            if (generation != previewGeneration) return@launch
            val current = preview
            if (current != null && current.sourceId == draft.id && current.sourceRevision == draft.revision) {
                preview = LocalFavoritesPublish.previewNote(
                    account,
                    draft,
                    favoritesOnline(context),
                    sessionReady = ready,
                    uploadAvailable = uploadNote != null,
                )
            }
            previewChecking = false
        }
    }

    fun confirmPublish() {
        val snapshot = preview ?: return
        if (publishing) return
        previewResult = null
        publishing = true
        scope.launch {
            try {
                val sender: (suspend (JSONObject) -> JSONObject?)? = if (snapshot.kind == LocalPublishKind.NOTE) {
                    uploadNote
                } else {
                    { payload -> call(payload) }
                }
                if (sender == null) {
                    previewResult = LocalPublishResult(
                        LocalPublishResult.BLOCKED,
                        null,
                        tr("笔记上传通道不可用"),
                    )
                    return@launch
                }
                val result = try {
                    publisher.publish(snapshot, confirmed = true, send = sender)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    LocalPublishResult(
                        LocalPublishResult.BLOCKED,
                        null,
                        failure.message ?: tr("发布失败"),
                    )
                }
                previewResult = result
                reviewLocked = publisher.reviewLocked
                when (result.outcome) {
                    LocalPublishResult.ACCEPTED -> {
                        notice = result.message
                        closePreview()
                    }

                    LocalPublishResult.REJECTED,
                    LocalPublishResult.NOT_SUBMITTED,
                    LocalPublishResult.BLOCKED,
                    -> {
                        notice = result.message
                        closePreview()
                    }

                    // needs_review keeps the dialog open with the durable lock visible.
                    else -> Unit
                }
            } finally {
                publishing = false
            }
        }
    }

    val detailFavorite = detailId?.let { id -> favorites.firstOrNull { it.id == id } }
    val activeEditor = editor

    Column(modifier.fillMaxSize().background(PyTheme.colors.groupedBackground)) {
        when {
            activeEditor != null -> LocalFavoritesEditorPane(
                editor = activeEditor,
                store = store,
                onCancel = { editor = null },
                onSaved = { message ->
                    syncFromStore()
                    notice = message
                    editor = null
                },
            )

            detailFavorite != null -> LocalFavoriteDetailPane(
                favorite = detailFavorite,
                reviewLocked = reviewLocked,
                lockedMessage = publisher.lockedMessage(),
                onBack = { detailId = null },
                onEdit = {
                    editor = when (detailFavorite.kind) {
                        LocalFavoriteKind.TEXT -> LocalFavoritesEditor.TextForm(detailFavorite.id)
                        LocalFavoriteKind.LINK -> LocalFavoritesEditor.LinkForm(detailFavorite.id)
                        LocalFavoriteKind.CHAT_RECORD -> LocalFavoritesEditor.RenameForm(detailFavorite.id)
                    }
                },
                onDelete = { deleteFavoriteBy = detailFavorite.id },
                onPublish = if (LocalFavoritesPublish.isCloudPublishable(detailFavorite.kind)) {
                    { startPreviewFavorite(detailFavorite) }
                } else {
                    null
                },
            )

            else -> LocalFavoritesHomePane(
                tab = tab,
                onTab = { tab = it },
                favorites = favorites,
                notes = notes,
                loadProblem = loadProblem,
                notice = notice,
                onDismissNotice = { notice = null },
                reviewLocked = reviewLocked,
                lockedMessage = publisher.lockedMessage(),
                onClearReviewLock = { confirmClearLock = true },
                onNewText = { editor = LocalFavoritesEditor.TextForm(null) },
                onNewLink = { editor = LocalFavoritesEditor.LinkForm(null) },
                onNewNote = { editor = LocalFavoritesEditor.NoteForm(null) },
                onOpenFavorite = { detailId = it },
                onOpenNote = { editor = LocalFavoritesEditor.NoteForm(it) },
                onPublishNote = { startPreviewNote(it) },
                onDeleteNote = { deleteNoteBy = it },
                onBack = onBack,
                uploadNoteAvailable = uploadNote != null,
            )
        }
    }

    deleteFavoriteBy?.let { id ->
        AlertDialog(
            onDismissRequest = { deleteFavoriteBy = null },
            title = { Text(tr("删除收藏？")) },
            text = { Text(tr("删除后无法恢复。")) },
            confirmButton = {
                TextButton(onClick = {
                    try {
                        store.deleteFavorite(id)
                        syncFromStore()
                        if (detailId == id) detailId = null
                        notice = tr("已删除收藏")
                    } catch (failure: Exception) {
                        notice = failure.message ?: tr("删除失败")
                    }
                    deleteFavoriteBy = null
                }) { Text(tr("删除")) }
            },
            dismissButton = {
                TextButton(onClick = { deleteFavoriteBy = null }) { Text(tr("取消")) }
            },
        )
    }

    deleteNoteBy?.let { id ->
        AlertDialog(
            onDismissRequest = { deleteNoteBy = null },
            title = { Text(tr("删除笔记草稿？")) },
            text = { Text(tr("删除后无法恢复。")) },
            confirmButton = {
                TextButton(onClick = {
                    try {
                        store.deleteNote(id)
                        syncFromStore()
                        notice = tr("已删除笔记草稿")
                    } catch (failure: Exception) {
                        notice = failure.message ?: tr("删除失败")
                    }
                    deleteNoteBy = null
                }) { Text(tr("删除")) }
            },
            dismissButton = {
                TextButton(onClick = { deleteNoteBy = null }) { Text(tr("取消")) }
            },
        )
    }

    if (confirmClearLock) {
        AlertDialog(
            onDismissRequest = { confirmClearLock = false },
            title = { Text(tr("清除锁定？")) },
            text = { Text(tr("请先到云端收藏确认上次发布的结果。清除后可以再次发布。")) },
            confirmButton = {
                TextButton(onClick = {
                    try {
                        publisher.clearReviewLock()
                        reviewLocked = publisher.reviewLocked
                        notice = tr("已清除锁定")
                    } catch (failure: Exception) {
                        notice = failure.message ?: tr("操作失败")
                    }
                    confirmClearLock = false
                }) { Text(tr("清除锁定")) }
            },
            dismissButton = {
                TextButton(onClick = { confirmClearLock = false }) { Text(tr("取消")) }
            },
        )
    }

    preview?.let { snapshot ->
        LocalPublishConfirmDialog(
            preview = snapshot,
            checking = previewChecking,
            lockedMessage = if (reviewLocked) publisher.lockedMessage() else null,
            result = previewResult,
            busy = publishing,
            canConfirm = snapshot.ready && !previewChecking && !publishing && !reviewLocked &&
                previewResult?.outcome != LocalPublishResult.NEEDS_REVIEW,
            onDismiss = { if (!publishing) closePreview() },
            onConfirm = { confirmPublish() },
        )
    }
}

@Composable
private fun LocalFavoritesHomePane(
    tab: LocalFavoritesTab,
    onTab: (LocalFavoritesTab) -> Unit,
    favorites: List<LocalFavorite>,
    notes: List<LocalNoteDraft>,
    loadProblem: String?,
    notice: String?,
    onDismissNotice: () -> Unit,
    reviewLocked: Boolean,
    lockedMessage: String?,
    onClearReviewLock: () -> Unit,
    onNewText: () -> Unit,
    onNewLink: () -> Unit,
    onNewNote: () -> Unit,
    onOpenFavorite: (String) -> Unit,
    onOpenNote: (String) -> Unit,
    onPublishNote: (LocalNoteDraft) -> Unit,
    onDeleteNote: (String) -> Unit,
    onBack: (() -> Unit)?,
    uploadNoteAvailable: Boolean,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    Column(Modifier.fillMaxSize()) {
        PyInlineTopBar(title = tr("本机收藏"), onBack = onBack)
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            PyFilterPill(
                label = tr("收藏 {0}", favorites.size),
                selected = tab == LocalFavoritesTab.Favorites,
                onClick = { onTab(LocalFavoritesTab.Favorites) },
            )
            PyFilterPill(
                label = tr("笔记草稿 {0}", notes.size),
                selected = tab == LocalFavoritesTab.Notes,
                onClick = { onTab(LocalFavoritesTab.Notes) },
            )
        }
        if (notice != null) {
            Row(
                modifier = Modifier.fillMaxWidth().background(colors.cardBackground).padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = notice,
                    style = type.footnote,
                    color = colors.primaryText,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onDismissNotice) { Text(tr("知道了")) }
            }
        }
        if (loadProblem != null) {
            Text(
                text = loadProblem,
                style = type.footnote,
                color = colors.destructive,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
            )
        }
        if (reviewLocked) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(colors.cardBackground)
                    .padding(12.dp),
            ) {
                Text(
                    text = lockedMessage ?: tr("上次发布结果待核对"),
                    style = type.footnote,
                    color = colors.warning,
                )
                TextButton(onClick = onClearReviewLock) { Text(tr("清除锁定")) }
            }
        }
        if (tab == LocalFavoritesTab.Favorites) {
            LazyColumn(
                modifier = Modifier.fillMaxSize().weight(1f),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        PyPrimaryButton(
                            text = tr("新建文字收藏"),
                            onClick = onNewText,
                            modifier = Modifier.weight(1f),
                        )
                        PyPrimaryButton(
                            text = tr("新建链接收藏"),
                            onClick = onNewLink,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
                if (favorites.isEmpty()) {
                    item {
                        Text(
                            text = tr("还没有本机收藏。收藏只保存在此账号的本机。"),
                            style = type.footnote,
                            color = colors.secondaryText,
                            modifier = Modifier.padding(vertical = 16.dp),
                        )
                    }
                }
                items(favorites, key = { it.id }) { favorite ->
                    LocalFavoriteCard(favorite = favorite, onClick = { onOpenFavorite(favorite.id) })
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize().weight(1f),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item {
                    PyPrimaryButton(text = tr("新建笔记草稿"), onClick = onNewNote)
                }
                if (notes.isEmpty()) {
                    item {
                        Text(
                            text = tr("还没有笔记草稿。草稿只保存在此账号的本机，点发布后才会上传。"),
                            style = type.footnote,
                            color = colors.secondaryText,
                            modifier = Modifier.padding(vertical = 16.dp),
                        )
                    }
                }
                items(notes, key = { it.id }) { draft ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(colors.cardBackground)
                            .clickable { onOpenNote(draft.id) }
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = draft.text,
                            style = type.subheadline,
                            color = colors.primaryText,
                            maxLines = 4,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            TextButton(onClick = { onPublishNote(draft) }) {
                                Text(if (uploadNoteAvailable) tr("发布到云端") else tr("云端发布未接入"))
                            }
                            TextButton(onClick = { onDeleteNote(draft.id) }) { Text(tr("删除")) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LocalFavoriteCard(favorite: LocalFavorite, onClick: () -> Unit) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(colors.cardBackground)
            .clickable(onClick = onClick)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = favorite.title,
                style = type.headline,
                color = colors.primaryText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(text = favorite.kind.label, style = type.caption, color = colors.secondaryText)
        }
        val preview = when (favorite.kind) {
            LocalFavoriteKind.LINK -> favorite.address
            else -> favorite.text
        }
        if (preview.isNotBlank()) {
            Text(
                text = preview,
                style = type.subheadline,
                color = colors.secondaryText,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (favorite.kind == LocalFavoriteKind.CHAT_RECORD) {
            val record = favorite.record
            if (record != null) {
                Text(
                    text = tr("共 {0} 条消息，{1} 项", record.messageCount, record.entries.size),
                    style = type.caption,
                    color = colors.tertiaryText,
                )
            }
        }
    }
}

@Composable
private fun LocalFavoriteDetailPane(
    favorite: LocalFavorite,
    reviewLocked: Boolean,
    lockedMessage: String?,
    onBack: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onPublish: (() -> Unit)?,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    Column(Modifier.fillMaxSize()) {
        PyInlineTopBar(title = tr("收藏详情"), onBack = onBack)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(text = favorite.kind.label, style = type.footnote, color = colors.accent)
            Text(text = favorite.title, style = type.headline, color = colors.primaryText)
            when (favorite.kind) {
                LocalFavoriteKind.TEXT -> Text(
                    text = favorite.text,
                    style = type.body,
                    color = colors.primaryText,
                )

                LocalFavoriteKind.LINK -> {
                    Text(text = tr("链接地址"), style = type.caption, color = colors.secondaryText)
                    Text(text = favorite.address, style = type.body, color = colors.primaryText)
                }

                LocalFavoriteKind.CHAT_RECORD -> {
                    Text(
                        text = tr("聊天记录仅保存在本机，不会上传云端。"),
                        style = type.footnote,
                        color = colors.secondaryText,
                    )
                    favorite.record?.let { record ->
                        Text(
                            text = tr("共 {0} 条消息，{1} 项", record.messageCount, record.entries.size),
                            style = type.footnote,
                            color = colors.secondaryText,
                        )
                        record.entries.forEach { entry ->
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = (entry.depth.coerceAtMost(4) * 12).dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(colors.cardBackground)
                                    .padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    text = chatRecordKindLabel(entry.kind) + " · " + tr("路径 {0}", entry.path),
                                    style = type.caption,
                                    color = colors.secondaryText,
                                )
                                if (entry.sender.isNotBlank()) {
                                    Text(text = entry.sender, style = type.caption, color = colors.tertiaryText)
                                }
                                Text(text = entry.text, style = type.subheadline, color = colors.primaryText)
                                if (entry.detail.isNotBlank()) {
                                    Text(text = entry.detail, style = type.caption, color = colors.secondaryText)
                                }
                                if (entry.linkUrl.isNotBlank()) {
                                    Text(text = entry.linkUrl, style = type.caption, color = colors.accent)
                                }
                            }
                        }
                    }
                }
            }
            if (reviewLocked) {
                Text(
                    text = lockedMessage ?: tr("上次发布结果待核对"),
                    style = type.footnote,
                    color = colors.warning,
                )
            }
            if (onPublish != null) {
                PyPrimaryButton(
                    text = tr("发布到云端"),
                    onClick = onPublish,
                    enabled = !reviewLocked,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TextButton(onClick = onEdit) {
                    Text(if (favorite.kind == LocalFavoriteKind.CHAT_RECORD) tr("重命名") else tr("编辑"))
                }
                TextButton(onClick = onDelete) { Text(tr("删除")) }
            }
        }
    }
}

@Composable
private fun LocalFavoritesEditorPane(
    editor: LocalFavoritesEditor,
    store: LocalFavoritesStore,
    onCancel: () -> Unit,
    onSaved: (String) -> Unit,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    var error by remember(editor) { mutableStateOf<String?>(null) }
    val screenTitle = when (editor) {
        is LocalFavoritesEditor.TextForm -> if (editor.favoriteId == null) tr("新建文字收藏") else tr("编辑文字收藏")
        is LocalFavoritesEditor.LinkForm -> if (editor.favoriteId == null) tr("新建链接收藏") else tr("编辑链接收藏")
        is LocalFavoritesEditor.NoteForm -> if (editor.noteId == null) tr("新建笔记草稿") else tr("编辑笔记草稿")
        is LocalFavoritesEditor.RenameForm -> tr("重命名收藏")
    }
    Column(Modifier.fillMaxSize()) {
        PyInlineTopBar(title = screenTitle, onBack = onCancel)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            when (editor) {
                is LocalFavoritesEditor.TextForm -> {
                    val existing = editor.favoriteId?.let(store::favorite)
                    var title by remember(editor) { mutableStateOf(existing?.title.orEmpty()) }
                    var body by remember(editor) { mutableStateOf(existing?.text.orEmpty()) }
                    OutlinedTextField(
                        value = title,
                        onValueChange = { title = it },
                        label = { Text(tr("标题")) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = body,
                        onValueChange = { body = it },
                        label = { Text(tr("内容")) },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 180.dp),
                    )
                    if (error != null) Text(error ?: "", color = colors.destructive, style = type.footnote)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        PyPrimaryButton(text = tr("保存"), onClick = {
                            val failure = try {
                                if (existing == null) store.addText(title, body) else store.updateText(existing.id, title, body)
                                null
                            } catch (failure: Exception) {
                                failure.message ?: tr("保存失败")
                            }
                            if (failure == null) onSaved(tr("已保存到本机")) else error = failure
                        })
                        TextButton(onClick = onCancel) { Text(tr("取消")) }
                    }
                }

                is LocalFavoritesEditor.LinkForm -> {
                    val existing = editor.favoriteId?.let(store::favorite)
                    var title by remember(editor) { mutableStateOf(existing?.title.orEmpty()) }
                    var address by remember(editor) { mutableStateOf(existing?.address.orEmpty()) }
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
                        label = { Text(tr("链接地址")) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (error != null) Text(error ?: "", color = colors.destructive, style = type.footnote)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        PyPrimaryButton(text = tr("保存"), onClick = {
                            val failure = try {
                                if (existing == null) store.addLink(title, address) else store.updateLink(existing.id, title, address)
                                null
                            } catch (failure: Exception) {
                                failure.message ?: tr("保存失败")
                            }
                            if (failure == null) onSaved(tr("已保存到本机")) else error = failure
                        })
                        TextButton(onClick = onCancel) { Text(tr("取消")) }
                    }
                }

                is LocalFavoritesEditor.NoteForm -> {
                    val existing = editor.noteId?.let(store::note)
                    var body by remember(editor) { mutableStateOf(existing?.text.orEmpty()) }
                    OutlinedTextField(
                        value = body,
                        onValueChange = { body = it },
                        label = { Text(tr("笔记内容")) },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 220.dp),
                    )
                    if (error != null) Text(error ?: "", color = colors.destructive, style = type.footnote)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        PyPrimaryButton(text = tr("保存"), onClick = {
                            val failure = try {
                                if (existing == null) store.addNote(body) else store.updateNote(existing.id, body)
                                null
                            } catch (failure: Exception) {
                                failure.message ?: tr("保存失败")
                            }
                            if (failure == null) onSaved(tr("已保存到本机")) else error = failure
                        })
                        TextButton(onClick = onCancel) { Text(tr("取消")) }
                    }
                }

                is LocalFavoritesEditor.RenameForm -> {
                    val existing = store.favorite(editor.favoriteId)
                    var title by remember(editor) { mutableStateOf(existing?.title.orEmpty()) }
                    OutlinedTextField(
                        value = title,
                        onValueChange = { title = it },
                        label = { Text(tr("标题")) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (error != null) Text(error ?: "", color = colors.destructive, style = type.footnote)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        PyPrimaryButton(text = tr("保存"), onClick = {
                            val failure = try {
                                store.renameFavorite(editor.favoriteId, title)
                                null
                            } catch (failure: Exception) {
                                failure.message ?: tr("保存失败")
                            }
                            if (failure == null) onSaved(tr("已重命名收藏")) else error = failure
                        })
                        TextButton(onClick = onCancel) { Text(tr("取消")) }
                    }
                }
            }
        }
    }
}

@Composable
private fun LocalPublishConfirmDialog(
    preview: LocalPublishPreview,
    checking: Boolean,
    lockedMessage: String?,
    result: LocalPublishResult?,
    busy: Boolean,
    canConfirm: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    PyDialog(
        onDismiss = onDismiss,
        title = tr("确认发布"),
        subtitle = tr("请核对将发送到云端的内容"),
        busy = busy,
        closeDisabled = busy,
        size = PyDialogSize.Lg,
        actions = {
            TextButton(onClick = onDismiss, enabled = !busy) { Text(tr("取消")) }
            PyPrimaryButton(
                text = if (busy) tr("正在发布…") else tr("确认发布"),
                onClick = onConfirm,
                enabled = canConfirm && !busy,
            )
        },
    ) {
        if (result != null && result.outcome == LocalPublishResult.NEEDS_REVIEW) {
            Text(
                text = result.message,
                style = type.footnote,
                color = colors.destructive,
                modifier = Modifier.padding(bottom = 6.dp),
            )
        }
        if (lockedMessage != null) {
            Text(
                text = lockedMessage,
                style = type.footnote,
                color = colors.warning,
                modifier = Modifier.padding(bottom = 6.dp),
            )
        }
        if (checking) {
            Text(text = tr("正在读取云端收藏…"), style = type.footnote, color = colors.secondaryText)
        }
        Text(text = tr("发布前检查"), style = type.headline, color = colors.primaryText)
        preview.checks.forEach { check ->
            Text(
                text = (if (check.ok) "✓ " else "✗ ") + check.label + "：" + check.detail,
                style = type.footnote,
                color = if (check.ok) colors.secondaryText else colors.destructive,
            )
        }
        PyRowDivider(Modifier.padding(vertical = 8.dp))
        Text(text = tr("将发送的内容"), style = type.headline, color = colors.primaryText)
        Text(
            text = tr("账号：{0}", preview.account),
            style = type.caption,
            color = colors.secondaryText,
            modifier = Modifier.padding(top = 4.dp),
        )
        if (preview.kind == LocalPublishKind.LINK) {
            Text(
                text = tr("标题：{0}", preview.title),
                style = type.body,
                color = colors.primaryText,
                modifier = Modifier.padding(top = 6.dp),
            )
            Text(
                text = tr("链接：{0}", preview.address.orEmpty()),
                style = type.body,
                color = colors.primaryText,
                modifier = Modifier.padding(top = 4.dp),
            )
        } else {
            Text(
                text = preview.text,
                style = type.body,
                color = colors.primaryText,
                modifier = Modifier.padding(top = 6.dp),
            )
        }
        if (preview.kind == LocalPublishKind.LINK || preview.kind == LocalPublishKind.TEXT || preview.kind == LocalPublishKind.NOTE) {
            Text(
                text = tr("只有点击“确认发布”后才会写入云端收藏。"),
                style = type.caption,
                color = colors.secondaryText,
                modifier = Modifier.padding(top = 8.dp),
            )
        }
    }
}
