package dev.agentwechat.litetalk.favorites.local

import dev.agentwechat.litetalk.chat.ChatRow
import dev.agentwechat.litetalk.chat.ForwardedRecordItem
import dev.agentwechat.litetalk.chat.ForwardedRecords
import dev.agentwechat.litetalk.chat.MAX_SELECTED_MESSAGES
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.web.WebPolicy
import org.json.JSONObject
import java.util.Locale

/**
 * Pure (host-testable) builder for a local favorite chat record.
 *
 * - Selected messages are re-ordered by their position in [messages], never by selection order.
 * - Paths are derived from our own position indexes ("0", "0/0", "0/1", ...), not trusted from
 *   the payload, so nested records from different messages can never collide.
 * - External links (top-level and nested) are collected for an explicit confirmation step.
 * - Only direct (top-level) image/video/file/voice entries are downloadable media.
 */
internal object ChatRecordFavorites {
    const val MAX_ENTRIES = 500

    /**
     * Returns null when no selected message exists. Recalled or unknown rows are skipped without
     * inventing content; unknown regular rows still produce an "other" entry so order is kept.
     */
    fun build(
        threadId: String,
        threadTitle: String,
        messages: List<ChatRow>,
        selectedIds: Set<String>,
    ): ChatRecordDocument? {
        require(threadId.isNotBlank()) { tr("会话不可用") }
        val chosen = messages.filter { it.id in selectedIds }
        if (chosen.isEmpty()) return null
        require(chosen.size <= MAX_SELECTED_MESSAGES) {
            tr("一次最多收藏 {0} 条消息", MAX_SELECTED_MESSAGES)
        }
        val entries = ArrayList<ChatRecordEntry>()
        val seen = HashSet<String>()
        var index = 0
        for (row in chosen) {
            if (!seen.add(row.id)) continue
            val payload = runCatching { JSONObject(row.payload.ifBlank { "{}" }) }.getOrNull()
            if (payload?.optBoolean("recalled") == true) continue
            addTop(row, payload, index.toString(), entries)
            index += 1
        }
        if (entries.isEmpty()) return null
        require(entries.size <= MAX_ENTRIES) { tr("聊天记录条目过多，请减少选择") }
        return ChatRecordDocument(
            threadId = threadId,
            threadTitle = threadTitle.trim().ifBlank { tr("聊天记录") },
            entries = entries,
        )
    }

    fun previewText(document: ChatRecordDocument): String =
        document.entries.asSequence()
            .filter { it.depth == 0 }
            .map { it.text.trim() }
            .filter { it.isNotEmpty() }
            .take(3)
            .joinToString("\n")

    fun links(document: ChatRecordDocument): List<ChatRecordLink> = document.links

    fun needsExternalLinkConfirmation(document: ChatRecordDocument): Boolean = document.links.isNotEmpty()

    fun externalLinkPrompt(document: ChatRecordDocument): String? {
        val count = document.links.size
        if (count == 0) return null
        return tr("该聊天记录包含 {0} 条外链，请确认后再保存。", count)
    }

    /** Keeps only paths the user selected AND that are direct media; order follows the record. */
    fun chosenMedia(document: ChatRecordDocument, chosenPaths: Set<String>): List<ChatRecordMedia> =
        document.directMedia.filter { it.path in chosenPaths }

    /** Downloads exactly the user-selected direct media, in record order. Returns what was chosen. */
    suspend fun downloadChosen(
        document: ChatRecordDocument,
        chosenPaths: Set<String>,
        download: suspend (ChatRecordMedia) -> Unit,
    ): List<ChatRecordMedia> {
        val chosen = chosenMedia(document, chosenPaths)
        for (media in chosen) download(media)
        return chosen
    }

