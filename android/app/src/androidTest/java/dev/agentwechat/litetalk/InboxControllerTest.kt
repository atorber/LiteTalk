package dev.agentwechat.litetalk

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.agentwechat.litetalk.chat.ChatRow
import dev.agentwechat.litetalk.chat.RecallTokens
import dev.agentwechat.litetalk.chat.recallTokens
import dev.agentwechat.litetalk.storage.MessageStore
import dev.agentwechat.litetalk.workspace.InboxController
import dev.agentwechat.litetalk.workspace.InboxState
import dev.agentwechat.litetalk.workspace.SavedAccount
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Real SQLite and Main dispatcher, isolated from the user's inbox, routes and Keystore. */
@RunWith(AndroidJUnit4::class)
class InboxControllerTest {
    private val base = InstrumentationRegistry.getInstrumentation().targetContext
    private val databaseName = "controller-test-${UUID.randomUUID()}.sqlite3"
    private val context = DatabaseContext(base, databaseName)
    private val account = "controller_${UUID.randomUUID().toString().replace("-", "")}"
    // Construct directly: never RouteStore, installationID, foreground, or native session setup.
    private val saved = SavedAccount(account, JSONObject().put("account", account).toString().toByteArray())
    private val controllers = mutableListOf<InboxController>()

    private suspend fun controller(): InboxController = withContext(Dispatchers.Main.immediate) {
        InboxController(context, saved).also { controllers += it }
    }

    private fun seed(block: (MessageStore) -> Unit) {
        MessageStore(context, account).use { store ->
            store.rememberPeers(listOf("peer_a", "peer_b"))
            block(store)
        }
    }

    private suspend fun awaitMain(reason: String, predicate: () -> Boolean) {
        withTimeout(5_000) {
            while (!withContext(Dispatchers.Main.immediate) { predicate() }) delay(10)
        }
        assertTrue(reason, withContext(Dispatchers.Main.immediate) { predicate() })
    }

    private suspend fun open(controller: InboxController, thread: String) {
        withContext(Dispatchers.Main.immediate) { controller.openThread(thread) }
        awaitMain("Thread must finish opening: $thread") {
            controller.selectedThread == thread && controller.threads.isEmpty()
        }
        awaitControllerTasks(controller)
    }

    // The production API is fire-and-forget. Observe its existing jobs only to await completion;
    // do not replace dispatchers, state, init recovery, or persistence with test doubles.
    private fun controllerJob(controller: InboxController, fieldName: String): Job {
        val field = InboxController::class.java.getDeclaredField(fieldName).apply { isAccessible = true }
        return (field.get(controller) as CoroutineScope).coroutineContext[Job]!!
    }

    private suspend fun awaitControllerTasks(controller: InboxController) {
        withTimeout(5_000) {
            val children = withContext(Dispatchers.Main.immediate) { controllerJob(controller, "scope").children.toList() }
            children.forEach { it.join() }
        }
    }

    private suspend fun disposeAndAwaitClosed(controller: InboxController) {
        withContext(Dispatchers.Main.immediate) { controller.dispose() }
        // The persistence scope completes only after final drain and store.close().
        withTimeout(5_000) { controllerJob(controller, "persistenceScope").join() }
    }

    @After fun cleanup() = runBlocking {
        withContext(Dispatchers.Main.immediate) { controllers.forEach { it.dispose() } }
        withTimeout(5_000) { controllers.forEach { controllerJob(it, "persistenceScope").join() } }
        context.deleteTestDatabases()
    }

    @Test fun switchingThreadsKeepsLatestDraftPerThreadAndDisposeDrainsIt() = runBlocking {
        seed { }
        val first = controller()
        open(first, "peer_a")
        withContext(Dispatchers.Main.immediate) {
            repeat(100) { first.updateDraft("A version $it") }
        }
        open(first, "peer_b")
        withContext(Dispatchers.Main.immediate) {
            assertEquals("", first.draft)
            repeat(100) { first.updateDraft("B version $it") }
        }
        open(first, "peer_a")
        withContext(Dispatchers.Main.immediate) {
            assertEquals("A version 99", first.draft)
            first.updateDraft("A final before dispose")
            first.dispose() // Same Main turn: final snapshot must drain without a UI idle gap.
        }
        disposeAndAwaitClosed(first)
        MessageStore(context, account).use {
            assertEquals("A final before dispose", it.draft("peer_a"))
            assertEquals("B version 99", it.draft("peer_b"))
        }

        val reopened = controller()
        open(reopened, "peer_b")
        withContext(Dispatchers.Main.immediate) { assertEquals("B version 99", reopened.draft) }
        open(reopened, "peer_a")
        withContext(Dispatchers.Main.immediate) {
            assertEquals("A final before dispose", reopened.draft)
            assertTrue(reopened.state is InboxState.Idle)
            assertFalse(reopened.canSend)
        }
    }

