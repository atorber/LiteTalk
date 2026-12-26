package dev.agentwechat.litetalk.translate

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 端侧图片 OCR 单测：输入校验、大图降采样数学、EXIF 旋转映射与 OCR -> 翻译完整状态流转。
 */
class ImageOcrTranslateTest {

    @Test
    fun imageValidationRejectsEmptyOversizedAndCorruptInputs() {
        val empty = OcrImageDownsampling.validateImageMetadata(byteSize = 0L, width = 100, height = 100)
        assertTrue(empty is OcrImageValidation.Invalid)

        val huge = OcrImageDownsampling.validateImageMetadata(
            byteSize = OcrImageDownsampling.MAX_INPUT_BYTES + 1L,
            width = 1000,
            height = 1000,
        )
        assertTrue(huge is OcrImageValidation.Invalid)

        val corrupt = OcrImageDownsampling.validateImageMetadata(byteSize = 1024L, width = -1, height = 0)
        assertTrue(corrupt is OcrImageValidation.Invalid)

        val valid = OcrImageDownsampling.validateImageMetadata(byteSize = 512_000L, width = 1280, height = 720)
        assertTrue(valid is OcrImageValidation.Valid)
        valid as OcrImageValidation.Valid
        assertEquals(1, valid.inSampleSize)
    }

    @Test
    fun downsamplingMathProducesPowerOfTwoWithinEdgeAndPixelBudgets() {
        assertEquals(1, OcrImageDownsampling.computeInSampleSize(800, 600))
        assertEquals(1, OcrImageDownsampling.computeInSampleSize(2000, 2000))

        // 12MP phone photo (4032 x 3024 = 12.19M px) -> sample=2 gives 2016x1512=3.05M px <= 4M & edge <= 2048
        assertEquals(2, OcrImageDownsampling.computeInSampleSize(4032, 3024))

        // 48MP photo (8000 x 6000) -> sample=4 gives 2000x1500=3M px
        assertEquals(4, OcrImageDownsampling.computeInSampleSize(8000, 6000))

        // Wide panorama (8192 x 1000) -> sample=4 gives 2048x250
        assertEquals(4, OcrImageDownsampling.computeInSampleSize(8192, 1000))

        // Invalid dimensions fall back safely to 1
        assertEquals(1, OcrImageDownsampling.computeInSampleSize(0, 100))
    }

    @Test
    fun exifOrientationMapsAllStandardValues() {
        assertTrue(OcrImageDownsampling.exifOrientationToTransform(OcrImageDownsampling.EXIF_ORIENTATION_NORMAL).isIdentity)
        assertEquals(
            ImageRotationTransform(90, flipHorizontal = false),
            OcrImageDownsampling.exifOrientationToTransform(OcrImageDownsampling.EXIF_ORIENTATION_ROTATE_90),
        )
        assertEquals(
            ImageRotationTransform(180, flipHorizontal = false),
            OcrImageDownsampling.exifOrientationToTransform(OcrImageDownsampling.EXIF_ORIENTATION_ROTATE_180),
        )
        assertEquals(
            ImageRotationTransform(270, flipHorizontal = false),
            OcrImageDownsampling.exifOrientationToTransform(OcrImageDownsampling.EXIF_ORIENTATION_ROTATE_270),
        )
        assertEquals(
            ImageRotationTransform(0, flipHorizontal = true),
            OcrImageDownsampling.exifOrientationToTransform(OcrImageDownsampling.EXIF_ORIENTATION_FLIP_HORIZONTAL),
        )
        assertEquals(
            ImageRotationTransform(90, flipHorizontal = true),
            OcrImageDownsampling.exifOrientationToTransform(OcrImageDownsampling.EXIF_ORIENTATION_TRANSPOSE),
        )
    }