    private fun addTop(row: ChatRow, payload: JSONObject?, path: String, out: MutableList<ChatRecordEntry>) {
        val fallback = row.body.trim()
        val sender = if (row.outgoing) tr("我") else ""
        if (payload == null) {
            out += ChatRecordEntry(
                path = path, depth = 0, messageId = row.id, kind = "text",
                text = fallback.ifBlank { tr("不支持的消息") }, sender = sender, timestamp = row.timestamp,
            )
            return
        }

        payload.optJSONObject("attachedForward")?.let { forward ->
            val record = ForwardedRecords.of(forward)
            val title = record?.title?.trim().orEmpty().ifBlank { fallback.ifBlank { tr("聊天记录") } }
            val notes = ArrayList<String>()
            record?.summary?.trim()?.takeIf { it.isNotEmpty() }?.let { notes += it }
            if (record?.truncated == true) notes += tr("内容已截断")
            if (record?.needsExpansion == true) notes += tr("记录需要展开")
            if (record?.hasMedia == true) notes += tr("记录含媒体")
            out += ChatRecordEntry(
                path = path, depth = 0, messageId = row.id, kind = "record", text = title,
                detail = notes.joinToString(" · "), sender = sender, timestamp = row.timestamp,
            )
            if (record != null) addNested(record.items, path, row.id, out)
            return
        }

        payload.optJSONObject("attachedLocation")?.let { location ->
            val name = location.recordString("name")
            val address = location.recordString("address")
            val text = name ?: address ?: fallback.ifBlank { tr("位置") }
            val detail = if (address != null && address != text) address else ""
            out += ChatRecordEntry(
                path = path, depth = 0, messageId = row.id, kind = "location", text = text,
                detail = detail, sender = sender, timestamp = row.timestamp,
            )
            return
        }

        payload.optJSONObject("attachedLink")?.let { link ->
            val url = link.recordString("url").orEmpty()
            val source = link.recordString("source")
            val text = link.recordString("title") ?: source ?: fallback.ifBlank { tr("链接") }
            val detail = listOfNotNull(link.recordString("summary"), source).distinct().joinToString(" · ")
            out += ChatRecordEntry(
                path = path, depth = 0, messageId = row.id, kind = "link", text = text,
                detail = detail,
                linkUrl = url.takeIf { WebPolicy.isHttpUrl(it) }.orEmpty(),
                sender = sender, timestamp = row.timestamp,
            )
            return
        }

        payload.optJSONObject("attachedFile")?.let { file ->
            val name = file.recordString("name")
            val size = file.positiveLong("byteCount")?.let { tr("{0} 字节", it) }.orEmpty()
            out += ChatRecordEntry(
                path = path, depth = 0, messageId = row.id, kind = "file",
                text = name ?: fallback.ifBlank { tr("文件") }, detail = size, media = true,
                sender = sender, timestamp = row.timestamp,
            )
            return
        }

        payload.optJSONObject("attachedVoice")?.let { voice ->
            val duration = voice.positiveLong("durationMS")?.let { tr("时长：{0}秒", it / 1000) }.orEmpty()
            out += ChatRecordEntry(
                path = path, depth = 0, messageId = row.id, kind = "voice",
                text = fallback.ifBlank { tr("语音") }, detail = duration, media = true,
                sender = sender, timestamp = row.timestamp,
            )
            return
        }

        payload.optJSONObject("attachedVideo")?.let { video ->
            val duration = video.positiveLong("seconds")?.let { tr("时长：{0}秒", it) }.orEmpty()
            out += ChatRecordEntry(
                path = path, depth = 0, messageId = row.id, kind = "video",
                text = fallback.ifBlank { tr("视频") }, detail = duration, media = true,
                sender = sender, timestamp = row.timestamp,
            )
            return
        }

        payload.optJSONObject("attachedImage")?.let { image ->
            val labels = ArrayList<String>()
            val variants = image.optJSONArray("variants")
            if (variants != null) {
                for (i in 0 until variants.length()) {
                    when (variants.optString(i)) {
                        "standard" -> labels += tr("清晰版")
                        "thumbnail" -> labels += tr("缩略图")
                        "original" -> labels += tr("原图")
                    }
                }
            }
            out += ChatRecordEntry(
                path = path, depth = 0, messageId = row.id, kind = "image",
                text = fallback.ifBlank { tr("图片") }, detail = labels.distinct().joinToString(" · "),
                media = true, sender = sender, timestamp = row.timestamp,
            )
            return
        }

        payload.optJSONObject("attachedSticker")?.let {
            out += ChatRecordEntry(
                path = path, depth = 0, messageId = row.id, kind = "sticker",
                text = fallback.ifBlank { tr("表情") }, sender = sender, timestamp = row.timestamp,
            )
            return
        }

        payload.optJSONObject("attachedContact")?.let { contact ->
            val text = contact.recordString("nickname") ?: contact.recordString("username")
                ?: fallback.ifBlank { tr("联系人名片") }
            out += ChatRecordEntry(
                path = path, depth = 0, messageId = row.id, kind = "contact", text = text,
                sender = sender, timestamp = row.timestamp,
            )
            return
        }

        payload.optJSONObject("attachedGroupNote")?.let { note ->
            val text = note.recordString("title") ?: fallback.ifBlank { tr("群接龙") }
            out += ChatRecordEntry(
                path = path, depth = 0, messageId = row.id, kind = "group_note", text = text,
                sender = sender, timestamp = row.timestamp,
            )
            return
        }

        val kind = when {
            payload.optJSONObject("callHistory") != null -> "call"
            payload.optJSONObject("applicationMessage") != null -> "other"
            payload.optJSONObject("forwardRich") != null -> "other"
            else -> "text"
        }
        out += ChatRecordEntry(
            path = path, depth = 0, messageId = row.id, kind = kind,
            text = fallback.ifBlank { tr("不支持的消息") }, sender = sender, timestamp = row.timestamp,
        )
    }

