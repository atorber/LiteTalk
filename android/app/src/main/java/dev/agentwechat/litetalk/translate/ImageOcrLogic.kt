package dev.agentwechat.litetalk.translate

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/*
 * 端侧图片 OCR 与「识别 -> 一键翻译」状态机及图像降采样数学（纯 Kotlin，零 android.* 依赖，
 * 便于宿主 JVM 单测覆盖所有边界与状态流转）。
 */

/** EXIF 方向对应的几何变换（角度与水平镜像）。 */
internal data class ImageRotationTransform(
    val rotationDegrees: Int,
    val flipHorizontal: Boolean = false,
) {
    val isIdentity: Boolean get() = rotationDegrees == 0 && !flipHorizontal

    /**
     * 标准 EXIF 矫正顺序：先按顺时针旋转（90/180/270），再水平镜像。
     * Android Matrix 的 `postRotate` 后接 `postScale(-1, 1)` 恰好合成 S·R，
     * 若反过来（先 scale 再 rotate）会把 EXIF 5（transpose）与 7（transverse）互换。
     */
    fun transformVector(x: Float, y: Float): Pair<Float, Float> {
        val (rx, ry) = when (((rotationDegrees % 360) + 360) % 360) {
            90 -> -y to x
            180 -> -x to -y
            270 -> y to -x
            else -> x to y
        }
        val fx = if (flipHorizontal) -rx else rx
        val fy = ry
        // Normalize -0.0f to 0.0f so callers/tests can compare vectors structurally.
        return (if (fx == 0f) 0f else fx) to (if (fy == 0f) 0f else fy)
    }
}

/** 图片输入校验与降采样结果。 */
internal sealed interface OcrImageValidation {
    data class Valid(
        val width: Int,
        val height: Int,
        val inSampleSize: Int,
    ) : OcrImageValidation

    data class Invalid(val message: String) : OcrImageValidation
}

/** 端侧 OCR 图像元数据校验与安全降采样工具（防大图 OOM + EXIF 旋转）。 */
internal object OcrImageDownsampling {
    const val DEFAULT_MAX_EDGE_PX = 2048
    const val DEFAULT_MAX_PIXELS = 4_000_000L
    const val MAX_INPUT_BYTES = 32L * 1024L * 1024L

    // 标准 EXIF Orientation 常量（与 android.media.ExifInterface 一致，纯数字常量避免依赖 android.*）
    const val EXIF_ORIENTATION_NORMAL = 1
    const val EXIF_ORIENTATION_FLIP_HORIZONTAL = 2
    const val EXIF_ORIENTATION_ROTATE_180 = 3
    const val EXIF_ORIENTATION_FLIP_VERTICAL = 4
    const val EXIF_ORIENTATION_TRANSPOSE = 5
    const val EXIF_ORIENTATION_ROTATE_90 = 6
    const val EXIF_ORIENTATION_TRANSVERSE = 7
    const val EXIF_ORIENTATION_ROTATE_270 = 8

    /**
     * 计算 2 的幂次 `inSampleSize`，使解码后的图片同时满足：
     * - 最长边 ≤ [maxEdgePx]
     * - 总像素数 ≤ [maxPixels]
     */
    fun computeInSampleSize(
        srcWidth: Int,
        srcHeight: Int,
        maxEdgePx: Int = DEFAULT_MAX_EDGE_PX,
        maxPixels: Long = DEFAULT_MAX_PIXELS,
    ): Int {
        if (srcWidth <= 0 || srcHeight <= 0) return 1
        require(maxEdgePx > 0) { "maxEdgePx must be positive" }
        require(maxPixels > 0L) { "maxPixels must be positive" }
        var sample = 1
        while (true) {
            val w = (srcWidth / sample).coerceAtLeast(1)
            val h = (srcHeight / sample).coerceAtLeast(1)
            val pixels = w.toLong() * h.toLong()
            if (w <= maxEdgePx && h <= maxEdgePx && pixels <= maxPixels) {
                return sample
            }
            if (sample >= 64) return sample
            sample *= 2
        }
    }

