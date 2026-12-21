package dev.agentwechat.litetalk.favorites.local

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private const val TEST_ACCOUNT = "acct-publish"

private class PublishMemoryPersistence : LocalFavoritesPersistence {
    private val rows = HashMap<String, String>()
    override fun read(account: String): String? = rows[account]
    override fun write(account: String, value: String) {
        rows[account] = value
    }
}

private class MemoryPublishJournal : LocalPublishJournal {
    private val rows = HashMap<String, String>()
    var writes = 0
        private set

    override fun read(account: String): String? = rows[account]

    override fun write(account: String, value: String?) {
        writes += 1
        if (value == null) rows.remove(account) else rows[account] = value
    }
}

private class OperationSequence {
    private var value = 0
    fun next(): String = (++value).toString(16).padStart(32, '0')
}

private fun newTestStore(account: String = TEST_ACCOUNT): LocalFavoritesStore =
    LocalFavoritesStore(account, PublishMemoryPersistence())

private fun writeReceipt(
    account: String,
    outcome: String,
    id: Long? = null,
    extra: JSONObject.() -> Unit = {},
): JSONObject {
    val body = JSONObject().put("outcome", outcome)
    if (id != null) body.put("id", id)
    body.apply(extra)
    return JSONObject()
        .put("kind", "cloud_favorite_write")
        .put("account", account)
        .put("cloudFavoriteWrite", body)
}

private fun LocalPublishPreview.check(key: String): LocalPublishCheck = checks.first { it.key == key }

class LocalFavoritesPublishTest {
    @Test
    fun preflightCoversEveryRequirementAndChatRecordsStayLocalOnly() {
        val store = newTestStore()
        val favorite = store.addText("标题", "hello")
        val offline = LocalFavoritesPublish.previewFavorite(TEST_ACCOUNT, favorite, online = false, sessionReady = false)!!
        assertEquals(listOf("account", "online", "session", "content"), offline.checks.map { it.key })
        assertFalse(offline.ready)
        assertTrue(offline.check("account").ok)
        assertFalse(offline.check("online").ok)
        assertFalse(offline.check("session").ok)
        assertTrue(offline.check("content").ok)

        val noSession = LocalFavoritesPublish.previewFavorite(TEST_ACCOUNT, favorite, online = true, sessionReady = false)!!
        assertTrue(noSession.check("online").ok)
        assertFalse(noSession.check("session").ok)
        assertFalse(noSession.ready)

        val ready = LocalFavoritesPublish.previewFavorite(TEST_ACCOUNT, favorite, online = true, sessionReady = true)!!
        assertTrue(ready.ready)
        assertNull(ready.firstProblem)
        assertEquals(favorite.id, ready.sourceId)
        assertEquals(favorite.revision, ready.sourceRevision)
        assertEquals("hello", ready.text)
        assertNull(ready.address)

        val wrongAccount = LocalFavoritesPublish.previewFavorite("", favorite, online = true, sessionReady = true)!!
        assertFalse(wrongAccount.check("account").ok)
        assertFalse(wrongAccount.ready)

        val big = store.addText("长文", "x".repeat(9000))
        val bigPreview = LocalFavoritesPublish.previewFavorite(TEST_ACCOUNT, big, online = true, sessionReady = true)!!
        assertFalse(bigPreview.check("content").ok)
        assertFalse(bigPreview.ready)
        assertNotNull(bigPreview.firstProblem)

        val link = store.addLink("Example", "https://example.com/path")
        val linkPreview = LocalFavoritesPublish.previewFavorite(TEST_ACCOUNT, link, online = true, sessionReady = true)!!
        assertTrue(linkPreview.ready)
        assertEquals("https://example.com/path", linkPreview.address)

        val doc = ChatRecordDocument(
            threadId = "thread-1",
            threadTitle = "会话",
            entries = listOf(ChatRecordEntry(path = "0", depth = 0, messageId = "m1", kind = "text", text = "hi")),
        )
        val chat = store.addChatRecord("聊天记录", doc)
        assertNull(LocalFavoritesPublish.previewFavorite(TEST_ACCOUNT, chat, online = true, sessionReady = true))
        assertFalse(LocalFavoritesPublish.isCloudPublishable(chat.kind))
        assertTrue(LocalFavoritesPublish.isCloudPublishable(LocalFavoriteKind.TEXT))
        assertTrue(LocalFavoritesPublish.isCloudPublishable(LocalFavoriteKind.LINK))

        val note = store.addNote("笔记正文")
        val noUpload = LocalFavoritesPublish.previewNote(TEST_ACCOUNT, note, true, true, uploadAvailable = false)
        assertEquals(listOf("account", "online", "session", "content", "upload"), noUpload.checks.map { it.key })
        assertTrue(noUpload.check("content").ok)
        assertFalse(noUpload.check("upload").ok)
        assertFalse(noUpload.ready)
        val withUpload = LocalFavoritesPublish.previewNote(TEST_ACCOUNT, note, true, true, uploadAvailable = true)
        assertTrue(withUpload.ready)
    }

