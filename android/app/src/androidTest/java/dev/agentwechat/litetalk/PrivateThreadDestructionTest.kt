package dev.agentwechat.litetalk

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.agentwechat.litetalk.storage.MessageStore
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Uses a unique test database only; never resets the app's inbox or requests the network. */
@RunWith(AndroidJUnit4::class)
class PrivateThreadDestructionTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "private-thread-test-${UUID.randomUUID()}.sqlite3"
    private val stores = mutableListOf<MessageStore>()
    private fun store(account: String = "alice") = MessageStore(context, account, name).also { stores += it }

    @After fun cleanup() { stores.forEach { it.close() }; context.deleteDatabase(name) }

    @Test fun destroyThreadMessagesRemovesOnlyThatThreadThroughTheCutoff() {
        val db = store()
        val other = store("bob")
        db.applyPage(page(1,
            row("old"),
            row("kept").put("timestamp", 3000),
            row("foreign", "other"),
            row("exact").put("timestamp", 2999),
        ))
        other.applyPage(page(1, row("bob peer")))
        assertEquals(2, db.destroyThreadMessages("peer", 2999))
        assertEquals(listOf("kept"), db.messages("peer").rows.map { it.getString("id") })
        assertEquals(listOf("foreign"), db.messages("other").rows.map { it.getString("id") })
        assertEquals(listOf("bob peer"), other.messages("peer").rows.map { it.getString("id") })
        assertNull(db.message("peer", "old"))
        assertEquals(1, db.destroyThreadMessages("peer", Long.MAX_VALUE))
        assertTrue(db.messages("peer").rows.isEmpty())
        assertEquals(0, db.destroyThreadMessages("peer", Long.MAX_VALUE))
        assertEquals(0, db.destroyThreadMessages("missing", 0))
    }

    @Test fun destroyThreadMessagesAlsoDropsRecallsAndOutboxOfThatThread() {
        val db = store()
        db.applyPage(page(1, row("one")))
        db.applyPage(JSONObject().put("cursor", JSONArray().put(2)).put("hasMore", false)
            .put("messages", JSONArray())
            .put("recalls", JSONArray().put(JSONObject()
                .put("threadID", "peer").put("serverOrLocalID", "one"))))
        assertEquals("消息已撤回", db.message("peer", "one")!!.getString("body"))
        assertEquals(1, db.destroyThreadMessages("peer", 100))
        assertNull(db.message("peer", "one"))
        try { db.destroyThreadMessages("", 0); fail("Empty thread must be rejected") } catch (_: IllegalArgumentException) { }
        try { db.destroyThreadMessages("peer", -1); fail("Negative cutoff must be rejected") } catch (_: IllegalArgumentException) { }
    }

    private fun row(id: String, thread: String = "peer") = JSONObject().put("id", id).put("threadID", thread)
        .put("timestamp", 100).put("outgoing", false).put("body", "hello $id")
    private fun page(cursor: Int, vararg messages: JSONObject) = JSONObject().put("cursor", JSONArray().put(cursor))
        .put("hasMore", false).put("messages", JSONArray(messages.toList()))
}
