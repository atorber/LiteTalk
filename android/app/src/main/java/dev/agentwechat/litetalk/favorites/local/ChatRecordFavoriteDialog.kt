package dev.agentwechat.litetalk.favorites.local

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.chat.ChatRow
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.pyui.PyDialog
import dev.agentwechat.litetalk.pyui.PyDialogSize
import dev.agentwechat.litetalk.pyui.PyFilterPill
import dev.agentwechat.litetalk.pyui.PyPrimaryButton
import dev.agentwechat.litetalk.pyui.PyRowDivider
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * ChatScreen multi-select → local chat-record favorite.
 *
 * Wire from ChatScreen's selection state (see report): the caller passes the complete message
 * list plus the selected ids. Messages are re-ordered by their position in [messages]. When the
 * record contains any external link the user must explicitly tick the confirmation before the
 * save button enables. Only direct (top-level) media are listed, never checked by default, and
 * only the checked ones are passed to [downloadMedia] — after the user taps save.
 *
 * [downloadMedia] is optional because ChatScreen's actual media readers live outside this package.
 * When it is null, media checkboxes stay disabled and a local text record can still be saved.
 * Chat records never go to the cloud.
 */
@Composable
internal fun ChatRecordFavoriteDialog(
    account: String,
    threadId: String,
    threadTitle: String,
    messages: List<ChatRow>,
    selectedIds: Set<String>,
    onDismiss: () -> Unit,
    onSaved: (LocalFavorite) -> Unit = {},
    downloadMedia: (suspend (ChatRecordMedia) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember(account) {
        LocalFavoritesStore(account, SharedPreferencesLocalFavoritesPersistence(context))
    }
    val build = remember(threadId, threadTitle, messages, selectedIds) {
        runCatching { ChatRecordFavorites.build(threadId, threadTitle, messages, selectedIds) }
    }
    val document = build.getOrNull()
    val buildProblem = build.exceptionOrNull()?.message
    var title by remember(threadId) { mutableStateOf(threadTitle.ifBlank { tr("聊天记录") }) }
    var linkConfirmed by remember(document) {
        mutableStateOf(document == null || document.links.isEmpty())
    }
    var chosenPaths by remember(document) { mutableStateOf(emptySet<String>()) }
    var saving by remember(document) { mutableStateOf(false) }
    var error by remember(document) { mutableStateOf<String?>(null) }

    if (document == null) {
        PyDialog(
            onDismiss = onDismiss,
            title = tr("收藏聊天记录"),
            closeDisabled = saving,
            actions = {
                TextButton(onClick = onDismiss) { Text(tr("关闭")) }
            },
        ) {
            Text(buildProblem ?: tr("请选择要收藏的消息"), color = PyTheme.colors.secondaryText)
        }
        return
    }

    val doc = document
    val mediaAvailable = downloadMedia != null
    val save = {
        if (!saving) {
            error = null
            if (!linkConfirmed) {
                error = tr("请先确认收藏内容中的外链")
            } else {
                scope.launch {
                    saving = true
                    try {
                        if (chosenPaths.isNotEmpty()) {
                            val download = downloadMedia
                            if (download == null) {
                                error = tr("当前会话未接入媒体下载，请取消勾选后再保存")
                            } else {
                                ChatRecordFavorites.downloadChosen(doc, chosenPaths, download)
                            }
                        }
                        if (error == null) {
                            val saved = try {
                                store.addChatRecord(title, doc, externalLinksConfirmed = linkConfirmed)
                            } catch (failure: Exception) {
                                error = failure.message ?: tr("保存失败")
                                null
                            }
                            if (saved != null) {
                                LocalFavoritesInvalidation.bump()
                                onSaved(saved)
                                onDismiss()
                            }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        error = failure.message ?: tr("媒体下载失败")
                    } finally {
                        saving = false
                    }
                }
            }
        }
    }

    PyDialog(
        onDismiss = { if (!saving) onDismiss() },
        title = tr("收藏聊天记录"),
        subtitle = tr("将按聊天中的原顺序保存到本机收藏"),
        busy = saving,
        closeDisabled = saving,
        size = PyDialogSize.Lg,
        modifier = modifier,
        actions = {
            TextButton(onClick = onDismiss, enabled = !saving) { Text(tr("取消")) }
            PyPrimaryButton(
                text = if (saving) tr("正在保存…") else tr("保存到本机收藏"),
                onClick = { save() },
                enabled = !saving && linkConfirmed,
            )
        },
    ) {
        val colors = PyTheme.colors
        val type = PyTheme.type
        Text(
            text = tr("共 {0} 条消息，{1} 项", doc.messageCount, doc.entries.size),
            style = type.headline,
            color = colors.primaryText,
        )
        OutlinedTextField(
            value = title,
            onValueChange = { title = it },
            label = { Text(tr("收藏标题")) },
            enabled = !saving,
            singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
        )

        val top = doc.entries.filter { it.depth == 0 }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 8.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(colors.groupedBackground)
                .padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            top.forEach { entry ->
                Column {
                    Text(
                        text = chatRecordKindLabel(entry.kind) + " · " + tr("路径 {0}", entry.path),
                        style = type.caption,
                        color = colors.secondaryText,
                    )
                    Text(
                        text = entry.text.ifBlank { tr("不支持的消息") },
                        style = type.subheadline,
                        color = colors.primaryText,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        if (doc.links.isNotEmpty()) {
            PyRowDivider(Modifier.padding(top = 10.dp))
            Text(
                text = tr("外链确认"),
                style = type.headline,
                color = colors.primaryText,
                modifier = Modifier.padding(top = 8.dp),
            )
            Text(
                text = ChatRecordFavorites.externalLinkPrompt(doc) ?: "",
                style = type.footnote,
                color = colors.warning,
                modifier = Modifier.padding(top = 4.dp),
            )
            doc.links.forEach { link ->
                Text(
                    text = tr("路径 {0}：{1}", link.path, link.url),
                    style = type.caption,
                    color = colors.secondaryText,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
            PyFilterPill(
                label = tr("我确认收藏内容中的外链"),
                selected = linkConfirmed,
                onClick = { linkConfirmed = !linkConfirmed },
                modifier = Modifier.padding(top = 6.dp),
            )
        }

        if (doc.directMedia.isNotEmpty()) {
            PyRowDivider(Modifier.padding(top = 10.dp))
            Text(
                text = tr("直属媒体（可选下载）"),
                style = type.headline,
                color = colors.primaryText,
                modifier = Modifier.padding(top = 8.dp),
            )
            Text(
                text = if (mediaAvailable) {
                    tr("只下载你勾选的项目；嵌套记录中的媒体不会下载。")
                } else {
                    tr("当前会话未接入媒体下载，只能收藏文字内容。")
                },
                style = type.footnote,
                color = colors.secondaryText,
                modifier = Modifier.padding(top = 4.dp),
            )
            doc.directMedia.forEach { media ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 40.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(enabled = mediaAvailable && !saving) {
                            chosenPaths = if (media.path in chosenPaths) {
                                chosenPaths - media.path
                            } else {
                                chosenPaths + media.path
                            }
                        }
                        .padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(
                        checked = media.path in chosenPaths,
                        onCheckedChange = null,
                        enabled = mediaAvailable && !saving,
                    )
                    Column(Modifier.padding(start = 4.dp)) {
                        Text(
                            text = media.label.ifBlank { chatRecordKindLabel(media.kind) },
                            style = type.subheadline,
                            color = colors.primaryText,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = tr("路径 {0} · {1}", media.path, chatRecordKindLabel(media.kind)),
                            style = type.caption,
                            color = colors.secondaryText,
                        )
                    }
                }
            }
        }

        if (error != null) {
            Text(
                text = error ?: "",
                style = type.footnote,
                color = colors.destructive,
                modifier = Modifier.padding(top = 10.dp),
            )
        }
    }
}

internal fun chatRecordKindLabel(kind: String): String = when (kind) {
    "text" -> tr("文字")
    "image" -> tr("图片")
    "video" -> tr("视频")
    "voice" -> tr("语音")
    "file" -> tr("文件")
    "link" -> tr("链接")
    "location" -> tr("位置")
    "record" -> tr("合并转发")
    "sticker" -> tr("表情")
    "contact" -> tr("名片")
    "group_note" -> tr("群笔记")
    "call" -> tr("通话")
    else -> tr("其他")
}