    @Test
    fun buildRequestMatchesTextLinkAndNoteCloudEnvelopes() {
        val store = newTestStore()
        val favorite = store.addText("标题", "正文")
        val textPreview = LocalFavoritesPublish.previewFavorite(TEST_ACCOUNT, favorite, true, true)!!
        val operation = "a".repeat(32)
        val textRequest = LocalFavoritesPublish.buildRequest(textPreview, operation)!!
        assertEquals(setOf("action", "account", "command"), textRequest.keys().asSequence().toSet())
        assertEquals("cloud_favorite_write", textRequest.getString("action"))
        assertEquals(TEST_ACCOUNT, textRequest.getString("account"))
        val textCommand = textRequest.getJSONObject("command")
        assertEquals(setOf("kind", "operation", "text"), textCommand.keys().asSequence().toSet())
        assertEquals("save_text", textCommand.getString("kind"))
        assertEquals(operation, textCommand.getString("operation"))
        assertEquals("正文", textCommand.getString("text"))

        val link = store.addLink("Example", "https://example.com/path")
        val linkPreview = LocalFavoritesPublish.previewFavorite(TEST_ACCOUNT, link, true, true)!!
        val linkRequest = LocalFavoritesPublish.buildRequest(linkPreview, operation)!!
        assertEquals("cloud_favorite_write", linkRequest.getString("action"))
        assertEquals(TEST_ACCOUNT, linkRequest.getString("account"))
        val linkCommand = linkRequest.getJSONObject("command")
        assertEquals(setOf("kind", "operation", "title", "address"), linkCommand.keys().asSequence().toSet())
        assertEquals("save_link", linkCommand.getString("kind"))
        assertEquals(operation, linkCommand.getString("operation"))
        assertEquals("Example", linkCommand.getString("title"))
        assertEquals("https://example.com/path", linkCommand.getString("address"))

        val note = store.addNote("笔记正文")
        val notePreview = LocalFavoritesPublish.previewNote(TEST_ACCOUNT, note, true, true, uploadAvailable = true)
        val noteRequest = LocalFavoritesPublish.buildRequest(notePreview, operation)!!
        assertFalse(noteRequest.has("action"))
        assertEquals(setOf("account", "operation", "plan"), noteRequest.keys().asSequence().toSet())
        assertEquals(TEST_ACCOUNT, noteRequest.getString("account"))
        assertEquals(operation, noteRequest.getString("operation"))
        val plan = noteRequest.getJSONObject("plan")
        assertEquals("create", plan.getString("kind"))
        val blocks = plan.getJSONArray("blocks")
        assertEquals(1, blocks.length())
        assertEquals("text", blocks.getJSONObject(0).getString("kind"))
        assertEquals("笔记正文", blocks.getJSONObject(0).getString("text"))

        assertNull(LocalFavoritesPublish.buildRequest(textPreview, "not-an-operation"))
        assertNull(LocalFavoritesPublish.buildRequest(textPreview, "A".repeat(32)))
        val offline = LocalFavoritesPublish.previewFavorite(TEST_ACCOUNT, favorite, false, false)!!
        assertNull(LocalFavoritesPublish.buildRequest(offline, operation))
    }

