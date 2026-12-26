package dev.agentwechat.litetalk.translate

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.provider.OpenableColumns
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.resume

/** 端侧图片文字识别抽象接口（与 UI / 翻译流程解耦）。 */
internal interface ImageOcrEngine {
    suspend fun recognize(bitmap: Bitmap): OcrRecognitionResult
}

/** 解码并完成降采样 + EXIF 方向校正后的图片载荷。 */
internal data class DecodedOcrImage(
    val bitmap: Bitmap,
    val originalWidth: Int,
    val originalHeight: Int,
    val inSampleSize: Int,
    val displayName: String,
    val byteSize: Long?,
)

internal sealed interface OcrBitmapLoadResult {
    data class Loaded(val image: DecodedOcrImage) : OcrBitmapLoadResult
    data class Failed(val message: String) : OcrBitmapLoadResult
}

/**
 * 安全的图片解码器：
 * 1. 查询文件名与大小，拦截空文件 / 超大文件；
 * 2. 读取 EXIF 方向；
 * 3. `inJustDecodeBounds = true` 读取原始宽高并按 [OcrImageDownsampling] 计算 `inSampleSize`；
 * 4. 降采样解码并应用 EXIF 旋转/翻转，及时回收中间位图防止 OOM。
 */
internal object OcrBitmapLoader {
    suspend fun load(resolver: ContentResolver, uri: Uri?): OcrBitmapLoadResult = withContext(Dispatchers.IO) {
        if (uri == null) {
            return@withContext OcrBitmapLoadResult.Failed("未选择有效图片。")
        }
        runCatching {
            val (displayName, byteSize) = queryDisplayMeta(resolver, uri)
            if (byteSize != null && byteSize <= 0L) {
                return@withContext OcrBitmapLoadResult.Failed("所选图片文件为空，请重新选择。")
            }
            if (byteSize != null && byteSize > OcrImageDownsampling.MAX_INPUT_BYTES) {
                return@withContext OcrBitmapLoadResult.Failed("图片文件过大（超过 32 MB），请压缩后再识别。")
            }

            val exifOrientation = runCatching {
                resolver.openInputStream(uri)?.use { stream ->
                    ExifInterface(stream).getAttributeInt(
                        ExifInterface.TAG_ORIENTATION,
                        ExifInterface.ORIENTATION_NORMAL,
                    )
                } ?: ExifInterface.ORIENTATION_NORMAL
            }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            val openedBounds = resolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, bounds)
                true
            } ?: false
            if (!openedBounds) {
                return@withContext OcrBitmapLoadResult.Failed("无法读取所选图片，请确认文件权限后重试。")
            }

            when (val check = OcrImageDownsampling.validateImageMetadata(byteSize, bounds.outWidth, bounds.outHeight)) {
                is OcrImageValidation.Invalid -> return@withContext OcrBitmapLoadResult.Failed(check.message)
                is OcrImageValidation.Valid -> {
                    val decodeOpts = BitmapFactory.Options().apply {
                        inSampleSize = check.inSampleSize
                        inPreferredConfig = Bitmap.Config.ARGB_8888
                    }
                    val rawBitmap = resolver.openInputStream(uri)?.use { stream ->
                        BitmapFactory.decodeStream(stream, null, decodeOpts)
                    } ?: return@withContext OcrBitmapLoadResult.Failed("图片解码失败（可能已损坏或格式不受支持）。")

                    val finalBitmap = applyExifTransform(rawBitmap, exifOrientation)
                    OcrBitmapLoadResult.Loaded(
                        DecodedOcrImage(
                            bitmap = finalBitmap,
                            originalWidth = check.width,
                            originalHeight = check.height,
                            inSampleSize = check.inSampleSize,
                            displayName = displayName,
                            byteSize = byteSize,
                        ),
                    )
                }
            }
        }.getOrElse { err ->
            if (err is CancellationException) throw err
            OcrBitmapLoadResult.Failed(err.message?.takeIf { it.isNotBlank() } ?: "读取图片失败，请重试。")
        }
    }

    private fun queryDisplayMeta(resolver: ContentResolver, uri: Uri): Pair<String, Long?> {
        var name = "已选图片"
        var size: Long? = null
        runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIdx >= 0) {
                        cursor.getString(nameIdx)?.takeIf { it.isNotBlank() }?.let { name = it }
                    }
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        size = cursor.getLong(sizeIdx)
                    }
                }
            }
        }
        return name to size
    }

    internal fun applyExifTransform(source: Bitmap, exifOrientation: Int): Bitmap {
        val transform = OcrImageDownsampling.exifOrientationToTransform(exifOrientation)
        if (transform.isIdentity) return source
        val matrix = Matrix().apply {
            // 先旋转后水平镜像（S·R），匹配 EXIF 5 transpose / 7 transverse 标准定义。
            if (transform.rotationDegrees != 0) {
                postRotate(transform.rotationDegrees.toFloat())
            }
            if (transform.flipHorizontal) {
                postScale(-1f, 1f)
            }
        }
        return try {
            val rotated = Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
            if (rotated !== source) source.recycle()
            rotated
        } catch (_: OutOfMemoryError) {
            runCatching { if (!source.isRecycled) source.recycle() }
            throw IllegalStateException("图片方向矫正失败（内存不足），请压缩图片后重试。")
        }
    }
}

