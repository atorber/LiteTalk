package dev.agentwechat.litetalk.favorites

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.security.MessageDigest

/**
 * 云收藏新建：三种草稿的载荷与指纹，以及单飞提交日志的状态机（accepted / rejected / not_submitted /
 * needs_review、send 返回 null、send 抛异常、已有待核对记录时拒绝、同指纹不可重试）。
 * 项目没有 kotlinx-coroutines-test，统一 runBlocking + 手动 join（同 MomentsPublisherTest）。
 */
@RunWith(AndroidJUnit4::class)
class FavoriteCreatorTest {
    private val account = "wxid_favorite_creator"
    private val revision = "a".repeat(64)
    private val operation = "2".repeat(32)

    private class MemoryJournal : FavoriteCreateJournal {
        var stored: String? = null
        var writes = 0
        var failRead = false
        var failWrite = false

        override fun read(): JSONObject? {
            if (failRead) throw IllegalStateException("journal unreadable")
            return stored?.let { JSONObject(it) }
        }

        override fun write(value: JSONObject) {
            if (failWrite) error("storage full")
            writes += 1
            stored = value.toString()
        }

        fun entry(): JSONObject? = stored?.let { JSONObject(it) }
    }

    private fun receipt(
        outcome: String,
        id: Long? = null,
        deleteResults: JSONArray? = null,
        inlineSaveIssue: String? = null,
    ): JSONObject {
        val write = JSONObject().put("outcome", outcome)
        if (id == null) write.put("id", JSONObject.NULL) else write.put("id", id)
        if (deleteResults != null) write.put("deleteResults", deleteResults)
        if (inlineSaveIssue != null) write.put("inlineSaveIssue", inlineSaveIssue)
        return JSONObject().put("kind", "cloud_favorite_write").put("account", account)
            .put("cloudFavoriteWrite", write)
    }

    private fun rejected(block: () -> Unit) {
        try {
            block()
        } catch (_: Exception) {
            return
        }
        org.junit.Assert.fail("无效输入必须被拒绝")
    }

    /** runBlocking 的 dispatcher 只在本函数挂起时才真正跑 submit 里 launch 的子协程。 */
    private suspend fun drain(scope: CoroutineScope) {
        scope.coroutineContext.job.children.toList().forEach { it.join() }
    }

    // ---- 草稿 ----

    @Test
    fun validFavoriteTextFollowsTheWireRules() {
        assertTrue(validFavoriteText("hello"))
        assertTrue(validFavoriteText("a\nb\tc\rd"))
        assertTrue(validFavoriteText("a".repeat(8192)))
        assertTrue(validFavoriteText("标".repeat(2730)))
        assertFalse(validFavoriteText(""))
        assertFalse(validFavoriteText("   "))
        assertFalse(validFavoriteText("a".repeat(8193)))
        assertFalse(validFavoriteText("标".repeat(2731)))
        assertFalse(validFavoriteText("a\u0001b"))
        assertFalse(validFavoriteText("a\u0000b"))
    }

    @Test
    fun textDraftCarriesTextAndTheSaveTextCommand() {
        val draft = FavoriteTextDraft("你好")
        assertEquals("save_text", draft.kind)
        assertEquals("你好", draft.fingerprint)
        assertNull(draft.problem())
        val payload = draft.payload(account, operation)
        assertEquals(setOf("kind", "operation", "text"), payload.keys().asSequence().toSet())
        assertEquals("save_text", payload.getString("kind"))
        assertEquals(operation, payload.getString("operation"))
        assertEquals("你好", payload.getString("text"))
        assertNotNull(FavoriteTextDraft("   ").problem())
    }

    @Test
    fun linkDraftFingerprintUsesTrimmedFields() {
        val draft = FavoriteLinkDraft(" 标题 ", " https://example.com ")
        assertEquals("save_link", draft.kind)
        assertEquals("标题\nhttps://example.com", draft.fingerprint)
        assertNull(draft.problem())
        val payload = draft.payload(account, operation)
        assertEquals(setOf("kind", "operation", "title", "address"), payload.keys().asSequence().toSet())
        assertEquals("save_link", payload.getString("kind"))
        assertEquals("标题", payload.getString("title"))
        assertEquals("https://example.com", payload.getString("address"))
        assertNotNull(FavoriteLinkDraft("", "https://example.com").problem())
    }

