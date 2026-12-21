package dev.agentwechat.litetalk.favorites

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.chat.ChatRequests
import dev.agentwechat.litetalk.pyui.PyDialog
import dev.agentwechat.litetalk.pyui.PyDialogSize
import dev.agentwechat.litetalk.pyui.PyDim
import dev.agentwechat.litetalk.pyui.PyGroupedCard
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyInlineTopBar
import dev.agentwechat.litetalk.pyui.PyNotice
import dev.agentwechat.litetalk.pyui.PyNoticeAction
import dev.agentwechat.litetalk.pyui.PyPrimaryButton
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PySecondaryButton
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

internal enum class NoteBlockKind { PARAGRAPH, TODO, LINK, DIVIDER }

internal data class NoteDraftBlock(
    val id: Int,
    val kind: NoteBlockKind,
    val text: String = "",
    val checked: Boolean = false,
)

/**
 * 微信云笔记编辑器：
 * 支持段落、待办清单、链接和分割线块，通过 `xm_session_favorite_upload` 提交结构化 `plan`，
 * 对齐 iOS `CloudNoteEditor.swift`。
 */
@Composable
internal fun CloudNoteEditorScreen(
    ownAccount: String,
    editingId: Long? = null,
    editingSequence: Long? = null,
    editingRevision: String? = null,
    initialText: String = "",
    uploadNotePlan: suspend (plan: JSONObject, operation: String) -> JSONObject,
    onSaved: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BackHandler(onBack = onBack)
    val scope = rememberCoroutineScope()
    val colors = PyTheme.colors
    val type = PyTheme.type

    var nextId by remember { mutableStateOf(2) }
    val blocks = remember(initialText) {
        mutableStateListOf<NoteDraftBlock>().apply {
            if (initialText.isBlank()) {
                add(NoteDraftBlock(1, NoteBlockKind.PARAGRAPH, ""))
            } else {
                initialText.lines().forEachIndexed { idx, line ->
                    val trimmed = line.trimStart()
                    when {
                        trimmed.startsWith("[x] ") || trimmed.startsWith("[X] ") ->
                            add(NoteDraftBlock(idx + 1, NoteBlockKind.TODO, trimmed.drop(4), checked = true))
                        trimmed.startsWith("[ ] ") ->
                            add(NoteDraftBlock(idx + 1, NoteBlockKind.TODO, trimmed.drop(4), checked = false))
                        trimmed == "---" ->
                            add(NoteDraftBlock(idx + 1, NoteBlockKind.DIVIDER, "---"))
                        else ->
                            add(NoteDraftBlock(idx + 1, NoteBlockKind.PARAGRAPH, line))
                    }
                }
                nextId = size + 1
            }
        }
    }
    var saving by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }

    val hasContent = blocks.any { it.kind == NoteBlockKind.DIVIDER || it.text.trim().isNotEmpty() }

    Column(modifier.fillMaxSize()) {
        PyInlineTopBar(
            title = if (editingId != null) "编辑云笔记" else "新建云笔记",
            onBack = onBack,
        )
        LazyColumn(
            modifier = Modifier.fillMaxWidth().weight(1f),
            contentPadding = PaddingValues(horizontal = PyDim.pagePadding, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            notice?.let { msg -> item { PyNotice(content = msg, action = PyNoticeAction("知道了", onClick = { notice = null }), modifier = Modifier.fillMaxWidth()) } }

            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    PySecondaryButton(
                        text = "+ 段落",
                        onClick = { blocks.add(NoteDraftBlock(nextId++, NoteBlockKind.PARAGRAPH)) },
                        modifier = Modifier.weight(1f),
                    )
                    PySecondaryButton(
                        text = "+ 待办",
                        onClick = { blocks.add(NoteDraftBlock(nextId++, NoteBlockKind.TODO)) },
                        modifier = Modifier.weight(1f),
                    )
                    PySecondaryButton(
                        text = "+ 链接",
                        onClick = { blocks.add(NoteDraftBlock(nextId++, NoteBlockKind.LINK, "https://")) },
                        modifier = Modifier.weight(1f),
                    )
                    PySecondaryButton(
                        text = "+ 分割线",
                        onClick = { blocks.add(NoteDraftBlock(nextId++, NoteBlockKind.DIVIDER, "---")) },
                        modifier = Modifier.weight(1f),
                    )
                }
            }

            itemsIndexed(blocks, key = { _, b -> b.id }) { index, block ->
                PyGroupedCard {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        when (block.kind) {
                            NoteBlockKind.PARAGRAPH -> {
                                OutlinedTextField(
                                    value = block.text,
                                    onValueChange = { blocks[index] = block.copy(text = it.take(4000)) },
                                    label = { Text("段落 ${index + 1}") },
                                    minLines = 2,
                                    maxLines = 8,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            NoteBlockKind.TODO -> {
                                Checkbox(
                                    checked = block.checked,
                                    onCheckedChange = { blocks[index] = block.copy(checked = it) },
                                )
                                OutlinedTextField(
                                    value = block.text,
                                    onValueChange = { blocks[index] = block.copy(text = it.take(400)) },
                                    label = { Text("待办事项") },
                                    singleLine = true,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            NoteBlockKind.LINK -> {
                                Icon(PyIcons.link, contentDescription = null, tint = colors.accent, modifier = Modifier.size(20.dp))
                                Spacer(Modifier.width(8.dp))
                                OutlinedTextField(
                                    value = block.text,
                                    onValueChange = { blocks[index] = block.copy(text = it.take(1024)) },
                                    label = { Text("网页链接") },
                                    singleLine = true,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            NoteBlockKind.DIVIDER -> {
                                Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
                                    Text("分割线", style = type.caption, color = colors.tertiaryText)
                                    Spacer(Modifier.height(4.dp))
                                    PyRowDivider()
                                }
                            }
                        }
                        if (blocks.size > 1) {
                            IconButton(onClick = { blocks.removeAt(index) }) {
                                Icon(PyIcons.delete, contentDescription = "移除此块", tint = colors.secondaryText)
                            }
                        }
                    }
                }
            }

            item {
                PyPrimaryButton(
                    text = if (saving) "正在保存到微信收藏…" else "保存云笔记",
                    enabled = !saving && hasContent,
                    onClick = {
                        scope.launch {
                            saving = true
                            notice = null
                            val parts = JSONArray()
                            blocks.forEach { b ->
                                val textLine = when (b.kind) {
                                    NoteBlockKind.PARAGRAPH -> b.text
                                    NoteBlockKind.TODO -> (if (b.checked) "[x] " else "[ ] ") + b.text
                                    NoteBlockKind.LINK -> b.text
                                    NoteBlockKind.DIVIDER -> "---"
                                }
                                if (textLine.isNotEmpty()) {
                                    parts.put(JSONObject().put("kind", "text").put("text", textLine))
                                }
                            }
                            val isEdit = editingId != null && editingSequence != null && !editingRevision.isNullOrBlank()
                            val plan = JSONObject()
                                .put("kind", if (isEdit) "edit" else "create")
                                .put("blocks", parts)
                            if (isEdit) {
                                plan.put(
                                    "version",
                                    JSONObject()
                                        .put("id", editingId)
                                        .put("sequence", editingSequence)
                                        .put("revision", editingRevision),
                                )
                            }
                            val op = ChatRequests.newFavoriteOperation()
                            runCatching { uploadNotePlan(plan, op) }
                                .onSuccess { reply ->
                                    val outcome = reply.optJSONObject("cloudFavoriteWrite")?.optString("outcome").orEmpty()
                                    when (outcome) {
                                        "accepted", "saved", "ok" -> onSaved()
                                        "needs_review" -> notice = "笔记已提交，请下拉刷新收藏确认结果，不要重复提交。"
                                        else -> notice = reply.optString("error").ifBlank { "云笔记保存未成功（$outcome）。" }
                                    }
                                }
                                .onFailure { notice = "云笔记保存失败，请检查网络连接。" }
                            saving = false
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(24.dp))
            }
        }
    }
}

/** 新增网页链接收藏弹窗 (`save_link`)。 */
@Composable
internal fun CloudFavoriteLinkDialog(
    onDismiss: () -> Unit,
    onSubmit: (title: String, url: String) -> Unit,
) {
    var title by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("https://") }
    val valid = title.trim().isNotEmpty() && (url.trim().startsWith("https://") || url.trim().startsWith("http://"))

    PyDialog(
        onDismiss = onDismiss,
        title = "收藏网页链接",
        size = PyDialogSize.Md,
        actions = {
            TextButton(onClick = onDismiss) { Text("取消") }
            TextButton(onClick = { onSubmit(title.trim(), url.trim()) }, enabled = valid) { Text("保存") }
        },
    ) {
        OutlinedTextField(
            value = title,
            onValueChange = { title = it.take(120) },
            label = { Text("标题") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = url,
            onValueChange = { url = it.take(1024) },
            label = { Text("链接地址（http/https）") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/** 批量给收藏项打标签弹窗 (`add_tags_batch`)。 */
@Composable
internal fun CloudFavoriteBatchTagsDialog(
    selectedCount: Int,
    onDismiss: () -> Unit,
    onSubmit: (List<String>) -> Unit,
) {
    var tagsRaw by remember { mutableStateOf("") }
    val parsed = remember(tagsRaw) {
        tagsRaw.split(',', '，', '\n').map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(12)
    }
    PyDialog(
        onDismiss = onDismiss,
        title = "批量添加标签（已选 $selectedCount 条）",
        size = PyDialogSize.Sm,
        actions = {
            TextButton(onClick = onDismiss) { Text("取消") }
            TextButton(onClick = { onSubmit(parsed) }, enabled = parsed.isNotEmpty()) { Text("应用") }
        },
    ) {
        OutlinedTextField(
            value = tagsRaw,
            onValueChange = { tagsRaw = it.take(200) },
            label = { Text("多个标签用逗号分隔") },
            modifier = Modifier.fillMaxWidth(),
        )
    }
}
