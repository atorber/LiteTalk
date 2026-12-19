package dev.agentwechat.litetalk.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.pyui.PyTheme
import java.net.URI
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/** Display-only projection. Opaque packets, keys, XML and thumbnail URLs never enter the UI. */
internal data class MessageContentProjection(
    val title: String? = null,
    val body: String? = null,
    val details: List<String> = emptyList(),
    val quote: String? = null,
    val notice: Boolean = false,
)

/**
 * 气泡内的富内容展示；[ink] 由气泡给出（onIncomingBubble / onOutgoingBubble），
 * 缺省沿用外层 LocalContentColor。所有内容可选择复制。
 */
@Composable
internal fun MessageContent(
    message: ChatRow,
    modifier: Modifier = Modifier,
    ink: Color = LocalContentColor.current,
) {
    val type = PyTheme.type
    val content = remember(message.body, message.payload) { projectMessageContent(message) }
    SelectionContainer(modifier) {
        // 气泡自带 14 / 10 内边距与最大宽度，这里只负责内容排版。
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            content.title?.let {
                Text(it, style = type.headline, color = ink)
            }
            content.quote?.let {
                Text(
                    it,
                    style = type.footnote,
                    color = ink.copy(alpha = 0.75f),
                    modifier = Modifier.padding(start = 8.dp, top = 2.dp, bottom = 2.dp),
                )
                HorizontalDivider(color = ink.copy(alpha = 0.15f))
            }
            content.body?.let {
                Text(it, style = if (content.notice) type.subheadline else type.body, color = ink)
            }
            content.details.forEach {
                Text(it, style = type.footnote, color = ink.copy(alpha = 0.8f))
            }
        }
    }
}

/** Consumes the same top-level row serialized by protocol-bridge's sync projection. */
internal fun projectMessageContent(message: ChatRow): MessageContentProjection {
    val row = runCatching { JSONObject(message.payload) }.getOrElse { JSONObject() }
    val body = message.body.takeIf { it.isNotBlank() } ?: "[消息内容为空]"
    // A redacted row must not accidentally render stale attachment metadata.
    if (body == "消息已撤回") return MessageContentProjection(body = body, notice = true)
    if (row.has("systemNoticeType") && !row.isNull("systemNoticeType")) {
        return MessageContentProjection(title = if (row.optJSONObject("patNotice") != null) "拍一拍" else "系统通知",
            body = body, notice = true)
    }
    val quote = quotePreview(row)
    fun card(title: String, text: String?, details: List<String> = emptyList()) =
        MessageContentProjection(title, text, details.distinct(), quote)
    row.optJSONObject("callHistory")?.let {
        return card("语音/视频通话", it.text("detail") ?: body)
    }
    row.optJSONObject("attachedContact")?.let {
        return card(if (it.text("cardKind") == "channels") "视频号名片" else "联系人名片",
            it.text("nickname") ?: it.text("username") ?: "未提供名称",
            listOfNotNull(it.text("username")?.let { value -> "账号：$value" },
                it.text("alias")?.let { value -> "微信号：$value" }, it.text("certInfo")))
    }
    row.optJSONObject("attachedLocation")?.let {
        val lat = it.optDouble("latitude", Double.NaN)
        val lon = it.optDouble("longitude", Double.NaN)
        val coordinates = if (lat.isFinite() && lon.isFinite() && lat in -90.0..90.0 && lon in -180.0..180.0)
            String.format(Locale.ROOT, "坐标：%.6f, %.6f（坐标系未确认）", lat, lon) else "坐标不可用"
        return card("位置", it.text("name") ?: it.text("address") ?: "位置标记",
            listOfNotNull(it.text("address"), coordinates))
    }
    row.optJSONObject("attachedGroupNote")?.let { note ->
        val entries = note.optJSONArray("entries").objects().mapIndexedNotNull { index, entry ->
            entry.text("text")?.let { "${index + 1}. $it" }
        }
        return card("群接龙", note.text("title") ?: body,
            listOfNotNull(note.text("format")?.let { "格式：$it" }, note.text("extra")) + entries +
                if (note.optBoolean("complete", false)) emptyList() else listOf("接龙内容尚不完整"))
    }
    row.optJSONObject("attachedForward")?.let {
        return card("合并转发", it.text("title") ?: "聊天记录",
            listOfNotNull(it.text("summary"), it.text("transcript"),
                "内容已截断".takeIf { _ -> it.optBoolean("truncated") },
                "完整记录尚待宿主展开接入".takeIf { _ -> it.optBoolean("needsExpansion") || it.text("transcript") == null },
                "记录包含媒体；媒体尚待宿主接入".takeIf { _ -> it.optBoolean("hasMedia") }))
    }
    row.optJSONObject("attachedLink")?.let {
        val kind = it.text("kind")
        val label = when (kind) { "music" -> "音乐分享"; "video" -> "视频链接"; "channels" -> "视频号"; else -> "链接卡片" }
        val music = it.optJSONObject("music")
        return card(label, it.text("title") ?: it.text("source") ?: label,
            listOfNotNull(it.text("summary"), it.text("source")?.let { value -> "来源：$value" },
                it.text("url")?.let(::displayWebAddress),
                music?.text("singer"), music?.text("album"),
                music?.positiveLong("durationMS")?.let { ms -> "时长：${ms / 1000}秒" },
                it.positiveLong("durationSeconds")?.let { seconds -> "时长：${seconds}秒" },
                MEDIA_PENDING.takeIf { kind == "channels" }))
    }
    row.optJSONObject("attachedFile")?.let {
        return card("文件", it.text("name") ?: "未命名文件", listOfNotNull(
            it.positiveLong("byteCount")?.let(::byteLabel),
            if (it.optBoolean("uploading")) "发送端正在上传；尚待宿主媒体接入" else MEDIA_PENDING))
    }
    row.optJSONObject("attachedVoice")?.let {
        val state = when (it.text("streamState")) { "pending" -> "语音接收中"; "incomplete" -> "语音不完整"; "cancelled" -> "语音已取消"; else -> null }
        return card("语音", it.positiveLong("durationMS")?.let { ms -> String.format(Locale.ROOT, "%.1f 秒", ms / 1000.0) },
            listOfNotNull(state, MEDIA_PENDING))
    }
    row.optJSONObject("attachedVideo")?.let {
        val copies = it.optJSONArray("copies").objects().map { copy ->
            listOfNotNull(when (copy.text("kind")) { "original" -> "原始版本"; else -> "标准版本" },
                copy.positiveLong("byteCount")?.let(::byteLabel)).joinToString(" · ")
        }
        return card("视频", it.positiveLong("seconds")?.let { seconds -> "时长：${seconds}秒" }, copies + MEDIA_PENDING)
    }
    row.optJSONObject("attachedImage")?.let {
        val variants = it.optJSONArray("variants")
        val labels = (0 until (variants?.length() ?: 0)).mapNotNull { index ->
            when (variants?.optString(index)) { "standard" -> "清晰版"; "thumbnail" -> "缩略图"; "original" -> "原图"; else -> null }
        }
        return card("图片", labels.takeIf { values -> values.isNotEmpty() }?.joinToString(" · "),
            listOfNotNull(row.positiveLong("imageGroupCount")?.let { count -> "图片组：${count}项" }, MEDIA_PENDING))
    }
    row.optJSONObject("attachedSticker")?.let {
        return card("表情", null, listOf(if (it.optBoolean("hasBlockedAddress")) "表情来源不可用；尚待宿主媒体接入" else MEDIA_PENDING))
    }
    val app = row.optJSONObject("applicationMessage")
    if (app?.optBoolean("placeholder") == true) {
        return card("暂不支持的消息", null, listOf("类型：${app.optInt("subtype")}",
            if (!app.isNull("expansionPacket")) "完整内容尚待宿主展开接入" else "尚无可展示的安全摘要"))
    }
    app?.optJSONObject("paymentCard")?.let {
        return card(when (it.text("kind")) { "transfer" -> "转账"; "groupAA" -> "群收款"; else -> "红包" },
            it.text("title") ?: body, listOfNotNull(it.text("amountText"), it.text("subtitle")))
    }
    row.optJSONObject("forwardRich")?.let { rich ->
        val fields = rich.optJSONObject("fields") ?: JSONObject()
        val identity = rich.optJSONObject("identity") ?: JSONObject()
        val label = applicationLabel(rich.optInt("kind"))
        val title = fields.text("title") ?: fields.text("textannouncement") ?: identity.text("desc") ?: body
        return card(label, title, listOfNotNull(fields.text("des"), fields.text("sourcedisplayname"),
            identity.text("nickname"), identity.text("bizNickname"), identity.text("sourcedisplayname"),
            identity.text("pagepath")?.let { "页面：$it" },
            (identity.text("appid") ?: fields.text("appid"))?.let { "应用 ID：$it" },
            fields.text("url")?.let(::displayWebAddress)))
    }
    return MessageContentProjection(title = app?.let { applicationLabel(it.optInt("subtype")) }, body = body, quote = quote)
}

