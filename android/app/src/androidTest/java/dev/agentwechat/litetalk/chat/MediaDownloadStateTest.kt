package dev.agentwechat.litetalk.chat

import dev.agentwechat.litetalk.native.MessageFileReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 统一下载状态机的全部转移、取消、失败重试、unavailable 与本地可读提示。 */
class MediaDownloadStateTest {
    private fun step(
        state: MediaDownloadState,
        vararg events: MediaDownloadEvent,
    ): MediaDownloadState = events.fold(state) { current, event -> MediaDownloadMachine.reduce(current, event) }

    @Test
    fun initialIsReadyAndDownloadable() {
        val state = MediaDownloadState()
        assertEquals(MediaDownloadPhase.READY, state.phase)
        assertTrue(state.canStart)
        assertFalse(state.busy)
        assertFalse(state.canCancel)
        assertNull(state.progress)
        assertEquals("下载", state.label)
    }

    @Test
    fun beginWithoutProgressIsPendingAndWithProgressIsDownloading() {
        val pending = MediaDownloadMachine.reduce(MediaDownloadState(), MediaDownloadEvent.BeginDownload())
        assertEquals(MediaDownloadPhase.PENDING, pending.phase)
        assertTrue(pending.busy)
        assertTrue(pending.canCancel)
        assertEquals("准备下载…", pending.label)

        val downloading = step(pending, MediaDownloadEvent.BeginDownload(progress = 0.25f))
        assertEquals(MediaDownloadPhase.DOWNLOADING, downloading.phase)
        assertEquals(0.25f, downloading.progress!!, 0.0001f)
        assertEquals("下载中 25%", downloading.label)
    }

    @Test
    fun progressMovesPendingToDownloadingAndClamps() {
        val pending = step(MediaDownloadState(), MediaDownloadEvent.BeginDownload())
        val low = step(pending, MediaDownloadEvent.Progress(-1f))
        assertEquals(MediaDownloadPhase.DOWNLOADING, low.phase)
        assertEquals(0f, low.progress!!, 0.0001f)
        val high = step(low, MediaDownloadEvent.Progress(9f))
        assertEquals(1f, high.progress!!, 0.0001f)
        val ignored = step(MediaDownloadState(), MediaDownloadEvent.Progress(0.5f))
        assertEquals(MediaDownloadPhase.READY, ignored.phase)
        assertNull(ignored.progress)
    }

    @Test
    fun verifiedReturnsToReadyWithDetail() {
        val downloading = step(
            MediaDownloadState(),
            MediaDownloadEvent.BeginDownload(0.4f),
        )
        // 下载中收到的 Progress 只更新进度：phase 仍是 DOWNLOADING、error 仍为空、detail 不变。
        val mid = step(downloading, MediaDownloadEvent.Progress(0.9f))
        assertEquals(MediaDownloadPhase.DOWNLOADING, mid.phase)
        assertEquals(0.9f, mid.progress!!, 0.0001f)
        assertEquals("下载中 90%", mid.label)
        assertNull(mid.error)
        assertEquals(downloading.detail, mid.detail)
        assertTrue(mid.busy)
        assertTrue(mid.canCancel)
        // 分数在 0..1 之外时被钳制而不是透传。
        assertEquals(0f, step(mid, MediaDownloadEvent.Progress(-0.5f)).progress!!, 0.0001f)
        assertEquals(1f, step(mid, MediaDownloadEvent.Progress(1.5f)).progress!!, 0.0001f)
        val verified = step(downloading, MediaDownloadEvent.DownloadVerified)
        assertEquals(MediaDownloadPhase.READY, verified.phase)
        assertEquals("已下载并校验", verified.detail)
        assertNull(verified.error)
        assertNull(verified.progress)
    }

