package dev.agentwechat.litetalk

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.agentwechat.litetalk.storage.MessageStore
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/** Uses a unique test database only; never resets the app's inbox or requests the network. */
@RunWith(AndroidJUnit4::class)
class MessageStoreTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "message-store-test-${UUID.randomUUID()}.sqlite3"
    private val stores = mutableListOf<MessageStore>()
    private fun store(account: String = "alice") = MessageStore(context, account, name).also { stores += it }

    @After fun cleanup() { stores.forEach { it.close() }; context.deleteDatabase(name) }

    @Test fun pageCursorAndMetadataRollbackTogetherAndSurviveReopen() {
        val db = store()
        db.applyPage(page(1, row("one")))
        val bad = page(2, row("two"), row("bad").put("outgoing", "invalid"))
            .put("recalls", JSONArray().put(JSONObject().put("threadID", "peer").put("serverOrLocalID", "one")))
        try { db.applyPage(bad); fail("Invalid row must roll back the page") } catch (_: IllegalArgumentException) { }
        assertEquals("[1]", db.cursor().toString())
        assertEquals(listOf("one"), db.messages("peer").rows.map { it.getString("id") })
        assertEquals("hello one", db.messages("peer").rows.single().getString("body"))
        assertEquals(1, db.journal().size)
        try { db.applyPage(page(3, row("three")), JSONArray().put(9)); fail("Reject stale writer") } catch (_: IllegalStateException) { }
        try { db.applyPage(page(1).put("hasMore", true)); fail("Reject stalled cursor") } catch (_: IllegalArgumentException) { }
        db.close()
        val reopened = store()
        assertEquals("[1]", reopened.cursor().toString())
        assertEquals("one", reopened.messages("peer").rows.single().getString("id"))
    }

    @Test fun duplicateRowsRetainFullMediaAndAccountAndThreadIdentity() {
        val alice = store()
        val bob = store("bob")
        val media = row("same").put("attachedImage", JSONObject().put("protectedPacket", JSONArray().put(7)).put("futureField", "keep"))
        alice.applyPage(page(1, media, row("same", "other")))
        alice.applyPage(page(2, media))
        bob.applyPage(page(9, row("same").put("body", "bob only")))
        assertEquals(2, alice.conversations().size)
        assertEquals(1, alice.messages("peer").rows.size)
        assertEquals("keep", alice.messages("peer").rows.single().getJSONObject("attachedImage").getString("futureField"))
        assertTrue(alice.search("bob only").rows.isEmpty())
        assertEquals("bob only", bob.messages("peer").rows.single().getString("body"))
        assertEquals("[2]", alice.cursor().toString())
        assertEquals("[9]", bob.cursor().toString())
    }

    @Test fun sqliteWriteFailureRollsBackMessagesAndCursor() {
        val db = store()
        db.applyPage(page(1, row("one")))
        SQLiteDatabase.openDatabase(context.getDatabasePath(name).path, null, SQLiteDatabase.OPEN_READWRITE).use {
            it.execSQL("CREATE TRIGGER test_fail BEFORE INSERT ON messages WHEN NEW.id='fail' BEGIN SELECT RAISE(ABORT,'test write failure'); END")
        }
        try { db.applyPage(page(2, row("two"), row("fail"))); fail("Must surface SQLite write failure") }
        catch (_: SQLiteException) { }
        assertEquals("[1]", db.cursor().toString())
        assertEquals(listOf("one"), db.messages("peer").rows.map { it.getString("id") })
        assertEquals(1, db.journal().size)
    }

    @Test fun recallsEraseMediaQuotesAndCannotBeUndoneByReplay() {
        val db = store()
        val original = row("target").put("attachedImage", JSONObject().put("secret", "bytes"))
        val quote = row("quote").put("quoteServerID", "target").put("embeddedQuote", JSONObject().put("body", "secret"))
        db.applyPage(page(1, original, quote, row("target", "other")))
        db.applyPage(page(2).put("recalls", JSONArray()
            .put(JSONObject().put("threadID", "peer").put("serverOrLocalID", "target"))
            .put(JSONObject().put("threadID", "peer").put("serverOrLocalID", "future"))))
        db.applyPage(page(3, original, quote, row("future")))
        val rows = db.messages("peer").rows.associateBy { it.getString("id") }
        assertEquals("消息已撤回", rows.getValue("target").getString("body"))
        assertFalse(rows.getValue("target").has("attachedImage"))
        assertFalse(rows.getValue("quote").has("embeddedQuote"))
        assertEquals("消息已撤回", rows.getValue("future").getString("body"))
        assertEquals("hello target", db.messages("other").rows.single().getString("body"))
        assertTrue(db.search("hello target", "peer").rows.isEmpty())
    }

    @Test fun keysetPaginationAndLiteralSearchDoNotSkipEqualTimestamps() {
        val db = store()
        db.applyPage(page(1, *(1..7).map { row(it.toString()).put("body", "100%_$it") }.toTypedArray()))
        val first = db.messages("peer", limit = 3)
        assertTrue(first.hasOlder)
        assertEquals(listOf("7", "6", "5"), first.rows.map { it.getString("id") })
        val second = db.messages("peer", MessageStore.MessagePosition(100, "5"), 3)
        assertEquals(listOf("4", "3", "2"), second.rows.map { it.getString("id") })
        val third = db.messages("peer", MessageStore.MessagePosition(100, "2"), 3)
        assertEquals(listOf("1"), third.rows.map { it.getString("id") })
        assertFalse(third.hasOlder)
        assertEquals(7, db.search("%_").rows.size)
        assertTrue(db.search("absent").rows.isEmpty())
    }

    @Test fun readCutoffsAreMonotonicAndAccountScoped() {
        val db = store()
        db.applyPage(page(1, row("one"), row("two").put("timestamp", 101), row("self").put("outgoing", true)))
        assertEquals(2, db.conversations().single().unreadCount)
        db.applyPage(page(2).put("readCutoffs", JSONObject().put("peer", 100)))
        assertEquals(1, db.conversations().single().unreadCount)
        db.markRead("peer", 99)
        assertEquals(100L, db.readCutoff("peer"))
        db.markRead("peer", 101)
        db.applyPage(page(3, row("late")))
        assertEquals(0, db.conversations().single().unreadCount)
        assertEquals(0L, store("bob").readCutoff("peer"))
    }

    @Test fun outboxPersistsUncertainAttemptWithoutBecomingRetryable() {
        val db = store()
        val payload = JSONObject().put("body", "send me")
        db.enqueue("op", "peer", 0xffff_ffffL, 100, payload)
        db.enqueue("op", "peer", 0xffff_ffffL, 100, payload)
        db.saveDraft("peer", "draft")
        assertTrue(db.begin("op"))
        assertFalse(db.begin("op"))
        db.enqueue("queued-before-crash", "peer", 3, 100, payload)
        db.close()
        val reopened = store()
        assertEquals(2, reopened.recoverOutbox())
        assertEquals(0, reopened.recoverOutbox())
        assertFalse(reopened.begin("op"))
        assertFalse(reopened.begin("queued-before-crash"))
        val recovered = reopened.outbox().associateBy { it.operationID }
        assertEquals("needs_review", recovered.getValue("op").phase)
        assertEquals("not_submitted", recovered.getValue("queued-before-crash").phase)
        assertEquals("draft", reopened.draft("peer"))
        assertTrue(store("bob").outbox().isEmpty())
        reopened.enqueue("op2", "peer", 2, 101, payload)
        assertTrue(reopened.begin("op2"))
        reopened.settle("op2", "accepted", JSONObject().put("serverID", "remote"))
        assertEquals("remote", reopened.outbox().last().receipt!!.getString("serverID"))
        assertFalse(reopened.begin("op2"))
    }

    @Test fun threadOutboxWindowIsBoundedAccountScopedAndKeepsAcceptedHistory() {
        val alice = store()
        val bob = store("bob")
        val payload = JSONObject().put("body", "outbox content")
        for ((index, operation) in listOf("a", "b", "c").withIndex()) {
            alice.enqueue(operation, "peer", index + 1L, if (operation == "a") 100 else 101, payload)
        }
        alice.begin("a")
        alice.settle("a", "accepted", JSONObject().put("serverID", "sent"))
        alice.enqueue("other-thread", "other", 4, 200, payload)
        bob.enqueue("other-account", "peer", 1, 300, payload)
        assertEquals(listOf("c", "b"), alice.outbox("peer", 2).map { it.operationID })
        assertEquals(listOf("c", "b", "a"), alice.outbox("peer").map { it.operationID })
        assertEquals("accepted", alice.outbox("peer").last().phase)
        assertEquals("sent", alice.outbox("peer").last().receipt!!.getString("serverID"))
        assertEquals(listOf("other-thread"), alice.outbox("other").map { it.operationID })
        assertEquals(listOf("other-account"), bob.outbox("peer").map { it.operationID })
        assertTrue(alice.outbox("unknown").isEmpty())
        assertEquals(3, alice.recoverOutbox())
        assertEquals("accepted", alice.outbox("peer").last().phase)
        assertEquals("queued", bob.outbox("peer").single().phase)
        for (invalid in listOf(0, 501)) {
            try { alice.outbox("peer", invalid); fail("Reject invalid display limit") }
            catch (_: IllegalArgumentException) { }
        }
    }

    @Test fun removedContactsStayBlockedAndOpaqueEventsSurviveFurtherPages() {
        val db = store()
        assertFalse(db.canMessage("peer"))
        db.applyPage(page(1, row("one")))
        assertTrue(db.canMessage("peer"))
        db.applyPage(page(2).put("contactRemovals", JSONArray().put("peer"))
            .put("callEvents", JSONArray().put(JSONObject().put("future", true)))
            .put("deferred", JSONArray().put(JSONObject().put("kind", 900).put("payload", JSONArray().put(7)))))
        db.applyPage(page(3, row("two")))
        assertFalse(db.canMessage("peer"))
        assertEquals(1, db.deferredCommands().size)
        assertTrue(db.journal()[1].page.getJSONArray("callEvents").getJSONObject(0).getBoolean("future"))
        assertEquals(2, db.journal(afterSequence = db.journal().first().sequence).size)
        val bob = store("bob")
        bob.applyPage(page(8, row("one")))
        assertTrue(bob.canMessage("peer"))
        assertEquals(1, bob.journal().size)
    }

    @Test fun queuedCancellationIsFinalAndCannotDowngradeAnyTerminalState() {
        val db = store()
        val payload = JSONObject().put("body", "cancel before send")
        db.enqueue("queued", "peer", 1, 100, payload)
        db.settle("queued", "not_submitted")
        assertFalse(db.begin("queued"))
        for ((index, phase) in listOf("accepted", "rejected", "needs_review").withIndex()) {
            db.enqueue(phase, "peer", index + 2L, 101 + index.toLong(), payload)
            assertTrue(db.begin(phase))
            db.settle(phase, phase)
        }
        for (entry in db.outbox()) {
            for (phase in listOf("not_submitted", "accepted", "rejected", "needs_review")) {
                try { db.settle(entry.operationID, phase); fail("Terminal state must be immutable") }
                catch (_: IllegalStateException) { }
            }
        }
        assertEquals(setOf("accepted", "rejected", "needs_review", "not_submitted"), db.outbox().map { it.phase }.toSet())
        db.enqueue("not-begun", "peer", 9, 120, payload)
        try { db.settle("not-begun", "accepted"); fail("Queued work cannot become accepted") }
        catch (_: IllegalStateException) { }
    }

    @Test fun emptyPollingAdvancesCursorWithoutJournalGrowthButKeepsUnknownEvents() {
        val db = store()
        for (cursor in 1..20) db.applyPage(page(cursor).put("recalls", JSONArray())
            .put("readCutoffs", JSONObject()).put("callEvents", JSONArray()).put("stickerLibraryChanged", false))
        assertEquals("[20]", db.cursor().toString())
        assertTrue(db.journal().isEmpty())
        db.applyPage(page(21).put("unknownFutureEvent", JSONObject().put("value", 0)))
        db.applyPage(page(22).put("stickerLibraryChanged", true))
        db.applyPage(page(23).put("unknownFlag", false))
        db.applyPage(page(24))
        assertEquals(3, db.journal().size)
        assertEquals(0, db.journal().first().page.getJSONObject("unknownFutureEvent").getInt("value"))
        assertEquals("[24]", db.cursor().toString())
    }

    @Test fun directoryPeersAreDurableAccountScopedAndCannotClearRemoval() {
        val alice = store()
        val bob = store("bob")
        alice.rememberPeers(listOf("new-peer", "removed", "alice", "new-peer"))
        assertTrue(alice.canMessage("new-peer"))
        assertFalse(alice.canMessage("alice"))
        assertFalse(alice.canMessage("unknown"))
        assertFalse(bob.canMessage("new-peer"))
        assertTrue(alice.messages("new-peer").rows.isEmpty())
        alice.applyPage(page(1).put("contactRemovals", JSONArray().put("removed")))
        alice.rememberPeers(listOf("removed"))
        assertFalse(alice.canMessage("removed"))
        bob.rememberPeers(listOf("removed"))
        assertTrue(bob.canMessage("removed"))
        alice.close()
        assertTrue(store().canMessage("new-peer"))
        assertFalse(store().canMessage("removed"))
    }

    @Test fun loadedWindowRefreshIncludesBoundaryAndReplacesRecalledMedia() {
        val db = store()
        db.applyPage(page(1, row("1"), row("2"), row("3").put("attachedImage", JSONObject().put("secret", true)), row("4", "other")))
        val loaded = db.messages("peer", limit = 2).rows
        assertTrue(loaded.first().has("attachedImage"))
        db.applyPage(page(2, row("4")).put("recalls", JSONArray().put(JSONObject()
            .put("threadID", "peer").put("serverOrLocalID", "3"))))
        val refreshed = db.messagesThrough("peer", MessageStore.MessagePosition(100, "2", "peer"))
        assertEquals(listOf("4", "3", "2"), refreshed.map { it.getString("id") })
        assertEquals("消息已撤回", refreshed[1].getString("body"))
        assertFalse(refreshed[1].has("attachedImage"))
        assertEquals(listOf("4", "3"), db.messagesThrough("peer", MessageStore.MessagePosition(100, "2"), 2).map { it.getString("id") })
        for (invalid in listOf(0, 1001)) {
            try { db.messagesThrough("peer", MessageStore.MessagePosition(100, "2"), invalid); fail("Reject invalid refresh limit") }
            catch (_: IllegalArgumentException) { }
        }
        assertTrue(store("bob").messagesThrough("peer", MessageStore.MessagePosition(100, "2")).isEmpty())
    }

    @Test fun versionOneMigrationPreservesInboxCursorOutboxAndDrafts() {
        val old = store()
        old.applyPage(page(7, row("old-row")))
        old.saveDraft("peer", "old draft")
        old.enqueue("old-operation", "peer", 17, 100, JSONObject().put("body", "old send"))
        old.markRead("peer", 100)
        old.close()
        // Reconstruct the exact v1 layout: v2..v4 only add independent tables.
        SQLiteDatabase.openDatabase(context.getDatabasePath(name).path, null, SQLiteDatabase.OPEN_READWRITE).use {
            for (table in listOf("known_peers", "moments_interactions", "friend_requests")) it.execSQL("DROP TABLE " + table)
            it.version = 1
        }
        val upgraded = store()
        assertEquals("[7]", upgraded.cursor().toString())
        assertEquals("old-row", upgraded.messages("peer").rows.single().getString("id"))
        assertEquals("old-operation", upgraded.outbox().single().operationID)
        assertEquals("old draft", upgraded.draft("peer"))
        assertEquals(100L, upgraded.readCutoff("peer"))
        assertEquals(1, upgraded.journal().size)
        assertTrue(upgraded.canMessage("peer"))
        upgraded.rememberPeers(listOf("new-peer"))
        assertTrue(upgraded.canMessage("new-peer"))
        SQLiteDatabase.openDatabase(context.getDatabasePath(name).path, null, SQLiteDatabase.OPEN_READONLY).use {
            assertEquals(4, it.version)
        }
    }

    @Test fun exactMessageLookupUsesAccountAndThreadAndReturnsCurrentRedaction() {
        val alice = store()
        val bob = store("bob")
        val original = row("same").put("body", "alice peer")
            .put("attachedImage", JSONObject().put("protectedPacket", JSONArray().put(42)))
        alice.applyPage(page(1, original, row("same", "other").put("body", "alice other")))
        bob.applyPage(page(2, row("same").put("body", "bob peer")))
        assertEquals("alice peer", alice.message("peer", "same")!!.getString("body"))
        assertEquals("alice other", alice.message("other", "same")!!.getString("body"))
        assertEquals("bob peer", bob.message("peer", "same")!!.getString("body"))
        assertNull(alice.message("missing", "same"))
        assertNull(alice.message("peer", "missing"))
        val detached = alice.message("peer", "same")!!
        detached.put("body", "caller mutation")
        assertEquals("alice peer", alice.message("peer", "same")!!.getString("body"))
        alice.applyPage(page(3).put("recalls", JSONArray().put(JSONObject()
            .put("threadID", "peer").put("serverOrLocalID", "same"))))
        alice.applyPage(page(4, original))
        val recalled = alice.message("peer", "same")!!
        assertEquals("消息已撤回", recalled.getString("body"))
        assertFalse(recalled.has("attachedImage"))
        assertEquals("alice other", alice.message("other", "same")!!.getString("body"))
        assertEquals("bob peer", bob.message("peer", "same")!!.getString("body"))
    }

    private fun row(id: String, thread: String = "peer") = JSONObject().put("id", id).put("threadID", thread)
        .put("timestamp", 100).put("outgoing", false).put("body", "hello $id")
    private fun page(cursor: Int, vararg messages: JSONObject) = JSONObject().put("cursor", JSONArray().put(cursor))
        .put("hasMore", false).put("messages", JSONArray(messages.toList()))
}
