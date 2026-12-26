package dev.agentwechat.litetalk.chat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 媒体批量导出纯逻辑单测：类型筛选、全选/清空、状态机流转、逐项进度、
 * 成功/跳过/失败汇总与取消/失败时的半成品清理回调。
 */
class BatchMediaExportTest {

    private fun sampleCandidates(): List<BatchExportCandidate> = listOf(
        BatchExportCandidate("1", BatchExportMediaType.IMAGE, "photo_1.jpg", 1700000001L, mimeType = "image/jpeg"),
        BatchExportCandidate("2", BatchExportMediaType.VIDEO, "clip_1.mp4", 1700000002L, durationSeconds = 12L, mimeType = "video/mp4"),
        BatchExportCandidate("3", BatchExportMediaType.FILE, "report.pdf", 1700000003L, sizeBytes = 2048L, mimeType = "application/pdf"),
        BatchExportCandidate("4", BatchExportMediaType.IMAGE, "photo_2.jpg", 1700000004L, mimeType = "image/jpeg"),
    )

    @Test
    fun filterCountsAndSelectionHelpersWorkAcrossTypes() {
        val candidates = sampleCandidates()
        var state = BatchMediaExportReducer.initial(candidates)

        assertEquals(2, state.imageCount)
        assertEquals(1, state.videoCount)
        assertEquals(1, state.fileCount)
        // MediaStore mode preselects images + videos (excluding files)
        assertEquals(setOf("1", "2", "4"), state.selectedIds)

        state = BatchMediaExportReducer.clearSelection(state)
        assertEquals(0, state.selectedCount)

        state = BatchMediaExportReducer.setFilter(state, BatchExportFilter.IMAGES)
        assertEquals(listOf("1", "4"), state.visibleCandidates.map { it.id })

        state = BatchMediaExportReducer.selectAllVisible(state)
        assertEquals(setOf("1", "4"), state.selectedIds)

        state = BatchMediaExportReducer.setFilter(state, BatchExportFilter.FILES)
        assertEquals(listOf("3"), state.visibleCandidates.map { it.id })
        state = BatchMediaExportReducer.toggleSelection(state, "3")
        assertEquals(setOf("1", "4", "3"), state.selectedIds)
        assertEquals(1, state.selectedFileCount)

        state = BatchMediaExportReducer.toggleSelection(state, "1")
        assertEquals(setOf("4", "3"), state.selectedIds)
    }

    @Test
    fun stateMachineGuardsMutationsWhileRunningAndSupportsRetryFailed() {
        val candidates = sampleCandidates()
        var state = BatchMediaExportReducer.initial(candidates)
        state = BatchMediaExportReducer.startRun(state)
        assertTrue(state.isBusy)
        assertTrue(state.phase is BatchExportPhase.Running)

        // Mutations ignored while running
        val attemptedFilter = BatchMediaExportReducer.setFilter(state, BatchExportFilter.FILES)
        assertEquals(BatchExportFilter.ALL, attemptedFilter.filter)
        val attemptedClear = BatchMediaExportReducer.clearSelection(state)
        assertEquals(state.selectedIds, attemptedClear.selectedIds)

        state = BatchMediaExportReducer.requestCancel(state)
        assertTrue(state.phase is BatchExportPhase.Cancelling)

        val summary = BatchExportSummary(
            mode = BatchExportMode.DIRECTORY_SAF,
            cancelled = false,
            totalRequested = 2,
            succeeded = listOf(BatchExportItemRecord(candidates[0], BatchExportItemOutcome.SUCCEEDED)),
            skipped = emptyList(),
            failed = listOf(BatchExportItemRecord(candidates[1], BatchExportItemOutcome.FAILED, "磁盘空间不足")),
        )
        state = BatchMediaExportReducer.complete(state, summary)
        assertFalse(state.isBusy)
        assertTrue(state.phase is BatchExportPhase.Completed)

        val retryState = BatchMediaExportReducer.selectFailedForRetry(state)
        assertEquals(BatchExportPhase.Idle, retryState.phase)
        assertEquals(setOf("2"), retryState.selectedIds)
    }