/**
 * 基于 Google ML Kit Bundled Chinese Text Recognition (`com.google.mlkit:text-recognition-chinese:16.0.1`)
 * 的纯端侧离线 OCR 实现：不上传原图、支持中英混排、带超时与取消保护；若运行时缺失原生依赖则如实返回 [OcrRecognitionResult.Unavailable]。
 */
internal class MlKitChineseImageOcrEngine(
    private val timeoutMs: Long = 15_000L,
) : ImageOcrEngine {

    override suspend fun recognize(bitmap: Bitmap): OcrRecognitionResult {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) {
            return OcrRecognitionResult.Failed("图片数据无效，无法进行文字识别。")
        }
        return withContext(Dispatchers.Default) {
            val recognizer = try {
                TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
            } catch (e: LinkageError) {
                return@withContext OcrRecognitionResult.Unavailable(
                    "当前安装包缺少端侧中文 OCR 运行时组件（${e.javaClass.simpleName}），无法离线识别。",
                )
            } catch (e: Exception) {
                return@withContext OcrRecognitionResult.Unavailable(
                    "端侧中文 OCR 引擎初始化失败：${e.message ?: "运行时不可用"}",
                )
            }

            val closed = java.util.concurrent.atomic.AtomicBoolean(false)
            fun closeRecognizerOnce() {
                if (closed.compareAndSet(false, true)) {
                    runCatching { recognizer.close() }
                }
            }

            try {
                withTimeout(timeoutMs) {
                    suspendCancellableCoroutine { cont ->
                        val input = InputImage.fromBitmap(bitmap, 0)
                        // Closing the recognizer cancels/aborts the in-flight ML Kit
                        // task when the coroutine times out or is cancelled.
                        cont.invokeOnCancellation { closeRecognizerOnce() }
                        recognizer.process(input)
                            .addOnSuccessListener { visionText ->
                                if (!cont.isActive) return@addOnSuccessListener
                                val lines = visionText.textBlocks
                                    .flatMap { it.lines }
                                    .map { it.text.trim() }
                                    .filter { it.isNotEmpty() }
                                val joined = if (lines.isNotEmpty()) {
                                    lines.joinToString("\n")
                                } else {
                                    visionText.text.trim()
                                }
                                if (joined.isBlank()) {
                                    cont.resume(OcrRecognitionResult.Empty)
                                } else {
                                    cont.resume(
                                        OcrRecognitionResult.Recognized(
                                            text = joined,
                                            lineCount = lines.size.coerceAtLeast(1),
                                            engineName = ENGINE_NAME,
                                        ),
                                    )
                                }
                            }
                            .addOnFailureListener { err ->
                                if (!cont.isActive) return@addOnFailureListener
                                val msg = err.message?.takeIf { it.isNotBlank() } ?: "文字识别失败，请稍后重试。"
                                if (msg.contains("model", ignoreCase = true) ||
                                    msg.contains("unavailable", ignoreCase = true) ||
                                    msg.contains("not found", ignoreCase = true)
                                ) {
                                    cont.resume(OcrRecognitionResult.Unavailable("端侧 OCR 模型不可用：$msg"))
                                } else {
                                    cont.resume(OcrRecognitionResult.Failed("文字识别失败：$msg"))
                                }
                            }
                            .addOnCanceledListener {
                                if (cont.isActive) {
                                    cont.resume(OcrRecognitionResult.Failed("已取消文字识别。"))
                                }
                            }
                    }
                }
            } catch (_: TimeoutCancellationException) {
                OcrRecognitionResult.Failed("图片文字识别超时，请重试或选择更清晰的图片。")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: LinkageError) {
                OcrRecognitionResult.Unavailable("端侧 OCR 原生库加载失败（${e.javaClass.simpleName}）。")
            } catch (e: Exception) {
                OcrRecognitionResult.Failed(e.message?.takeIf { it.isNotBlank() } ?: "图片文字识别失败，请重试。")
            } finally {
                closeRecognizerOnce()
            }
        }
    }

    companion object {
        const val ENGINE_NAME = "ML Kit 端侧中文 OCR（本机离线）"
    }
}
