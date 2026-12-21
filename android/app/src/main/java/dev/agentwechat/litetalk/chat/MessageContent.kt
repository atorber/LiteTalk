package dev.agentwechat.litetalk.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.agentwechat.litetalk.pyui.PyIcons
import dev.agentwechat.litetalk.pyui.PyPlayBadge
import dev.agentwechat.litetalk.pyui.PyPlayBadgeSize
import dev.agentwechat.litetalk.pyui.PyTheme
import dev.agentwechat.litetalk.pyui.tokenWhite
import java.net.URI
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.channels.ChannelsPlayback
import dev.agentwechat.litetalk.richtext.RichMessageContentView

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
 * 缺省沿用外层 LocalContentColor。默认不套 [SelectionContainer]，避免吞掉外层
 * 气泡的点击预览、多选点按与长按呼出菜单手势。
 */
@Composable
internal fun MessageContent(
    message: ChatRow,
    modifier: Modifier = Modifier,
    ink: Color = LocalContentColor.current,
    selectable: Boolean = false,
    mediaInteractive: Boolean = false,
    onQuoteClick: (() -> Unit)? = null,
    onOpenForwardLink: ((String, String?) -> Unit)? = null,
    onOpenChannels: ((ChatRow) -> Unit)? = null,
) {
    val content = remember(message.body, message.payload) { projectMessageContent(message) }
    val raw = remember(message.payload) { runCatching { JSONObject(message.payload) }.getOrElse { JSONObject() } }
    val inner: @Composable () -> Unit = {
        MessageContentBody(
            message = message,
            content = content,
            raw = raw,
            ink = ink,
            mediaInteractive = mediaInteractive,
            onQuoteClick = onQuoteClick,
            onOpenForwardLink = onOpenForwardLink,
            onOpenChannels = onOpenChannels,
        )
    }
    if (selectable) {
        SelectionContainer(modifier) { inner() }
    } else {
        Box(modifier) { inner() }
    }
}

@Composable
private fun MessageContentBody(
    message: ChatRow,
    content: MessageContentProjection,
    raw: JSONObject,
    ink: Color,
    mediaInteractive: Boolean,
    onQuoteClick: (() -> Unit)?,
    onOpenForwardLink: ((String, String?) -> Unit)?,
    onOpenChannels: ((ChatRow) -> Unit)? = null,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        // 引用块：左侧 3dp accent 竖条 + 柔和衬底，可点击跳回原消息。
        content.quote?.let { quoteText ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(ink.copy(alpha = 0.06f))
                    .then(
                        if (onQuoteClick != null) Modifier.clickable(onClick = onQuoteClick)
                        else Modifier,
                    )
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    Modifier
                        .width(3.dp)
                        .height(26.dp)
                        .clip(RoundedCornerShape(percent = 50))
                        .background(colors.accent),
                )
                Text(
                    text = quoteText,
                    style = type.footnote,
                    color = ink.copy(alpha = 0.78f),
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        // 撤回或系统通知保持克制纯文本。
        if (content.notice || message.body == "消息已撤回") {
            content.title?.let {
                Text(it, style = type.footnote.copy(fontWeight = FontWeight.Medium), color = ink.copy(alpha = 0.8f))
            }
            content.body?.let {
                Text(it, style = type.subheadline, color = ink)
            }
            return@Column
        }

        // 按消息载荷形态选择主流 IM 卡片化布局（仍严格只展示安全投影字段）。
        val voice = raw.optJSONObject("attachedVoice")
        val file = raw.optJSONObject("attachedFile")
        val video = raw.optJSONObject("attachedVideo")
        val image = raw.optJSONObject("attachedImage")
        val forward = raw.optJSONObject("attachedForward")
        val payment = raw.optJSONObject("applicationMessage")?.optJSONObject("paymentCard")
        val call = raw.optJSONObject("callHistory")
        val link = raw.optJSONObject("attachedLink")
        val location = raw.optJSONObject("attachedLocation")
        val contact = raw.optJSONObject("attachedContact")
        val rich = raw.optJSONObject("forwardRich")

        when {
            voice != null -> VoiceBubbleContent(voice, content, ink, mediaInteractive)
            file != null -> FileCardContent(file, content, ink, mediaInteractive)
            video != null -> MediaPlaceholderCard(
                isVideo = true,
                badge = video.positiveLong("seconds")?.let(::formatDurationSeconds),
                caption = if (mediaInteractive) tr("点击播放") else content.details.firstOrNull(),
                ink = ink,
            )
            image != null -> {
                val groupCount = raw.positiveLong("imageGroupCount")
                val badge = when {
                    groupCount != null -> tr("{0}张", groupCount)
                    content.body?.contains("原图") == true -> tr("原图")
                    else -> null
                }
                MediaPlaceholderCard(
                    isVideo = false,
                    badge = badge,
                    caption = if (mediaInteractive) tr("点击查看") else content.details.firstOrNull(),
                    ink = ink,
                )
            }
            payment != null -> PaymentCardContent(content, ink)
            forward != null -> ForwardRecordCardContent(forward, content, ink, onOpenForwardLink)
            call != null -> CallHistoryContent(content, ink)
            link != null -> {
                val icon = when (link.text("kind")) {
                    "music" -> PyIcons.music
                    "video", "channels" -> PyIcons.video
                    else -> PyIcons.link
                }
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    StructuredCardContent(icon = icon, content = content, ink = ink)
                    if (onOpenChannels != null && ChannelsPlayback.hasPlayableLink(message.payload)) {
                        Text(
                            text = tr("播放视频号视频"),
                            style = type.footnote.copy(fontWeight = FontWeight.SemiBold),
                            color = colors.accent,
                            modifier = Modifier.clickable { onOpenChannels(message) }.padding(vertical = 4.dp),
                        )
                    }
                }
            }
            location != null -> StructuredCardContent(icon = PyIcons.location, content = content, ink = ink)
            contact != null -> StructuredCardContent(icon = PyIcons.contacts, content = content, ink = ink)
            rich != null -> StructuredCardContent(icon = PyIcons.link, content = content, ink = ink)
            else -> {
                content.title?.let {
                    Text(it, style = type.headline, color = ink)
                }
                content.body?.let {
                    RichMessageContentView(source = it, color = ink)
                }
                content.details.forEach {
                    Text(it, style = type.footnote, color = ink.copy(alpha = 0.8f))
                }
            }
        }
    }
}

