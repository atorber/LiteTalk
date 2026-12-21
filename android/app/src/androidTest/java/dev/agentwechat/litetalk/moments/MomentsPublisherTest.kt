package dev.agentwechat.litetalk.moments

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 发表状态机测试：真 transport 换成假实现，台账用内存 journal。
 *
 * 项目没有 kotlinx-coroutines-test，因此统一 runBlocking + 手动 join：
 * `MomentsPublisher.submit` 在 scope 上 launch，测试等它的子 Job 结束再断言。
 */
class MomentsPublisherTest {
    private val account = "wxid_me"
    private val operation = "11111111-2222-3333-4444-555555555555"
    private val postID = "1234567890123456789"

    private class MemoryJournal : MomentsPublishJournal {
        var stored: String? = null
        var writes = 0

        override fun read(): JSONObject? = stored?.let { JSONObject(it) }

        override fun write(value: JSONObject) {
            writes += 1
            stored = value.toString()
        }

        fun pending(): JSONObject? = stored?.let { JSONObject(it).optJSONObject("pending") }
    }

    /** 记录调用次数的假通道；respond 由各个用例决定返回值或抛异常。 */
    private class FakeTransport(private val respond: (JSONObject) -> JSONObject?) : MomentsPublishTransport {
        var calls = 0
        var lastIntent: JSONObject? = null
        var lastMedia: List<ByteArray> = emptyList()

        override suspend fun publish(intent: JSONObject, media: List<ByteArray>): JSONObject? {
            calls += 1
            lastIntent = intent
            lastMedia = media
            return respond(intent)
        }
    }

    private class Rig(respond: (JSONObject) -> JSONObject? = { null }) {
        val journal = MemoryJournal()
        val transport = FakeTransport(respond)
        val ledger = MomentsPublishLedger("wxid_me", journal)
        var now: Long = 1_700_000_000L
        val publisher = MomentsPublisher(
            account = "wxid_me",
            ledger = ledger,
            transport = transport,
            platformContext = { JSONObject().put("osVersion", "14").put("hwModel", "Pixel") },
            now = { now },
        )

        fun submit(
            scope: CoroutineScope,
            text: String = "正文",
            images: List<ByteArray> = emptyList(),
            video: MomentsVideoDraft? = null,
            visibility: String = "friends",
            visibleUsers: List<String> = emptyList(),
            hiddenUsers: List<String> = emptyList(),
            remindUsers: List<String> = emptyList(),
        ) {
            publisher.submit(scope, text, images, video, visibility, visibleUsers, hiddenUsers, remindUsers)
        }
    }

    /**
     * 等待 submit 内部 launch 的子 Job 结束。必须在 runBlocking 里、submit 之后立刻调用：
     * runBlocking 的 dispatcher 只有在本函数挂起时才会真正跑那个子协程。
     */
    private suspend fun drain(scope: CoroutineScope) {
        scope.coroutineContext.job.children.toList().forEach { it.join() }
    }

    // ---- 成功路径 ----

    @Test
    fun acceptedReplyClearsTheLedgerAndMarksAccepted() = runBlocking {
        val rig = Rig { intent -> acceptedReply(intent) }
        val scope = CoroutineScope(coroutineContext)
        rig.submit(scope)
        drain(scope)

        assertTrue(rig.publisher.accepted)
        assertFalse(rig.publisher.busy)
        assertNull(rig.publisher.error)
        assertEquals("朋友圈已发布。", rig.publisher.notice)
        // 只有 accepted 才清台账，且通道只被调用一次。
        assertNull(rig.ledger.pending)
        assertNull(rig.journal.pending())
        assertEquals(1, rig.transport.calls)
        assertFalse(rig.publisher.locked)
    }

    @Test
    fun acceptedReplyPublishesTheIntendedIntentAndMedia() = runBlocking {
        val rig = Rig { intent -> acceptedReply(intent) }
        val scope = CoroutineScope(coroutineContext)
        val images = listOf(jpegBytes(8 * 1024), jpegBytes(6 * 1024))
        rig.submit(scope, text = "今天天气不错", images = images, visibility = "friends")
        drain(scope)

        val intent = requireNotNull(rig.transport.lastIntent)
        assertEquals(account, intent.getString("account"))
        assertEquals("今天天气不错", intent.getString("content"))
        assertEquals("images", intent.getString("mediaKind"))
        assertEquals("friends", intent.getString("visibility"))
        assertTrue(MomentsPublish.OPERATION.matches(intent.getString("operation")))
        assertEquals(1_700_000_000L, intent.getLong("createdAt"))
        assertTrue(intent.has("platformContext"))
        assertEquals(2, rig.transport.lastMedia.size)
        assertTrue(images[0].contentEquals(rig.transport.lastMedia[0]))
    }

    // ---- 未提交 / 结果未知 ----

