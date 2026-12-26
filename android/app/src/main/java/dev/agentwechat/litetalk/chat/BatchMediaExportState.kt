package dev.agentwechat.litetalk.chat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/*
 * 媒体批量导出纯 Kotlin 状态机与编排器（零 android.* / androidx.* 依赖，便于宿主 JVM 单测）。
 *
 * 对齐 iOS `BatchExportPanel.swift` + `PhotosMediaExport.swift`：
 * - 支持按类型筛选：图片 / 视频 / 文件（含计数、全选当前、清空选择）；
 * - 支持两种导出模式：保存到相册（MediaStore）/ 导出到目录（SAF）；
 * - 支持逐项进度、当前项索引与名称、实时计数、成功/跳过/失败汇总与失败明细；
 * - 支持取消导出，并在取消或失败时通过 `NonCancellable` 确保触发所有半成品清理回调。
 */

internal enum class BatchExportMediaType {
    IMAGE,
    VIDEO,
    FILE,
}

internal enum class BatchExportFilter {
    ALL,
    IMAGES,
    VIDEOS,
    FILES,
}

internal enum class BatchExportMode {
    GALLERY_MEDIA_STORE,
    DIRECTORY_SAF,
}

internal data class BatchExportCandidate(
    val id: String,
    val type: BatchExportMediaType,
    val displayName: String,
    val timestamp: Long,
    val sizeBytes: Long? = null,
    val durationSeconds: Long? = null,
    val mimeType: String,
)

internal enum class BatchExportItemOutcome {
    SUCCEEDED,
    SKIPPED,
    FAILED,
}

internal data class BatchExportItemRecord(
    val candidate: BatchExportCandidate,
    val outcome: BatchExportItemOutcome,
    val detail: String? = null,
)

internal data class BatchExportProgress(
    val currentIndex: Int,
    val totalCount: Int,
    val currentItemName: String,
    val succeededCount: Int,
    val skippedCount: Int,
    val failedCount: Int,
) {
    val processedCount: Int get() = succeededCount + skippedCount + failedCount

    val fraction: Float
        get() = if (totalCount <= 0) 0f else (processedCount.toFloat() / totalCount.toFloat()).coerceIn(0f, 1f)
}

internal data class BatchExportSummary(
    val mode: BatchExportMode,
    val cancelled: Boolean,
    val totalRequested: Int,
    val succeeded: List<BatchExportItemRecord>,
    val skipped: List<BatchExportItemRecord>,
    val failed: List<BatchExportItemRecord>,
    /** Non-fatal cleanup failures (e.g. SAF provider refused to delete a half-written document). */
    val cleanupFailures: List<String> = emptyList(),
) {
    val succeededCount: Int get() = succeeded.size
    val skippedCount: Int get() = skipped.size
    val failedCount: Int get() = failed.size
    val processedCount: Int get() = succeededCount + skippedCount + failedCount
}

internal sealed interface BatchExportPhase {
    data object Idle : BatchExportPhase
    data class Running(val progress: BatchExportProgress) : BatchExportPhase
    data class Cancelling(val progress: BatchExportProgress) : BatchExportPhase
    data class Completed(val summary: BatchExportSummary) : BatchExportPhase
}

internal sealed interface BatchExportActionResult {
    data object Succeeded : BatchExportActionResult
    data class Skipped(val reason: String) : BatchExportActionResult
    data class Failed(val reason: String) : BatchExportActionResult
}

