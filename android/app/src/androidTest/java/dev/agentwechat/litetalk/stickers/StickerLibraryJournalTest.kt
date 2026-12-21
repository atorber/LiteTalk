package dev.agentwechat.litetalk.stickers

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 表情台账测试：用内存 StickerJournalStore 复刻 SharedPreferences 语义。
 *
 * 覆盖登记/结算/核销三条路径、同一对象互斥、accepted 必须兑现才销账、
 * needs_review 保留并可被 reconcile 核销、落盘失败回滚，以及不可信台账整体忽略。
 */
class StickerLibraryJournalTest {
    private val account = "wxid_me"
    private val digest = "0123456789abcdef0123456789abcdef"
    private val other = "fedcba9876543210fedcba9876543210"

    private class MemoryStore : StickerJournalStore {
        var stored: String? = null
        var writes = 0
        var failWrite = false

        override fun read(): String? = stored

        override fun write(value: String) {
            if (failWrite) throw IllegalStateException("unwritable")
            writes += 1
            stored = value
        }
    }

    private fun newJournal(store: MemoryStore = MemoryStore()): StickerLibraryJournal =
        StickerLibraryJournal(account, store).also { it.load() }

    private fun saved(vararg ids: String) =
        StickerLibraryResult(ids.toList(), null, null, null, null, null, null, null)

    private fun packFeed(packs: List<StickerPackRow>, complete: Boolean = true) =
        StickerLibraryResult(null, packs, true, complete, null, null, null, null)

    private fun packRow(id: String) =
        StickerPackRow(id, "名称", "", eligible = true, hasIcon = false)

    @Test
    fun freshJournalIsEmpty() {
        val journal = newJournal()
        assertEquals(0, journal.pendingCount())
        assertNull(journal.error)
        assertNull(journal.pending(StickerEdit.Save(digest)))
    }

    @Test
    fun beginPersistsAndBlocksSameKey() {
        val store = MemoryStore()
        val journal = newJournal(store)
        val edit = StickerEdit.Save(digest)
        val operation = journal.begin(edit)
        assertNotNull(operation)
        assertTrue(StickerLibrary.validOperation(operation!!))
        assertEquals(1, journal.pendingCount())
        assertTrue(journal.hasPending(edit))
        assertEquals(operation, journal.pending(edit)!!.operation)
        assertNotNull(store.stored)

        assertNull(journal.begin(edit))
        assertEquals(1, journal.pendingCount())

        // 同一个收藏 id：save / remove / move 共用 key，互相排斥。
        assertNull(journal.begin(StickerEdit.Remove(digest)))
        assertNull(journal.begin(StickerEdit.Move(digest, other)))
        assertNotNull(journal.begin(StickerEdit.Save(other)))
    }

    @Test
    fun beginRejectsInvalidEditAndRollsBackOnWriteFailure() {
        val store = MemoryStore()
        val journal = newJournal(store)
        assertNull(journal.begin(StickerEdit.Save("not-a-digest")))
        assertEquals(0, journal.pendingCount())

        store.failWrite = true
        assertNull(journal.begin(StickerEdit.Save(digest)))
        assertEquals(0, journal.pendingCount())
        assertFalse(journal.hasPending(StickerEdit.Save(digest)))
    }

    @Test
    fun acceptedRequiresVerifiedResult() {
        val journal = newJournal()
        val edit = StickerEdit.Save(digest)
        val operation = journal.begin(edit)!!

        // 回执没有兑现（收藏列表里没有这个 id）：保留未决。
        assertTrue(journal.finish(operation, "accepted", saved(other)))
        assertTrue(journal.hasPending(edit))
        // 回执兑现后才销账。
        assertTrue(journal.finish(operation, "accepted", saved(digest)))
        assertFalse(journal.hasPending(edit))
        assertEquals(0, journal.pendingCount())
    }

    @Test
    fun acceptedWithoutResultKeepsRecord() {
        val journal = newJournal()
        val edit = StickerEdit.Remove(digest)
        val operation = journal.begin(edit)!!
        assertTrue(journal.finish(operation, "accepted", null))
        assertTrue(journal.hasPending(edit))
    }

    @Test
    fun notSubmittedAndRejectedClearRecord() {
        for (outcome in listOf("not_submitted", "rejected")) {
            val journal = newJournal()
            val edit = StickerEdit.Save(digest)
            val operation = journal.begin(edit)!!
            assertTrue(journal.finish(operation, outcome, null))
            assertFalse(journal.hasPending(edit))
        }
    }

    @Test
    fun needsReviewKeepsRecordAndUnknownOutcomeIsIgnored() {
        val store = MemoryStore()
        val journal = newJournal(store)
        val edit = StickerEdit.Save(digest)
        val operation = journal.begin(edit)!!
        assertFalse(journal.finish(operation, "pending", null))
        assertTrue(journal.hasPending(edit))
        assertTrue(journal.finish(operation, "needs_review", null))
        assertTrue(journal.hasPending(edit))

        val blob = JSONObject(store.stored!!)
        assertEquals(1, blob.getJSONArray("records").length())
        assertEquals(1, blob.getJSONArray("reviewed").length())
    }

    @Test
    fun packNeedsReviewIsNotRecordedInReviewed() {
        val store = MemoryStore()
        val journal = newJournal(store)
        val edit = StickerEdit.Pack("pack-1", added = true)
        val operation = journal.begin(edit)!!
        assertTrue(journal.finish(operation, "needs_review", null))
        assertTrue(journal.hasPending(edit))
        val blob = JSONObject(store.stored!!)
        assertEquals(0, blob.getJSONArray("reviewed").length())
    }