    /** 将 EXIF Orientation (1..8) 转为旋转角度与水平镜像参数。 */
    fun exifOrientationToTransform(exifOrientation: Int): ImageRotationTransform = when (exifOrientation) {
        EXIF_ORIENTATION_FLIP_HORIZONTAL -> ImageRotationTransform(0, flipHorizontal = true)
        EXIF_ORIENTATION_ROTATE_180 -> ImageRotationTransform(180, flipHorizontal = false)
        EXIF_ORIENTATION_FLIP_VERTICAL -> ImageRotationTransform(180, flipHorizontal = true)
        EXIF_ORIENTATION_TRANSPOSE -> ImageRotationTransform(90, flipHorizontal = true)
        EXIF_ORIENTATION_ROTATE_90 -> ImageRotationTransform(90, flipHorizontal = false)
        EXIF_ORIENTATION_TRANSVERSE -> ImageRotationTransform(270, flipHorizontal = true)
        EXIF_ORIENTATION_ROTATE_270 -> ImageRotationTransform(270, flipHorizontal = false)
        else -> ImageRotationTransform(0, flipHorizontal = false)
    }

    /** 校验输入图片大小与解码边界（处理空文件、损坏图片与超大文件）。 */
    fun validateImageMetadata(
        byteSize: Long?,
        width: Int,
        height: Int,
        maxEdgePx: Int = DEFAULT_MAX_EDGE_PX,
        maxPixels: Long = DEFAULT_MAX_PIXELS,
    ): OcrImageValidation {
        if (byteSize != null && byteSize <= 0L) {
            return OcrImageValidation.Invalid("所选图片文件为空，请重新选择。")
        }
        if (byteSize != null && byteSize > MAX_INPUT_BYTES) {
            return OcrImageValidation.Invalid("图片文件过大（超过 32 MB），请压缩后再识别。")
        }
        if (width <= 0 || height <= 0) {
            return OcrImageValidation.Invalid("无法解析该图片（格式不受支持或文件已损坏）。")
        }
        val sample = computeInSampleSize(width, height, maxEdgePx, maxPixels)
        return OcrImageValidation.Valid(width = width, height = height, inSampleSize = sample)
    }
}

/** 端侧 OCR 引擎返回结果。 */
internal sealed interface OcrRecognitionResult {
    data class Recognized(
        val text: String,
        val lineCount: Int,
        val engineName: String,
    ) : OcrRecognitionResult

    data object Empty : OcrRecognitionResult

    data class Unavailable(val reason: String) : OcrRecognitionResult

    data class Failed(val message: String) : OcrRecognitionResult
}

/** OCR -> 翻译完整状态机。 */
internal sealed interface OcrTranslateUiState {
    data object Idle : OcrTranslateUiState

    data object Loading : OcrTranslateUiState

    data object Empty : OcrTranslateUiState

    data class Error(val message: String) : OcrTranslateUiState

    data class Unavailable(val reason: String) : OcrTranslateUiState

    data class Recognized(
        val recognizedText: String,
        val lineCount: Int,
        val engineName: String,
    ) : OcrTranslateUiState

    data class Translating(
        val recognizedText: String,
        val lineCount: Int,
        val engineName: String,
        val targetLang: String,
    ) : OcrTranslateUiState

    data class Translated(
        val recognizedText: String,
        val lineCount: Int,
        val engineName: String,
        val translatedText: String,
        val targetLang: String,
        val translationNote: String? = null,
    ) : OcrTranslateUiState

    data class TranslateFailed(
        val recognizedText: String,
        val lineCount: Int,
        val engineName: String,
        val targetLang: String,
        val errorMessage: String,
    ) : OcrTranslateUiState

    /** 提取当前已识别文本（在 Recognized / Translating / Translated / TranslateFailed 下均可用）。 */
    val activeRecognizedText: String?
        get() = when (this) {
            is Recognized -> recognizedText
            is Translating -> recognizedText
            is Translated -> recognizedText
            is TranslateFailed -> recognizedText
            else -> null
        }

    val activeEngineName: String?
        get() = when (this) {
            is Recognized -> engineName
            is Translating -> engineName
            is Translated -> engineName
            is TranslateFailed -> engineName
            else -> null
        }

    val activeLineCount: Int
        get() = when (this) {
            is Recognized -> lineCount
            is Translating -> lineCount
            is Translated -> lineCount
            is TranslateFailed -> lineCount
            else -> 0
        }
}

/** 纯 Kotlin 状态流转规则（负责校验识别文本、翻译请求长度、取消回退与错误恢复）。 */
internal object OcrTranslateStateMachine {
    fun beginRecognition(): OcrTranslateUiState = OcrTranslateUiState.Loading