    private fun addNested(
        items: List<ForwardedRecordItem>,
        parentPath: String,
        messageId: String,
        out: MutableList<ChatRecordEntry>,
    ) {
        items.forEachIndexed { index, item ->
            val path = parentPath + "/" + index
            val kind = forwardedKind(item.dataType)
            val text = nestedHeadline(item, kind)
            val extras = ArrayList<String>()
            val desc = item.desc.trim()
            if (desc.isNotEmpty() && desc != text) extras += desc
            if (item.hasMedia) extras += tr("含媒体")
            item.fileExt.trim().takeIf { it.isNotEmpty() }?.let { extras += it }
            item.fileSize?.let { extras += String.format(Locale.ROOT, "%.1f KB", it / 1024.0) }
            out += ChatRecordEntry(
                path = path,
                depth = path.count { it == '/' },
                messageId = messageId,
                kind = kind,
                text = text,
                detail = extras.joinToString(" · "),
                linkUrl = item.linkUrl.orEmpty(),
                media = false,
                sender = item.senderName.trim(),
                time = item.timestampText.trim(),
            )
            addNested(item.nested, path, messageId, out)
        }
    }

    private fun nestedHeadline(item: ForwardedRecordItem, kind: String): String {
        val headline = item.headline.trim()
        if (headline.isNotEmpty() && headline != item.dataType.toString()) return headline
        return when (kind) {
            "text" -> tr("文字")
            "image" -> tr("图片")
            "voice" -> tr("语音")
            "video" -> tr("视频")
            "link" -> tr("链接")
            "file" -> tr("文件")
            "record" -> tr("聊天记录")
            else -> tr("不支持的消息")
        }
    }

    private fun forwardedKind(dataType: Int): String = when (dataType) {
        1 -> "text"
        2 -> "image"
        3 -> "voice"
        4 -> "video"
        5 -> "link"
        6 -> "location"
        8 -> "file"
        17 -> "record"
        else -> "other"
    }

    private fun JSONObject.recordString(key: String): String? =
        (opt(key) as? String)?.trim()?.takeIf { it.isNotEmpty() }

    private fun JSONObject.positiveLong(key: String): Long? =
        (opt(key) as? Number)?.toLong()?.takeIf { it > 0 }

}