    @Test
    fun publishRefusesWithoutConfirmationThenSendsOnceAndClearsItsJournal() {
        val store = newTestStore()
        val favorite = store.addText("标题", "正文")
        val preview = LocalFavoritesPublish.previewFavorite(TEST_ACCOUNT, favorite, true, true)!!
        val journal = MemoryPublishJournal()
        val operations = OperationSequence()
        val publisher = LocalFavoritesPublisher(TEST_ACCOUNT, journal, operations::next)
        var calls = 0

        val unconfirmed = runBlocking {
            publisher.publish(preview, confirmed = false) {
                calls += 1
                writeReceipt(TEST_ACCOUNT, "accepted", id = 1)
            }
        }
        assertEquals(LocalPublishResult.BLOCKED, unconfirmed.outcome)
        assertEquals(0, calls)
        assertEquals(0, journal.writes)
        assertNull(journal.read(TEST_ACCOUNT))
        assertFalse(publisher.reviewLocked)

        var captured: JSONObject? = null
        val result = runBlocking {
            publisher.publish(preview, confirmed = true) { request ->
                calls += 1
                captured = JSONObject(request.toString())
                val pending = JSONObject(journal.read(TEST_ACCOUNT)!!)
                assertEquals("submitting", pending.getString("phase"))
                assertEquals(preview.kind.wire, pending.getString("kind"))
                assertEquals(preview.sourceId, pending.getString("sourceId"))
                assertEquals(preview.sourceRevision, pending.getString("sourceRevision"))
                writeReceipt(TEST_ACCOUNT, "accepted", id = 77)
            }
        }
        assertEquals(LocalPublishResult.ACCEPTED, result.outcome)
        assertTrue(result.accepted)
        assertEquals(77L, result.id)
        assertEquals(1, calls)
        assertNotNull(captured)
        val request = captured!!
        assertEquals("cloud_favorite_write", request.getString("action"))
        assertEquals(TEST_ACCOUNT, request.getString("account"))
        val command = request.getJSONObject("command")
        assertEquals("save_text", command.getString("kind"))
        assertEquals("1".padStart(32, '0'), command.getString("operation"))
        assertEquals("正文", command.getString("text"))
        assertNull(journal.read(TEST_ACCOUNT))
        assertFalse(publisher.reviewLocked)
        assertEquals(2, journal.writes)
    }

    @Test
    fun settledRejectionsClearThePendingJournalAndDoNotLock() {
        val store = newTestStore()
        val favorite = store.addText("标题", "正文")
        val preview = LocalFavoritesPublish.previewFavorite(TEST_ACCOUNT, favorite, true, true)!!
        for (outcome in listOf("rejected", "not_submitted")) {
            val journal = MemoryPublishJournal()
            val operations = OperationSequence()
            val publisher = LocalFavoritesPublisher(TEST_ACCOUNT, journal, operations::next)
            val result = runBlocking {
                publisher.publish(preview, confirmed = true) {
                    writeReceipt(TEST_ACCOUNT, outcome) {
                        if (outcome == "rejected") put("inlineSaveIssue", "内容被拒绝")
                    }
                }
            }
            val expected = if (outcome == "rejected") LocalPublishResult.REJECTED else LocalPublishResult.NOT_SUBMITTED
            assertEquals(expected, result.outcome)
            assertNull(result.id)
            assertTrue(result.message.isNotBlank())
            if (outcome == "rejected") assertEquals("内容被拒绝", result.message)
            assertNull(journal.read(TEST_ACCOUNT))
            assertFalse(publisher.reviewLocked)
        }
    }

