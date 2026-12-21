package dev.agentwechat.litetalk.moments

import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.agentwechat.litetalk.storage.MessageStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/**
 * 互动收件箱控制器的本地优先语义测试：只用一个随机名的测试库，不碰应用收件箱、不发网络。
 *
 * 覆盖：台账解码、moments_sync 单次触发与游标前进、游标回退/回执无效/落库失败时内存不变、
 * 已读水位只在推进时发协议、超过时钟上界不发协议、单条已读先落库再放行。
 */
@RunWith(AndroidJUnit4::class)
class MomentsInteractionsControllerTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "moments-interactions-test-${UUID.randomUUID()}.sqlite3"
    private val account = "wxid_me"
    private lateinit var store: MessageStore
    private lateinit var host: FakeHost
    private val scope = CoroutineScope(Dispatchers.Unconfined)

    private class FakeHost(
        override val account: String,
        private val store: MessageStore,
   ) : MomentsInteractionsHost {
        override var connected = true
        var failStore = false
        var syncReply: JSONObject? = null
        var readReply: JSONObject? = null
        val syncKeys = mutableListOf<ByteArray?>()
        val notices = mutableListOf<Long>()

        override suspend fun momentsSync(key: ByteArray?): JSONObject? {
            syncKeys += key
            return syncReply
        }

        override suspend fun markNoticesRead(through: Long): JSONObject? {
            notices += through
            return readReply
        }

        override suspend fun <T> store(block: suspend (MessageStore) -> T): T? =
            if (failStore) null else runCatching { block(store) }.getOrNull()
    }

    @Before fun setup() {
        store = MessageStore(context, account, name)
        host = FakeHost(account, store)
    }

    @After fun cleanup() {
        store.close()
        context.deleteDatabase(name)
    }

    private fun controller(nowSeconds: () -> Long = { 1_000L }) =
        MomentsInteractionsController(host, scope, nowSeconds)

    private fun key(text: String) = Base64.encodeToString(text.toByteArray(), Base64.NO_WRAP)

    private fun row(id: String, createdAt: Long, from: String = "wxid_friend"): JSONObject = JSONObject()
        .put("id", id).put("post_id", "30").put("from_username", from).put("from_nickname", "朋友")
        .put("to_username", account).put("to_nickname", "我").put("kind", 1).put("category", "like")
        .put("content", "").put("created_at", createdAt)
        .put("comment_id", JSONObject.NULL).put("reply_comment_id", JSONObject.NULL)
        .put("comment_id2", JSONObject.NULL).put("reply_comment_id2", JSONObject.NULL)
        .put("ref_content", JSONObject.NULL)

    private fun reply(nextKey: String, vararg rows: JSONObject): JSONObject = JSONObject()
        .put("kind", "moments_sync").put("account", account)
        .put("momentsSync", JSONObject().put("next_key", nextKey).put("has_more", false)
            .put("interactions", JSONArray(rows.toList())).put("moments", JSONObject.NULL))

    private fun ledger() = store.loadMomentsLedger()?.let(MomentsInteractionsModel::decode)

    @Test
    fun startRestoresThePersistedLedger() {
        val seed = MomentsInteractionsModel.State(
            "seed".toByteArray(),
            listOf(MomentsInteractionsModel.Interaction(
                "a", "30", "wxid_friend", "朋友", account, "我", 1, "like", "", 100, null, null, null, null, null)),
            setOf("a"), 0, emptySet(),
        )
        store.commitMomentsLedger(null, MomentsInteractionsModel.encode(seed))
        val controller = controller()
        controller.start()
        assertEquals(1, controller.unreadCount)
        assertEquals(listOf("a"), controller.state.interactions.map { it.id })
        assertEquals("seed", String(controller.state.syncKey!!))
    }

    @Test
    fun syncMergesPersistsAndSendsTheAdvancedKeyNextTime() {
        host.syncReply = reply(key("k1"), row("a", 100), row("b", 200))
        val controller = controller()
        assertTrue(controller.sync())
        assertEquals(listOf("b", "a"), controller.state.interactions.map { it.id })
        assertEquals(setOf("a", "b"), controller.state.unreadIds)
        assertNull(controller.message)
        assertEquals(1, host.syncKeys.size)
        assertNull(host.syncKeys.single())
        assertEquals(listOf("b", "a"), ledger()!!.interactions.map { it.id })
        assertEquals("k1", String(ledger()!!.syncKey!!))
        host.syncReply = reply(key("k2"), row("c", 300))
        assertTrue(controller.sync())
        assertEquals(listOf("c", "b", "a"), controller.state.interactions.map { it.id })
        assertEquals(2, host.syncKeys.size)
        assertEquals("k1", String(host.syncKeys[1]!!))
        assertEquals("k2", String(ledger()!!.syncKey!!))
        // 同一时刻只允许一个在途同步。
        assertTrue(controller.sync())
        assertEquals(3, host.syncKeys.size)
    }

    @Test
    fun syncRejectsCursorRegressionAndInvalidRepliesWithoutTouchingState() {
        host.syncReply = reply(key("k1"), row("a", 100))
        val controller = controller()
        controller.sync()
        val before = controller.state
        host.syncReply = reply("", row("b", 200))
        controller.sync()
        assertEquals("朋友圈互动同步回执无效。", controller.message)
        assertEquals(before.interactions, controller.state.interactions)
        assertEquals("k1", String(ledger()!!.syncKey!!))
        host.syncReply = reply(key("k2")).put("kind", "moments_error")
        controller.sync()
        assertEquals("朋友圈互动同步回执无效。", controller.message)
        assertEquals(1, controller.state.interactions.size)
        host.syncReply = null
        controller.sync()
        assertEquals("朋友圈互动同步失败，稍后再试。", controller.message)
        assertEquals(1, controller.state.interactions.size)
        assertEquals("k1", String(ledger()!!.syncKey!!))
    }

    @Test
    fun syncKeepsMemoryWhenTheLedgerCannotBeCommitted() {
        host.syncReply = reply(key("k1"), row("a", 100))
        host.failStore = true
        val controller = controller()
        controller.sync()
        assertEquals("朋友圈互动及同步进度未保存，稍后重试。", controller.message)
        assertTrue(controller.state.interactions.isEmpty())
        assertNull(ledger())
    }

    @Test
    fun syncRequiresAConnectedAccount() {
        host.connected = false
        val controller = controller()
        assertFalse(controller.sync())
        assertEquals("未连接，稍后再试。", controller.message)
        assertTrue(host.syncKeys.isEmpty())
    }

    @Test
    fun markAllReadPersistsFirstThenSendsTheWatermark() {
        host.syncReply = reply(key("k1"), row("a", 100), row("b", 300))
        host.readReply = JSONObject().put("kind", "moment_notices_read").put("account", account).put("accepted", true)
        val controller = controller()
        controller.sync()
        controller.markAllRead()
        assertEquals(listOf(300L), host.notices)
        assertEquals("已读状态已同步。", controller.message)
        assertFalse(controller.markingRead)
        assertTrue(controller.state.unreadIds.isEmpty())
        assertEquals(300L, ledger()!!.readThrough)
        assertEquals(0, controller.unreadCount)
        // 再次点击没有可推进的水位：不重复发协议。
        controller.markAllRead()
        assertEquals(listOf(300L), host.notices)
    }

    @Test
    fun markAllReadReportsLocalOnlyWhenTheServiceDoesNotConfirm() {
        host.syncReply = reply(key("k1"), row("a", 300))
        host.readReply = JSONObject().put("kind", "moment_notices_read").put("account", account).put("accepted", false)
        val controller = controller()
        controller.sync()
        controller.markAllRead()
        assertEquals(listOf(300L), host.notices)
        assertEquals("已在本机标为已读，其他设备尚未确认。", controller.message)
        assertTrue(controller.state.unreadIds.isEmpty())
        host.syncReply = null
        host.readReply = null
        val other = controller()
        other.sync()
        assertEquals(0, other.unreadCount)
    }

    @Test
    fun markAllReadSendsNoProtocolWhenTheWatermarkDoesNotAdvanceOrExceedsTheClock() {
        host.syncReply = reply(key("k1"), row("a", 100))
        val stale = controller()
        stale.sync()
        val frozen = MomentsInteractionsModel.State(
            stale.state.syncKey, stale.state.interactions, stale.state.unreadIds, 500, emptySet())
        store.commitMomentsLedger(store.loadMomentsLedger(), MomentsInteractionsModel.encode(frozen))
        val controller = controller()
        controller.start()
        controller.markAllRead()
        assertTrue(host.notices.isEmpty())
        assertNull(controller.message)
        assertTrue(controller.state.unreadIds.isEmpty())
        assertEquals(500L, ledger()!!.readThrough)

        host.syncReply = reply(key("k2"), row("future", 5_000))
        val ahead = controller { 1_000L }
        ahead.start()
        ahead.sync()
        ahead.markAllRead()
        assertTrue(host.notices.isEmpty())
        assertEquals("已在本机标为已读，其他设备尚未确认。", ahead.message)
        assertEquals(5_000L, ledger()!!.readThrough)
    }

    @Test
    fun markAllReadKeepsUnreadWhenTheLedgerCannotBeCommitted() {
        host.syncReply = reply(key("k1"), row("a", 300))
        val controller = controller()
        controller.sync()
        host.failStore = true
        controller.markAllRead()
        assertEquals("未能保存已读状态，请稍后重试。", controller.message)
        assertEquals(setOf("a"), controller.state.unreadIds)
        assertTrue(host.notices.isEmpty())
        assertFalse(controller.markingRead)
    }

    @Test
    fun singleItemReadPersistsBeforeItReportsSuccess() {
        host.syncReply = reply(key("k1"), row("a", 100), row("b", 200))
        val controller = controller()
        controller.sync()
        assertTrue(runBlocking { controller.markRead("a") })
        assertEquals(setOf("b"), controller.state.unreadIds)
        assertEquals(setOf("b"), ledger()!!.unreadIds)
        // 已读条目再次点击不需要写库，也直接放行。
        assertTrue(runBlocking { controller.markRead("a") })
        host.failStore = true
        assertFalse(runBlocking { controller.markRead("b") })
        assertEquals("未能保存互动记录，请稍后重试。", controller.message)
        assertEquals(setOf("b"), controller.state.unreadIds)
        assertTrue(host.notices.isEmpty())
    }

    @Test
    fun clearLocalEmptiesTheListWithoutProtocolOrCursorLoss() {
        host.syncReply = reply(key("k1"), row("a", 100))
        val controller = controller()
        controller.sync()
        controller.clearLocal()
        assertTrue(controller.state.interactions.isEmpty())
        assertEquals("k1", String(controller.state.syncKey!!))
        assertTrue(ledger()!!.interactions.isEmpty())
        assertTrue(host.notices.isEmpty())
        host.failStore = true
        host.syncReply = reply(key("k2"), row("b", 200))
        controller.sync()
        assertTrue(controller.state.interactions.isEmpty())
        assertEquals("朋友圈互动及同步进度未保存，稍后重试。", controller.message)
    }
}
