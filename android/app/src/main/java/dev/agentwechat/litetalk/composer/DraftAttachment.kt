package dev.agentwechat.litetalk.composer

import dev.agentwechat.litetalk.i18n.tr
import java.util.Locale
import java.util.UUID

/** S19 草稿里的附件种类（与 iOS ConversationAttachmentDraft 的图片/文件/视频对齐）。 */
internal enum class AttachmentKind(val wire: String) {
    Image("image"),
    File("file"),
    Video("video");

    companion object {
        fun fromWire(value: String?): AttachmentKind? = entries.firstOrNull { it.wire == value }
    }
}

/**
 * 一条已经复制进应用私有目录的草稿附件。
 *
 * [uri] 始终指向 composer-drafts 暂存文件（file://）；[displayName] 是给用户看的原始名字，
 * [size] 是暂存文件字节数。[durationSeconds] 仅视频使用（秒，向上取整，暂存时探测）。
 */
internal data class DraftAttachment(
    val id: String,
    val kind: AttachmentKind,
    val uri: String,
    val displayName: String,
    val size: Long,
    val mime: String,
    val durationSeconds: Int? = null,
)

internal fun newDraftAttachmentId(): String = UUID.randomUUID().toString()

private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "gif", "webp", "heic", "heif", "bmp", "avif")
private val VIDEO_EXTENSIONS = setOf("mp4", "m4v", "mov", "webm", "mkv", "3gp", "avi")

/** 用 MIME 判种类；MIME 缺失或为通用二进制时再按文件名后缀推断。 */
internal fun attachmentKindFor(mime: String?, displayName: String? = null): AttachmentKind {
    val clean = mime?.substringBefore(';')?.trim()?.lowercase(Locale.US).orEmpty()
    when {
        clean.startsWith("image/") -> return AttachmentKind.Image
        clean.startsWith("video/") -> return AttachmentKind.Video
    }
    if (clean.isEmpty() || clean == "*/*" || clean == "application/octet-stream") {
        val ext = displayName?.substringAfterLast('.', "")?.lowercase(Locale.US).orEmpty()
        if (ext in IMAGE_EXTENSIONS) return AttachmentKind.Image
        if (ext in VIDEO_EXTENSIONS) return AttachmentKind.Video
    }
    return AttachmentKind.File
}

/** 与 iOS 的图片/视频/文件标签一致；也用作未知名时的兜底显示名。 */
internal fun attachmentKindLabel(kind: AttachmentKind): String = when (kind) {
    AttachmentKind.Image -> tr("图片")
    AttachmentKind.Video -> tr("视频")
    AttachmentKind.File -> tr("文件")
}

internal fun attachmentSizeLabel(size: Long): String {
    if (size < 0) return ""
    if (size < 1024) return "$size B"
    val kb = size / 1024.0
    if (kb < 1024) return String.format(Locale.US, "%.1f KB", kb)
    val mb = kb / 1024.0
    if (mb < 1024) return String.format(Locale.US, "%.1f MB", mb)
    return String.format(Locale.US, "%.1f GB", mb / 1024.0)
}

internal fun attachmentDurationLabel(seconds: Int): String {
    val clamped = seconds.coerceAtLeast(0)
    return String.format(Locale.US, "%d:%02d", clamped / 60, clamped % 60)
}

/** 弹窗/条目的单行副标题：类型 · 大小（· 时长）。 */
internal fun attachmentSummary(attachment: DraftAttachment): String {
    val parts = ArrayList<String>(3)
    parts += attachmentKindLabel(attachment.kind)
    if (attachment.size > 0) parts += attachmentSizeLabel(attachment.size)
    attachment.durationSeconds?.let { parts += attachmentDurationLabel(it) }
    return parts.joinToString(" · ")
}