    @Test
    fun savingLifecycle() {
        val saving = step(MediaDownloadState(), MediaDownloadEvent.BeginSaving)
        assertEquals(MediaDownloadPhase.SAVING, saving.phase)
        assertTrue(saving.busy)
        assertTrue(saving.canCancel)
        assertEquals("保存中…", saving.label)
        val saved = step(saving, MediaDownloadEvent.Saved)
        assertEquals(MediaDownloadPhase.READY, saved.phase)
        assertEquals("已保存到所选位置", saved.detail)
        assertTrue(saved.canStart)
        // 保存事件在错误状态下不生效。
        val failed = step(
            MediaDownloadState(),
            MediaDownloadEvent.BeginDownload(),
            MediaDownloadEvent.Fail("x"),
        )
        assertEquals(MediaDownloadPhase.FAILED, step(failed, MediaDownloadEvent.Saved).phase)
        // 进行中的下载不能被另存为打断。
        val downloading = step(MediaDownloadState(), MediaDownloadEvent.BeginDownload(0.4f))
        assertEquals(MediaDownloadPhase.DOWNLOADING, step(downloading, MediaDownloadEvent.BeginSaving).phase)
    }

    @Test
    fun saveFailureCanBeRetriedWithoutRedownloading() {
        val failedSave = step(
            MediaDownloadState(),
            MediaDownloadEvent.BeginSaving,
            MediaDownloadEvent.Fail("导出失败"),
        )
        assertEquals(MediaDownloadPhase.FAILED, failedSave.phase)
        assertEquals("导出失败", failedSave.error)
        assertFalse(failedSave.busy)
        // 重试保存直接回到 saving（是否需要重新下载由对话框按临时文件是否还在决定）。
        val retried = step(failedSave, MediaDownloadEvent.BeginSaving)
        assertEquals(MediaDownloadPhase.SAVING, retried.phase)
        assertNull(retried.error)
        assertEquals(MediaDownloadPhase.READY, step(retried, MediaDownloadEvent.Saved).phase)
    }

    @Test
    fun cancelOnlyWhileBusyAndClearsProgress() {
        val downloading = step(
            MediaDownloadState(),
            MediaDownloadEvent.BeginDownload(0.6f),
        )
        val cancelled = step(downloading, MediaDownloadEvent.Cancel)
        assertEquals(MediaDownloadPhase.READY, cancelled.phase)
        assertNull(cancelled.progress)
        assertEquals("已取消", cancelled.detail)
        assertTrue(cancelled.canStart)
        // 空闲状态下的取消不改写 detail。
        val idle = step(cancelled, MediaDownloadEvent.Cancel)
        assertEquals("已取消", idle.detail)
        // 取消后旧进度不能把状态又拉回下载中。
        assertEquals(MediaDownloadPhase.READY, step(cancelled, MediaDownloadEvent.Progress(0.9f)).phase)
    }

    @Test
    fun failureKeepsReadableErrorAndRetryStartsAgain() {
        val failed = step(
            MediaDownloadState(),
            MediaDownloadEvent.BeginDownload(),
            MediaDownloadEvent.Fail("文件下载或校验失败，请稍后重试。"),
        )
        assertEquals(MediaDownloadPhase.FAILED, failed.phase)
        assertFalse(failed.busy)
        assertTrue(failed.canStart)
        assertEquals("重试", failed.label)
        assertEquals("文件下载或校验失败，请稍后重试。", failed.error)

        val retried = step(failed, MediaDownloadEvent.BeginDownload())
        assertEquals(MediaDownloadPhase.PENDING, retried.phase)
        assertNull(retried.error)
        assertEquals("准备下载…", retried.label)
    }

    @Test
    fun unavailableIgnoresStartUntilReset() {
        val unavailable = step(
            MediaDownloadState(),
            MediaDownloadEvent.Unavailable("此消息没有可下载的文件。"),
        )
        assertEquals(MediaDownloadPhase.UNAVAILABLE, unavailable.phase)
        assertEquals("此消息没有可下载的文件。", unavailable.unavailableReason)
        assertFalse(unavailable.canStart)
        assertFalse(unavailable.busy)
        assertEquals("不可下载", unavailable.label)
        val attempted = step(unavailable, MediaDownloadEvent.BeginDownload())
        assertEquals(MediaDownloadPhase.UNAVAILABLE, attempted.phase)
        assertEquals(MediaDownloadPhase.READY, step(unavailable, MediaDownloadEvent.Reset).phase)
        assertNull(step(unavailable, MediaDownloadEvent.Reset).unavailableReason)
    }

