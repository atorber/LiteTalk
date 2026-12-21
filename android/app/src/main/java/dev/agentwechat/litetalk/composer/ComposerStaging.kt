package dev.agentwechat.litetalk.composer

import android.content.ContentResolver
import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import dev.agentwechat.litetalk.chat.MediaSendRequests
import dev.agentwechat.litetalk.i18n.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

internal sealed interface StageResult {
    data class Staged(val attachment: DraftAttachment) : StageResult
    data class Failed(val message: String) : StageResult
}

/**
 * 选中的/粘贴的 URI 先复制进应用私有目录（filesDir/composer-drafts/<account>-<thread>/<attachmentId>/<name>），
 * 这样临时授权过期或进程重启后草稿仍然可读。发送前的压缩/编码仍由现有 ChatOutgoingMedia 完成，不在这里重做。
 */
internal object ComposerStaging {
    private const val ROOT_DIR = "composer-drafts"
    private const val IMAGE_COPY_LIMIT = 64L * 1024 * 1024
    private const val OTHER_COPY_LIMIT = 16L * 1024 * 1024
    private const val COPY_BUFFER = 64 * 1024

    internal fun stagingRoot(context: Context, account: String, threadId: String): File =
        File(File(context.applicationContext.filesDir, ROOT_DIR), sha256Hex(account).take(16) + "-" + sha256Hex(threadId).take(16))

    internal fun attachmentDirectory(context: Context, account: String, threadId: String, id: String): File =
        File(stagingRoot(context, account, threadId), id)

    suspend fun stageUri(
        context: Context,
        account: String,
        threadId: String,
        uri: Uri,
        mimeHint: String? = null,
    ): StageResult = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val resolver = appContext.contentResolver
        val detectedMime = try { resolver.getType(uri) } catch (error: Exception) { null }
        val mime = mimeHint?.takeIf { it.isNotBlank() } ?: detectedMime.orEmpty()
        val rawName = resolveDisplayName(resolver, uri) ?: kindFallbackName(attachmentKindFor(mime, null))
        val displayName = rawName.trim().ifBlank { kindFallbackName(attachmentKindFor(mime, null)) }
        val kind = attachmentKindFor(mime, displayName)
        val limit = if (kind == AttachmentKind.Image) IMAGE_COPY_LIMIT else OTHER_COPY_LIMIT

        val declaredSize = resolveDeclaredSize(resolver, uri)
        if (declaredSize != null && declaredSize > limit) return@withContext StageResult.Failed(limitMessage(kind))

        val id = UUID.randomUUID().toString()
        val directory = attachmentDirectory(appContext, account, threadId, id)
        if (!directory.mkdirs()) return@withContext StageResult.Failed(tr("无法读取所选文件。"))
        val target = File(directory, safeFileName(displayName))
        try {
            val input = resolver.openInputStream(uri) ?: run {
                directory.deleteRecursively()
                return@withContext StageResult.Failed(tr("无法读取所选文件。"))
            }
            var total = 0L
            input.use { stream ->
                FileOutputStream(target).use { out ->
                    val buffer = ByteArray(COPY_BUFFER)
                    while (true) {
                        val read = stream.read(buffer)
                        if (read < 0) break
                        total += read
                        if (total > limit) {
                            directory.deleteRecursively()
                            return@withContext StageResult.Failed(limitMessage(kind))
                        }
                        out.write(buffer, 0, read)
                    }
                }
            }
            if (total <= 0L) {
                directory.deleteRecursively()
                return@withContext StageResult.Failed(tr("无法读取所选文件。"))
            }
        } catch (error: Exception) {
            directory.deleteRecursively()
            return@withContext StageResult.Failed(tr("无法读取所选文件。"))
        }

        var duration: Int? = null
        if (kind == AttachmentKind.Video) {
            val seconds = probeVideoSeconds(target)
            if (seconds == null) {
                directory.deleteRecursively()
                return@withContext StageResult.Failed(tr("无法读取视频时长。"))
            }
            if (seconds > MediaSendRequests.MAX_VIDEO_SECONDS) {
                directory.deleteRecursively()
                return@withContext StageResult.Failed(tr("视频最长 {0} 秒，请剪辑后再发送。", MediaSendRequests.MAX_VIDEO_SECONDS))
            }
            duration = seconds
        }