    @Test
    fun noteDraftUsesCreateOrEditPlanAndRevsionInTheFingerprint() {
        val created = FavoriteNoteDraft("第一行\n第二行", null, listOf(revision))
        assertEquals("note", created.kind)
        assertEquals("new\n第一行\n第二行\n" + revision, created.fingerprint)
        assertNull(created.problem())
        val createPlan = created.payload(account, operation)
        assertEquals(account, createPlan.getString("account"))
        assertEquals("create", createPlan.getJSONObject("plan").getString("kind"))

        val version = FavoriteNoteVersion(3, 4, revision)
        val edited = FavoriteNoteDraft("改后", version)
        assertEquals(revision + "\n改后\n", edited.fingerprint)
        assertNull(edited.problem())
        val editPlan = edited.payload(account, operation)
        assertEquals("edit", editPlan.getJSONObject("plan").getString("kind"))
        assertEquals(3L, editPlan.getJSONObject("plan").getJSONObject("version").getLong("id"))

        assertNotNull(FavoriteNoteDraft("a".repeat(100_001), null).problem())
        assertNotNull(FavoriteNoteDraft("x", null, listOf("not-a-sha")).problem())
    }

    // ---- 提交成功路径 ----

    @Test
    fun acceptedReceiptRunsAfterDurableSubmittingState() = runBlocking {
        val journal = MemoryJournal()
        val creator = FavoriteCreator(account, journal)
        creator.setForeground(true)
        var accepted = 0
        creator.submit(this, FavoriteTextDraft("hello"), true, true, { request ->
            assertEquals("submitting", journal.read()?.getString("phase"))
            assertEquals(setOf("kind", "operation", "text"), request.keys().asSequence().toSet())
            assertEquals("save_text", request.getString("kind"))
            assertEquals("hello", request.getString("text"))
            assertTrue(request.getString("operation").matches(Regex("[0-9a-f]{32}")))
            receipt("accepted", 4_294_967_295L)
        }, { accepted += 1 })
        drain(this)

        assertEquals("accepted", creator.phase)
        assertFalse(creator.busy)
        assertNull(creator.error)
        assertEquals(1, accepted)
        val entry = requireNotNull(journal.entry())
        assertEquals("accepted", entry.getString("phase"))
        assertEquals("save_text", entry.getString("kind"))
        assertEquals("hello", entry.getString("fingerprint"))
        assertEquals(account, entry.getString("account"))
        assertEquals(4_294_967_295L, entry.getJSONObject("receipt").getLong("id"))
        assertEquals("accepted", entry.getJSONObject("receipt").getString("outcome"))
    }

    @Test
    fun acceptedReceiptWithoutIdDowngradesToNeedsReview() = runBlocking {
        val journal = MemoryJournal()
        val creator = FavoriteCreator(account, journal)
        creator.setForeground(true)
        creator.submit(this, FavoriteTextDraft("hello"), true, true, { receipt("accepted") }, {})
        drain(this)

        assertEquals("needs_review", creator.phase)
        assertNotNull(creator.error)
        assertFalse(creator.canCreate)
        assertEquals("needs_review", journal.entry()?.getString("phase"))
    }

    @Test
    fun rejectedAndNotSubmittedAreRecordedAsFinalOutcomes() = runBlocking {
        for (outcome in listOf("rejected", "not_submitted")) {
            val journal = MemoryJournal()
            val creator = FavoriteCreator(account, journal)
            creator.setForeground(true)
            var accepted = 0
            creator.submit(this, FavoriteTextDraft("hello"), true, true, { receipt(outcome) }, { accepted += 1 })
            drain(this)

            assertEquals(outcome, creator.phase)
            assertEquals(0, accepted)
            assertNull(creator.error)
            assertEquals(outcome, journal.entry()?.getString("phase"))
            assertFalse(journal.entry()?.getJSONObject("receipt")?.has("id") ?: true)
        }
    }

    @Test
    fun needsReviewOutcomeLocksTheEntry() = runBlocking {
        val journal = MemoryJournal()
        val creator = FavoriteCreator(account, journal)
        creator.setForeground(true)
        creator.submit(this, FavoriteTextDraft("hello"), true, true, { receipt("needs_review", 9) }, {})
        drain(this)

        assertEquals("needs_review", creator.phase)
        assertFalse(creator.canCreate)
        assertEquals(9L, journal.entry()?.getJSONObject("receipt")?.getLong("id"))
    }

    @Test
    fun nullReplyAndThrowingSendBothBecomeNeedsReview() = runBlocking {
        val fromNull = MemoryJournal()
        val nullCreator = FavoriteCreator(account, fromNull)
        nullCreator.setForeground(true)
        var calls = 0
        nullCreator.submit(this, FavoriteTextDraft("hello"), true, true, { calls += 1; null }, {})
        drain(this)
        assertEquals("needs_review", nullCreator.phase)
        assertEquals(1, calls)
        assertNotNull(nullCreator.error)

        val fromThrow = MemoryJournal()
        val throwCreator = FavoriteCreator(account, fromThrow)
        throwCreator.setForeground(true)
        throwCreator.submit(this, FavoriteTextDraft("hello"), true, true, { calls += 1; error("bridge died") }, {})
        drain(this)
        assertEquals("needs_review", throwCreator.phase)
        assertEquals(2, calls)
        assertEquals("needs_review", fromThrow.entry()?.getString("phase"))
    }