    @Test
    fun coordinatorTracksProgressMixedOutcomesAndFailureCleanups() = runBlocking {
        val candidates = sampleCandidates()
        val progressEvents = mutableListOf<BatchExportProgress>()
        val cleanedIds = mutableListOf<String>()

        val summary = BatchMediaExportCoordinator.run(
            candidates = candidates,
            mode = BatchExportMode.GALLERY_MEDIA_STORE,
            onProgress = { progressEvents.add(it) },
        ) { candidate, registerCleanup ->
            registerCleanup { cleanedIds.add(candidate.id) }
            when (candidate.id) {
                "1" -> BatchExportActionResult.Succeeded
                "2" -> BatchExportActionResult.Failed("写入相册失败")
                "4" -> throw IllegalStateException("媒体解码损坏")
                else -> error("FILE candidate should be skipped automatically in MediaStore mode")
            }
        }

        assertFalse(summary.cancelled)
        assertEquals(4, summary.totalRequested)
        assertEquals(1, summary.succeededCount)
        assertEquals(1, summary.skippedCount)
        assertEquals(2, summary.failedCount)

        assertEquals(listOf("1"), summary.succeeded.map { it.candidate.id })
        assertEquals(listOf("3"), summary.skipped.map { it.candidate.id })
        assertEquals(BatchMediaExportCoordinator.MEDIA_STORE_FILE_SKIP_REASON, summary.skipped.first().detail)
        assertEquals(listOf("2", "4"), summary.failed.map { it.candidate.id })
        assertEquals("写入相册失败", summary.failed[0].detail)
        assertEquals("媒体解码损坏", summary.failed[1].detail)

        // Cleanup invoked ONLY for failed items ("2" and "4"), never for succeeded item ("1")
        assertEquals(listOf("2", "4"), cleanedIds)

        // Progress tracked smoothly to 100%
        assertTrue(progressEvents.isNotEmpty())
        val last = progressEvents.last()
        assertEquals(4, last.currentIndex)
        assertEquals(4, last.totalCount)
        assertEquals(1f, last.fraction, 0.001f)
        assertEquals(1, last.succeededCount)
        assertEquals(1, last.skippedCount)
        assertEquals(2, last.failedCount)
    }

    @Test
    fun coordinatorRunsCleanupOnCancellationAndReportsCancelledSummary() = runBlocking {
        val candidates = sampleCandidates().take(3)
        val cleaned = mutableListOf<String>()
        var readySummary: BatchExportSummary? = null

        var caughtCancel = false
        try {
            BatchMediaExportCoordinator.run(
                candidates = candidates,
                mode = BatchExportMode.DIRECTORY_SAF,
                onSummaryReady = { readySummary = it },
            ) { candidate, registerCleanup ->
                registerCleanup { cleaned.add("partial:${candidate.id}") }
                if (candidate.id == "1") {
                    BatchExportActionResult.Succeeded
                } else {
                    throw CancellationException("user cancelled mid-stream")
                }
            }
        } catch (_: CancellationException) {
            caughtCancel = true
        }

        assertTrue(caughtCancel)
        assertEquals(listOf("partial:2"), cleaned)
        assertTrue(readySummary != null)
        assertTrue(readySummary!!.cancelled)
        assertEquals(1, readySummary!!.succeededCount)
        assertEquals(0, readySummary!!.failedCount)
        assertEquals(3, readySummary!!.totalRequested)
    }

