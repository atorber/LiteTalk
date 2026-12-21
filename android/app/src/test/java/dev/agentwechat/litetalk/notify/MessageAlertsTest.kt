package dev.agentwechat.litetalk.notify

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** MessageAlerts 的宿主单测：前两个向量取自 iOS CoreBoundariesTests 的 testAlertPolicyUsesEligibleUnreadRowsAndExistingWindow。 */
class MessageAlertsTest {
    private val now = 123_456L * 1000L
    private val a = AlertKey("fixture", "1")
    private val b = AlertKey("muted", "2")

    private fun rows(vararg keys: AlertKey): List<AlertEntry> = keys.map { AlertEntry(it, now) }

    @Test
    fun newestUnmutedUnreadRowIsShown() {
        val decision = MessageAlerts.decide(rows(b, a), now, now, setOf(a, b)) { if (it == b) AlertSkip.MUTED else null }
        assertEquals(AlertDecision.Show(a), decision)
    }

    @Test
    fun blockedNewestFallsThroughToTheNextUnreadRow() {
        val decision = MessageAlerts.decide(rows(b, a), now, now, setOf(b)) { AlertSkip.READING }
        assertEquals(AlertDecision.Skip(AlertSkip.READING), decision)
    }

    @Test
    fun emptyBatchHasNoDecision() {
        assertNull(MessageAlerts.decide(emptyList(), now, now, setOf(a, b)))
    }

    @Test
    fun rowsOlderThanTwoMinutesAreOutsideTheWindow() {
        val stale = AlertEntry(a, now - 120_001L)
        val decision = MessageAlerts.decide(listOf(stale), startMillis = now, nowMillis = now, unread = setOf(a))
        assertEquals(AlertDecision.Skip(AlertSkip.BEFORE_FOREGROUND), decision)
    }

    @Test
    fun windowStartsTwoSecondsBeforeThisReceiveBegan() {
        // 本轮接收刚开始：notBefore = max(start - 2 秒, now - 120 秒) = now - 2 秒，更早的不提醒。
        val justBefore = AlertEntry(a, now - 2_001L)
        val edge = AlertEntry(a, now - 2_000L)
        assertEquals(
            AlertDecision.Skip(AlertSkip.BEFORE_FOREGROUND),
            MessageAlerts.decide(listOf(justBefore), startMillis = now, nowMillis = now, unread = setOf(a)),
        )
        assertEquals(AlertDecision.Show(a), MessageAlerts.decide(listOf(edge), now, now, setOf(a)))
        // 本轮接收已持续近两分钟：窗口退到 120 秒上限。
        val longRunning = now - 118_000L
        assertEquals(
            AlertDecision.Skip(AlertSkip.BEFORE_FOREGROUND),
            MessageAlerts.decide(listOf(AlertEntry(a, now - 120_001L)), longRunning, now, setOf(a)),
        )
        assertEquals(AlertDecision.Show(a), MessageAlerts.decide(listOf(AlertEntry(a, now - 120_000L)), longRunning, now, setOf(a)))
    }

    @Test
    fun futureTimestampsBeyondTenSecondsAreIgnored() {
        val future = AlertEntry(a, now + 10_001L)
        assertEquals(
            AlertDecision.Skip(AlertSkip.BEFORE_FOREGROUND),
            MessageAlerts.decide(listOf(future), now, now, setOf(a)),
        )
    }

    @Test
    fun readRowsAreSkippedEvenWhenTheyAreTheOnlyCandidates() {
        assertEquals(AlertDecision.Skip(AlertSkip.ALREADY_READ), MessageAlerts.decide(rows(a), now, now, emptySet()))
    }

    @Test
    fun inputOrderDoesNotMatterAndNewestWins() {
        val older = AlertEntry(a, now - 1_000L)
        // 最新一条被屏蔽时才轮到旧的一条，与传入顺序无关。
        val decision = MessageAlerts.decide(listOf(older, AlertEntry(b, now)), now, now, setOf(a, b)) { key ->
            if (key == b) AlertSkip.MUTED else null
        }
        assertEquals(AlertDecision.Show(a), decision)
    }

    @Test
    fun equalTimestampsBreakTiesOnTheLargerId() {
        var shown: AlertKey? = null
        val decision = MessageAlerts.decide(listOf(AlertEntry(a, now), AlertEntry(b, now)), now, now, setOf(a, b)) { key ->
            shown = key
            null
        }
        assertEquals(AlertDecision.Show(b), decision)
        assertEquals(b, shown)
    }

    private fun row(vararg fields: Pair<String, Any>): JSONObject = JSONObject().apply {
        put("threadID", "t1")
        put("id", "m1")
        put("timestamp", 1_700_000_000L)
        fields.forEach { (key, value) -> put(key, value) }
    }

    @Test
    fun candidateTakesPlainIncomingRows() {
        val entry = MessageAlerts.candidate(row())
        assertEquals(AlertEntry(AlertKey("t1", "m1"), 1_700_000_000_000L), entry)
    }

    @Test
    fun candidateRejectsRowsThatNeverAlert() {
        assertNull(MessageAlerts.candidate(row("outgoing" to true)))
        assertNull(MessageAlerts.candidate(row("systemNoticeType" to 1)))
        assertNull(MessageAlerts.candidate(row("patNotice" to JSONObject())))
        assertNull(MessageAlerts.candidate(row("callHistory" to JSONObject())))
        assertNull(MessageAlerts.candidate(row("countsAsUnread" to false)))
        assertNull(MessageAlerts.candidate(row("id" to "")))
        assertNull(MessageAlerts.candidate(row("threadID" to "")))
    }

    @Test
    fun messageTextUsesConversationNameOrAppLabel() {
        assertEquals("张三" to "发来一条新消息", MessageAlerts.messageText("张三", "wxid_1", "小而美"))
        assertEquals("小而美" to "有一条新消息", MessageAlerts.messageText(null, "wxid_1", "小而美"))
        assertEquals("小而美" to "有一条新消息", MessageAlerts.messageText("  ", "wxid_1", "小而美"))
        assertEquals("小而美" to "有一条新消息", MessageAlerts.messageText("wxid_1", "wxid_1", "小而美"))
    }
}