    @Test
    fun nullReplyIsTreatedAsNotSubmittedAndKeepsTheDraft() = runBlocking {
        val rig = Rig { _ -> null }
        val scope = CoroutineScope(coroutineContext)
        rig.submit(scope)
        drain(scope)

        assertFalse(rig.publisher.accepted)
        assertFalse(rig.publisher.busy)
        assertEquals("未提交；草稿已保留。", rig.publisher.error)
        assertEquals(1, rig.transport.calls)
        // 没有提交成功就不清台账：pending 保留，入口锁定。
        assertEquals("not_submitted", requireNotNull(rig.ledger.pending).getString("phase"))
        assertTrue(rig.publisher.locked)
        // 用户核对后可以解锁，草稿侧不被自动清空。
        rig.publisher.unlockConfirmed()
        assertFalse(rig.publisher.locked)
        assertNull(rig.ledger.pending)
        assertEquals("已解除发表锁定。", rig.publisher.notice)
    }

    @Test
    fun throwingTransportLocksTheEntryAsNeedsReviewAndNeverRetries() = runBlocking {
        val rig = Rig { throw IllegalStateException("bridge died") }
        val scope = CoroutineScope(coroutineContext)
        rig.submit(scope)
        drain(scope)

        assertFalse(rig.publisher.accepted)
        assertFalse(rig.publisher.busy)
        assertNotNull(rig.publisher.error)
        assertEquals(1, rig.transport.calls)
        // 结果未知：记录必须留在 needs_review，入口锁定，绝不自动重发。
        assertEquals("needs_review", requireNotNull(rig.ledger.pending).getString("phase"))
        // 本次提交没有图片/视频：台账里的媒体数必须与 intent 的 imageCount 一致。
        assertEquals(
            rig.transport.lastIntent!!.getInt("imageCount"),
            rig.ledger.pending!!.getInt("mediaCount"),
        )
        assertTrue(rig.publisher.locked)

        // 再点一次也不会打到通道。
        rig.submit(scope)
        drain(scope)
        assertEquals(1, rig.transport.calls)
    }

    @Test
    fun needsReviewReplyLocksUntilTheUserConfirms() = runBlocking {
        val rig = Rig { intent -> needsReviewReply(intent) }
        val scope = CoroutineScope(coroutineContext)
        rig.submit(scope)
        drain(scope)

        assertFalse(rig.publisher.accepted)
        assertEquals(1, rig.transport.calls)
        assertEquals("needs_review", requireNotNull(rig.ledger.pending).getString("phase"))
        assertTrue(rig.publisher.locked)
        assertNotNull(rig.publisher.error)

        rig.publisher.unlockConfirmed()
        assertFalse(rig.publisher.locked)
        assertFalse(rig.publisher.busy)
        assertNull(rig.publisher.error)
        assertEquals("已解除发表锁定。", rig.publisher.notice)
    }

    @Test
    fun submitIsRefusedWhileAPendingRecordExists() = runBlocking {
        val rig = Rig { intent -> acceptedReply(intent) }
        assertTrue(rig.ledger.reserve(operation, publishIntent(), 0))
        val scope = CoroutineScope(coroutineContext)
        rig.submit(scope)
        drain(scope)

        assertEquals(0, rig.transport.calls)
        assertFalse(rig.publisher.accepted)
        assertEquals("当前账号有一条发表结果尚待核对，已暂停新的发表。", rig.publisher.error)
        assertEquals(operation, requireNotNull(rig.ledger.pending).getString("operation"))
    }

    // ---- 提交前的本地校验：全都不允许打到通道 ----

    @Test
    fun blankTextWithoutMediaIsRejectedBeforeAnyTransportCall() = runBlocking {
        val rig = Rig { intent -> acceptedReply(intent) }
        val scope = CoroutineScope(coroutineContext)
        rig.submit(scope, text = "   ")
        drain(scope)

        assertEquals(0, rig.transport.calls)
        assertEquals("请输入正文，或选择图片/视频后再发表。", rig.publisher.error)
        assertNull(rig.ledger.pending)
        assertEquals(0, rig.journal.writes)
    }

    @Test
    fun tooManyImagesAreRejectedBeforeAnyTransportCall() = runBlocking {
        val rig = Rig { intent -> acceptedReply(intent) }
        val scope = CoroutineScope(coroutineContext)
        val images = List(MomentsPublish.MAX_IMAGES + 1) { jpegBytes(4 * 1024) }
        rig.submit(scope, text = "", images = images)
        drain(scope)

        assertEquals(0, rig.transport.calls)
        assertEquals("一条动态最多 9 张图片。", rig.publisher.error)
        assertNull(rig.ledger.pending)
    }

    @Test
    fun imagesAndVideoTogetherAreRejectedBeforeAnyTransportCall() = runBlocking {
        val rig = Rig { intent -> acceptedReply(intent) }
        val scope = CoroutineScope(coroutineContext)
        rig.submit(scope, text = "混发", images = listOf(jpegBytes(4 * 1024)), video = videoDraft())
        drain(scope)

        assertEquals(0, rig.transport.calls)
        assertEquals("不支持同一条动态同时带图片和视频。", rig.publisher.error)
        assertNull(rig.ledger.pending)
    }