    @Test
    fun nonNoteReceiptsMustNotCarryBatchOrInlineResults() = runBlocking {
        val batch = MemoryJournal()
        val batchCreator = FavoriteCreator(account, batch)
        batchCreator.setForeground(true)
        batchCreator.submit(this, FavoriteTextDraft("hello"), true, true, {
            receipt("accepted", 1, deleteResults = JSONArray(listOf(JSONObject().put("id", 1).put("deleted", true))))
        }, {})
        drain(this)
        assertEquals("needs_review", batchCreator.phase)

        val inline = MemoryJournal()
        val inlineCreator = FavoriteCreator(account, inline)
        inlineCreator.setForeground(true)
        inlineCreator.submit(this, FavoriteTextDraft("hello"), true, true, {
            receipt("accepted", 1, inlineSaveIssue = "duplicate")
        }, {})
        drain(this)
        assertEquals("needs_review", inlineCreator.phase)
    }

    @Test
    fun noteReceiptsOnlyValidateTheOutcome() = runBlocking {
        val journal = MemoryJournal()
        val creator = FavoriteCreator(account, journal)
        creator.setForeground(true)
        var accepted = 0
        creator.submit(this, FavoriteNoteDraft("你好", null), true, true, { receipt("accepted") }, { accepted += 1 })
        drain(this)

        assertEquals("accepted", creator.phase)
        assertEquals(1, accepted)
        assertEquals("accepted", journal.entry()?.getString("phase"))
    }

    // ---- 提交前拦截 ----

    @Test
    fun backgroundOfflineUnreadyAndInvalidDraftsNeverReachTheChannel() = runBlocking {
        val journal = MemoryJournal()
        val creator = FavoriteCreator(account, journal)
        var calls = 0
        val send: suspend (JSONObject) -> JSONObject? = { calls += 1; receipt("accepted", 1) }
        creator.submit(this, FavoriteTextDraft("hello"), true, true, send, {})
        creator.setForeground(true)
        creator.submit(this, FavoriteTextDraft("hello"), false, true, send, {})
        creator.submit(this, FavoriteTextDraft("hello"), true, false, send, {})
        creator.submit(this, FavoriteTextDraft("   "), true, true, send, {})
        creator.submit(this, FavoriteLinkDraft("", "https://example.com"), true, true, send, {})
        drain(this)

        assertEquals(0, calls)
        assertNull(creator.entry)
        assertNull(journal.stored)
        assertNotNull(creator.error)
        assertFalse(creator.busy)
    }

    @Test
    fun sameFingerprintCannotBeRetriedAfterAcceptedOrRejected() = runBlocking {
        for (outcome in listOf("accepted", "rejected")) {
            val journal = MemoryJournal()
            val creator = FavoriteCreator(account, journal)
            creator.setForeground(true)
            var calls = 0
            creator.submit(this, FavoriteTextDraft("hello"), true, true, {
                calls += 1
                if (outcome == "accepted") receipt("accepted", 5) else receipt("rejected")
            }, {})
            drain(this)
            assertEquals(calls, 1)

            creator.submit(this, FavoriteTextDraft("hello"), true, true, { calls += 1; receipt("accepted", 6) }, {})
            assertEquals(1, calls)
            assertEquals(outcome, creator.phase)
            assertNotNull(creator.error)
        }
    }

    @Test
    fun changedFingerprintAfterAcceptedIsAllowedWithAFreshOperation() = runBlocking {
        val journal = MemoryJournal()
        val creator = FavoriteCreator(account, journal)
        creator.setForeground(true)
        creator.submit(this, FavoriteTextDraft("hello"), true, true, { receipt("accepted", 5) }, {})
        drain(this)
        val first = journal.entry()?.getString("operation")

        creator.submit(this, FavoriteTextDraft("world"), true, true, { receipt("accepted", 6) }, {})
        drain(this)

        assertEquals("accepted", creator.phase)
        assertEquals("world", journal.entry()?.getString("fingerprint"))
        assertFalse(first == journal.entry()?.getString("operation"))
    }