private const val MEDIA_PENDING = "未下载 · 尚待宿主媒体下载、预览和播放接入"

private fun quotePreview(row: JSONObject): String? {
    val excerpt = row.optJSONObject("embeddedQuote")
    if (excerpt == null) return row.text("quoteServerID")?.let { "引用消息 · 原文未随本条消息提供" }
    val label = when (excerpt.text("kind")) {
        "image" -> "图片"; "sticker" -> "表情"; "contact" -> "联系人名片"; "location" -> "位置"
        "link" -> "链接"; "file" -> "文件"; "forwarded" -> "合并转发"; "channels" -> "视频号"; else -> "文字"
    }
    val link = excerpt.optJSONObject("link")
    val text = excerpt.text("text") ?: link?.text("title") ?: link?.text("summary")
    return listOfNotNull("引用 · $label", text,
        "（摘要已截断）".takeIf { excerpt.optBoolean("truncated") }).joinToString("\n")
}

private fun applicationLabel(subtype: Int): String = when (subtype) {
    1 -> "应用文本"; 3 -> "音乐分享"; 4 -> "视频链接"; 17 -> "实时位置"; 24 -> "笔记"; 33, 36 -> "小程序"; 51 -> "视频号"; 63 -> "视频号直播"
    74 -> "群工具"; 87 -> "群公告"; 2000 -> "转账"; 2001 -> "红包 / 群收款"; else -> "应用消息"
}

/** Read only actual strings, never JSONObject.toString() or encoded packet contents. */
private fun JSONObject.text(key: String): String? = (opt(key) as? String)?.trim()?.takeIf { it.isNotEmpty() }
private fun JSONObject.positiveLong(key: String): Long? = (opt(key) as? Number)?.toLong()?.takeIf { it > 0 }
private fun JSONArray?.objects(): List<JSONObject> =
    if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

/** URLs remain inert selectable text; schemes outside http(s) are never displayed as destinations. */
private fun displayWebAddress(value: String): String? = runCatching {
    val uri = URI(value)
    value.takeIf { uri.scheme?.lowercase(Locale.ROOT) in listOf("http", "https") && !uri.host.isNullOrEmpty() && uri.userInfo == null }
}.getOrNull()

private fun byteLabel(bytes: Long): String = when {
    bytes >= 1024 * 1024 -> String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0))
    bytes >= 1024 -> String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0)
    else -> "$bytes B"
}
