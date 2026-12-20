package dev.agentwechat.litetalk.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.pyui.PyTheme
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import dev.agentwechat.litetalk.i18n.tr

/**
 * 群接龙的编辑种子。existing 为 true 时沿用 note_id/author，只追加本次内容；
 * 发起新接龙时没有 note_id/author，由 Rust 生成。
 */
internal data class GroupNoteSeed(
    val noteID: String?,
    val title: String,
    val format: String?,
    val extra: String?,
    val author: String?,
    val entries: List<Triple<String, String, String>>,
    val ownAccount: String,
) {
    val existing: Boolean get() = !noteID.isNullOrBlank() && title.isNotBlank()
}

/** 把消息投影里的 attachedGroupNote 转成续写种子；结构不完整时返回 null。 */
internal fun groupNoteSeed(row: ChatRow, account: String, nowSeconds: Long): GroupNoteSeed? {
    val note = row.payloadObject().optJSONObject("attachedGroupNote") ?: return null
    val noteID = jsonString(note, "noteId") ?: return null
    val title = jsonString(note, "title") ?: return null
    val entries = mutableListOf<Triple<String, String, String>>()
    val array = note.optJSONArray("entries")
    if (array != null) {
        for (index in 0 until array.length()) {
            val entry = array.optJSONObject(index) ?: continue
            val text = jsonString(entry, "text") ?: continue
            entries += Triple(
                jsonString(entry, "senderId") ?: account,
                jsonString(entry, "createdAt") ?: nowSeconds.toString(),
                text,
            )
        }
    }
    return GroupNoteSeed(
        noteID = noteID,
        title = title,
        format = jsonString(note, "format"),
        extra = jsonString(note, "extra"),
        author = jsonString(note, "authorId"),
        entries = entries,
        ownAccount = account,
    )
}

@Composable
private fun DialogField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    multiline: Boolean = false,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        modifier = Modifier.fillMaxWidth(),
        singleLine = !multiline,
        minLines = if (multiline) 2 else 1,
        maxLines = if (multiline) 5 else 1,
    )
}

@Composable
private fun DialogError(message: String?) {
    if (message != null) {
        Text(message, style = PyTheme.type.footnote, color = PyTheme.colors.destructive)
    }
}

@Composable
internal fun GroupNoteDialog(
    threadID: String,
    seed: GroupNoteSeed?,
    account: String,
    nowSeconds: Long,
    onDismiss: () -> Unit,
    onSend: (JSONObject) -> Unit,
) {
    val existing = seed?.takeIf { it.existing }
    var title by remember { mutableStateOf(existing?.title.orEmpty()) }
    var format by remember { mutableStateOf(existing?.format.orEmpty()) }
    var extra by remember { mutableStateOf(existing?.extra.orEmpty()) }
    var content by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }

    fun submit() {
        val cleanTitle = title.trim()
        val cleanContent = content.trim()
        when {
            cleanTitle.isEmpty() -> { error = tr("请填写接龙标题"); return }
            cleanContent.isEmpty() -> { error = tr("请填写本次接龙内容"); return }
        }
        val entries = seed?.entries.orEmpty() + Triple(account, nowSeconds.toString(), cleanContent)
        val request = ChatRequests.sendGroupNote(
            chatUsername = threadID,
            title = cleanTitle,
            entries = entries,
            format = format.trim().takeIf { it.isNotEmpty() },
            extra = extra.trim().takeIf { it.isNotEmpty() },
            noteID = existing?.noteID,
            author = existing?.author,
        )
        onSend(request)
        onDismiss()
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (existing != null) tr("参与接龙") else tr("发起接龙")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (existing != null) {
                    Text(tr("当前接龙：{0}", existing.title), style = PyTheme.type.footnote, color = PyTheme.colors.secondaryText)
                } else {
                    DialogField(tr("标题"), title, { title = it })
                    DialogField(tr("格式（可选）"), format, { format = it })
                    DialogField(tr("补充（可选）"), extra, { extra = it })
                }
                DialogField(tr("本次内容"), content, { content = it }, multiline = true)
                DialogError(error)
            }
        },
        confirmButton = { TextButton(onClick = ::submit) { Text(tr("发送")) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(tr("取消")) } },
    )
}