    @Test
    fun visibleToWithoutAnAudienceIsRejectedBeforeAnyTransportCall() = runBlocking {
        val rig = Rig { intent -> acceptedReply(intent) }
        val scope = CoroutineScope(coroutineContext)
        rig.submit(scope, visibility = "visible_to")
        drain(scope)

        assertEquals(0, rig.transport.calls)
        assertEquals("部分可见需要至少选择一位联系人。", rig.publisher.error)
        assertNull(rig.ledger.pending)

        val hidden = Rig { intent -> acceptedReply(intent) }
        hidden.submit(scope, visibility = "hidden_from")
        drain(scope)
        assertEquals(0, hidden.transport.calls)
        assertEquals("不给谁看需要至少选择一位联系人。", hidden.publisher.error)
    }

    @Test
    fun onlyMeWithRemindUsersIsRejectedBeforeAnyTransportCall() = runBlocking {
        val rig = Rig { intent -> acceptedReply(intent) }
        val scope = CoroutineScope(coroutineContext)
        rig.submit(scope, visibility = "only_me", remindUsers = listOf("wxid_friend"))
        drain(scope)

        assertEquals(0, rig.transport.calls)
        assertEquals("仅自己可见时不能提醒他人。", rig.publisher.error)
    }

    @Test
    fun mediaThatIsNotAJpegIsRejectedBeforeAnyTransportCall() = runBlocking {
        val rig = Rig { intent -> acceptedReply(intent) }
        val scope = CoroutineScope(coroutineContext)
        rig.submit(scope, text = "", images = listOf(ByteArray(8 * 1024)))
        drain(scope)

        assertEquals(0, rig.transport.calls)
        assertEquals("图片必须重新编码为 JPEG 后才能发表。", rig.publisher.error)
    }

    @Test
    fun videoBeyondTheDurationLimitIsRejectedBeforeAnyTransportCall() = runBlocking {
        val rig = Rig { intent -> acceptedReply(intent) }
        val scope = CoroutineScope(coroutineContext)
        rig.submit(scope, text = "", video = videoDraft(seconds = MomentsPublish.MAX_VIDEO_SECONDS + 1))
        drain(scope)

        assertEquals(0, rig.transport.calls)
        assertEquals("视频需在 1–120 秒之间。", rig.publisher.error)
    }

    @Test
    fun videoPressRunsOnceWithMovieAndPoster() = runBlocking {
        val rig = Rig { intent -> acceptedReply(intent) }
        val scope = CoroutineScope(coroutineContext)
        rig.submit(scope, text = "", video = videoDraft())
        drain(scope)

        assertTrue(rig.publisher.accepted)
        assertEquals(1, rig.transport.calls)
        assertEquals("video", requireNotNull(rig.transport.lastIntent).getString("mediaKind"))
        assertEquals(15L, requireNotNull(rig.transport.lastIntent).getLong("videoDurationSeconds"))
        // movie + poster 两个 blob。
        assertEquals(2, rig.transport.lastMedia.size)
    }

    // ---- fixtures ----

    private fun acceptedReply(intent: JSONObject): JSONObject {
        val node = JSONObject()
            .put("operation", intent.getString("operation"))
            .put("status", "accepted")
            .put("postId", postID)
            .put("momentPost", JSONObject().put("id", postID))
        return JSONObject()
            .put("kind", "moments_publish_outcome")
            .put("account", account)
            .put("momentsPublishOutcome", node)
    }

    private fun needsReviewReply(intent: JSONObject): JSONObject {
        val node = JSONObject()
            .put("operation", intent.getString("operation"))
            .put("status", "needs_review")
            .put("reason", "result_unavailable")
        return JSONObject()
            .put("kind", "moments_publish_outcome")
            .put("account", account)
            .put("momentsPublishOutcome", node)
    }

    private fun publishIntent(): JSONObject =
        MomentsPublish.intent(account, operation, 1_700_000_000L, "friends", "正文", "none", 0)

    private fun videoDraft(seconds: Int = 15): MomentsVideoDraft =
        MomentsVideoDraft(movie = mp4Bytes(64 * 1024), poster = jpegBytes(8 * 1024), seconds = seconds)

    private fun jpegBytes(size: Int): ByteArray {
        val bytes = ByteArray(size)
        for (index in bytes.indices) bytes[index] = (index % 251).toByte()
        bytes[0] = 0xFF.toByte()
        bytes[1] = 0xD8.toByte()
        bytes[2] = 0xFF.toByte()
        bytes[size - 2] = 0xFF.toByte()
        bytes[size - 1] = 0xD9.toByte()
        return bytes
    }

    private fun mp4Bytes(size: Int): ByteArray {
        val bytes = ByteArray(size)
        for (index in bytes.indices) bytes[index] = (index % 241).toByte()
        // ISO-BMFF：偏移 4..7 必须是 ftyp。
        bytes[4] = 0x66
        bytes[5] = 0x74
        bytes[6] = 0x79
        bytes[7] = 0x70
        return bytes
    }
}