    @Test fun restoreOnlySafeTerminalRowsAndNeverOverwriteNewerDraft() = runBlocking {
        val phases = listOf("not_submitted", "rejected", "accepted", "needs_review")
        seed { store ->
            phases.forEachIndexed { index, phase ->
                store.enqueue(phase, "peer_a", (index + 1).toLong(), 100L + index,
                    JSONObject().put("body", "saved $phase"))
                if (phase != "not_submitted") assertTrue(store.begin(phase))
                store.settle(phase, phase)
            }
        }
        val inbox = controller()
        open(inbox, "peer_a")
        awaitMain("All terminal outbox rows must be published") { inbox.messages.size == phases.size }
        fun row(phase: String) = ChatRow("outbox:$phase", "forged UI body", true, 1, delivery = "rejected")

        // Admit these after the real startup recovery has completed, so they remain live work.
        seed { store ->
            store.enqueue("queued", "peer_a", 10, 200, JSONObject().put("body", "saved queued"))
            store.enqueue("submitting", "peer_a", 11, 201, JSONObject().put("body", "saved submitting"))
            assertTrue(store.begin("submitting"))
        }

        for (phase in listOf("not_submitted", "rejected")) {
            withContext(Dispatchers.Main.immediate) { inbox.restoreDraft(row(phase)) }
            awaitMain("Restore current stored text for $phase") { inbox.draft == "saved $phase" }
            withContext(Dispatchers.Main.immediate) { inbox.updateDraft("") }
        }

        // Accepted/review rows deliberately claim a rejected UI status; the store is authoritative.
        for (phase in listOf("accepted", "needs_review", "queued", "submitting")) {
            withContext(Dispatchers.Main.immediate) { inbox.restoreDraft(row(phase)) }
            awaitControllerTasks(inbox)
            withContext(Dispatchers.Main.immediate) { assertEquals("Must refuse $phase", "", inbox.draft) }
        }

        withContext(Dispatchers.Main.immediate) {
            inbox.updateDraft("newer draft")
            inbox.restoreDraft(row("rejected"))
        }
        awaitMain("Restoration must explicitly refuse to overwrite a newer draft") {
            inbox.notice?.contains("先保存或清空当前草稿") == true
        }
        withContext(Dispatchers.Main.immediate) {
            assertEquals("newer draft", inbox.draft)
            inbox.restoreDraft(row("not_submitted"))
            inbox.openThread("peer_b")
        }
        awaitMain("Switch must invalidate in-flight restoration") { inbox.selectedThread == "peer_b" }
        awaitControllerTasks(inbox)
        withContext(Dispatchers.Main.immediate) { assertEquals("", inbox.draft) }
        disposeAndAwaitClosed(inbox)
        MessageStore(context, account).use { assertEquals("newer draft", it.draft("peer_a")) }
    }

    @Test fun publishesRecallTokensForAcceptedOutboxAndSyncedHistory() = runBlocking {
        seed { store ->
            val pendingPayload = JSONObject()
                .put("operation", "op-pending")
                .put("client_id", 101L)
                .put("body", "pending body")
            store.enqueue("op-pending", "peer_a", 101L, 1_700_000_001L, pendingPayload)
            assertTrue(store.begin("op-pending"))
            store.settle("op-pending", "accepted", JSONObject().put("kind", "accepted").put("serverID", "9001"))

            val syncedPayload = JSONObject()
                .put("operation", "op-synced")
                .put("client_id", 102L)
                .put("body", "synced body")
            store.enqueue("op-synced", "peer_a", 102L, 1_700_000_002L, syncedPayload)
            assertTrue(store.begin("op-synced"))
            store.settle("op-synced", "accepted", JSONObject().put("kind", "accepted").put("serverID", "9002"))

            store.applyPage(
                JSONObject()
                    .put("cursor", JSONArray().put(1))
                    .put(
                        "messages",
                        JSONArray().put(
                            JSONObject()
                                .put("threadID", "peer_a")
                                .put("id", "9002")
                                .put("timestamp", 1_700_000_002L)
                                .put("outgoing", true)
                                .put("body", "synced body"),
                        ),
                    ),
            )
        }
        val inbox = controller()
        withContext(Dispatchers.Main.immediate) { inbox.openThread("peer_a") }
        awaitMain("Both accepted outbox and synced history rows must be published") {
            inbox.selectedThread == "peer_a" && inbox.messages.size == 2
        }
        awaitControllerTasks(inbox)
        val pendingRow = inbox.messages.first { it.id == "outbox:op-pending" }
        val syncedRow = inbox.messages.first { it.id == "9002" }
        assertEquals(RecallTokens("9001", "op-pending", 101L), recallTokens(pendingRow))
        assertEquals(RecallTokens("9002", "op-synced", 102L), recallTokens(syncedRow))
    }

    /** Preserve separate schemas while redirecting every database to this test's random prefix. */
    private class DatabaseContext(base: Context, private val testName: String) : ContextWrapper(base) {
        private val databaseNames = linkedMapOf<String, String>()
        private fun isolatedName(name: String): String = synchronized(databaseNames) {
            databaseNames.getOrPut(name) { "$testName-${databaseNames.size}.db" }
        }
        override fun getApplicationContext(): Context = this
        override fun getDatabasePath(name: String): File = baseContext.getDatabasePath(isolatedName(name))
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            baseContext.openOrCreateDatabase(isolatedName(name), mode, factory)
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?,
            errorHandler: DatabaseErrorHandler?): SQLiteDatabase =
            baseContext.openOrCreateDatabase(isolatedName(name), mode, factory, errorHandler)

        fun deleteTestDatabases() {
            val names = synchronized(databaseNames) { databaseNames.values.toList() }
            for (name in names) {
                check(name.startsWith("$testName-"))
                if (baseContext.getDatabasePath(name).exists()) {
                    assertTrue("Delete only an isolated test database: $name", baseContext.deleteDatabase(name))
                }
            }
        }
    }
}