internal data class BatchExportUiState(
    val candidates: List<BatchExportCandidate>,
    val filter: BatchExportFilter = BatchExportFilter.ALL,
    val mode: BatchExportMode = BatchExportMode.GALLERY_MEDIA_STORE,
    val selectedIds: Set<String> = emptySet(),
    val phase: BatchExportPhase = BatchExportPhase.Idle,
) {
    val imageCount: Int get() = candidates.count { it.type == BatchExportMediaType.IMAGE }
    val videoCount: Int get() = candidates.count { it.type == BatchExportMediaType.VIDEO }
    val fileCount: Int get() = candidates.count { it.type == BatchExportMediaType.FILE }

    val visibleCandidates: List<BatchExportCandidate>
        get() = when (filter) {
            BatchExportFilter.ALL -> candidates
            BatchExportFilter.IMAGES -> candidates.filter { it.type == BatchExportMediaType.IMAGE }
            BatchExportFilter.VIDEOS -> candidates.filter { it.type == BatchExportMediaType.VIDEO }
            BatchExportFilter.FILES -> candidates.filter { it.type == BatchExportMediaType.FILE }
        }

    val selectedCandidates: List<BatchExportCandidate>
        get() = candidates.filter { it.id in selectedIds }

    val selectedCount: Int get() = selectedCandidates.size

    val selectedFileCount: Int get() = selectedCandidates.count { it.type == BatchExportMediaType.FILE }

    val isBusy: Boolean
        get() = phase is BatchExportPhase.Running || phase is BatchExportPhase.Cancelling
}

internal object BatchMediaExportReducer {
    /**
     * Without a readable media lease only ordinary files can be exported via SAF;
     * image/video candidates are hidden so the gallery/save action cannot be
     * offered for them.
     */
    fun exportableCandidates(
        candidates: List<BatchExportCandidate>,
        mediaReadAvailable: Boolean,
    ): List<BatchExportCandidate> =
        if (mediaReadAvailable) candidates else candidates.filter { it.type == BatchExportMediaType.FILE }

    fun initial(
        candidates: List<BatchExportCandidate>,
        initialFilter: BatchExportFilter = BatchExportFilter.ALL,
        initialMode: BatchExportMode = BatchExportMode.GALLERY_MEDIA_STORE,
    ): BatchExportUiState {
        val preselected = if (initialMode == BatchExportMode.GALLERY_MEDIA_STORE) {
            candidates.filter { it.type != BatchExportMediaType.FILE }.map { it.id }.toSet()
        } else {
            candidates.map { it.id }.toSet()
        }
        return BatchExportUiState(
            candidates = candidates,
            filter = initialFilter,
            mode = initialMode,
            selectedIds = preselected,
            phase = BatchExportPhase.Idle,
        )
    }

    fun setFilter(state: BatchExportUiState, filter: BatchExportFilter): BatchExportUiState =
        if (state.isBusy) state else state.copy(filter = filter)

    fun setMode(state: BatchExportUiState, mode: BatchExportMode): BatchExportUiState =
        if (state.isBusy) state else state.copy(mode = mode)

    fun toggleSelection(state: BatchExportUiState, id: String): BatchExportUiState {
        if (state.isBusy) return state
        val next = if (id in state.selectedIds) state.selectedIds - id else state.selectedIds + id
        return state.copy(selectedIds = next)
    }

    fun selectAllVisible(state: BatchExportUiState): BatchExportUiState {
        if (state.isBusy) return state
        return state.copy(selectedIds = state.selectedIds + state.visibleCandidates.map { it.id })
    }

    fun clearSelection(state: BatchExportUiState): BatchExportUiState =
        if (state.isBusy) state else state.copy(selectedIds = emptySet())

    fun startRun(state: BatchExportUiState): BatchExportUiState {
        val chosen = state.selectedCandidates
        if (chosen.isEmpty() || state.isBusy) return state
        return state.copy(
            phase = BatchExportPhase.Running(
                BatchExportProgress(
                    currentIndex = 1,
                    totalCount = chosen.size,
                    currentItemName = chosen.first().displayName,
                    succeededCount = 0,
                    skippedCount = 0,
                    failedCount = 0,
                ),
            ),
        )
    }

    fun updateProgress(state: BatchExportUiState, progress: BatchExportProgress): BatchExportUiState =
        when (state.phase) {
            is BatchExportPhase.Running -> state.copy(phase = BatchExportPhase.Running(progress))
            is BatchExportPhase.Cancelling -> state.copy(phase = BatchExportPhase.Cancelling(progress))
            else -> state
        }

    fun requestCancel(state: BatchExportUiState): BatchExportUiState =
        when (val p = state.phase) {
            is BatchExportPhase.Running -> state.copy(phase = BatchExportPhase.Cancelling(p.progress))
            else -> state
        }