    @Test
    fun exifTransposeAndTransverseApplyRotateBeforeHorizontalFlipMatrix() {
        // Standard EXIF 5 (transpose) is R90 then flip horizontal: (1,0)->(0,1), (0,1)->(1,0).
        val transpose = OcrImageDownsampling.exifOrientationToTransform(
            OcrImageDownsampling.EXIF_ORIENTATION_TRANSPOSE,
        )
        assertEquals(1.0f to 0.0f, transpose.transformVector(0f, 1f))
        assertEquals(0.0f to 1.0f, transpose.transformVector(1f, 0f))
        assertEquals(1.0f to 1.0f, transpose.transformVector(1f, 1f))

        // Standard EXIF 7 (transverse) is R270 then flip horizontal: (1,0)->(0,-1), (0,1)->(-1,0).
        val transverse = OcrImageDownsampling.exifOrientationToTransform(
            OcrImageDownsampling.EXIF_ORIENTATION_TRANSVERSE,
        )
        assertEquals(0.0f to -1.0f, transverse.transformVector(1f, 0f))
        assertEquals(-1.0f to 0.0f, transverse.transformVector(0f, 1f))
        assertEquals(-1.0f to -1.0f, transverse.transformVector(1f, 1f))
        // The old (flip-then-rotate) order swapped EXIF 5 and 7, so the two must differ.
        assertFalse(transpose.transformVector(1f, 0f) == transverse.transformVector(1f, 0f))

        // EXIF 6 / 8 rotations (no mirror) keep orientation unambiguous.
        val rot90 = OcrImageDownsampling.exifOrientationToTransform(OcrImageDownsampling.EXIF_ORIENTATION_ROTATE_90)
        assertEquals(0.0f to 1.0f, rot90.transformVector(1f, 0f))
        val rot270 = OcrImageDownsampling.exifOrientationToTransform(OcrImageDownsampling.EXIF_ORIENTATION_ROTATE_270)
        assertEquals(0.0f to -1.0f, rot270.transformVector(1f, 0f))
    }

    @Test
    fun stateTransitionsCoverIdleLoadingEmptyErrorUnavailableAndCancel() {
        var state: OcrTranslateUiState = OcrTranslateUiState.Idle
        state = OcrTranslateStateMachine.beginRecognition()
        assertEquals(OcrTranslateUiState.Loading, state)

        // Cancel during loading returns to Idle
        assertEquals(OcrTranslateUiState.Idle, OcrTranslateStateMachine.cancelActive(state))

        // Empty recognition result
        assertEquals(
            OcrTranslateUiState.Empty,
            OcrTranslateStateMachine.applyRecognitionResult(OcrRecognitionResult.Empty),
        )

        // Blank text treated as Empty
        assertEquals(
            OcrTranslateUiState.Empty,
            OcrTranslateStateMachine.applyRecognitionResult(
                OcrRecognitionResult.Recognized("   \n  ", lineCount = 0, engineName = "ML Kit"),
            ),
        )

        // Error result
        val errState = OcrTranslateStateMachine.applyRecognitionResult(OcrRecognitionResult.Failed("识别超时"))
        assertTrue(errState is OcrTranslateUiState.Error)
        assertEquals("识别超时", (errState as OcrTranslateUiState.Error).message)

        // Unavailable result (honest degradation)
        val unavail = OcrTranslateStateMachine.applyRecognitionResult(OcrRecognitionResult.Unavailable("缺少端侧模型"))
        assertTrue(unavail is OcrTranslateUiState.Unavailable)
        assertEquals("缺少端侧模型", (unavail as OcrTranslateUiState.Unavailable).reason)
    }