    @Test
    fun malformedReceiptLocksDurablyUntilTheUserClearsAfterChecking() {
        val store = newTestStore()
        val favorite = store.addText("标题", "正文")
        val preview = LocalFavoritesPublish.previewFavorite(TEST_ACCOUNT, favorite, true, true)!!
        val journal = MemoryPublishJournal()
        val operations = OperationSequence()
        val publisher = LocalFavoritesPublisher(TEST_ACCOUNT, journal, operations::next)
        var calls = 0
        val first = runBlocking {
            publisher.publish(preview, confirmed = true) {
                calls += 1
                JSONObject().put("unexpected", true)
            }
        }
        assertEquals(LocalPublishResult.NEEDS_REVIEW, first.outcome)
        assertTrue(publisher.reviewLocked)
        assertEquals(1, calls)
        assertEquals("needs_review", JSONObject(journal.read(TEST_ACCOUNT)!!).getString("phase"))

        val restarted = LocalFavoritesPublisher(TEST_ACCOUNT, journal, operations::next)
        assertTrue(restarted.reviewLocked)
        val blocked = runBlocking {
            restarted.publish(preview, confirmed = true) {
                calls += 1
                writeReceipt(TEST_ACCOUNT, "accepted", id = 1)
            }
        }
        assertEquals(LocalPublishResult.BLOCKED, blocked.outcome)
        assertEquals(1, calls)
        assertNotNull(journal.read(TEST_ACCOUNT))

        restarted.clearReviewLock()
        assertFalse(restarted.reviewLocked)
        assertNull(journal.read(TEST_ACCOUNT))
        val accepted = runBlocking {
            restarted.publish(preview, confirmed = true) {
                calls += 1
                writeReceipt(TEST_ACCOUNT, "accepted", id = 91)
            }
        }
        assertEquals(LocalPublishResult.ACCEPTED, accepted.outcome)
        assertEquals(91L, accepted.id)
        assertEquals(2, calls)
        assertNull(journal.read(TEST_ACCOUNT))
    }

    @Test
    fun nullThrowingAndNeedsReviewRepliesAllLockForManualReview() {
        val store = newTestStore()
        val favorite = store.addText("标题", "正文")
        val preview = LocalFavoritesPublish.previewFavorite(TEST_ACCOUNT, favorite, true, true)!!
        for (variant in listOf("null", "exception", "needs_review")) {
            val journal = MemoryPublishJournal()
            val operations = OperationSequence()
            val publisher = LocalFavoritesPublisher(TEST_ACCOUNT, journal, operations::next)
            val result = runBlocking {
                publisher.publish(preview, confirmed = true) {
                    when (variant) {
                        "null" -> null
                        "exception" -> throw IllegalStateException("network lost")
                        else -> writeReceipt(TEST_ACCOUNT, "needs_review")
                    }
                }
            }
            assertEquals(variant, LocalPublishResult.NEEDS_REVIEW, result.outcome)
            assertTrue(variant, publisher.reviewLocked)
            assertTrue(variant, result.message.isNotBlank())
            assertEquals(variant, "needs_review", JSONObject(journal.read(TEST_ACCOUNT)!!).getString("phase"))
        }
    }

    @Test
    fun acceptedReceiptWithoutIdIsNotTrusted() {
        val store = newTestStore()
        val favorite = store.addText("标题", "正文")
        val preview = LocalFavoritesPublish.previewFavorite(TEST_ACCOUNT, favorite, true, true)!!
        val journal = MemoryPublishJournal()
        val operations = OperationSequence()
        val publisher = LocalFavoritesPublisher(TEST_ACCOUNT, journal, operations::next)
        val result = runBlocking {
            publisher.publish(preview, confirmed = true) { writeReceipt(TEST_ACCOUNT, "accepted") }
        }
        assertEquals(LocalPublishResult.NEEDS_REVIEW, result.outcome)
        assertTrue(publisher.reviewLocked)
        assertEquals("needs_review", JSONObject(journal.read(TEST_ACCOUNT)!!).getString("phase"))
    }

