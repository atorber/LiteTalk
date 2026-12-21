package dev.agentwechat.litetalk.mentions

import dev.agentwechat.litetalk.i18n.AppLocale
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class LocalMentionHistoryTest {
    private val me = "wxid_me"
    private val roomA = "1001@chatroom"
    private val roomB = "1002@chatroom"

    private lateinit var rows: List<LocalMentionMessage>
    private lateinit var index: LocalMentionIndex
    private lateinit var conversations: List<LocalMentionConversation>
    private lateinit var history: LocalMentionHistory

    @Before
    fun setUp() {
        AppLocale.reset()
        rows = listOf(
            message("101", roomA, 1_000, body = "  hello   team\nnext  "),
            message("102", roomA, 2_000, mentionIDs = listOf("notify@all"), body = "café meeting", senderID = "wxid_system"),
            message("201", roomB, 3_000, body = "hello from Bob", senderID = "wxid_bob"),
            message("103", roomA, 1_500, body = "😀".repeat(250)),
            message("104", roomA, 4_000, outgoing = true, body = "outgoing hello"),
            message("105", roomA, 5_000, local = true, body = "local hello"),
            message("106", roomA, 1_700, recalled = true, body = "消息已撤回"),
            message("107", roomA, 1_600, mentionIDs = listOf("wxid_other"), body = "hello other"),
            message("108", roomA, 1_600, mentionIDs = null, body = "hello none"),
        )
        index = LocalMentionIndex(me, rows)
        conversations = listOf(
            LocalMentionConversation(
                threadID = roomA,
                title = "Product Team",
                unreadMessageIDs = setOf(rows[0].key, rows[3].key),
                searchDetails = listOf("Room Alias"),
            ),
            LocalMentionConversation(
                threadID = roomB,
                title = "Design Group",
                searchDetails = listOf("Design Alias"),
            ),
        )
        history = LocalMentionHistory(
            index = index,
            conversations = conversations,
            senderName = { senderNameFor(it) },
            senderSearchTerms = { senderTermsFor(it) },
        )
    }

    private fun message(
        id: String,
        thread: String,
        ts: Long,
        mentionIDs: List<String>? = listOf(me),
        body: String = "",
        outgoing: Boolean = false,
        senderID: String? = "wxid_alice",
        local: Boolean? = null,
        recalled: Boolean = false,
    ): LocalMentionMessage {
        val base = LocalMentionMessage(
            id = id,
            threadID = thread,
            timestampMillis = ts,
            outgoing = outgoing,
            mentionIDs = mentionIDs,
            senderID = senderID,
            body = body,
            recalled = recalled,
        )
        return if (local == null) base else base.copy(local = local)
    }

    private fun senderNameFor(row: LocalMentionMessage): String? = when (row.senderID) {
        "wxid_alice" -> "Alice Zhang"
        "wxid_bob" -> "Bob Li"
        "wxid_system" -> "System Bot"
        else -> null
    }

    private fun senderTermsFor(row: LocalMentionMessage): List<String> =
        if (row.senderID == "wxid_alice") listOf("小艾", "老艾") else emptyList()

    private fun ids(page: LocalMentionPage): List<String> = page.items.map { it.messageID }

    @Test
    fun classifyRequiresAnIncomingValidServerGroupMentionAndDirectWins() {
        val base = message("501", roomA, 1_000)
        assertEquals(LocalMentionKind.Direct, LocalMentionKind.classify(base, me))
        assertEquals(
            LocalMentionKind.Direct,
            LocalMentionKind.classify(base.copy(mentionIDs = listOf("notify@all", me)), me),
        )
        assertEquals(
            LocalMentionKind.Everyone,
            LocalMentionKind.classify(base.copy(mentionIDs = listOf("notify@all")), me),
        )
        assertNull(LocalMentionKind.classify(base.copy(mentionIDs = listOf("wxid_other")), me))
        assertNull(LocalMentionKind.classify(base.copy(mentionIDs = null), me))
        assertNull(LocalMentionKind.classify(base.copy(outgoing = true), me))
        assertNull(LocalMentionKind.classify(base.copy(local = true), me))
        assertNull(LocalMentionKind.classify(base.copy(id = "not-a-server-id"), me))
        assertNull(LocalMentionKind.classify(base.copy(id = "0"), me))
        assertNull(LocalMentionKind.classify(base.copy(threadID = "wxid_bob"), me))

        assertEquals(LocalMentionKind.Direct, LocalMentionKind.fromWire("direct"))
        assertEquals(LocalMentionKind.Everyone, LocalMentionKind.fromWire("everyone"))
        assertNull(LocalMentionKind.fromWire("Direct"))
        assertNull(LocalMentionKind.fromWire("at"))
        assertEquals("@我", LocalMentionKind.Direct.title)
        assertEquals("@所有人", LocalMentionKind.Everyone.title)
    }

    @Test
    fun fromJsonReadsSecondsMentionsSenderAndRedaction() {
        val parsed = LocalMentionMessage.fromJson(
            JSONObject()
                .put("id", "9001")
                .put("threadID", roomA)
                .put("timestamp", 1_700_000_000L)
                .put("outgoing", false)
                .put("body", "hello")
                .put("mentionIDs", JSONArray().put(me).put(""))
                .put("groupSenderID", "wxid_alice"),
        )
        assertEquals("9001", parsed.id)
        assertEquals(roomA, parsed.threadID)
        assertEquals(1_700_000_000_000L, parsed.timestampMillis)
        assertEquals(listOf(me), parsed.mentionIDs)
        assertEquals("wxid_alice", parsed.senderID)
        assertEquals("hello", parsed.body)
        assertFalse(parsed.local)
        assertFalse(parsed.recalled)
        assertTrue(parsed.readable)
        assertEquals(LocalMentionKind.Direct, LocalMentionKind.classify(parsed, me))

        val outbox = LocalMentionMessage.fromJson(
            JSONObject().put("id", "outbox:op").put("threadID", roomA).put("timestamp", 1L)
                .put("mentionIDs", JSONArray().put(me)),
        )
        assertTrue(outbox.local)
        assertFalse(outbox.readable)
        assertNull(LocalMentionKind.classify(outbox, me))

        val missingIds = LocalMentionMessage.fromJson(
            JSONObject().put("id", "9002").put("threadID", roomA).put("timestamp", 1L),
        )
        assertNull(missingIds.mentionIDs)
        assertNull(missingIds.senderID)

        val fallbackSender = LocalMentionMessage.fromJson(
            JSONObject().put("id", "9005").put("threadID", roomA).put("timestamp", 1L)
                .put("groupSenderID", "").put("senderID", "wxid_bob"),
        )
        assertEquals("wxid_bob", fallbackSender.senderID)

        val recalled = LocalMentionMessage.fromJson(
            JSONObject().put("id", "9003").put("threadID", roomA).put("timestamp", 1L)
                .put("body", "消息已撤回").put("mentionIDs", JSONArray().put(me)),
        )
        assertTrue(recalled.recalled)
        assertFalse(recalled.readable)

        val flagged = LocalMentionMessage.fromJson(
            JSONObject().put("id", "9004").put("threadID", roomA).put("timestamp", 1L).put("recalled", true),
        )
        assertTrue(flagged.recalled)

        assertEquals(1_700_000_000_000L, mentionTimestampMillis(1_700_000_000_000L))
        assertEquals(1_700_000_000_000L, mentionTimestampMillis(1_700_000_000L))
        assertEquals(0L, mentionTimestampMillis(0L))

        val fromJsonIndex = LocalMentionIndex.fromJson(
            me,
            listOf(
                JSONObject().put("id", "9001").put("threadID", roomA).put("timestamp", 1_700_000_000L)
                    .put("mentionIDs", JSONArray().put(me)),
            ),
        )
        assertEquals(1, fromJsonIndex.entries.size)
        assertEquals("9001", fromJsonIndex.message(fromJsonIndex.entries.single()).id)
    }

    @Test
    fun indexSortsByTimestampThreadAndIdDescendingAndKeepsSnapshotDuplicates() {
        assertEquals(listOf("201", "102", "106", "103", "101"), index.entries.map { index.message(it).id })
        assertEquals(5, index.entries.size)
        assertEquals(rows.size, index.rows.size)
        assertEquals(setOf(roomA, roomB), index.rooms)
        assertEquals(
            listOf(LocalMentionKind.Direct, LocalMentionKind.Everyone, LocalMentionKind.Direct, LocalMentionKind.Direct, LocalMentionKind.Direct),
            index.entries.map { it.kind },
        )

        val first = message("10", roomA, 500)
        val second = message("11", roomA, 500)
        // Server ids must be canonical positive decimals, so the tie uses a valid roomB id.
        val otherRoom = message("299", roomB, 500)
        val tieIndex = LocalMentionIndex(me, listOf(first, otherRoom, second))
        assertEquals(listOf("299", "11", "10"), tieIndex.entries.map { tieIndex.message(it).id })

        val duplicates = LocalMentionIndex(me, listOf(first, first))
        assertEquals(2, duplicates.entries.size)
        assertEquals(setOf(roomA), duplicates.rooms)
    }

    @Test
    fun queryReturnsReadableHitsNewestFirstWithUnreadAndPreview() {
        val page = history.query()
        assertEquals(4, page.count)
        assertFalse(page.queryTooLong)
        assertEquals(listOf("201", "102", "103", "101"), ids(page))

        val bob = page.items[0]
        assertEquals(me, bob.account)
        assertEquals("201", bob.messageID)
        assertEquals(roomB, bob.threadID)
        assertEquals(LocalMentionKind.Direct, bob.kind)
        assertEquals(3_000L, bob.timestampMillis)
        assertEquals("Design Group", bob.chatTitle)
        assertEquals("Bob Li", bob.sender)
        assertEquals("hello from Bob", bob.preview)
        assertFalse(bob.unread)

        val everyone = page.items[1]
        assertEquals(LocalMentionKind.Everyone, everyone.kind)
        assertEquals("System Bot", everyone.sender)
        assertEquals("café meeting", everyone.preview)
        assertFalse(everyone.unread)

        val longHit = page.items[2]
        assertEquals("103", longHit.messageID)
        assertEquals("Alice Zhang", longHit.sender)
        assertTrue(longHit.unread)
        assertEquals(200, longHit.preview.codePointCount(0, longHit.preview.length))
        assertEquals("😀".repeat(200), longHit.preview)

        val first = page.items[3]
        assertEquals("101", first.messageID)
        assertEquals("hello team next", first.preview)
        assertTrue(first.unread)
        assertEquals("Alice Zhang", first.sender)
    }

    @Test
    fun querySupportsKindScopeLimitAndTotalCount() {
        assertEquals(listOf("201", "103", "101"), ids(history.query(kind = LocalMentionKind.Direct)))
        assertEquals(3, history.query(kind = LocalMentionKind.Direct).count)
        assertEquals(listOf("102"), ids(history.query(kind = LocalMentionKind.Everyone)))

        val scoped = history.query(scope = setOf(roomB))
        assertEquals(1, scoped.count)
        assertEquals(listOf("201"), ids(scoped))
        assertEquals(0, history.query(scope = emptySet()).count)
        assertEquals(0, history.query(scope = setOf("1003@chatroom")).count)

        val limited = history.query(limit = 2)
        assertEquals(4, limited.count)
        assertEquals(listOf("201", "102"), ids(limited))
        assertEquals(0, history.query(limit = 0).count)
        assertTrue(history.query(limit = 0).items.isEmpty())
    }

    @Test
    fun querySearchesTitleDetailsBodyAndSenderWithFoldedAccents() {
        assertEquals(listOf("201", "101"), ids(history.query("hello")))
        assertEquals(2, history.query("hello").count)
        assertEquals(listOf("201", "101"), ids(history.query("  hello  ")))
        assertEquals(listOf("102"), ids(history.query("CAFE")))
        assertEquals(listOf("102"), ids(history.query("café")))
        assertEquals(listOf("102", "103", "101"), ids(history.query("product")))
        assertEquals(listOf("102", "103", "101"), ids(history.query("room alias")))
        assertEquals(listOf("201"), ids(history.query("design alias")))
        assertEquals(listOf("103", "101"), ids(history.query("zhang")))
        assertEquals(listOf("103", "101"), ids(history.query("alice")))
        assertEquals(listOf("201"), ids(history.query("bob")))
        assertTrue(history.query("no-such-term").items.isEmpty())
        assertEquals(0, history.query("no-such-term").count)
    }

    @Test
    fun queryRejectsSearchTermsOver512Utf8Bytes() {
        val tooLong = history.query("x".repeat(513))
        assertTrue(tooLong.queryTooLong)
        assertEquals(0, tooLong.count)
        assertTrue(tooLong.items.isEmpty())
        assertFalse(history.query("x".repeat(512)).queryTooLong)
        assertTrue(history.query("你".repeat(171)).queryTooLong)
        assertFalse(history.query("你".repeat(170)).queryTooLong)
    }

    @Test
    fun queryOnlyUsesLocalSenderNamesWhenRequestedAndUnscoped() {
        assertEquals(0, history.query("小艾").count)
        assertEquals(0, history.query("小艾", includeLocalNames = false).count)
        assertEquals(listOf("103", "101"), ids(history.query("小艾", includeLocalNames = true)))
        assertEquals(listOf("103", "101"), ids(history.query("老艾", includeLocalNames = true)))
        assertEquals(0, history.query("小艾", scope = setOf(roomA), includeLocalNames = true).count)
    }

    @Test
    fun permitsLocalMentionRechecksAccountVisibilityAndFreshRow() {
        val page = history.query(kind = LocalMentionKind.Direct)
        val bob = page.items.first { it.messageID == "201" }
        val alice = page.items.first { it.messageID == "101" }
        assertTrue(history.permitsLocalMention(bob))
        assertTrue(history.permitsLocalMention(alice))
        assertFalse(history.permitsLocalMention(bob.copy(account = "wxid_other")))
        assertFalse(history.permitsLocalMention(bob.copy(kind = LocalMentionKind.Everyone)))
        assertFalse(history.permitsLocalMention(bob.copy(messageID = "999")))

        val withoutRoomB = LocalMentionHistory(
            index = index,
            conversations = conversations.filter { it.threadID == roomA },
            senderName = { senderNameFor(it) },
            senderSearchTerms = { senderTermsFor(it) },
        )
        assertFalse(withoutRoomB.permitsLocalMention(bob))

        var fresh: LocalMentionMessage? = null
        val reloading = LocalMentionHistory(
            index = index,
            conversations = conversations,
            senderName = { senderNameFor(it) },
            senderSearchTerms = { senderTermsFor(it) },
            reloadMessage = { _, _ -> fresh },
        )
        fresh = rows[2]
        assertTrue(reloading.permitsLocalMention(bob))
        fresh = rows[2].copy(outgoing = true)
        assertFalse(reloading.permitsLocalMention(bob))
        fresh = rows[2].copy(recalled = true)
        assertFalse(reloading.permitsLocalMention(bob))
        fresh = rows[2].copy(mentionIDs = listOf("wxid_other"))
        assertFalse(reloading.permitsLocalMention(bob))
        fresh = rows[2].copy(local = true)
        assertFalse(reloading.permitsLocalMention(bob))
        fresh = null
        assertFalse(reloading.permitsLocalMention(bob))
    }
}