    @Test
    fun recognizedToTranslateStateFlowWithRealTranslateClient() = runBlocking {
        var state = OcrTranslateStateMachine.applyRecognitionResult(
            OcrRecognitionResult.Recognized(
                text = "  你好，世界\n第二行  ",
                lineCount = 2,
                engineName = "ML Kit 端侧中文 OCR",
            ),
        )
        assertTrue(state is OcrTranslateUiState.Recognized)
        assertEquals("你好，世界\n第二行", state.activeRecognizedText)
        assertEquals(2, state.activeLineCount)

        // Begin translation -> Translating
        val translating = OcrTranslateStateMachine.beginTranslation(state, targetLang = "en")
        assertTrue(translating is OcrTranslateUiState.Translating)

        // Cancel during translation returns cleanly to Recognized without losing text
        val cancelledBack = OcrTranslateStateMachine.cancelActive(translating)
        assertTrue(cancelledBack is OcrTranslateUiState.Recognized)
        assertEquals("你好，世界\n第二行", cancelledBack.activeRecognizedText)

        // Run through TranslateClient with mock reply -> Translated
        val mockCall: suspend (JSONObject) -> JSONObject = {
            JSONObject()
                .put("kind", "mobileFeature")
                .put(
                    "mobileFeature",
                    JSONObject().put(
                        "translatedText",
                        JSONObject()
                            .put("translatedText", "Hello, world\nSecond line")
                            .put("targetLang", "en")
                            .put("brandWording", "微信翻译"),
                    ),
                )
        }
        val req = TranslateRequests.translateText(text = state.activeRecognizedText!!, targetLang = "en")
        val entryOutcome = TranslateClient.translateText(mockCall, req, "en")
        state = OcrTranslateStateMachine.applyTranslationOutcome(translating, "en", entryOutcome)
        assertTrue(state is OcrTranslateUiState.Translated)
        state as OcrTranslateUiState.Translated
        assertEquals("Hello, world\nSecond line", state.translatedText)
        assertEquals("en", state.targetLang)
        assertTrue(state.translationNote!!.contains("English"))

        // Editing text resets Translated -> Recognized
        val edited = OcrTranslateStateMachine.updateRecognizedText(state, "修改后的文本")
        assertTrue(edited is OcrTranslateUiState.Recognized)
        assertEquals("修改后的文本", edited.activeRecognizedText)

        // Failure keeps recognized text intact for retry
        val failed = OcrTranslateStateMachine.applyTranslationOutcome(
            edited,
            "ja",
            TranslateEntryState.Failed("网络异常"),
        )
        assertTrue(failed is OcrTranslateUiState.TranslateFailed)
        assertEquals("修改后的文本", failed.activeRecognizedText)
        assertEquals("网络异常", (failed as OcrTranslateUiState.TranslateFailed).errorMessage)

        // Oversized text fails validation before network call
        val oversized = OcrTranslateStateMachine.updateRecognizedText(
            edited,
            "A".repeat(TranslateRequests.MAX_TEXT_BYTES + 10),
        )
        val rejected = OcrTranslateStateMachine.beginTranslation(oversized, "en")
        assertTrue(rejected is OcrTranslateUiState.TranslateFailed)
        assertFalse(rejected is OcrTranslateUiState.Translating)
    }

    @Test
    fun translationInProgressIgnoresRecognizedTextEditsAndStaleRequestTokensAreDropped() {
        val recognized = OcrTranslateStateMachine.applyRecognitionResult(
            OcrRecognitionResult.Recognized("原文", 1, "ML Kit 端侧中文 OCR"),
        )
        val translating = OcrTranslateStateMachine.beginTranslation(recognized, "en")
        assertTrue(translating is OcrTranslateUiState.Translating)
        // Editing during translation must not overwrite the in-flight recognized text.
        val ignoredEdit = OcrTranslateStateMachine.updateRecognizedText(translating, "用户新输入")
        assertEquals(translating, ignoredEdit)
        assertEquals("原文", ignoredEdit.activeRecognizedText)

        val gate = OcrRequestGate()
        val first = gate.begin()
        assertTrue(gate.isCurrent(first))
        val second = gate.begin()
        assertFalse(gate.isCurrent(first))
        assertTrue(gate.isCurrent(second))
        gate.invalidate()
        assertFalse(gate.isCurrent(second))
    }