    @Test
    fun localPreflightFailuresAndJournalWriteFailureNeverCallSend() {
        val store = newTestStore()
        val favorite = store.addText("标题", "正文")
        val preview = LocalFavoritesPublish.previewFavorite(TEST_ACCOUNT, favorite, true, true)!!
        val journal = MemoryPublishJournal()
        val operations = OperationSequence()
        val publisher = LocalFavoritesPublisher(TEST_ACCOUNT, journal, operations::next)
        var calls = 0

        val wrongAccount = preview.copy(account = "another-account")
        val wrong = runBlocking {
            publisher.publish(wrongAccount, confirmed = true) {
                calls += 1
                writeReceipt(TEST_ACCOUNT, "accepted", id = 1)
            }
        }
        assertEquals(LocalPublishResult.BLOCKED, wrong.outcome)
        assertEquals(0, calls)
        assertEquals(0, journal.writes)

        val offline = preview.copy(checks = preview.checks.map { check ->
            if (check.key == "online") check.copy(ok = false) else check
        })
        val notReady = runBlocking {
            publisher.publish(offline, confirmed = true) {
                calls += 1
                writeReceipt(TEST_ACCOUNT, "accepted", id = 1)
            }
        }
        assertEquals(LocalPublishResult.BLOCKED, notReady.outcome)
        assertEquals(0, calls)
        assertEquals(0, journal.writes)

        val brokenJournal = object : LocalPublishJournal {
            override fun read(account: String): String? = null
            override fun write(account: String, value: String?) {
                throw IllegalStateException("disk full")
            }
        }
        val blockedByJournal = LocalFavoritesPublisher(TEST_ACCOUNT, brokenJournal, operations::next)
        val unwritten = runBlocking {
            blockedByJournal.publish(preview, confirmed = true) {
                calls += 1
                writeReceipt(TEST_ACCOUNT, "accepted", id = 1)
            }
        }
        assertEquals(LocalPublishResult.BLOCKED, unwritten.outcome)
        assertEquals(0, calls)
        assertFalse(blockedByJournal.reviewLocked)
        assertTrue(unwritten.message.isNotBlank())
    }

    @Test
    fun notePublishUsesTheUploadEnvelopeAndAcceptsANullReceiptId() {
        val store = newTestStore()
        val note = store.addNote("笔记正文")
        val preview = LocalFavoritesPublish.previewNote(TEST_ACCOUNT, note, true, true, uploadAvailable = true)
        val journal = MemoryPublishJournal()
        val operations = OperationSequence()
        val publisher = LocalFavoritesPublisher(TEST_ACCOUNT, journal, operations::next)
        var captured: JSONObject? = null
        val result = runBlocking {
            publisher.publish(preview, confirmed = true) { request ->
                captured = JSONObject(request.toString())
                writeReceipt(TEST_ACCOUNT, "accepted") { put("noteSaveIssue", "正文已保存") }
            }
        }
        assertEquals(LocalPublishResult.ACCEPTED, result.outcome)
        assertNull(result.id)
        assertEquals("正文已保存", result.message)
        assertEquals("needs_review check not triggered", false, publisher.reviewLocked)
        assertNull(journal.read(TEST_ACCOUNT))
        val request = captured!!
        assertFalse(request.has("action"))
        assertEquals(TEST_ACCOUNT, request.getString("account"))
        assertEquals("create", request.getJSONObject("plan").getString("kind"))
        val block = request.getJSONObject("plan").getJSONArray("blocks").getJSONObject(0)
        assertEquals("text", block.getString("kind"))
        assertEquals("笔记正文", block.getString("text"))
    }
}
