package dev.agentwechat.litetalk.composer

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyGroupedCard
import dev.agentwechat.litetalk.pyui.PyIconButton
import dev.agentwechat.litetalk.pyui.PyIconButtonSize
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyNotice
import dev.agentwechat.litetalk.pyui.PyNoticeAction
import dev.agentwechat.litetalk.pyui.PyNoticeTone
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * 多附件草稿的 Compose 状态容器：持有当前草稿、一次性的错误提示与暂存进度。
 *
 * 所有修改都经由持久化回调落盘，并在之后调用 prune 清掉不再引用的暂存目录。
 * 纯数据逻辑（顺序、上限、撤销）全部在 [ComposerDraft] 里，这里只负责保存与通知 UI。
 */
@Stable
internal class ComposerDraftState(
    val account: String,
    val threadId: String,
    initial: ComposerDraft = ComposerDraft(),
    private val persist: (String, String, ComposerDraft) -> Unit = { _, _, _ -> },
    private val prune: (String, String, ComposerDraft) -> Unit = { _, _, _ -> },
) {
    var draft: ComposerDraft by mutableStateOf(initial)
        private set

    /** 最近一次草稿操作失败的原因；打开新的选择器或下一次成功编辑时清空。 */
    var notice: String? by mutableStateOf(null)
        private set

    /** 正在把选择的 URI 复制进应用私有目录。期间入口禁用，避免重叠暂存。 */
    var staging: Boolean by mutableStateOf(false)
        private set

    fun apply(edit: DraftEdit): DraftEdit {
        if (edit.changed) {
            draft = edit.draft
            persist(account, threadId, draft)
            prune(account, threadId, draft)
            notice = null
        } else if (edit.message != null) {
            notice = edit.message
        }
        return edit
    }

    fun add(attachments: List<DraftAttachment>): DraftEdit = apply(draft.add(attachments))
    fun remove(id: String): DraftEdit = apply(draft.remove(id))
    fun undoRemove(): DraftEdit = apply(draft.undoRemove())
    fun moveUp(id: String): DraftEdit = apply(draft.moveUp(id))
    fun moveDown(id: String): DraftEdit = apply(draft.moveDown(id))
    fun reorder(ids: List<String>): DraftEdit = apply(draft.reorder(ids))
    fun clear(): DraftEdit = apply(draft.clear())

    fun showNotice(message: String?) { notice = message }
    fun dismissNotice() { notice = null }
    fun updateStaging(value: Boolean) { staging = value }

    /**
     * 发送批次回执回收：只把 accepted 的附件移出草稿（并清掉撤销）；被拒绝/未提交的附件保留。
     * 文本是否被接受在结果里（textAccepted），由持有输入框的宿主决定何时清空文字。
     */
    fun applyBatchResult(result: ComposerBatchResult) {
        val next = applyComposerBatchResult(draft, result)
        if (next == draft) return
        draft = next
        persist(account, threadId, next)
        prune(account, threadId, next)
    }
}

/** 按账号 + 会话创建并恢复草稿状态：SharedPreferences 持久化 + 私有目录暂存文件清理。 */
@Composable
internal fun rememberComposerDraftState(account: String, threadId: String): ComposerDraftState {
    val context = LocalContext.current.applicationContext
    return remember(account, threadId) {
        val storage = SharedPreferencesComposerDraftStorage(context)
        val restored = ComposerStaging.loadDraft(context, storage, account, threadId)
        ComposerDraftState(
            account = account,
            threadId = threadId,
            initial = restored,
            persist = { owner, thread, value -> storage.save(owner, thread, value) },
            prune = { owner, thread, value -> ComposerStaging.prune(context, owner, thread, value) },
        )
    }
}