@Composable
internal fun ContactCardPickerDialog(
    load: suspend () -> List<ContactCardChoice>,
    onDismiss: () -> Unit,
    onSend: (ContactCardChoice) -> Unit,
) {
    var choices by remember { mutableStateOf<List<ContactCardChoice>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var query by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        try {
            choices = load()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error = tr("读取通讯录失败：{0}", failure.message ?: "请稍后再试")
        }
    }
    val filtered = choices.orEmpty().filter {
        query.isBlank() || it.name.contains(query, ignoreCase = true) || it.username.contains(query, ignoreCase = true)
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr("分享名片")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                DialogField(tr("搜索联系人"), query, { query = it })
                when {
                    error != null -> DialogError(error)
                    choices == null -> Text(tr("正在读取通讯录…"), style = PyTheme.type.footnote)
                    choices.isNullOrEmpty() -> Text(
                        tr("没有可分享的普通联系人。请先到通讯录刷新联系人目录。"),
                        style = PyTheme.type.footnote,
                    )
                    filtered.isEmpty() -> Text(tr("没有匹配的联系人。"), style = PyTheme.type.footnote)
                    else -> LazyColumn(modifier = Modifier.heightIn(max = 320.dp)) {
                        items(filtered, key = { it.username }) { choice ->
                            TextButton(
                                onClick = { onSend(choice); onDismiss() },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text("${choice.name}  ${choice.username}")
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(tr("取消")) } },
    )
}

@Composable
internal fun ShareLinkDialog(
    recipient: String,
    onDismiss: () -> Unit,
    onSend: (JSONObject) -> Unit,
) {
    var title by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var summary by remember { mutableStateOf("") }
    var thumbnail by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }

    fun submit() {
        val cleanTitle = title.trim()
        val cleanUrl = url.trim()
        when {
            cleanTitle.isEmpty() -> { error = tr("请填写链接标题"); return }
            cleanUrl.isEmpty() -> { error = tr("请填写链接地址"); return }
            !(cleanUrl.startsWith("http://") || cleanUrl.startsWith("https://")) -> {
                error = tr("链接地址需以 http:// 或 https:// 开头"); return
            }
        }
        onSend(
            ChatRequests.sendShare(
                recipient = recipient,
                operation = ChatRequests.newOperation(),
                clientID = ChatRequests.newClientID(),
                createdAt = System.currentTimeMillis() / 1_000,
                title = cleanTitle,
                url = cleanUrl,
                summary = summary.trim().takeIf { it.isNotEmpty() },
                thumbnailUrl = thumbnail.trim().takeIf { it.isNotEmpty() },
            ),
        )
        onDismiss()
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr("分享链接")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                DialogField(tr("标题"), title, { title = it })
                DialogField(tr("链接地址"), url, { url = it })
                DialogField(tr("摘要（可选）"), summary, { summary = it }, multiline = true)
                DialogField(tr("缩略图地址（可选）"), thumbnail, { thumbnail = it })
                DialogError(error)
            }
        },
        confirmButton = { TextButton(onClick = ::submit) { Text(tr("发送")) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(tr("取消")) } },
    )
}

@Composable
internal fun MusicCardDialog(
    recipient: String,
    onDismiss: () -> Unit,
    onSend: (JSONObject) -> Unit,
) {
    var title by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var singer by remember { mutableStateOf("") }
    var album by remember { mutableStateOf("") }
    var cover by remember { mutableStateOf("") }
    var dataUrl by remember { mutableStateOf("") }
    var lyric by remember { mutableStateOf("") }
    var duration by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }

    fun submit() {
        val cleanTitle = title.trim()
        val cleanUrl = url.trim()
        val seconds = duration.trim()
        val durationMs = if (seconds.isEmpty()) null else seconds.toLongOrNull()?.takeIf { it in 1..0xffff_ffffL }
        when {
            cleanTitle.isEmpty() -> { error = tr("请填写歌曲标题"); return }
            cleanUrl.isEmpty() -> { error = tr("请填写音乐链接"); return }
            seconds.isNotEmpty() && durationMs == null -> { error = tr("时长须为 1–4294967295 的毫秒整数"); return }
            !(cleanUrl.startsWith("http://") || cleanUrl.startsWith("https://")) -> {
                error = tr("音乐链接需以 http:// 或 https:// 开头"); return
            }
        }
        onSend(
            ChatRequests.sendMusicCard(
                recipient = recipient,
                operation = ChatRequests.newOperation(),
                clientID = ChatRequests.newClientID(),
                createdAt = System.currentTimeMillis() / 1_000,
                fields = MusicShareFields(
                    title = cleanTitle,
                    url = cleanUrl,
                    singer = singer.trim().takeIf { it.isNotEmpty() },
                    album = album.trim().takeIf { it.isNotEmpty() },
                    coverUrl = cover.trim().takeIf { it.isNotEmpty() },
                    dataUrl = dataUrl.trim().takeIf { it.isNotEmpty() },
                    lyric = lyric.trim().takeIf { it.isNotEmpty() },
                    durationMs = durationMs,
                ),
            ),
        )
        onDismiss()
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr("分享音乐")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                DialogField(tr("歌曲标题"), title, { title = it })
                DialogField(tr("音乐链接"), url, { url = it })
                DialogField(tr("歌手（可选）"), singer, { singer = it })
                DialogField(tr("专辑（可选）"), album, { album = it })
                DialogField(tr("封面地址（可选）"), cover, { cover = it })
                DialogField(tr("音频地址（可选）"), dataUrl, { dataUrl = it })
                DialogField(tr("歌词（可选）"), lyric, { lyric = it }, multiline = true)
                DialogField(tr("时长（毫秒，可选）"), duration, { duration = it })
                DialogError(error)
            }
        },
        confirmButton = { TextButton(onClick = ::submit) { Text(tr("发送")) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(tr("取消")) } },
    )
}