    fun applyRecognitionResult(result: OcrRecognitionResult): OcrTranslateUiState = when (result) {
        is OcrRecognitionResult.Recognized -> {
            val cleaned = result.text.trim()
            if (cleaned.isEmpty()) {
                OcrTranslateUiState.Empty
            } else {
                OcrTranslateUiState.Recognized(
                    recognizedText = cleaned,
                    lineCount = result.lineCount.coerceAtLeast(cleaned.lines().count { it.isNotBlank() }),
                    engineName = result.engineName,
                )
            }
        }
        OcrRecognitionResult.Empty -> OcrTranslateUiState.Empty
        is OcrRecognitionResult.Unavailable -> OcrTranslateUiState.Unavailable(result.reason)
        is OcrRecognitionResult.Failed -> OcrTranslateUiState.Error(result.message)
    }

    /**
     * 允许用户在翻译前微调识别结果；若先前已有译文则回到 Recognized 状态等待重新翻译。
     * 翻译进行中禁止编辑（返回当前状态），避免旧任务结果覆盖用户新输入。
     */
    fun updateRecognizedText(current: OcrTranslateUiState, newText: String): OcrTranslateUiState {
        if (current is OcrTranslateUiState.Translating) return current
        val engine = current.activeEngineName ?: return current
        val lines = newText.lines().count { it.isNotBlank() }
        return OcrTranslateUiState.Recognized(
            recognizedText = newText,
            lineCount = lines,
            engineName = engine,
        )
    }

    /** 校验并进入 Translating 状态；若文本为空或超 16 KiB 上限，直接进入 TranslateFailed。 */
    fun beginTranslation(current: OcrTranslateUiState, targetLang: String): OcrTranslateUiState {
        val source = current.activeRecognizedText ?: return OcrTranslateUiState.Error("请先识别图片中的文字。")
        val engine = current.activeEngineName.orEmpty()
        val lineCount = current.activeLineCount
        val trimmed = source.trim()
        if (trimmed.isEmpty()) {
            return OcrTranslateUiState.TranslateFailed(
                recognizedText = source,
                lineCount = lineCount,
                engineName = engine,
                targetLang = targetLang,
                errorMessage = "识别结果为空，无法翻译。",
            )
        }
        if (trimmed.toByteArray(Charsets.UTF_8).size > TranslateRequests.MAX_TEXT_BYTES) {
            return OcrTranslateUiState.TranslateFailed(
                recognizedText = source,
                lineCount = lineCount,
                engineName = engine,
                targetLang = targetLang,
                errorMessage = "识别文字过长，单次翻译最多 16 KiB，请精简后再试。",
            )
        }
        return OcrTranslateUiState.Translating(
            recognizedText = source,
            lineCount = lineCount,
            engineName = engine,
            targetLang = targetLang,
        )
    }

    /** 将既有 [TranslateClient.translateText] 的结果映射回 OCR 状态机。 */
    fun applyTranslationOutcome(
        current: OcrTranslateUiState,
        targetLang: String,
        outcome: TranslateEntryState,
    ): OcrTranslateUiState {
        val source = current.activeRecognizedText ?: return current
        val engine = current.activeEngineName.orEmpty()
        val lineCount = current.activeLineCount
        return when (outcome) {
            TranslateEntryState.Loading -> OcrTranslateUiState.Translating(
                recognizedText = source,
                lineCount = lineCount,
                engineName = engine,
                targetLang = targetLang,
            )
            is TranslateEntryState.Ready -> OcrTranslateUiState.Translated(
                recognizedText = source,
                lineCount = lineCount,
                engineName = engine,
                translatedText = outcome.text,
                targetLang = targetLang,
                translationNote = outcome.note,
            )
            is TranslateEntryState.Failed -> OcrTranslateUiState.TranslateFailed(
                recognizedText = source,
                lineCount = lineCount,
                engineName = engine,
                targetLang = targetLang,
                errorMessage = outcome.message,
            )
        }
    }

    /** 取消进行中的识别或翻译，恢复到安全稳定态。 */
    fun cancelActive(current: OcrTranslateUiState): OcrTranslateUiState = when (current) {
        OcrTranslateUiState.Loading -> OcrTranslateUiState.Idle
        is OcrTranslateUiState.Translating -> OcrTranslateUiState.Recognized(
            recognizedText = current.recognizedText,
            lineCount = current.lineCount,
            engineName = current.engineName,
        )
        else -> current
    }

    fun reset(): OcrTranslateUiState = OcrTranslateUiState.Idle
}

/**
 * 单任务代际门闸：每次开始识别/翻译都递增 token，旧协程的取消/结果回调必须
 * 通过 [isCurrent] 检查后才能写入 UI 状态，避免竞态覆盖新任务。
 */