/** 无状态草稿条：预览列表、上移/下移、移除、清空与「撤销删除」。空草稿且无撤销时不渲染。 */
@Composable
internal fun AttachmentDraftBar(
    draft: ComposerDraft,
    onDraftChange: (DraftEdit) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    if (draft.items.isEmpty() && draft.undo == null) return
    val colors = PyTheme.colors
    val type = PyTheme.type
    Column(modifier = modifier.fillMaxWidth()) {
        if (draft.items.isNotEmpty()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = tr("已选 {0} 个附件", draft.count),
                    style = type.footnote,
                    color = colors.secondaryText,
                    modifier = Modifier.weight(1f),
                )
                ComposerTextAction(tr("清空"), enabled = enabled) { onDraftChange(draft.clear()) }
            }
            PyGroupedCard(
                modifier = Modifier
                    .padding(horizontal = PyDim.pagePadding)
                    .heightIn(max = 220.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                draft.items.forEachIndexed { index, attachment ->
                    if (index > 0) PyRowDivider(modifier = Modifier.padding(horizontal = 12.dp))
                    AttachmentDraftRow(
                        attachment = attachment,
                        canMoveUp = enabled && index > 0,
                        canMoveDown = enabled && index < draft.items.lastIndex,
                        enabled = enabled,
                        onMoveUp = { onDraftChange(draft.moveUp(attachment.id)) },
                        onMoveDown = { onDraftChange(draft.moveDown(attachment.id)) },
                        onRemove = { onDraftChange(draft.remove(attachment.id)) },
                    )
                }
            }
        }
        val undo = draft.undo
        if (undo != null) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = tr("已移除「{0}」", undo.attachment.displayName),
                    style = type.footnote,
                    color = colors.secondaryText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                ComposerTextAction(tr("撤销"), enabled = enabled) { onDraftChange(draft.undoRemove()) }
            }
        }
    }
}

@Composable
private fun AttachmentDraftRow(
    attachment: DraftAttachment,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    enabled: Boolean,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onRemove: () -> Unit,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = attachment.displayName,
                style = type.body,
                color = colors.primaryText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = attachmentSummary(attachment),
                style = type.caption,
                color = colors.secondaryText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        PyIconButton(
            label = tr("上移"),
            onClick = onMoveUp,
            icon = Icons.Filled.KeyboardArrowUp,
            size = PyIconButtonSize.Sm,
            enabled = canMoveUp,
        )
        PyIconButton(
            label = tr("下移"),
            onClick = onMoveDown,
            icon = PyIcons.arrowDown,
            size = PyIconButtonSize.Sm,
            enabled = canMoveDown,
        )
        PyIconButton(
            label = tr("移除"),
            onClick = onRemove,
            icon = PyIcons.close,
            size = PyIconButtonSize.Sm,
            enabled = enabled,
        )
    }
}

/** iOS 风格的紧凑文字动作（footnote + accent，命中区 44dp）。 */
@Composable
private fun ComposerTextAction(text: String, enabled: Boolean, onClick: () -> Unit) {
    val colors = PyTheme.colors
    Row(
        modifier = Modifier
            .heightIn(min = PyDim.minTouch)
            .clip(RoundedCornerShape(percent = 50))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 8.dp)
            .alpha(if (enabled) 1f else 0.45f),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text = text, style = PyTheme.type.footnote, color = colors.accent)
    }
}

/**
 * 完整的多附件 composer 块：错误提示 + 草稿条 + 四个入口（图片/文件/视频/剪贴板）。
 *
 * 宿主在 ChatScreen 的输入区里调用它，并传入 [onPasteText] 把剪贴板文字并入输入框。
 * 发送仍由宿主构造文字后调用 [ComposerSendPlanner.build] → [runComposerBatch] → [ComposerDraftState.applyBatchResult]。
 */
