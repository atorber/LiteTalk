package dev.agentwechat.litetalk.workspace

import dev.agentwechat.litetalk.chat.ChatRow
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 已读回执的纯逻辑测试：边界选取规则、`read_sync::Intent` 的 JSON 形状（键名逐字）、
 * (thread, serverId) 去重，以及 [Conversation.unreadCount] 的透传。
 * 不发网络、不碰账号；Intent 形状必须与
 * rust/crates/protocol-bridge/src/read_sync.rs 的 `deny_unknown_fields` 定义一致。
 */
class ReadReceiptTest {
    private fun row(
        id: String,
        timestamp: Long,
        payload: JSONObject = JSONObject(),
        outgoing: Boolean = false,
    ) = ChatRow(id = id, body = "body", outgoing = outgoing, timestamp = timestamp, payload = payload.toString())

    @Test
    fun selectReadBoundaryPicksLatestEligibleIncomingRow() {
        val rows = listOf(
            row("1001", 100),
            // 对方撤回的消息不能当边界。
            row("1002", 101, JSONObject().put("recalled", true)),
            // 自己发的消息不算已读边界。
            row("1003", 102, outgoing = true),
            // 时间戳超出 u32 秒的行不能当边界。
            row("1004", 4_294_967_296L),
            row("1005", 103),
        )
        val boundary = selectReadBoundary("peer", rows)
        assertEquals(ReadReceiptBoundary("peer", "1005", 103L), boundary)
    }

    @Test
    fun selectReadBoundarySkipsMalformedServerIds() {
        val rows = listOf(
            // 行 id 是 outbox 前缀（历史行不会出现，但兜底规则同样要能拒绝）。
            row("outbox:op", 100),
            // 服务端编号带前导零 / 非数字都不规范。
            row("0123", 101),
            row("abc", 102),
            row("123456789012345678901", 103),
            row("1005", 104),
        )
        assertEquals("1005", selectReadBoundary("peer", rows)?.serverId)
    }

    @Test
    fun selectReadBoundaryPrefersPayloadServerMessageID() {
        // payload 上的 serverMessageID 优先于行 id 兜底。
        val rows = listOf(row("fallback-id", 100, JSONObject().put("serverMessageID", "9876543210")))
        assertEquals("9876543210", selectReadBoundary("peer", rows)?.serverId)
    }

    @Test
    fun selectReadBoundaryFallsBackToServerMessageIdKey() {
        val rows = listOf(row("row-id", 100, JSONObject().put("serverMessageId", "2468")))
        assertEquals("2468", selectReadBoundary("peer", rows)?.serverId)
    }

    @Test
    fun selectReadBoundaryReturnsNullWhenNothingQualifies() {
        assertNull(selectReadBoundary("peer", emptyList()))
        // 全是自己发的：没有可确认的边界。
        assertNull(selectReadBoundary("peer", listOf(row("1001", 100, outgoing = true))))
        // 时间戳 0 / 负数不算。
        assertNull(selectReadBoundary("peer", listOf(row("1001", 0))))
        assertNull(selectReadBoundary("peer", listOf(row("1001", -1))))
        // 坏 JSON payload 的行直接跳过。
        assertNull(selectReadBoundary("peer", listOf(ChatRow(id = "1001", body = "body", outgoing = false, timestamp = 100, payload = "not json"))))
    }

    @Test
    fun readReceiptIntentMatchesRustReadSyncIntentShape() {
        val boundary = ReadReceiptBoundary("peer", "9876543210", 100L)
        val intent = readReceiptIntent("account", boundary, "11111111-2222-3333-4444-555555555555")
        // 外层 snake_case 且 deny_unknown_fields：恰好这四个键。
        assertEquals(setOf("account", "confirmed_thread", "operation", "boundary"), intent.keys().asSequence().toSet())
        assertEquals("account", intent.getString("account"))
        assertEquals("peer", intent.getString("confirmed_thread"))
        assertEquals("11111111-2222-3333-4444-555555555555", intent.getString("operation"))
        // boundary 内是 camelCase 且 deny_unknown_fields：恰好这三个键。
        val nested = intent.getJSONObject("boundary")
        assertEquals(setOf("thread", "serverId", "throughTime"), nested.keys().asSequence().toSet())
        assertEquals("peer", nested.getString("thread"))
        assertEquals("9876543210", nested.getString("serverId"))
        assertEquals(100L, nested.getLong("throughTime"))
    }

    @Test
    fun readReceiptIntentSurvivesRoundTripThroughRustDenyUnknownFields() {
        // Rust 端反序列化一次再序列化，字段必须原样保留（deny_unknown_fields 下多一个键都活不下来）。
        val boundary = ReadReceiptBoundary("peer", "9876543210", 100L)
        val intent = readReceiptIntent("account", boundary, "operation")
        val round = JSONObject(intent.toString())
        assertEquals(readReceiptIntent("account", boundary, "operation").toString(), round.toString())
    }

    @Test
    fun ledgerDedupsByThreadAndServerId() {
        val ledger = ReadReceiptLedger()
        val boundary = ReadReceiptBoundary("peer", "9876543210", 100L)
        assertTrue(ledger.claim(boundary))
        assertFalse(ledger.claim(boundary))
        // 同一会话不同消息编号仍要发；不同会话同名编号也要发。
        assertTrue(ledger.claim(ReadReceiptBoundary("peer", "9876543211", 101L)))
        assertTrue(ledger.claim(ReadReceiptBoundary("other", "9876543210", 100L)))
    }

    @Test
    fun conversationUnreadCountDefaultsAndPassesThrough() {
        assertEquals(0, Conversation("peer", "preview", 100L, false).unreadCount)
        assertEquals(7, Conversation("peer", "preview", 100L, false, "title", 7).unreadCount)
    }
}