    /**
     * Safety net for cancellation that arrives before the coordinator's
     * onSummaryReady fires (e.g. job cancelled before its first suspension):
     * transition out of Running/Cancelling instead of leaving the dialog stuck.
     */
    fun forceCompleteCancelled(state: BatchExportUiState): BatchExportUiState {
        val progress = when (val p = state.phase) {
            is BatchExportPhase.Running -> p.progress
            is BatchExportPhase.Cancelling -> p.progress
            else -> return state
        }
        return state.copy(
            phase = BatchExportPhase.Completed(
                BatchExportSummary(
                    mode = state.mode,
                    cancelled = true,
                    totalRequested = progress.totalCount.coerceAtLeast(state.selectedCount),
                    succeeded = emptyList(),
                    skipped = emptyList(),
                    failed = emptyList(),
                ),
            ),
        )
    }

    fun complete(state: BatchExportUiState, summary: BatchExportSummary): BatchExportUiState =
        state.copy(phase = BatchExportPhase.Completed(summary))

    fun resetToIdle(state: BatchExportUiState): BatchExportUiState =
        state.copy(phase = BatchExportPhase.Idle)

    fun selectFailedForRetry(state: BatchExportUiState): BatchExportUiState {
        val completed = state.phase as? BatchExportPhase.Completed ?: return state
        val failedIds = completed.summary.failed.map { it.candidate.id }.toSet()
        if (failedIds.isEmpty()) return state.copy(phase = BatchExportPhase.Idle)
        return state.copy(
            selectedIds = failedIds,
            phase = BatchExportPhase.Idle,
        )
    }

    /** 清洗并去重导出文件名，避免路径分隔符/控制字符或重名覆盖冲突。 */
    fun uniqueSafeFileName(
        rawName: String,
        fallbackPrefix: String,
        defaultExtension: String,
        usedNames: MutableSet<String>,
    ): String {
        val cleaned = rawName.map { ch ->
            if (ch == '/' || ch == '\\' || ch == ':' || ch == '*' || ch == '?' ||
                ch == '"' || ch == '<' || ch == '>' || ch == '|' || ch.isISOControl()
            ) '_' else ch
        }.joinToString("").trim().trim('.').take(120)

        val baseWithExt = when {
            cleaned.isBlank() -> "$fallbackPrefix.$defaultExtension"
            cleaned.contains('.') -> cleaned
            else -> "$cleaned.$defaultExtension"
        }

        if (usedNames.add(baseWithExt.lowercase())) {
            return baseWithExt
        }
        val dot = baseWithExt.lastIndexOf('.')
        val stem = if (dot > 0) baseWithExt.substring(0, dot) else baseWithExt
        val ext = if (dot > 0) baseWithExt.substring(dot) else ""
        var counter = 2
        while (true) {
            val candidate = "${stem}_$counter$ext"
            if (usedNames.add(candidate.lowercase())) {
                return candidate
            }
            counter++
        }
    }
}

/**
 * 批量导出编排器：
 * - 逐项执行并实时回调进度；
 * - MediaStore 模式下自动将普通文件归类为「跳过」并给出清晰原因；
 * - 任何失败或取消都会在 `NonCancellable` 上下文中执行该项注册的所有清理回调，确保不残留未完成文件或 MediaStore `IS_PENDING` 脏记录。
 */
internal object BatchMediaExportCoordinator {
    const val MEDIA_STORE_FILE_SKIP_REASON = "普通文件无法保存到系统相册，请改用「导出到目录（SAF）」"