    @Test
    fun chatImageOcrPolicyPrefersLocalResultsAndOffersRemoteFallbackOnLocalFailure() {
        val recognized = ChatImageOcrPolicy.decide(
            OcrRecognitionResult.Recognized("本地文字", 1, "ML Kit 端侧中文 OCR（本机离线）"),
            qrText = "https://example.test",
        )
        assertTrue(recognized is ChatImageOcrOutcome.Ready)
        recognized as ChatImageOcrOutcome.Ready
        assertTrue(recognized.text.contains("本地文字"))
        assertTrue(recognized.text.contains("二维码/条码内容"))
        assertEquals("ML Kit 端侧中文 OCR（本机离线）", recognized.engineLabel)

        val unavailable = ChatImageOcrPolicy.decide(
            OcrRecognitionResult.Unavailable("缺少端侧 OCR 运行时"),
            qrText = null,
        )
        assertTrue(unavailable is ChatImageOcrOutcome.LocalFailed)
        assertTrue((unavailable as ChatImageOcrOutcome.LocalFailed).reason.contains("缺少端侧 OCR 运行时"))
        assertFalse(unavailable.empty)

        val failed = ChatImageOcrPolicy.decide(
            OcrRecognitionResult.Failed("识别超时"),
            qrText = null,
        )
        assertTrue(failed is ChatImageOcrOutcome.LocalFailed)
        assertTrue((failed as ChatImageOcrOutcome.LocalFailed).reason.contains("识别超时"))

        val empty = ChatImageOcrPolicy.decide(OcrRecognitionResult.Empty, qrText = null)
        assertTrue(empty is ChatImageOcrOutcome.LocalFailed)
        assertTrue((empty as ChatImageOcrOutcome.LocalFailed).empty)

        // Local runtime unavailable still surfaces a locally decoded QR payload.
        val qrOnly = ChatImageOcrPolicy.decide(
            OcrRecognitionResult.Unavailable("缺模型"),
            qrText = "https://qr.example",
        )
        assertTrue(qrOnly is ChatImageOcrOutcome.Ready)
        assertTrue((qrOnly as ChatImageOcrOutcome.Ready).text.contains("https://qr.example"))
    }

    @Test
    fun ocrTaskRunnerClosesRecognizerOnceOnTimeoutCancellationAndLateCallbacks() = runBlocking {
        // Timeout: task never completes -> failed with timeout message and close once.
        var closes = 0
        val timedOut = OcrTaskRunner.await(timeoutMs = 30, close = { closes++ }) { _, _, _ -> }
        assertTrue(timedOut is OcrRecognitionResult.Failed)
        assertTrue((timedOut as OcrRecognitionResult.Failed).message.contains("超时"))
        assertEquals(1, closes)

        // Immediate success maps through and closes once.
        closes = 0
        val ok = OcrTaskRunner.await(timeoutMs = 1_000, close = { closes++ }) { onSuccess, _, _ ->
            onSuccess(OcrRecognitionResult.Recognized("ocr", 1, "ML Kit"))
        }
        assertTrue(ok is OcrRecognitionResult.Recognized)
        assertEquals("ocr", (ok as OcrRecognitionResult.Recognized).text)
        assertEquals(1, closes)

        // Model/unavailable failure is classified honestly.
        closes = 0
        val unavailable = OcrTaskRunner.await(timeoutMs = 1_000, close = { closes++ }) { _, onFailure, _ ->
            onFailure(RuntimeException("model missing"))
        }
        assertTrue(unavailable is OcrRecognitionResult.Unavailable)
        assertTrue((unavailable as OcrRecognitionResult.Unavailable).reason.contains("模型"))
        assertEquals(1, closes)

        // Task-reported cancellation maps to a failed result and closes once.
        closes = 0
        val canceled = OcrTaskRunner.await(timeoutMs = 1_000, close = { closes++ }) { _, _, onCanceled ->
            onCanceled()
        }
        assertTrue(canceled is OcrRecognitionResult.Failed)
        assertTrue((canceled as OcrRecognitionResult.Failed).message.contains("取消"))
        assertEquals(1, closes)

        // Coroutine cancellation (new request/panel leave) closes once and rethrows.
        closes = 0
        val job = launch {
            OcrTaskRunner.await(timeoutMs = 10_000, close = { closes++ }) { _, _, _ -> }
        }
        yield()
        job.cancel()
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(1, closes)
    }

    @Test
    fun exifOomHasExplicitObservableFailureMessage() {
        assertTrue(OcrExifFailure.OOM_MESSAGE.contains("方向矫正失败"))
        assertTrue(OcrExifFailure.OOM_MESSAGE.contains("内存不足"))
    }
}