    @Test
    fun aPendingNeedsReviewEntryBlocksEveryNewSubmit() = runBlocking {
        val journal = MemoryJournal()
        val creator = FavoriteCreator(account, journal)
        creator.setForeground(true)
        var calls = 0
        creator.submit(this, FavoriteTextDraft("hello"), true, true, { calls += 1; null }, {})
        drain(this)
        assertEquals("needs_review", creator.phase)

        creator.submit(this, FavoriteTextDraft("hello"), true, true, { calls += 1; receipt("accepted", 1) }, {})
        creator.submit(this, FavoriteTextDraft("别的"), true, true, { calls += 1; receipt("accepted", 2) }, {})
        drain(this)
        assertEquals(1, calls)
        assertEquals("needs_review", creator.phase)
    }

    @Test
    fun cancelDuringFlightPersistsNeedsReviewAndReleasesBusy() = runBlocking {
        val journal = MemoryJournal()
        val creator = FavoriteCreator(account, journal)
        creator.setForeground(true)
        val gate = CompletableDeferred<Unit>()
        creator.submit(this, FavoriteTextDraft("hello"), true, true, { gate.await(); receipt("accepted", 1) }, {})
        yield()
        assertTrue(creator.busy)
        creator.cancel()
        assertEquals("needs_review", creator.phase)
        assertFalse(creator.busy)
        gate.complete(Unit)
        drain(this)
        assertEquals("needs_review", journal.entry()?.getString("phase"))
        assertEquals("needs_review", creator.phase)
    }

    // ---- 日志恢复 ----

    @Test
    fun submittingJournalRecoversAsNeedsReview() = runBlocking {
        val journal = MemoryJournal()
        val creator = FavoriteCreator(account, journal)
        creator.setForeground(true)
        creator.submit(this, FavoriteTextDraft("hello"), true, true, { null }, {})
        drain(this)
        journal.write(JSONObject(requireNotNull(journal.stored)).put("phase", "submitting"))

        val recovered = FavoriteCreator(account, journal)
        assertEquals("needs_review", recovered.phase)
        assertFalse(recovered.canCreate)
        assertEquals("needs_review", journal.entry()?.getString("phase"))
    }

    @Test
    fun unreadableOrForeignJournalDisablesCreation() {
        val broken = MemoryJournal().apply { failRead = true }
        val brokenCreator = FavoriteCreator(account, broken)
        assertFalse(brokenCreator.canCreate)
        assertNotNull(brokenCreator.error)

        val garbage = MemoryJournal().apply { stored = "not json" }
        assertFalse(FavoriteCreator(account, garbage).canCreate)

        val foreign = MemoryJournal().apply {
            stored = JSONObject()
                .put("account", "wxid_other")
                .put("operation", operation)
                .put("kind", "save_text")
                .put("fingerprint", "hello")
                .put("payload", JSONObject().put("kind", "save_text").put("operation", operation).put("text", "hello"))
                .put("phase", "needs_review")
                .toString()
        }
        assertFalse(FavoriteCreator(account, foreign).canCreate)
        assertNotNull(FavoriteCreator(account, foreign).error)
    }

    @Test
    fun journalWriteFailurePreventsTheCloudCall() = runBlocking {
        val journal = MemoryJournal().apply { failWrite = true }
        val creator = FavoriteCreator(account, journal)
        creator.setForeground(true)
        var calls = 0
        creator.submit(this, FavoriteTextDraft("hello"), true, true, { calls += 1; receipt("accepted", 1) }, {})
        drain(this)

        assertEquals(0, calls)
        assertEquals("提交日志写入失败，未调用云端；请保留现场检查。", creator.error)
        assertFalse(creator.canCreate)
    }

    // ---- 真实 SharedPreferences 日志 ----

    private fun sha256Hex(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
            .joinToString("") { "%02x".format(it) }

    @Test
    fun preferencesJournalPersistsPerAccount() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val unique = "wxid_journal_" + System.nanoTime()
        val preferences = "favorite-create-" + sha256Hex(unique)
        context.deleteSharedPreferences(preferences)
        try {
            val journal = PreferencesFavoriteCreateJournal(context, unique)
            assertNull(journal.read())
            journal.write(JSONObject().put("phase", "prepared").put("marker", 3))

            val reopened = PreferencesFavoriteCreateJournal(context, unique)
            assertEquals(3, requireNotNull(reopened.read()).getInt("marker"))
            assertEquals("prepared", requireNotNull(reopened.read()).getString("phase"))
            assertNull(PreferencesFavoriteCreateJournal(context, unique + "_other").read())
            rejected { PreferencesFavoriteCreateJournal(context, unique).write(JSONObject().put("big", "a".repeat(70 * 1024))) }
        } finally {
            context.deleteSharedPreferences(preferences)
        }
    }
}