internal class OcrRequestGate {
    private var generation = 0L

    @Synchronized
    fun begin(): Long {
        generation += 1
        return generation
    }

    @Synchronized
    fun invalidate() {
        generation += 1
    }

    @Synchronized
    fun isCurrent(token: Long): Boolean = token == generation
}

/** 聊天图片 OCR 本地优先结果：本地成功直接展示；不可用/失败/无文字时由 UI 提示并允许远端降级。 */
internal sealed interface ChatImageOcrOutcome {
    data class Ready(
        val text: String,
        val engineLabel: String,
    ) : ChatImageOcrOutcome

    data class LocalFailed(
        val reason: String,
        val empty: Boolean = false,
    ) : ChatImageOcrOutcome
}

internal object ChatImageOcrPolicy {
    fun decide(result: OcrRecognitionResult, qrText: String?): ChatImageOcrOutcome {
        val parts = mutableListOf<String>()
        var engineLabel = "端侧二维码识别"
        when (result) {
            is OcrRecognitionResult.Recognized -> {
                val text = result.text.trim()
                if (text.isNotEmpty()) {
                    parts.add(text)
                    engineLabel = result.engineName
                }
            }
            OcrRecognitionResult.Empty -> Unit
            is OcrRecognitionResult.Unavailable -> {
                if (qrText.isNullOrBlank()) {
                    return ChatImageOcrOutcome.LocalFailed(
                        reason = "端侧 OCR 不可用：${result.reason}",
                    )
                }
            }
            is OcrRecognitionResult.Failed -> {
                if (qrText.isNullOrBlank()) {
                    return ChatImageOcrOutcome.LocalFailed(
                        reason = "端侧 OCR 识别失败：${result.message}",
                    )
                }
            }
        }
        if (!qrText.isNullOrBlank()) {
            parts.add("【二维码/条码内容】\n$qrText")
        }
        if (parts.isNotEmpty()) {
            return ChatImageOcrOutcome.Ready(
                text = parts.joinToString("\n\n"),
                engineLabel = engineLabel,
            )
        }
        return ChatImageOcrOutcome.LocalFailed(
            reason = "未在图片中识别到文字或二维码内容。",
            empty = result is OcrRecognitionResult.Empty ||
                (result is OcrRecognitionResult.Recognized && result.text.isBlank()),
        )
    }
}

/** EXIF 方向矫正 OOM 的显式失败文案（供加载器转为可见错误）。 */
internal object OcrExifFailure {
    const val OOM_MESSAGE = "图片方向矫正失败（内存不足），请压缩图片后重试。"
}

/**
 * Shared timeout/cancellation runner for a callback-style OCR task (ML Kit
 * `Task` in production, fake callbacks in host tests). It guarantees:
 * - timeout/cancellation closes the recognizer exactly once;
 * - late success/failure/canceled callbacks after cancellation are ignored;
 * - model/unavailable failures are classified as honest Unavailable.
 */
internal object OcrTaskRunner {
    suspend fun await(
        timeoutMs: Long,
        close: () -> Unit,
        start: (
            onSuccess: (OcrRecognitionResult) -> Unit,
            onFailure: (Throwable) -> Unit,
            onCanceled: () -> Unit,
        ) -> Unit,
    ): OcrRecognitionResult {
        val closed = AtomicBoolean(false)
        fun closeOnce() {
            if (closed.compareAndSet(false, true)) {
                runCatching { close() }
            }
        }
        return try {
            withTimeout(timeoutMs) {
                suspendCancellableCoroutine { cont ->
                    cont.invokeOnCancellation { closeOnce() }
                    start(
                        { result -> if (cont.isActive) cont.resume(result) },
                        { err -> if (cont.isActive) cont.resume(classifyFailure(err)) },
                        { if (cont.isActive) cont.resume(OcrRecognitionResult.Failed("已取消文字识别。")) },
                    )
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
            closeOnce()
        }
    }

    fun classifyFailure(err: Throwable): OcrRecognitionResult {
        val msg = err.message?.takeIf { it.isNotBlank() } ?: "文字识别失败，请稍后重试。"
        return if (msg.contains("model", ignoreCase = true) ||
            msg.contains("unavailable", ignoreCase = true) ||
            msg.contains("not found", ignoreCase = true)
        ) {
            OcrRecognitionResult.Unavailable("端侧 OCR 模型不可用：$msg")
        } else {
            OcrRecognitionResult.Failed("文字识别失败：$msg")
        }
    }
}