@Composable
internal fun AttachmentComposer(
    state: ComposerDraftState,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onPasteText: (String) -> Unit = {},
) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val colors = PyTheme.colors
    val type = PyTheme.type
    val busy = state.staging
    val addEnabled = enabled && !busy && !state.draft.atLimit

    // 把一组 URI 暂存到私有目录，再一次性加入草稿；任一失败只提示并保留已成功的那部分。
    val stageUris: (List<Uri>, List<String?>?) -> Unit = { uris, hints ->
        if (uris.isNotEmpty() && !state.staging) {
            state.dismissNotice()
            state.updateStaging(true)
            scope.launch {
                var failure: String? = null
                val staged = ArrayList<DraftAttachment>(uris.size)
                try {
                    for ((index, uri) in uris.withIndex()) {
                        if (state.draft.atLimit) {
                            failure = tr("最多只能添加 {0} 个附件。", MAX_DRAFT_ATTACHMENTS)
                            break
                        }
                        when (val result = ComposerStaging.stageUri(context, state.account, state.threadId, uri, hints?.getOrNull(index))) {
                            is StageResult.Staged -> staged += result.attachment
                            is StageResult.Failed -> failure = result.message
                        }
                    }
                    if (staged.isNotEmpty()) {
                        val edit = state.add(staged)
                        if (!edit.changed) {
                            for (item in staged) {
                                ComposerStaging.discard(context, state.account, state.threadId, item.id)
                            }
                            failure = edit.message ?: failure
                        }
                    }
                } catch (cancelled: CancellationException) {
                    for (item in staged) ComposerStaging.discard(context, state.account, state.threadId, item.id)
                    throw cancelled
                } catch (error: Exception) {
                    for (item in staged) ComposerStaging.discard(context, state.account, state.threadId, item.id)
                    failure = tr("无法读取所选文件。")
                } finally {
                    state.updateStaging(false)
                    failure?.let { state.showNotice(it) }
                }
            }
        }
    }

    val pictureLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(MAX_DRAFT_ATTACHMENTS),
    ) { uris -> stageUris(uris, null) }
    val documentLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris -> stageUris(uris, null) }
    val videoLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent(),
    ) { uri -> if (uri != null) stageUris(listOf(uri), listOf("video/*")) }

    Column(modifier = modifier.fillMaxWidth()) {
        state.notice?.let { message ->
            PyNotice(
                content = message,
                tone = PyNoticeTone.Error,
                action = PyNoticeAction(text = tr("关闭"), onClick = { state.dismissNotice() }),
                modifier = Modifier.fillMaxWidth().padding(horizontal = PyDim.pagePadding, vertical = 4.dp),
            )
        }
        AttachmentDraftBar(
            draft = state.draft,
            onDraftChange = { edit -> state.apply(edit) },
            enabled = enabled && !busy,
        )
        if (busy) {
            Text(
                text = tr("正在准备附件…"),
                style = type.footnote,
                color = colors.secondaryText,
                modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 4.dp),
            )
        }
        if (state.draft.atLimit && enabled && !busy) {
            Text(
                text = tr("最多只能添加 {0} 个附件。", MAX_DRAFT_ATTACHMENTS),
                style = type.caption,
                color = colors.secondaryText,
                modifier = Modifier.padding(horizontal = PyDim.pagePadding, vertical = 2.dp),
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            ComposerEntry(tr("添加图片"), PyIcons.image, addEnabled) {
                pictureLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            }
            ComposerEntry(tr("添加文件"), PyIcons.file, addEnabled) {
                documentLauncher.launch(arrayOf("*/*"))
            }
            ComposerEntry(tr("添加视频"), PyIcons.video, addEnabled) {
                videoLauncher.launch("video/*")
            }
            ComposerEntry(tr("粘贴附件"), PyIcons.copy, enabled && !busy) {
                state.dismissNotice()
                val pasted = parseClipboard(context)
                pasted.text?.let(onPasteText)
                if (pasted.attachments.isNotEmpty()) {
                    stageUris(
                        pasted.attachments.map { Uri.parse(it.uri) },
                        pasted.attachments.map { it.mime },
                    )
                } else if (pasted.text == null) {
                    state.showNotice(tr("剪贴板里没有可粘贴的附件。"))
                }
            }
        }
    }
}

/** 与 ChatScreen 现有 AttachmentEntry 相同的视觉：32dp 圆角图标底 + caption 文案。 */
@Composable
private fun ComposerEntry(label: String, icon: ImageVector, enabled: Boolean, onClick: () -> Unit) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .size(PyDim.minTouch)
            .clip(RoundedCornerShape(PyDim.cardCorner))
            .clickable(enabled = enabled, onClick = onClick)
            .alpha(if (enabled) 1f else 0.45f),
    ) {
        Box(
            modifier = Modifier.size(32.dp).clip(RoundedCornerShape(PyDim.cardCorner))
                .background(colors.groupedBackground),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = colors.primaryText,
                modifier = Modifier.size(18.dp),
            )
        }
        Text(
            text = label,
            style = type.caption,
            color = colors.secondaryText,
            maxLines = 1,
            modifier = Modifier.padding(top = 2.dp),
        )
    }
}