@Composable
private fun VoiceBubbleContent(
    voice: JSONObject,
    content: MessageContentProjection,
    ink: Color,
    mediaInteractive: Boolean,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    val durationMs = voice.positiveLong("durationMS") ?: 2_000L
    val seconds = (durationMs / 1000.0).coerceAtLeast(1.0)
    val barWidth = (72f + (seconds.coerceAtMost(60.0) / 60.0 * 96.0).toFloat()).dp
    val streamState = voice.text("streamState")
    val subText = when (streamState) {
        "pending" -> tr("语音接收中")
        "incomplete" -> tr("语音不完整")
        "cancelled" -> tr("语音已取消")
        else -> if (mediaInteractive) tr("点击播放") else content.details.firstOrNull()
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.widthIn(min = barWidth),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = PyIcons.voice,
                contentDescription = null,
                tint = colors.accent,
                modifier = Modifier.size(18.dp),
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                val heights = listOf(8.dp, 14.dp, 10.dp, 18.dp, 12.dp, 16.dp, 9.dp)
                heights.forEach { h ->
                    Box(
                        Modifier
                            .width(2.5.dp)
                            .height(h)
                            .clip(RoundedCornerShape(percent = 50))
                            .background(ink.copy(alpha = 0.45f)),
                    )
                }
            }
            Text(
                text = content.body ?: String.format(Locale.ROOT, "%.1f\"", seconds),
                style = type.subheadline.copy(fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum"),
                color = ink,
            )
        }
        if (!subText.isNullOrBlank()) {
            Text(
                text = subText,
                style = type.caption2,
                color = ink.copy(alpha = 0.65f),
            )
        }
    }
}