    @Test
    fun reconcileSettlesOnlyVerifiedRecords() {
        val store = MemoryStore()
        val journal = newJournal(store)
        val save = StickerEdit.Save(digest)
        val saveOther = StickerEdit.Save(other)
        journal.begin(save)!!
        journal.begin(saveOther)!!
        journal.reconcile(saved(digest))
        assertFalse(journal.hasPending(save))
        assertTrue(journal.hasPending(saveOther))
        assertEquals(1, journal.pendingCount())

        journal.reconcile(saved(digest, other))
        assertEquals(0, journal.pendingCount())
    }

    @Test
    fun reconcileWithNoMatchKeepsRecordsAndSkipsWrite() {
        val store = MemoryStore()
        val journal = newJournal(store)
        journal.begin(StickerEdit.Save(digest))!!
        val writes = store.writes
        journal.reconcile(saved(other))
        assertEquals(writes, store.writes)
        assertEquals(1, journal.pendingCount())
    }

    @Test
    fun ledgerSurvivesReload() {
        val store = MemoryStore()
        val first = newJournal(store)
        val edit = StickerEdit.Move(digest, other)
        val operation = first.begin(edit)!!

        val second = newJournal(store)
        assertEquals(1, second.pendingCount())
        assertEquals(operation, second.pending(edit)!!.operation)
        assertEquals(edit, second.pending(edit)!!.edit)
        assertNull(second.error)
    }

    @Test
    fun corruptOrForeignLedgerIsIgnoredEntirely() {
        val unreadable = MemoryStore().apply { stored = "not json" }
        val ignored = newJournal(unreadable)
        assertEquals(0, ignored.pendingCount())
        assertNotNull(ignored.error)

        val foreign = MemoryStore().apply {
            stored = JSONObject()
                .put("account", "wxid_other")
                .put("records", JSONArray())
                .put("reviewed", JSONArray())
                .toString()
        }
        assertEquals(0, newJournal(foreign).pendingCount())
        assertNotNull(newJournal(foreign).error)
    }

    @Test
    fun duplicateOperationOrKeyRejectsLedger() {
        val operation = "11111111-2222-3333-4444-555555555555"
        val rows = JSONArray()
            .put(JSONObject().put("operation", operation).put("edit", StickerEdit.Save(digest).toJson()))
            .put(JSONObject().put("operation", operation).put("edit", StickerEdit.Save(other).toJson()))
        val store = MemoryStore().apply {
            stored = JSONObject()
                .put("account", account)
                .put("records", rows)
                .put("reviewed", JSONArray())
                .toString()
        }
        val journal = newJournal(store)
        assertEquals(0, journal.pendingCount())
        assertNotNull(journal.error)

        val sameKey = JSONArray()
            .put(JSONObject().put("operation", operation).put("edit", StickerEdit.Save(digest).toJson()))
            .put(
                JSONObject()
                    .put("operation", "22222222-2222-3333-4444-555555555555")
                    .put("edit", StickerEdit.Remove(digest).toJson()),
            )
        val duplicate = MemoryStore().apply {
            stored = JSONObject()
                .put("account", account)
                .put("records", sameKey)
                .put("reviewed", JSONArray())
                .toString()
        }
        assertEquals(0, newJournal(duplicate).pendingCount())
    }

    @Test
    fun reviewedRowsMustMatchTheirPendingRecord() {
        val operation = "11111111-2222-3333-4444-555555555555"
        val edit = StickerEdit.Save(digest)
        fun blob(reviewedEdit: StickerEdit, reviewedOperation: String = operation): String = JSONObject()
            .put("account", account)
            .put(
                "records",
                JSONArray().put(JSONObject().put("operation", operation).put("edit", edit.toJson())),
            )
            .put(
                "reviewed",
                JSONArray().put(
                    JSONObject().put("operation", reviewedOperation).put("edit", reviewedEdit.toJson()),
                ),
            )
            .toString()

        val matching = MemoryStore().apply { stored = blob(edit) }
        assertEquals(1, newJournal(matching).pendingCount())

        val mismatched = MemoryStore().apply { stored = blob(StickerEdit.Remove(digest)) }
        assertNotNull(newJournal(mismatched).error)

        val foreignOperation = MemoryStore().apply {
            stored = blob(edit, "22222222-2222-3333-4444-555555555555")
        }
        assertNotNull(newJournal(foreignOperation).error)

        val packReviewed = MemoryStore().apply {
            stored = JSONObject()
                .put("account", account)
                .put("records", JSONArray())
                .put("reviewed", JSONArray().put(
                    JSONObject().put("operation", operation).put("edit", StickerEdit.Pack("pack-1", true).toJson()),
                ))
                .toString()
        }
        assertNotNull(newJournal(packReviewed).error)
    }

    @Test
    fun oversizeLedgerStopsWriting() {
        val store = MemoryStore()
        val journal = newJournal(store)
        val edits = (0 until StickerLibraryJournal.MAX_RECORDS).map {
            StickerEdit.Save(String.format("%032x", it))
        }
        for (edit in edits) {
            assertNotNull(journal.begin(edit))
        }
        assertEquals(StickerLibraryJournal.MAX_RECORDS, journal.pendingCount())
        // 第 129 条：直接拒收并给出提示。
        assertNull(journal.begin(StickerEdit.Save(String.format("%032x", 999))))
        assertNotNull(journal.error)
    }
}