    @Test
    fun cooperativeCancelStopsBeforeNextItem() = runBlocking {
        val candidates = sampleCandidates()
        var cancelRequested = false
        val visited = mutableListOf<String>()

        val summary = BatchMediaExportCoordinator.run(
            candidates = candidates,
            mode = BatchExportMode.DIRECTORY_SAF,
            isCancelled = { cancelRequested },
        ) { candidate, _ ->
            visited.add(candidate.id)
            if (candidate.id == "2") cancelRequested = true
            BatchExportActionResult.Succeeded
        }

        assertTrue(summary.cancelled)
        assertEquals(listOf("1", "2"), visited)
        assertEquals(2, summary.succeededCount)
    }

    @Test
    fun uniqueSafeFileNameSanitizesAndDeduplicates() {
        val used = mutableSetOf<String>()
        val first = BatchMediaExportReducer.uniqueSafeFileName("a/b:c*?.pdf", "file", "bin", used)
        val second = BatchMediaExportReducer.uniqueSafeFileName("a/b:c*?.pdf", "file", "bin", used)
        val blank = BatchMediaExportReducer.uniqueSafeFileName("...", "litetalk_9", "jpg", used)
        assertEquals("a_b_c__.pdf", first)
        assertEquals("a_b_c___2.pdf", second)
        assertEquals("litetalk_9.jpg", blank)
    }

    @Test
    fun forceCompleteCancelledUnsticksCancellingWhenCoordinatorNeverStarted() = runBlocking {
        val candidates = sampleCandidates()
        var state = BatchMediaExportReducer.initial(candidates)
        state = BatchMediaExportReducer.startRun(state)
        state = BatchMediaExportReducer.requestCancel(state)
        assertTrue(state.phase is BatchExportPhase.Cancelling)
        state = BatchMediaExportReducer.forceCompleteCancelled(state)
        assertFalse(state.isBusy)
        val completed = state.phase as BatchExportPhase.Completed
        assertTrue(completed.summary.cancelled)
        assertEquals(3, completed.summary.totalRequested)
        assertEquals(0, completed.summary.processedCount)
    }

    @Test
    fun coordinatorRecordsCleanupFailuresInSummary() = runBlocking {
        val candidates = sampleCandidates().take(1)
        val summary = BatchMediaExportCoordinator.run(
            candidates = candidates,
            mode = BatchExportMode.DIRECTORY_SAF,
        ) { _, registerCleanup ->
            registerCleanup { throw IllegalStateException("provider refused deleteDocument") }
            BatchExportActionResult.Failed("目标文件写入失败")
        }
        assertEquals(1, summary.failedCount)
        assertEquals(1, summary.cleanupFailures.size)
        assertTrue(summary.cleanupFailures.single().contains("provider refused deleteDocument"))
        assertTrue(summary.cleanupFailures.single().contains(candidates[0].displayName))
    }

    @Test
    fun mediaStorePermissionPolicyCoversApi26to28AndModernAndroid() {
        assertTrue(BatchMediaExportIo.requiresLegacyStoragePermission(26))
        assertTrue(BatchMediaExportIo.requiresLegacyStoragePermission(28))
        assertFalse(BatchMediaExportIo.requiresLegacyStoragePermission(29))
        assertFalse(BatchMediaExportIo.requiresLegacyStoragePermission(36))
        assertFalse(BatchMediaExportIo.canWriteMediaStore(28, legacyPermissionGranted = false))
        assertTrue(BatchMediaExportIo.canWriteMediaStore(28, legacyPermissionGranted = true))
        assertTrue(BatchMediaExportIo.canWriteMediaStore(29, legacyPermissionGranted = false))
    }

    @Test
    fun withoutMediaLeaseOnlySafeFileCandidatesRemainAvailable() {
        val all = sampleCandidates()
        assertEquals(all, BatchMediaExportReducer.exportableCandidates(all, mediaReadAvailable = true))
        val filesOnly = BatchMediaExportReducer.exportableCandidates(all, mediaReadAvailable = false)
        assertEquals(listOf("3"), filesOnly.map { it.id })
        assertTrue(filesOnly.all { it.type == BatchExportMediaType.FILE })
    }
}