@Composable
private fun FileCardContent(
    file: JSONObject,
    content: MessageContentProjection,
    ink: Color,
    mediaInteractive: Boolean,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    val fileName = file.text("name") ?: content.body ?: tr("未命名文件")
    val ext = fileName.substringAfterLast('.', "").uppercase(Locale.ROOT).takeIf {
        it.isNotEmpty() && it != fileName.uppercase(Locale.ROOT) && it.length <= 4
    }
    val sizeText = file.positiveLong("byteCount")?.let(::byteLabel)
    val uploading = file.optBoolean("uploading")
    val meta = listOfNotNull(
        sizeText,
        when {
            uploading -> tr("发送端上传中")
            mediaInteractive -> tr("点击查看")
            else -> content.details.firstOrNull { it != sizeText }
        },
    ).joinToString(" · ")
    Row(
        modifier = Modifier.widthIn(min = 180.dp, max = 260.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(
            modifier = Modifier
                .size(40.dp)
                .clip(RoundedCornerShape(9.dp))
                .background(colors.accent.copy(alpha = 0.14f)),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Icon(
                imageVector = PyIcons.file,
                contentDescription = null,
                tint = colors.accent,
                modifier = Modifier.size(if (ext != null) 16.dp else 20.dp),
            )
            if (ext != null) {
                Text(
                    text = ext,
                    style = type.caption2.copy(fontWeight = FontWeight.Bold),
                    color = colors.accent,
                    maxLines = 1,
                )
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = fileName,
                style = type.subheadline.copy(fontWeight = FontWeight.SemiBold),
                color = ink,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (meta.isNotEmpty()) {
                Text(
                    text = meta,
                    style = type.caption2,
                    color = ink.copy(alpha = 0.68f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun MediaPlaceholderCard(
    isVideo: Boolean,
    badge: String?,
    caption: String?,
    ink: Color,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Box(
            modifier = Modifier
                .width(168.dp)
                .height(104.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(ink.copy(alpha = 0.08f)),
            contentAlignment = Alignment.Center,
        ) {
            if (isVideo) {
                PyPlayBadge(size = PyPlayBadgeSize.Md)
            } else {
                Icon(
                    imageVector = PyIcons.image,
                    contentDescription = null,
                    tint = ink.copy(alpha = 0.48f),
                    modifier = Modifier.size(32.dp),
                )
            }
            if (!badge.isNullOrBlank()) {
                Text(
                    text = badge,
                    style = type.caption2.copy(fontWeight = FontWeight.Medium, fontFeatureSettings = "tnum"),
                    color = colors.tokenWhite,
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(6.dp)
                        .clip(RoundedCornerShape(percent = 50))
                        .background(colors.primaryText.copy(alpha = 0.56f))
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }
        }
        if (!caption.isNullOrBlank()) {
            Text(
                text = caption,
                style = type.caption2,
                color = ink.copy(alpha = 0.65f),
            )
        }
    }
}

@Composable
private fun PaymentCardContent(content: MessageContentProjection, ink: Color) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    Row(
        modifier = Modifier
            .widthIn(min = 188.dp, max = 250.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(colors.warning.copy(alpha = 0.14f))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            modifier = Modifier
                .size(36.dp)
                .clip(RoundedCornerShape(9.dp))
                .background(colors.warning.copy(alpha = 0.22f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = PyIcons.payment,
                contentDescription = null,
                tint = colors.warning,
                modifier = Modifier.size(20.dp),
            )
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            content.body?.let {
                Text(
                    text = it,
                    style = type.subheadline.copy(fontWeight = FontWeight.SemiBold),
                    color = ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            val meta = (listOfNotNull(content.title) + content.details).distinct().joinToString(" · ")
            if (meta.isNotEmpty()) {
                Text(
                    text = meta,
                    style = type.caption2,
                    color = ink.copy(alpha = 0.72f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun ForwardRecordCardContent(
    forward: JSONObject,
    content: MessageContentProjection,
    ink: Color,
    onOpenLink: ((String, String?) -> Unit)?,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    val record = remember(forward) { ForwardedRecords.of(forward) }
    val flattened = record?.flattened.orEmpty()
    val shownItems = flattened.take(FORWARD_ITEMS_SHOWN)
    val excerptLines = content.details.flatMap { it.lines() }.filter { it.isNotBlank() }.take(4)
    Column(
        modifier = Modifier.widthIn(min = 184.dp, max = 260.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = content.body ?: tr("聊天记录"),
            style = type.subheadline.copy(fontWeight = FontWeight.SemiBold),
            color = ink,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (excerptLines.isNotEmpty()) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(
                    Modifier
                        .width(2.dp)
                        .height((excerptLines.size * 16).coerceAtLeast(18).dp)
                        .clip(RoundedCornerShape(percent = 50))
                        .background(ink.copy(alpha = 0.25f)),
                )
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    excerptLines.forEach { line ->
                        Text(
                            text = line,
                            style = type.caption,
                            color = ink.copy(alpha = 0.72f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
        HorizontalDivider(thickness = 0.5.dp, color = ink.copy(alpha = 0.14f))
        if (shownItems.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                shownItems.forEach { item ->
                    Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                        if (item.senderName.isNotEmpty()) {
                            Text(
                                text = item.senderName,
                                style = type.caption2,
                                color = ink.copy(alpha = 0.58f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Text(
                            text = item.headline,
                            style = type.caption,
                            color = ink.copy(alpha = 0.86f),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val link = item.linkUrl
                        if (link != null && onOpenLink != null) {
                            Row(
                                modifier = Modifier.clickable { onOpenLink(link, item.title.takeIf { it.isNotEmpty() }) },
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Icon(
                                    imageVector = PyIcons.link,
                                    contentDescription = null,
                                    tint = colors.accent,
                                    modifier = Modifier.size(12.dp),
                                )
                                Text(
                                    text = link,
                                    style = type.caption2,
                                    color = colors.accent,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
            HorizontalDivider(thickness = 0.5.dp, color = ink.copy(alpha = 0.14f))
        }
        Text(
            text = if (flattened.isNotEmpty()) tr("聊天记录 · 共 {0} 条", flattened.size) else tr("聊天记录"),
            style = type.caption2,
            color = ink.copy(alpha = 0.58f),
        )
    }
}

@Composable
private fun CallHistoryContent(content: MessageContentProjection, ink: Color) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            imageVector = PyIcons.call,
            contentDescription = null,
            tint = colors.accent,
            modifier = Modifier.size(18.dp),
        )
        Text(
            text = content.body ?: content.title ?: tr("语音/视频通话"),
            style = type.subheadline,
            color = ink,
        )
    }
}

@Composable
private fun StructuredCardContent(
    icon: ImageVector,
    content: MessageContentProjection,
    ink: Color,
) {
    val colors = PyTheme.colors
    val type = PyTheme.type
    Column(
        modifier = Modifier.widthIn(min = 160.dp, max = 260.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        content.title?.let { label ->
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = colors.accent,
                    modifier = Modifier.size(14.dp),
                )
                Text(
                    text = label,
                    style = type.caption.copy(fontWeight = FontWeight.Medium),
                    color = ink.copy(alpha = 0.7f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        content.body?.let {
            Text(
                text = it,
                style = type.subheadline.copy(fontWeight = FontWeight.SemiBold),
                color = ink,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        content.details.take(3).forEach {
            Text(
                text = it,
                style = type.caption,
                color = ink.copy(alpha = 0.72f),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private fun formatDurationSeconds(seconds: Long): String {
    val min = seconds / 60L
    val sec = seconds % 60L
    return String.format(Locale.US, "%d:%02d", min, sec)
}

/** Consumes the same top-level row serialized by protocol-bridge's sync projection. */
internal fun projectMessageContent(message: ChatRow): MessageContentProjection {
    val row = runCatching { JSONObject(message.payload) }.getOrElse { JSONObject() }
    val body = message.body.takeIf { it.isNotBlank() } ?: tr("[消息内容为空]")
    // A redacted row must not accidentally render stale attachment metadata.
    if (body == "消息已撤回") return MessageContentProjection(body = body, notice = true)
    if (row.has("systemNoticeType") && !row.isNull("systemNoticeType")) {
        return MessageContentProjection(title = if (row.optJSONObject("patNotice") != null) tr("拍一拍") else tr("系统通知"),
            body = body, notice = true)
    }
    val quote = quotePreview(row)
    fun card(title: String, text: String?, details: List<String> = emptyList()) =
        MessageContentProjection(title, text, details.distinct(), quote)
    row.optJSONObject("callHistory")?.let {
        return card(tr("语音/视频通话"), it.text("detail") ?: body)
    }
    row.optJSONObject("attachedContact")?.let {
        return card(if (it.text("cardKind") == "channels") tr("视频号名片") else tr("联系人名片"),
            it.text("nickname") ?: it.text("username") ?: tr("未提供名称"),
            listOfNotNull(it.text("username")?.let { value -> tr("账号：{0}", value) },
                it.text("alias")?.let { value -> tr("微信号：{0}", value) }, it.text("certInfo")))
    }
    row.optJSONObject("attachedLocation")?.let {
        val lat = it.optDouble("latitude", Double.NaN)
        val lon = it.optDouble("longitude", Double.NaN)
        val coordinates = if (lat.isFinite() && lon.isFinite() && lat in -90.0..90.0 && lon in -180.0..180.0)
            String.format(Locale.ROOT, tr("坐标：%.6f, %.6f（坐标系未确认）"), lat, lon) else tr("坐标不可用")
        return card(tr("位置"), it.text("name") ?: it.text("address") ?: tr("位置标记"),
            listOfNotNull(it.text("address"), coordinates))
    }
    row.optJSONObject("attachedGroupNote")?.let { note ->
        val entries = note.optJSONArray("entries").objects().mapIndexedNotNull { index, entry ->
            entry.text("text")?.let { "${index + 1}. $it" }
        }
        return card(tr("群接龙"), note.text("title") ?: body,
            listOfNotNull(note.text("format")?.let { tr("格式：{0}", it) }, note.text("extra")) + entries +
                if (note.optBoolean("complete", false)) emptyList() else listOf(tr("接龙内容尚不完整")))
    }
    row.optJSONObject("attachedForward")?.let {
        return card(tr("合并转发"), it.text("title") ?: tr("聊天记录"),
            listOfNotNull(it.text("summary"), it.text("transcript"),
                tr("内容已截断").takeIf { _ -> it.optBoolean("truncated") },
                tr("完整记录尚待宿主展开接入").takeIf { _ -> it.optBoolean("needsExpansion") || it.text("transcript") == null },
                tr("记录包含媒体；媒体尚待宿主接入").takeIf { _ -> it.optBoolean("hasMedia") }))
    }
    row.optJSONObject("attachedLink")?.let {
        val kind = it.text("kind")
        val label = when (kind) { "music" -> tr("音乐分享"); "video" -> tr("视频链接"); "channels" -> tr("视频号"); else -> tr("链接卡片") }
        val music = it.optJSONObject("music")
        return card(label, it.text("title") ?: it.text("source") ?: label,
            listOfNotNull(it.text("summary"), it.text("source")?.let { value -> tr("来源：{0}", value) },
                it.text("url")?.let(::displayWebAddress),
                music?.text("singer"), music?.text("album"),
                music?.positiveLong("durationMS")?.let { ms -> tr("时长：{0}秒", ms / 1000) },
                it.positiveLong("durationSeconds")?.let { seconds -> tr("时长：{0}秒", seconds) },
                MEDIA_PENDING.takeIf { kind == "channels" }))
    }
    row.optJSONObject("attachedFile")?.let {
        return card(tr("文件"), it.text("name") ?: tr("未命名文件"), listOfNotNull(
            it.positiveLong("byteCount")?.let(::byteLabel),
            if (it.optBoolean("uploading")) tr("发送端正在上传；尚待宿主媒体接入") else MEDIA_PENDING))
    }
    row.optJSONObject("attachedVoice")?.let {
        val state = when (it.text("streamState")) { "pending" -> tr("语音接收中"); "incomplete" -> tr("语音不完整"); "cancelled" -> tr("语音已取消"); else -> null }
        return card(tr("语音"), it.positiveLong("durationMS")?.let { ms -> String.format(Locale.ROOT, tr("%.1f 秒"), ms / 1000.0) },
            listOfNotNull(state, MEDIA_PENDING))
    }
    row.optJSONObject("attachedVideo")?.let {
        val copies = it.optJSONArray("copies").objects().map { copy ->
            listOfNotNull(when (copy.text("kind")) { "original" -> tr("原始版本"); else -> tr("标准版本") },
                copy.positiveLong("byteCount")?.let(::byteLabel)).joinToString(" · ")
        }
        return card(tr("视频"), it.positiveLong("seconds")?.let { seconds -> tr("时长：{0}秒", seconds) }, copies + MEDIA_PENDING)
    }
    row.optJSONObject("attachedImage")?.let {
        val variants = it.optJSONArray("variants")
        val labels = (0 until (variants?.length() ?: 0)).mapNotNull { index ->
            when (variants?.optString(index)) { "standard" -> tr("清晰版"); "thumbnail" -> tr("缩略图"); "original" -> tr("原图"); else -> null }
        }
        return card(tr("图片"), labels.takeIf { values -> values.isNotEmpty() }?.joinToString(" · "),
            listOfNotNull(row.positiveLong("imageGroupCount")?.let { count -> tr("图片组：{0}项", count) }, MEDIA_PENDING))
    }
    row.optJSONObject("attachedSticker")?.let {
        return card(tr("表情"), null, listOf(if (it.optBoolean("hasBlockedAddress")) tr("表情来源不可用；尚待宿主媒体接入") else MEDIA_PENDING))
    }
    val app = row.optJSONObject("applicationMessage")
    if (app?.optBoolean("placeholder") == true) {
        return card(tr("暂不支持的消息"), null, listOf(tr("类型：{0}", app.optInt("subtype")),
            if (!app.isNull("expansionPacket")) tr("完整内容尚待宿主展开接入") else tr("尚无可展示的安全摘要")))
    }
    app?.optJSONObject("paymentCard")?.let {
        return card(when (it.text("kind")) { "transfer" -> tr("转账"); "groupAA" -> tr("群收款"); else -> tr("红包") },
            it.text("title") ?: body, listOfNotNull(it.text("amountText"), it.text("subtitle")))
    }
    row.optJSONObject("forwardRich")?.let { rich ->
        val fields = rich.optJSONObject("fields") ?: JSONObject()
        val identity = rich.optJSONObject("identity") ?: JSONObject()
        val label = applicationLabel(rich.optInt("kind"))
        val title = fields.text("title") ?: fields.text("textannouncement") ?: identity.text("desc") ?: body
        return card(label, title, listOfNotNull(fields.text("des"), fields.text("sourcedisplayname"),
            identity.text("nickname"), identity.text("bizNickname"), identity.text("sourcedisplayname"),
            identity.text("pagepath")?.let { tr("页面：{0}", it) },
            (identity.text("appid") ?: fields.text("appid"))?.let { tr("应用 ID：{0}", it) },
            fields.text("url")?.let(::displayWebAddress)))
    }
    return MessageContentProjection(title = app?.let { applicationLabel(it.optInt("subtype")) }, body = body, quote = quote)
}

private val MEDIA_PENDING: String get() = tr("未下载 · 尚待宿主媒体下载、预览和播放接入")

private fun quotePreview(row: JSONObject): String? {
    val excerpt = row.optJSONObject("embeddedQuote")
    if (excerpt == null) return row.text("quoteServerID")?.let { tr("引用消息 · 原文未随本条消息提供") }
    val label = when (excerpt.text("kind")) {
        "image" -> tr("图片"); "sticker" -> tr("表情"); "contact" -> tr("联系人名片"); "location" -> tr("位置")
        "link" -> tr("链接"); "file" -> tr("文件"); "forwarded" -> tr("合并转发"); "channels" -> tr("视频号"); else -> tr("文字")
    }
    val link = excerpt.optJSONObject("link")
    val text = excerpt.text("text") ?: link?.text("title") ?: link?.text("summary")
    return listOfNotNull(tr("引用 · {0}", label), text,
        tr("（摘要已截断）").takeIf { excerpt.optBoolean("truncated") }).joinToString("\n")
}

private fun applicationLabel(subtype: Int): String = when (subtype) {
    1 -> tr("应用文本"); 3 -> tr("音乐分享"); 4 -> tr("视频链接"); 17 -> tr("实时位置"); 24 -> tr("笔记"); 33, 36 -> tr("小程序"); 51 -> tr("视频号"); 63 -> tr("视频号直播")
    74 -> tr("群工具"); 87 -> tr("群公告"); 2000 -> tr("转账"); 2001 -> tr("红包 / 群收款"); else -> tr("应用消息")
}

/** Read only actual strings, never JSONObject.toString() or encoded packet contents. */
/** 合并转发记录卡片内最多直接列出的条目数，其余只计数。 */
private const val FORWARD_ITEMS_SHOWN = 5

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
