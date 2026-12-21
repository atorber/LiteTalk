package dev.agentwechat.litetalk.contacts

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 好友申请台账：与 Rust target_key / iOS FriendRequestJournal 的阻塞语义对齐。 */
class FriendRequestLedgerTest {
    private class MemoryJournal(initial: JSONObject? = null) : FriendRequestJournal {
        var stored: JSONObject? = initial
            private set
        var writes: Int = 0

        override fun read(): JSONObject? = stored

        override fun write(value: JSONObject) {
            stored = value
            writes++
        }
    }

    private fun record(
        peer: String,
        operation: String = "op-$peer",
        outcome: String = FriendRequestOutcome.SUBMITTING.wire,
    ) = FriendRequestRecord(
        operation = operation,
        peer = peer,
        submittedAt = 1_700_000_000L,
        outcome = outcome,
        nickname = "昵称",
        greeting = "你好",
    )

    @Test
    fun emptyJournalLoadsReadyWithNoRecords() {
        val ledger = FriendRequestLedger(MemoryJournal())
        assertFalse(ledger.ready)
        ledger.load()
        assertTrue(ledger.ready)
        assertTrue(ledger.records.isEmpty())
        assertFalse(ledger.blocked("wxid_a"))
    }

    @Test
    fun beginPersistsSubmittingRecordAndBlocksSameTarget() {
        val journal = MemoryJournal()
        val ledger = FriendRequestLedger(journal)
        ledger.load()
        assertTrue(ledger.begin(record("WXID_A@stranger")))
        assertEquals(1, journal.writes)
        val stored = journal.stored!!.getJSONArray("records").getJSONObject(0)
        assertEquals("WXID_A@stranger", stored.getString("peer"))
        assertEquals("submitting", stored.getString("outcome"))
        assertEquals("昵称", stored.getString("nickname"))
        assertEquals(1_700_000_000L, stored.getLong("submittedAt"))

        assertTrue(ledger.blocked("wxid_a"))
        assertTrue(ledger.blocked("wxid_A@stranger"))
        assertFalse(ledger.blocked("wxid_b"))
        assertFalse(ledger.begin(record("wxid_a@stranger", "op-other")))
        assertEquals(1, ledger.recordCount())
    }

    @Test
    fun finishMovesOnlySubmittingRecordsAndBlocksAccordingToOutcome() {
        val journal = MemoryJournal()
        val ledger = FriendRequestLedger(journal)
        ledger.load()
        assertTrue(ledger.begin(record("wxid_a", "op-1")))
        assertFalse(ledger.finish("op-missing", FriendRequestOutcome.ADDED))
        assertTrue(ledger.finish("op-1", FriendRequestOutcome.REJECTED))
        assertFalse(ledger.finish("op-1", FriendRequestOutcome.ADDED))
        assertFalse(ledger.blocked("wxid_a"))
        assertTrue(ledger.begin(record("wxid_a", "op-2")))
        assertTrue(ledger.finish("op-2", FriendRequestOutcome.ADDED))
        assertTrue(ledger.blocked("wxid_a"))
        assertEquals(2, journal.stored!!.getJSONArray("records").length())
    }

    @Test
    fun duplicateOperationIsRefusedWithoutWriting() {
        val journal = MemoryJournal()
        val ledger = FriendRequestLedger(journal)
        ledger.load()
        assertTrue(ledger.begin(record("wxid_a", "op-same")))
        val writes = journal.writes
        assertFalse(ledger.begin(record("wxid_b", "op-same")))
        assertEquals(writes, journal.writes)
        assertEquals(1, ledger.recordCount())
    }

    @Test
    fun openIMTargetsKeepSuffixAndInvalidTargetsAreRefused() {
        val journal = MemoryJournal()
        val ledger = FriendRequestLedger(journal)
        ledger.load()
        assertTrue(ledger.begin(record("ZhangSan@openim", "op-wecom")))
        assertTrue(ledger.blocked("zhangsan@openim"))
        assertFalse(ledger.blocked("zhangsan"))
        assertFalse(ledger.begin(record("bad peer", "op-space")))
        assertEquals(1, ledger.recordCount())
    }

    @Test
    fun reloadRestoresRecordsAndSkipsBrokenRows() {
        val rows = JSONArray()
            .put(record("wxid_a", "op-1", FriendRequestOutcome.NEEDS_REVIEW.wire).toJson())
            .put(JSONObject().put("operation", "op-2").put("outcome", "accepted"))
            .put("not-an-object")
            .put(record("wxid_b", "op-3", "unknown-wire").toJson())
        val ledger = FriendRequestLedger(MemoryJournal(JSONObject().put("records", rows)))
        ledger.load()
        assertEquals(2, ledger.recordCount())
        assertTrue(ledger.blocked("wxid_a"))
        assertFalse(ledger.blocked("wxid_b"))
        assertEquals("你好", ledger.records[0].greeting)
    }

    @Test
    fun ledgerStopsAt512Records() {
        val rows = JSONArray()
        repeat(512) { rows.put(record("wxid_$it", "op-$it", FriendRequestOutcome.REJECTED.wire).toJson()) }
        val ledger = FriendRequestLedger(MemoryJournal(JSONObject().put("records", rows)))
        ledger.load()
        assertEquals(512, ledger.recordCount())
        assertFalse(ledger.begin(record("wxid_new", "op-new")))
    }

    @Test
    fun preferencesJournalRoundTripsPerAccount() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val account = "wxid_friend_ledger_test"
        val name = "friend-requests-" + sha256(account)
        val preferences = context.getSharedPreferences(name, Context.MODE_PRIVATE)
        try {
            preferences.edit().clear().commit()
            val journal = PreferencesFriendRequestJournal(context, account)
            assertNull(journal.read())
            val ledger = FriendRequestLedger(journal)
            ledger.load()
            assertTrue(ledger.begin(record("wxid_a", "op-prefs")))
            assertTrue(ledger.finish("op-prefs", FriendRequestOutcome.ACCEPTED))
            assertNotNull(PreferencesFriendRequestJournal(context, account).read())
            val reloaded = FriendRequestLedger(PreferencesFriendRequestJournal(context, account))
            reloaded.load()
            assertTrue(reloaded.blocked("wxid_a"))
            assertEquals(FriendRequestOutcome.ACCEPTED.wire, reloaded.records.single().outcome)
        } finally {
            preferences.edit().clear().commit()
        }
    }

    private fun sha256(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