    suspend fun run(
        candidates: List<BatchExportCandidate>,
        mode: BatchExportMode,
        isCancelled: () -> Boolean = { false },
        onProgress: (BatchExportProgress) -> Unit = {},
        onSummaryReady: (BatchExportSummary) -> Unit = {},
        exportItem: suspend (
            candidate: BatchExportCandidate,
            registerCleanup: (suspend () -> Unit) -> Unit,
        ) -> BatchExportActionResult,
    ): BatchExportSummary {
        val succeeded = mutableListOf<BatchExportItemRecord>()
        val skipped = mutableListOf<BatchExportItemRecord>()
        val failed = mutableListOf<BatchExportItemRecord>()
        val cleanupFailures = mutableListOf<String>()
        val total = candidates.size

        fun currentSummary(cancelled: Boolean) = BatchExportSummary(
            mode = mode,
            cancelled = cancelled,
            totalRequested = total,
            succeeded = succeeded.toList(),
            skipped = skipped.toList(),
            failed = failed.toList(),
            cleanupFailures = cleanupFailures.toList(),
        )

        if (total == 0) {
            val empty = currentSummary(cancelled = false)
            onSummaryReady(empty)
            return empty
        }

        for ((idx, candidate) in candidates.withIndex()) {
            if (isCancelled() || !currentCoroutineContext().isActive) {
                val cancelledSummary = currentSummary(cancelled = true)
                onSummaryReady(cancelledSummary)
                return cancelledSummary
            }

            onProgress(
                BatchExportProgress(
                    currentIndex = idx + 1,
                    totalCount = total,
                    currentItemName = candidate.displayName,
                    succeededCount = succeeded.size,
                    skippedCount = skipped.size,
                    failedCount = failed.size,
                ),
            )

            if (mode == BatchExportMode.GALLERY_MEDIA_STORE && candidate.type == BatchExportMediaType.FILE) {
                skipped.add(
                    BatchExportItemRecord(
                        candidate = candidate,
                        outcome = BatchExportItemOutcome.SKIPPED,
                        detail = MEDIA_STORE_FILE_SKIP_REASON,
                    ),
                )
                onProgress(
                    BatchExportProgress(
                        currentIndex = idx + 1,
                        totalCount = total,
                        currentItemName = candidate.displayName,
                        succeededCount = succeeded.size,
                        skippedCount = skipped.size,
                        failedCount = failed.size,
                    ),
                )
                continue
            }

            val cleanups = mutableListOf<suspend () -> Unit>()
            val registerCleanup: (suspend () -> Unit) -> Unit = { block -> cleanups.add(block) }

            suspend fun runCleanupsSafely() {
                if (cleanups.isEmpty()) return
                withContext(NonCancellable) {
                    for (cleanup in cleanups.asReversed()) {
                        runCatching { cleanup() }.onFailure { err ->
                            val detail = err.message?.takeIf { it.isNotBlank() } ?: "清理失败"
                            cleanupFailures.add("${candidate.displayName}：$detail")
                        }
                    }
                }
                cleanups.clear()
            }

            val outcome: BatchExportActionResult = try {
                exportItem(candidate, registerCleanup)
            } catch (cancelled: CancellationException) {
                runCleanupsSafely()
                val summary = currentSummary(cancelled = true)
                onSummaryReady(summary)
                throw cancelled
            } catch (err: Exception) {
                runCleanupsSafely()
                BatchExportActionResult.Failed(err.message?.takeIf { it.isNotBlank() } ?: "导出发生未知错误")
            }

            when (outcome) {
                BatchExportActionResult.Succeeded -> {
                    cleanups.clear()
                    succeeded.add(BatchExportItemRecord(candidate, BatchExportItemOutcome.SUCCEEDED))
                }
                is BatchExportActionResult.Skipped -> {
                    runCleanupsSafely()
                    skipped.add(BatchExportItemRecord(candidate, BatchExportItemOutcome.SKIPPED, outcome.reason))
                }
                is BatchExportActionResult.Failed -> {
                    runCleanupsSafely()
                    failed.add(BatchExportItemRecord(candidate, BatchExportItemOutcome.FAILED, outcome.reason))
                }
            }

            onProgress(
                BatchExportProgress(
                    currentIndex = idx + 1,
                    totalCount = total,
                    currentItemName = candidate.displayName,
                    succeededCount = succeeded.size,
                    skippedCount = skipped.size,
                    failedCount = failed.size,
                ),
            )
        }

        val finalSummary = currentSummary(cancelled = isCancelled())
        onSummaryReady(finalSummary)
        return finalSummary
    }
}
