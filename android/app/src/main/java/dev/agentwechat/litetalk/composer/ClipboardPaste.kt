package dev.agentwechat.litetalk.composer

import android.content.ClipboardManager
import android.content.Context
import java.util.Locale

/**
 * ClipData 的纯数据快照：不依赖 android.*，解析逻辑可以在宿主 JVM 单测里跑。
 * 每个条目对应 ClipData 的一个 item；[mime] 是该 item 的描述 MIME（可能为空）。
 */
internal data class ClipItem(
    val mime: String? = null,
    val text: String? = null,
    val uri: String? = null,
)

internal data class ClipSnapshot(val items: List<ClipItem> = emptyList())

internal data class ClipboardAttachment(val uri: String, val mime: String? = null)

internal data class ClipboardParseResult(
    val text: String? = null,
    val attachments: List<ClipboardAttachment> = emptyList(),
) {
    val isEmpty: Boolean get() = text == null && attachments.isEmpty()
}

/**
 * 把剪贴板快照拆成「文字」和「可加入草稿的附件 URI」。规则：
 * - content:// / file:// / android.resource:// 的 URI，且 MIME 不以 text/ 开头 → 附件；
 * - text/uri-list 或纯文字里「每一行都是受支持的 URI」→ 附件列表；
 * - 其它文字 → 文字草稿（保留原始空白，不裁剪）；
 * - 同一 URI 只保留第一次出现；不支持的 http(s) 链接按文字处理。
 */
internal object ClipboardPaste {
    private val supportedSchemes = listOf("content://", "file://", "android.resource://")

    fun isSupportedUri(raw: String): Boolean {
        val value = raw.trim()
        return supportedSchemes.any { value.startsWith(it, ignoreCase = true) }
    }

    fun parse(snapshot: ClipSnapshot): ClipboardParseResult {
        val attachments = LinkedHashMap<String, ClipboardAttachment>()
        var text: String? = null

        for (item in snapshot.items) {
            val mime = item.mime?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT).orEmpty()
            val uri = item.uri?.trim().orEmpty()
            val itemText = item.text?.takeIf { it.isNotBlank() }

            if (uri.isNotEmpty() && isSupportedUri(uri) && !mime.startsWith("text/")) {
                val mimeHint = mime.takeIf { it.isNotEmpty() && it != "*/*" && it != "text/uri-list" }
                attachments.putIfAbsent(uri, ClipboardAttachment(uri, mimeHint))
                continue
            }

            if (itemText == null) continue

            if (mime == "text/uri-list") {
                val lines = itemText.lineSequence()
                    .map { it.trim() }
                    .filter { it.isNotEmpty() && !it.startsWith("#") }
                    .toList()
                if (lines.isNotEmpty() && lines.all(::isSupportedUri)) {
                    lines.forEach { attachments.putIfAbsent(it, ClipboardAttachment(it, null)) }
                } else if (text == null) {
                    text = itemText
                }
                continue
            }

            if (mime == "text/plain" || mime.isEmpty() || mime == "text/*" || mime == "text/html") {
                val lines = itemText.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
                if (lines.isNotEmpty() && lines.all(::isSupportedUri)) {
                    lines.forEach { attachments.putIfAbsent(it, ClipboardAttachment(it, null)) }
                } else if (text == null) {
                    text = itemText
                }
                continue
            }

            // 非文本 MIME 但只有文字（或无法识别/不受支持的 URI）→ 当文字草稿处理。
            if (text == null) text = itemText
        }

        return ClipboardParseResult(text = text, attachments = attachments.values.toList())
    }
}

/** 读取系统剪贴板为纯数据快照；无权限/空剪贴板/读取出错时返回 null。 */
internal fun readClipSnapshot(context: Context): ClipSnapshot? {
    val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return null
    val clip = try { manager.primaryClip } catch (error: Exception) { null } ?: return null
    if (clip.itemCount == 0) return null
    val description = clip.description
    val items = ArrayList<ClipItem>(clip.itemCount)
    for (index in 0 until clip.itemCount) {
        val item = clip.getItemAt(index)
        val uri = item.uri?.toString()
        val plain = item.text?.toString()
        val text = plain?.takeIf { it.isNotBlank() } ?: item.htmlText
        val mime: String? = try {
            val count = description.mimeTypeCount
            if (count == 0) null else description.getMimeType(if (index < count) index else 0)
        } catch (error: Exception) {
            null
        }
        items += ClipItem(mime = mime, text = text, uri = uri)
    }
    return ClipSnapshot(items)
}

/** UI 入口：读剪贴板并解析；读不到时返回空结果。 */
internal fun parseClipboard(context: Context): ClipboardParseResult {
    val snapshot = readClipSnapshot(context) ?: return ClipboardParseResult()
    return ClipboardPaste.parse(snapshot)
}