    @Test
    fun duplicateBeginAndFailAreIgnored() {
        val downloading = step(
            MediaDownloadState(),
            MediaDownloadEvent.BeginDownload(0.3f),
            MediaDownloadEvent.BeginDownload(0.9f),
        )
        assertEquals(MediaDownloadPhase.DOWNLOADING, downloading.phase)
        assertEquals(0.3f, downloading.progress!!, 0.0001f)
        val verified = step(downloading, MediaDownloadEvent.DownloadVerified)
        assertEquals(MediaDownloadPhase.READY, verified.phase)
        // 完成后的 Fail 不能把成功改回失败。
        assertEquals(MediaDownloadPhase.READY, step(verified, MediaDownloadEvent.Fail("late")).phase)
        // 校验后的文件可以另存为。
        assertEquals(MediaDownloadPhase.SAVING, step(verified, MediaDownloadEvent.BeginSaving).phase)
    }

    @Test
    fun precheckRejectsUnusablePayloadsWithReadableReasons() {
        assertTrue(MediaDownloadPrecheck.evaluate("not json") is MediaDownloadAvailability.Unavailable)
        assertTrue(MediaDownloadPrecheck.evaluate(null) is MediaDownloadAvailability.Unavailable)
        assertTrue(
            MediaDownloadPrecheck.evaluate("""{"recalled":true,"attachedFile":{}}""")
                is MediaDownloadAvailability.Unavailable,
        )
        assertTrue(
            MediaDownloadPrecheck.evaluate("""{"attachedFile":{"byteCount":10}}""")
                is MediaDownloadAvailability.Unavailable,
        )
        assertTrue(
            MediaDownloadPrecheck.evaluate(
                """{"attachedFile":{"byteCount":10,"protectedPacket":"abc","uploading":true}}""",
            ) is MediaDownloadAvailability.Unavailable,
        )
        assertTrue(
            MediaDownloadPrecheck.evaluate("""{"attachedFile":{"byteCount":0,"protectedPacket":"abc"}}""")
                is MediaDownloadAvailability.Unavailable,
        )
        assertTrue(
            MediaDownloadPrecheck.evaluate(
                """{"attachedFile":{"byteCount":${MessageFileReader.MAX_BYTES + 1},"protectedPacket":"abc"}}""",
            ) is MediaDownloadAvailability.Unavailable,
        )
        assertEquals(
            MediaDownloadAvailability.Ready,
            MediaDownloadPrecheck.evaluate(
                """{"attachedFile":{"byteCount":${MessageFileReader.MAX_BYTES},"protectedPacket":"abc"}}""",
            ),
        )
        assertEquals(
            MediaDownloadAvailability.Ready,
            MediaDownloadPrecheck.evaluate(
                """{"attachedFile":{"byteCount":10,"protectedPacket":"abc","uploading":false}}""",
            ),
        )
    }

    @Test
    fun fileDialogPrimaryActionFollowsDownloadAndSaveSteps() {
        val ready = MediaDownloadState()
        assertEquals(MediaFileAction.DOWNLOAD, mediaFileAction(ready, hasResult = false, hasDestination = false))
        assertEquals(MediaFileAction.CHOOSE_DESTINATION, mediaFileAction(ready, hasResult = true, hasDestination = false))
        assertEquals(MediaFileAction.EXPORT, mediaFileAction(ready, hasResult = true, hasDestination = true))
        // 空闲状态下收到 Fail 不应把按钮变成「重试」；只有下载中失败才进入 failed。
        val strayFail = MediaDownloadMachine.reduce(ready, MediaDownloadEvent.Fail("x"))
        assertEquals(MediaDownloadPhase.READY, strayFail.phase)
        val failed = step(
            ready,
            MediaDownloadEvent.BeginDownload(),
            MediaDownloadEvent.Fail("x"),
        )
        assertEquals(MediaFileAction.RETRY, mediaFileAction(failed, hasResult = false, hasDestination = false))
        val saving = MediaDownloadMachine.reduce(ready, MediaDownloadEvent.BeginSaving)
        assertEquals(MediaFileAction.BLOCKED, mediaFileAction(saving, hasResult = true, hasDestination = true))
        val unavailable = MediaDownloadMachine.reduce(ready, MediaDownloadEvent.Unavailable("x"))
        assertEquals(MediaFileAction.BLOCKED, mediaFileAction(unavailable, hasResult = false, hasDestination = false))
        assertFalse(MediaFileAction.BLOCKED.enabled)
        assertEquals("另存为", MediaFileAction.CHOOSE_DESTINATION.label)
    }
}
