package dev.agentwechat.litetalk.chat

import android.Manifest
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import dev.agentwechat.litetalk.native.MediaReader
import dev.agentwechat.litetalk.native.MessageFileReader
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream

/**
 * 媒体批量导出 Android I/O 实现：
 * - MediaStore（API 29+ 使用 `IS_PENDING = 1` 写入，完成后清零；失败或取消自动删除未完成条目）
 * - SAF 目录（`OpenDocumentTree` + `DocumentsContract.createDocument`，失败或取消自动删除半成品文档）
 */
internal object BatchMediaExportIo {
    private const val STREAM_BUFFER_BYTES = 64 * 1024

    /** API 26–28 write public Pictures/Movies directly and need WRITE_EXTERNAL_STORAGE. */
    internal fun requiresLegacyStoragePermission(sdkInt: Int = Build.VERSION.SDK_INT): Boolean = sdkInt < 29

    internal fun canWriteMediaStore(sdkInt: Int, legacyPermissionGranted: Boolean): Boolean =
        !requiresLegacyStoragePermission(sdkInt) || legacyPermissionGranted

    internal fun hasLegacyStoragePermission(context: Context, sdkInt: Int = Build.VERSION.SDK_INT): Boolean =
        if (!requiresLegacyStoragePermission(sdkInt)) {
            true
        } else {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.WRITE_EXTERNAL_STORAGE,
            ) == PackageManager.PERMISSION_GRANTED
        }

    /** 从会话消息列表提取可导出的图片 / 视频 / 文件候选项（排除已撤回消息，最新在前）。 */
    fun extractCandidates(messages: List<ChatRow>): Pair<List<BatchExportCandidate>, Map<String, ChatRow>> {
        val candidates = mutableListOf<BatchExportCandidate>()
        val rowById = LinkedHashMap<String, ChatRow>()

        for (row in messages.asReversed()) {
            if (MessageActionRules.isRecalled(row)) continue
            val payload = row.payloadObject()
            val attachedImage = payload.optJSONObject("attachedImage")
            val attachedVideo = payload.optJSONObject("attachedVideo")
            val attachedFile = payload.optJSONObject("attachedFile")

            when {
                attachedImage != null -> {
                    val candidate = BatchExportCandidate(
                        id = row.id,
                        type = BatchExportMediaType.IMAGE,
                        displayName = "litetalk_img_${row.id}.jpg",
                        timestamp = row.timestamp,
                        mimeType = "image/jpeg",
                    )
                    candidates.add(candidate)
                    rowById[row.id] = row
                }
                attachedVideo != null -> {
                    val sec = attachedVideo.optLong("seconds", 0L).takeIf { it > 0L }
                    val candidate = BatchExportCandidate(
                        id = row.id,
                        type = BatchExportMediaType.VIDEO,
                        displayName = "litetalk_video_${row.id}.mp4",
                        timestamp = row.timestamp,
                        durationSeconds = sec,
                        mimeType = "video/mp4",
                    )
                    candidates.add(candidate)
                    rowById[row.id] = row
                }
                attachedFile != null -> {
                    val rawName = attachedFile.optString("name").ifBlank { "attachment_${row.id}" }
                    val byteCount = attachedFile.optLong("byteCount", -1L).takeIf { it > 0L }
                    val candidate = BatchExportCandidate(
                        id = row.id,
                        type = BatchExportMediaType.FILE,
                        displayName = rawName,
                        timestamp = row.timestamp,
                        sizeBytes = byteCount,
                        mimeType = guessMimeForFileName(rawName),
                    )
                    candidates.add(candidate)
                    rowById[row.id] = row
                }
            }
        }
        return candidates to rowById
    }

    /** 将单条媒体保存到系统相册（MediaStore）。 */
    suspend fun exportToMediaStore(
        context: Context,
        candidate: BatchExportCandidate,
        row: ChatRow,
        readMedia: (suspend (ChatRow) -> MediaReader.Result)?,
        safeFileName: String,
        registerCleanup: (suspend () -> Unit) -> Unit,
    ): BatchExportActionResult {
        if (candidate.type == BatchExportMediaType.FILE) {
            return BatchExportActionResult.Skipped(BatchMediaExportCoordinator.MEDIA_STORE_FILE_SKIP_REASON)
        }
        if (readMedia == null) {
            return BatchExportActionResult.Failed("当前会话未连接或暂不支持读取媒体内容")
        }

        return withContext(Dispatchers.IO) {
            currentCoroutineContext().ensureActive()
            val media = try {
                readMedia(row)
            } catch (e: MediaReader.Unsupported) {
                return@withContext BatchExportActionResult.Skipped(e.message ?: "该媒体格式暂不支持导出")
            } catch (e: MediaReader.Rejected) {
                return@withContext BatchExportActionResult.Failed(e.message ?: "媒体读取被拒绝或已过期")
            } catch (e: Exception) {
                return@withContext BatchExportActionResult.Failed(e.message ?: "读取媒体失败")
            }

            media.use { result ->
                currentCoroutineContext().ensureActive()
                when (result) {
                    is MediaReader.Image -> writeImageToMediaStore(
                        context = context,
                        bitmap = result.bitmap,
                        fileName = safeFileName,
                        registerCleanup = registerCleanup,
                    )
                    is MediaReader.Video -> writeVideoToMediaStore(
                        context = context,
                        source = result.file,
                        fileName = safeFileName,
                        registerCleanup = registerCleanup,
                    )
                    is MediaReader.Voice -> BatchExportActionResult.Skipped("语音消息不支持保存到相册")
                }
            }
        }
    }

    /** 将单条图片 / 视频 / 文件导出到用户通过 SAF 选择的目录树（treeUri）。 */
    suspend fun exportToSafDirectory(
        context: Context,
        treeUri: Uri,
        candidate: BatchExportCandidate,
        row: ChatRow,
        readMedia: (suspend (ChatRow) -> MediaReader.Result)?,
        readFile: (suspend (ChatRow) -> MessageFileReader.Result)?,
        safeFileName: String,
        registerCleanup: (suspend () -> Unit) -> Unit,
    ): BatchExportActionResult = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        val resolver = context.contentResolver
        val parentDocUri = runCatching {
            DocumentsContract.buildDocumentUriUsingTree(
                treeUri,
                DocumentsContract.getTreeDocumentId(treeUri),
            )
        }.getOrElse {
            return@withContext BatchExportActionResult.Failed("目标目录权限无效，请重新选择目录")
        }

        when (candidate.type) {
            BatchExportMediaType.IMAGE, BatchExportMediaType.VIDEO -> {
                if (readMedia == null) {
                    return@withContext BatchExportActionResult.Failed("当前会话暂不支持读取图片/视频内容")
                }
                val media = try {
                    readMedia(row)
                } catch (e: MediaReader.Unsupported) {
                    return@withContext BatchExportActionResult.Skipped(e.message ?: "该媒体暂不支持导出")
                } catch (e: Exception) {
                    return@withContext BatchExportActionResult.Failed(e.message ?: "读取媒体失败")
                }
                media.use { result ->
                    currentCoroutineContext().ensureActive()
                    val docUri = DocumentsContract.createDocument(
                        resolver,
                        parentDocUri,
                        candidate.mimeType,
                        safeFileName,
                    ) ?: return@withContext BatchExportActionResult.Failed("无法在所选目录创建文件：$safeFileName")
                    registerCleanup { deleteSafDocumentSafely(resolver, docUri) }

                    when (result) {
                        is MediaReader.Image -> {
                            resolver.openOutputStream(docUri, "w")?.use { out ->
                                currentCoroutineContext().ensureActive()
                                check(result.bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)) {
                                    "图片编码失败"
                                }
                                out.flush()
                            } ?: return@withContext BatchExportActionResult.Failed("无法打开目标文件输出流")
                            currentCoroutineContext().ensureActive()
                            BatchExportActionResult.Succeeded
                        }
                        is MediaReader.Video -> {
                            if (!result.file.isFile) {
                                return@withContext BatchExportActionResult.Failed("视频临时文件不存在")
                            }
                            resolver.openOutputStream(docUri, "w")?.use { out ->
                                result.file.inputStream().use { input ->
                                    copyStreamCancellable(input, out)
                                }
                                out.flush()
                            } ?: return@withContext BatchExportActionResult.Failed("无法打开目标视频输出流")
                            currentCoroutineContext().ensureActive()
                            BatchExportActionResult.Succeeded
                        }
                        is MediaReader.Voice -> BatchExportActionResult.Skipped("暂不支持导出语音附件")
                    }
                }
            }
            BatchExportMediaType.FILE -> {
                if (readFile == null) {
                    return@withContext BatchExportActionResult.Skipped("当前入口未启用文件批量下载，请点击单条文件单独下载保存")
                }
                val fileRes = try {
                    readFile(row)
                } catch (e: MessageFileReader.Rejected) {
                    return@withContext BatchExportActionResult.Failed(e.message ?: "文件暂不可用或已过期")
                } catch (e: Exception) {
                    return@withContext BatchExportActionResult.Failed(e.message ?: "文件下载校验失败")
                }
                fileRes.use { verified ->
                    currentCoroutineContext().ensureActive()
                    val docUri = DocumentsContract.createDocument(
                        resolver,
                        parentDocUri,
                        candidate.mimeType,
                        safeFileName,
                    ) ?: return@withContext BatchExportActionResult.Failed("无法在所选目录创建文件：$safeFileName")
                    registerCleanup { deleteSafDocumentSafely(resolver, docUri) }

                    resolver.openOutputStream(docUri, "w")?.use { out ->
                        verified.file.inputStream().use { input ->
                            copyStreamCancellable(input, out)
                        }
                        out.flush()
                    } ?: return@withContext BatchExportActionResult.Failed("无法打开目标文件输出流")
                    currentCoroutineContext().ensureActive()
                    BatchExportActionResult.Succeeded
                }
            }
        }
    }

    internal suspend fun writeImageToMediaStore(
        context: Context,
        bitmap: Bitmap,
        fileName: String,
        registerCleanup: (suspend () -> Unit) -> Unit,
    ): BatchExportActionResult {
        val resolver = context.contentResolver
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/LiteTalk")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: return BatchExportActionResult.Failed("无法创建相册图片条目")
            registerCleanup { runCatching { resolver.delete(uri, null, null) } }

            resolver.openOutputStream(uri)?.use { out ->
                currentCoroutineContext().ensureActive()
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)) { "图片写入失败" }
                out.flush()
            } ?: return BatchExportActionResult.Failed("无法打开相册输出流")

            currentCoroutineContext().ensureActive()
            val publish = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
            val updated = resolver.update(uri, publish, null, null)
            if (updated <= 0) {
                return BatchExportActionResult.Failed("相册图片条目发布失败（IS_PENDING 未清除，已清理未完成条目）")
            }
            return BatchExportActionResult.Succeeded
        } else {
            if (!hasLegacyStoragePermission(context)) {
                return BatchExportActionResult.Failed(
                    "Android 8/9 保存到相册需要存储权限（WRITE_EXTERNAL_STORAGE）；请在系统设置授权，或改用「导出到目录（SAF）」。",
                )
            }
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                "LiteTalk",
            ).apply { mkdirs() }
            val tempFile = File(dir, "$fileName.part")
            val finalFile = File(dir, fileName)
            registerCleanup { runCatching { tempFile.delete() } }
            FileOutputStream(tempFile).use { out ->
                currentCoroutineContext().ensureActive()
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)) { "图片写入失败" }
                out.flush()
            }
            currentCoroutineContext().ensureActive()
            if (finalFile.exists()) finalFile.delete()
            check(tempFile.renameTo(finalFile)) { "保存图片重命名失败" }
            MediaScannerConnection.scanFile(context, arrayOf(finalFile.absolutePath), arrayOf("image/jpeg"), null)
            return BatchExportActionResult.Succeeded
        }
    }

    internal suspend fun writeVideoToMediaStore(
        context: Context,
        source: File,
        fileName: String,
        registerCleanup: (suspend () -> Unit) -> Unit,
    ): BatchExportActionResult {
        if (!source.isFile) return BatchExportActionResult.Failed("视频文件不存在")
        val resolver = context.contentResolver
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/LiteTalk")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: return BatchExportActionResult.Failed("无法创建相册视频条目")
            registerCleanup { runCatching { resolver.delete(uri, null, null) } }

            resolver.openOutputStream(uri)?.use { out ->
                source.inputStream().use { input ->
                    copyStreamCancellable(input, out)
                }
                out.flush()
            } ?: return BatchExportActionResult.Failed("无法打开相册视频输出流")

            currentCoroutineContext().ensureActive()
            val publish = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
            val updated = resolver.update(uri, publish, null, null)
            if (updated <= 0) {
                return BatchExportActionResult.Failed("相册视频条目发布失败（IS_PENDING 未清除，已清理未完成条目）")
            }
            return BatchExportActionResult.Succeeded
        } else {
            if (!hasLegacyStoragePermission(context)) {
                return BatchExportActionResult.Failed(
                    "Android 8/9 保存到相册需要存储权限（WRITE_EXTERNAL_STORAGE）；请在系统设置授权，或改用「导出到目录（SAF）」。",
                )
            }
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
                "LiteTalk",
            ).apply { mkdirs() }
            val tempFile = File(dir, "$fileName.part")
            val finalFile = File(dir, fileName)
            registerCleanup { runCatching { tempFile.delete() } }
            FileOutputStream(tempFile).use { out ->
                source.inputStream().use { input ->
                    copyStreamCancellable(input, out)
                }
                out.flush()
            }
            currentCoroutineContext().ensureActive()
            if (finalFile.exists()) finalFile.delete()
            check(tempFile.renameTo(finalFile)) { "保存视频重命名失败" }
            MediaScannerConnection.scanFile(context, arrayOf(finalFile.absolutePath), arrayOf("video/mp4"), null)
            return BatchExportActionResult.Succeeded
        }
    }

    private suspend fun copyStreamCancellable(input: InputStream, output: OutputStream) {
        val buf = ByteArray(STREAM_BUFFER_BYTES)
        while (true) {
            currentCoroutineContext().ensureActive()
            val n = input.read(buf)
            if (n < 0) break
            output.write(buf, 0, n)
        }
    }

    private fun deleteSafDocumentSafely(resolver: ContentResolver, uri: Uri) {
        // Propagate provider refusal so the coordinator can record a cleanup failure
        // in the summary instead of silently leaving a half-written document behind.
        DocumentsContract.deleteDocument(resolver, uri)
    }

    private fun guessMimeForFileName(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        return when (ext) {
            "pdf" -> "application/pdf"
            "txt", "log", "md" -> "text/plain"
            "json" -> "application/json"
            "csv" -> "text/csv"
            "zip" -> "application/zip"
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "mp4" -> "video/mp4"
            "mp3" -> "audio/mpeg"
            "doc" -> "application/msword"
            "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
            "xls" -> "application/vnd.ms-excel"
            "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
            "ppt" -> "application/vnd.ms-powerpoint"
            "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
            else -> "application/octet-stream"
        }
    }
}
