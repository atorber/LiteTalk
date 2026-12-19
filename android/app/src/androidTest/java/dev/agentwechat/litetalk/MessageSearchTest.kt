package dev.agentwechat.litetalk

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.agentwechat.litetalk.storage.MessageStore
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Real SQLite search only; each test owns a random database, never the app inbox or Keystore. */
@RunWith(AndroidJUnit4::class)
class MessageSearchTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val databaseName = "message-search-test-${UUID.randomUUID()}.sqlite3"
    private val stores = mutableListOf<MessageStore>()

    private fun store(account: String = "alice") =
        MessageStore(context, account, databaseName).also { stores += it }

    private fun close(store: MessageStore) {
        store.close()
        stores.remove(store)
    }

    @After fun cleanup() {
        try { stores.forEach { it.close() } }
        finally { context.deleteDatabase(databaseName) }
    }

    @Test fun accountAndOptionalThreadScopeCannotLeakIdenticalMessageKeys() {
        val alice = store()
        val bob = store("bob")
        alice.applyPage(page(1,
            row("same", "peer", "shared alice-only"),
            row("same", "other", "shared other-thread")))
        bob.applyPage(page(2, row("same", "peer", "shared bob-only")))

        assertEquals(setOf("peer" to "same", "other" to "same"), keys(alice.search("shared")))
        assertEquals(listOf("shared bob-only"), bob.search("shared").rows.map { it.getString("body") })
        assertTrue(alice.search("bob-only").rows.isEmpty())
        assertTrue(bob.search("alice-only").rows.isEmpty())
        assertEquals(listOf("shared alice-only"), alice.search("shared", threadID = "peer")
            .rows.map { it.getString("body") })
        assertTrue(alice.search("shared", threadID = "missing").rows.isEmpty())
    }

    @Test fun globalKeysetVisitsEveryThreadAtEqualTimestampAndIdExactlyOnce() {
        val db = store()
        db.applyPage(page(1,
            row("same", "thread-c", "needle", 100),
            row("same", "thread-a", "needle", 100),
            row("same", "thread-b", "needle", 100),
            row("z", "thread-c", "needle", 100),
            row("old", "thread-a", "needle", 99),
            row("new", "thread-b", "needle", 101),
            row("unmatched", "thread-a", "different", 102)))
        val expected = listOf(
            "thread-b" to "new", "thread-c" to "z", "thread-a" to "same",
            "thread-b" to "same", "thread-c" to "same", "thread-a" to "old",
        )

        // Page sizes 1 and 2 split inside the identical timestamp/id group. Size 3 makes
        // the final page exactly full, proving hasOlder does not invent an extra page.
        for (limit in listOf(1, 2, 3)) {
            var before: MessageStore.MessagePosition? = null
            val visited = mutableListOf<Pair<String, String>>()
            var finished = false
            repeat(expected.size + 1) {
                if (!finished) {
                    val found = db.search("needle", before = before, limit = limit)
                    assertTrue("Every advertised page must advance", found.rows.isNotEmpty())
                    visited += found.rows.map { it.getString("threadID") to it.getString("id") }
                    val last = found.rows.last()
                    before = MessageStore.MessagePosition(last.getLong("timestamp"),
                        last.getString("id"), last.getString("threadID"))
                    finished = !found.hasOlder
                }
            }
            assertTrue("Pagination must terminate", finished)
            assertEquals(expected, visited)
            assertEquals(visited.size, visited.toSet().size)
            val afterEnd = db.search("needle", before = before, limit = limit)
            assertTrue(afterEnd.rows.isEmpty())
            assertFalse(afterEnd.hasOlder)
        }
    }

    @Test fun chineseAsciiAndSqlWildcardsUseLiteralBodySubstringSemantics() {
        val db = store()
        db.applyPage(page(1,
            row("literal", body = "中文 AbC 100%_\\done"),
            row("plain", body = "中文 abc 100XXdone"),
            row("percent", body = "percent % only"),
            row("underscore", body = "under_score"),
            row("slash", body = "path\\segment"),
            row("payload-only", body = "ordinary").put("embeddedQuote", JSONObject().put("body", "quote-only"))))

        assertEquals(setOf("peer" to "literal", "peer" to "plain"), keys(db.search("中文")))
        assertEquals(keys(db.search("abc")), keys(db.search("ABC")))
        assertEquals(2, db.search("ABC").rows.size)
        assertEquals(setOf("peer" to "literal", "peer" to "percent"), keys(db.search("%")))
        assertEquals(setOf("peer" to "literal", "peer" to "underscore"), keys(db.search("_")))
        assertEquals(setOf("peer" to "literal", "peer" to "slash"), keys(db.search("\\")))
        assertEquals(setOf("peer" to "literal"), keys(db.search("%_\\")))
        assertTrue(db.search("quote-only").rows.isEmpty())
        assertTrue(db.search("absent").rows.isEmpty())
    }

    @Test fun recallExcludesOriginalBodyAndStripsQuotedOriginalFromSearchPayloads() {
        val db = store()
        val original = row("target", body = "private-original")
        val quote = row("quote", body = "reply-visible").put("quoteServerID", "target")
            .put("embeddedQuote", JSONObject().put("body", "private-original"))
            .put("forwardQuote", JSONObject().put("body", "private-original"))
        db.applyPage(page(1, original, quote))
        assertEquals(1, db.search("private-original").rows.size)

        db.applyPage(page(2).put("recalls", JSONArray().put(JSONObject()
            .put("threadID", "peer").put("serverOrLocalID", "target"))))
        // Replaying pre-recall payloads must not restore either the body or quoted original.
        db.applyPage(page(3, original, quote))
        assertTrue(db.search("private-original").rows.isEmpty())
        assertTrue(db.search("消息已撤回").rows.isEmpty())
        val retainedReply = db.search("reply-visible").rows.single()
        assertEquals("quote", retainedReply.getString("id"))
        assertFalse(retainedReply.has("embeddedQuote"))
        assertFalse(retainedReply.has("forwardQuote"))
        assertFalse(retainedReply.toString().contains("private-original"))

        close(db)
        val reopened = store()
        assertTrue(reopened.search("private-original").rows.isEmpty())
        assertFalse(reopened.search("reply-visible").rows.single().has("embeddedQuote"))
        assertFalse(reopened.search("reply-visible").rows.single().has("forwardQuote"))
    }

    @Test fun reopenedStorePreservesSearchBodiesScopeAndPaginationBoundary() {
        val db = store()
        db.applyPage(page(1,
            row("same", "a", "持久 needle", 100),
            row("same", "b", "持久 needle", 100),
            row("older", "a", "持久 needle", 99)))
        val first = db.search("持久", limit = 1)
        assertTrue(first.hasOlder)
        val last = first.rows.single()
        val before = MessageStore.MessagePosition(last.getLong("timestamp"),
            last.getString("id"), last.getString("threadID"))
        close(db)

        val reopened = store()
        assertEquals(setOf("a" to "same", "b" to "same", "a" to "older"), keys(reopened.search("持久")))
        assertEquals(listOf("b" to "same", "a" to "older"), reopened.search("持久", before = before)
            .rows.map { it.getString("threadID") to it.getString("id") })
        assertEquals(setOf("b" to "same"), keys(reopened.search("持久", threadID = "b")))
        assertTrue(store("bob").search("持久").rows.isEmpty())
    }

    private fun keys(page: MessageStore.MessagePage): Set<Pair<String, String>> =
        page.rows.map { it.getString("threadID") to it.getString("id") }.toSet()

    private fun row(id: String, thread: String = "peer", body: String, stamp: Long = 100) =
        JSONObject().put("id", id).put("threadID", thread).put("body", body)
            .put("timestamp", stamp).put("outgoing", false)

    private fun page(cursor: Int, vararg rows: JSONObject) = JSONObject()
        .put("cursor", JSONArray().put(cursor)).put("hasMore", false)
        .put("messages", JSONArray().also { array -> rows.forEach { array.put(it) } })
}
