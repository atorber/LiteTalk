package dev.agentwechat.litetalk.workspace

import dev.agentwechat.litetalk.chat.ChatRow
import dev.agentwechat.litetalk.native.MessageFileReader
import dev.agentwechat.litetalk.settings.AutoDownloadPolicy
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 有界自动下载预取的候选选择（纯逻辑）：阈值过滤、去重、上限、撤回 / 上传中跳过。
 * 不发网络、不碰 Android 上下文，也不需要 Compose 规则。
 */
class AutoDownloadPrefetchTest {
    private fun row(
        id: String,
        timestamp: Long,
        payload: JSONObject,
        outgoing: Boolean = false,
    ) = ChatRow(id = id, body = "body $id", outgoing = outgoing, timestamp = timestamp, payload = payload.toString())

    private fun file(id: String, timestamp: Long, byteCount: Long, extra: JSONObject? = null): ChatRow {
        val attached = JSONObject().put("byteCount", byteCount)
        extra?.let { attached.put("extra", it) }
        return row(id, timestamp, JSONObject().put("attachedFile", attached))
    }

    @Test
    fun thresholdFiltersUnknownAndOversizedAttachments() {
        val oneMb = 1024L * 1024L
        val rows = listOf(
            file("small", 100, 900 * 1024L),
            file("oversize", 101, 2 * oneMb),
            // 图片 / 语音投影当前不带 byteCount：未知大小不预取。
            row("image", 102, JSONObject().put("attachedImage", JSONObject().put("variants", 1))),
            row("voice", 103, JSONObject().put("attachedVoice", JSONObject().put("durationMS", 3000))),
            file("zero", 104, 0),
        )
        val picked = AutoDownloadPrefetch.selectCandidates(rows, oneMb, emptySet())
        assertEquals(listOf("small"), picked.map { it.id })
    }

    @Test
    fun singleFileCapAlwaysWinsOverAccountThreshold() {
        // 账号阈值远大于单文件上限时，有效阈值是 min(阈值, MessageFileReader.MAX_BYTES)。
        val max = AutoDownloadPolicy.clamp(512L * 1024L * 1024L)
        assertTrue(max > MessageFileReader.MAX_BYTES)
        val rows = listOf(
            file("under-cap", 100, MessageFileReader.MAX_BYTES - 1),
            file("over-cap", 101, MessageFileReader.MAX_BYTES + 1),
        )
        val picked = AutoDownloadPrefetch.selectCandidates(rows, max, emptySet())
        assertEquals(listOf("under-cap"), picked.map { it.id })
    }

    @Test
    fun disabledThresholdReturnsNothing() {
        val rows = listOf(file("a", 100, 10))
        assertTrue(AutoDownloadPrefetch.selectCandidates(rows, 0L, emptySet()).isEmpty())
        assertTrue(AutoDownloadPrefetch.selectCandidates(rows, -5L, emptySet()).isEmpty())
    }

    @Test
    fun seenRowsAndDuplicatesAreSkipped() {
        val rows = listOf(
            file("seen", 100, 10),
            file("fresh", 101, 10),
            // 同一 id 重复出现（不同时间戳）只取一次。
            file("fresh", 102, 10),
        )
        val picked = AutoDownloadPrefetch.selectCandidates(rows, 1024L * 1024L, setOf("seen"))
        assertEquals(listOf("fresh"), picked.map { it.id })
    }

    @Test
    fun limitCapsSelection() {
        val rows = (0 until 4).map { file("row$it", 100 + it.toLong(), 10) }
        assertEquals(2, AutoDownloadPrefetch.selectCandidates(rows, 1024L * 1024L, emptySet(), limit = 2).size)
        assertTrue(AutoDownloadPrefetch.selectCandidates(rows, 1024L * 1024L, emptySet(), limit = 0).isEmpty())
    }

    @Test
    fun newestRowsWinAndOrderIsNewestFirst() {
        val rows = listOf(
            file("oldest", 100, 10),
            file("middle", 101, 10),
            file("newest", 102, 10),
        )
        val picked = AutoDownloadPrefetch.selectCandidates(rows, 1024L * 1024L, emptySet(), limit = 2)
        assertEquals(listOf("newest", "middle"), picked.map { it.id })
    }

    @Test
    fun recalledUploadingAndStreamingRowsAreSkipped() {
        val rows = listOf(
            row("recalled", 100, JSONObject().put("recalled", true).put("attachedFile", JSONObject().put("byteCount", 5))),
            row("uploading", 101, JSONObject().put("attachedFile", JSONObject().put("byteCount", 5).put("uploading", true))),
            row("streaming", 102, JSONObject().put("attachedVoice", JSONObject().put("byteCount", 5).put("streamState", "progress"))),
            file("ready", 103, 5),
        )
        val picked = AutoDownloadPrefetch.selectCandidates(rows, 1024L * 1024L, emptySet())
        assertEquals(listOf("ready"), picked.map { it.id })
    }

    @Test
    fun attachmentByteCountOnlyTrustsPositiveNumbersOnAttachmentObjects() {
        assertEquals(7L, AutoDownloadPrefetch.attachmentByteCount(file("a", 100, 7)))
        // 文本型 / 负数 / 0 都是未知。
        assertEquals(null, AutoDownloadPrefetch.attachmentByteCount(row("t", 100, JSONObject().put("attachedFile", JSONObject().put("byteCount", "7000")))))
        assertEquals(null, AutoDownloadPrefetch.attachmentByteCount(row("n", 101, JSONObject().put("attachedFile", JSONObject().put("byteCount", -1)))))
        assertEquals(null, AutoDownloadPrefetch.attachmentByteCount(row("none", 102, JSONObject().put("body", "text only"))))
    }
}