        StageResult.Staged(
            DraftAttachment(
                id = id,
                kind = kind,
                uri = Uri.fromFile(target).toString(),
                displayName = displayName,
                size = target.length(),
                mime = mime.ifBlank { "application/octet-stream" },
                durationSeconds = duration,
            ),
        )
    }

    /** 删掉不属于当前草稿（含待撤销删除）的暂存目录。 */
    internal fun prune(context: Context, account: String, threadId: String, draft: ComposerDraft) {
        val keep = HashSet<String>(draft.items.size + 1)
        draft.items.forEach { keep += it.id }
        draft.undo?.let { keep += it.attachment.id }
        pruneIds(context, account, threadId, keep)
    }

    internal fun pruneIds(context: Context, account: String, threadId: String, keepIds: Set<String>) {
        val root = stagingRoot(context, account, threadId)
        val children = root.listFiles() ?: return
        for (child in children) {
            if (child.name !in keepIds) runCatching { child.deleteRecursively() }
        }
    }

    /** 单个暂存附件放弃加入草稿（如超过数量上限）时，删掉它刚复制进来的目录。 */
    internal fun discard(context: Context, account: String, threadId: String, id: String) {
        runCatching { attachmentDirectory(context.applicationContext, account, threadId, id).deleteRecursively() }
    }

    internal fun clear(context: Context, account: String, threadId: String) {
        runCatching { stagingRoot(context, account, threadId).deleteRecursively() }
    }

    /** 只认 composer-drafts 的暂存文件：进程重启后 content:// 的临时授权可能已失效。 */
    internal fun isStagedFilePresent(attachment: DraftAttachment): Boolean {
        val value = Uri.parse(attachment.uri)
        if (value.scheme != "file") return false
        val path = value.path ?: return false
        return File(path).isFile
    }

    /** 加载并清理：丢弃已不存在的暂存文件，顺手清理孤儿目录。 */
    internal fun loadDraft(context: Context, storage: ComposerDraftStorage, account: String, threadId: String): ComposerDraft {
        val loaded = storage.load(account, threadId)
        val usable = loaded.items.filter { isStagedFilePresent(it) }
        val base = if (usable.size != loaded.items.size) {
            val repaired = loaded.copy(items = usable, undo = null)
            if (usable.isEmpty()) storage.remove(account, threadId) else storage.save(account, threadId, repaired)
            repaired
        } else {
            loaded
        }
        prune(context, account, threadId, base)
        return base.copy(undo = null)
    }

    private fun kindFallbackName(kind: AttachmentKind): String = attachmentKindLabel(kind)

    private fun limitMessage(kind: AttachmentKind): String = when (kind) {
        AttachmentKind.Image -> tr("图片过大，无法加入草稿。")
        AttachmentKind.Video -> tr("视频超过 16 MiB 上限。")
        AttachmentKind.File -> tr("文件超过 16 MiB 上限。")
    }

    private fun safeFileName(name: String): String {
        val cleaned = name.trim()
            .replace('/', '_')
            .replace('\\', '_')
            .replace(':', '_')
            .filter { !it.isISOControl() }
        if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") return "attachment"
        return if (cleaned.toByteArray(Charsets.UTF_8).size > 200) cleaned.take(80).ifBlank { "attachment" } else cleaned
    }

    private fun resolveDisplayName(resolver: ContentResolver, uri: Uri): String? {
        try {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (index >= 0) {
                        val value = cursor.getString(index)
                        if (!value.isNullOrBlank()) return value
                    }
                }
            }
        } catch (error: Exception) {
            // 回退到 URI 末段。
        }
        return uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
    }

    private fun resolveDeclaredSize(resolver: ContentResolver, uri: Uri): Long? {
        try {
            resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val index = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (index >= 0 && !cursor.isNull(index)) return cursor.getLong(index)
                }
            }
        } catch (error: Exception) {
            // 没声明大小就靠复制时的上限判断。
        }
        return null
    }

    /** 与 ChatOutgoingMedia.prepareVideo 相同的取整方式：向上取整到秒。 */
    private fun probeVideoSeconds(file: File): Int? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
            if (durationMs == null || durationMs <= 0L) null else ((durationMs + 999L) / 1000L).toInt()
        } catch (error: Exception) {
            null
        } finally {
            try { retriever.release() } catch (ignored: Exception) { }
        }
    }
}