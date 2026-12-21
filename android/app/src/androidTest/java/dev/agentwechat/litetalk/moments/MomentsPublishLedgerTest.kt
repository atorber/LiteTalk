package dev.agentwechat.litetalk.moments

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 发表台账测试：用内存 MomentsPublishJournal 复刻 SharedPreferences 的读写语义。
 *
 * 覆盖时钟单调与设备时间回退、落盘失败即停用、pending 生命周期、重启语义（submitting → needs_review），
 * 以及台账不可信时整体停用（账号串台 / operation 不规范 / 超 128 KiB / 读不出来）。
 */
class MomentsPublishLedgerTest {
    private val account = "wxid_me"
    private val operation = "11111111-2222-3333-4444-55555555aaaa"
    private val otherOperation = "22222222-2222-3333-4444-55555555bbbb"

    /** 与 PreferencesMomentsPublishJournal 同语义：read 也强制 128 KiB 上限。 */
    private class MemoryJournal : MomentsPublishJournal {
        var stored: String? = null
        var writes = 0
        var failRead = false
        var failWrite = false

        override fun read(): JSONObject? {
            if (failRead) throw IllegalStateException("journal unreadable")
            val text = stored ?: return null
            require(text.toByteArray().size <= MomentsPublishLedger.MAX_JOURNAL_BYTES)
            return JSONObject(text)
        }

        override fun write(value: JSONObject) {
            if (failWrite) throw IllegalStateException("journal unwritable")
            writes += 1
            stored = value.toString()
        }

        fun pending(): JSONObject? = stored?.let { JSONObject(it).optJSONObject("pending") }
        fun clock(): Long = stored?.let { JSONObject(it).optLong("clock", -1L) } ?: -1L
    }

    private fun newLedger(journal: MemoryJournal = MemoryJournal()): MomentsPublishLedger =
        MomentsPublishLedger(account, journal)

    private fun publishIntent(content: String = "正文"): JSONObject =
        MomentsPublish.intent(account, operation, 1_700_000_000L, "friends", content, "none", 0)

    // ---- 全新台账 ----

    @Test
    fun freshLedgerHasNoPendingAndIsUsable() {
        val ledger = newLedger()
        assertNull(ledger.pending)
        assertFalse(ledger.hasPending)
        assertTrue(ledger.usable)
        assertNull(ledger.error)
        assertEquals(0L, ledger.clockSeconds)
    }

    // ---- 时钟 ----

    @Test
    fun reserveTimeIsMonotonicAndPersistsTheClock() {
        val journal = MemoryJournal()
        val ledger = newLedger(journal)
        assertEquals(1_000L, ledger.reserveTime(1_000L))
        assertEquals(1_000L, ledger.clockSeconds)
        // 同一秒内再预约：必须严格递增，否则 Rust 会把两次发表当成同一次。
        assertEquals(1_001L, ledger.reserveTime(1_000L))
        assertEquals(1_001L, ledger.clockSeconds)
        assertEquals(1_001L, journal.clock())
        // 时间前进了 90 秒：直接取当前时间。
        assertEquals(1_091L, ledger.reserveTime(1_091L))
        assertNull(ledger.error)
        assertTrue(ledger.usable)
    }

    @Test
    fun reserveTimeRefusesWhenTheDeviceClockRunsBehind() {
        val journal = MemoryJournal()
        val ledger = newLedger(journal)
        ledger.reserveTime(10_000L)
        // now 落后 9000 秒：next = 10001 > 1000 + 60。
        assertNull(ledger.reserveTime(1_000L))
        assertNotNull(ledger.error)
        // 这是时间问题而不是存储问题：台账仍可用，已落盘的 clock 不被改写。
        assertTrue(ledger.usable)
        assertEquals(10_000L, ledger.clockSeconds)
        assertEquals(10_000L, journal.clock())
    }

    @Test
    fun reserveTimeFailsAndDisablesTheLedgerWhenTheJournalCannotBeWritten() {
        val journal = MemoryJournal()
        val ledger = newLedger(journal)
        journal.failWrite = true
        assertNull(ledger.reserveTime(1_000L))
        assertFalse(ledger.usable)
        assertNotNull(ledger.error)
        assertEquals(0L, ledger.clockSeconds)
        // 停用后不再尝试落盘。
        journal.failWrite = false
        assertNull(ledger.reserveTime(1_000L))
        assertEquals(0, journal.writes)
    }

    // ---- reserve ----

    @Test
    fun reserveStoresAPreparedRecordWithACopiedIntent() {
        val journal = MemoryJournal()
        val ledger = newLedger(journal)
        ledger.reserveTime(1_000L)
        val intent = publishIntent()
        assertTrue(ledger.reserve(operation, intent, 3))
        val pending = ledger.pending
        requireNotNull(pending)
        assertEquals("prepared", pending.getString("phase"))
        assertEquals(3, pending.getInt("mediaCount"))
        assertEquals(account, pending.getString("account"))
        assertEquals(operation, pending.getString("operation"))
        assertEquals(operation, pending.getJSONObject("intent").getString("operation"))
        assertEquals(1_000L, journal.clock())
        assertEquals("prepared", requireNotNull(journal.pending()).getString("phase"))
        // 台账里的 intent 是深拷贝：改动原对象不会污染已落盘的记录。
        intent.put("content", "改过的正文")
        assertEquals("正文", pending.getJSONObject("intent").getString("content"))
        assertEquals("正文", requireNotNull(journal.pending()).getJSONObject("intent").getString("content"))
    }

    @Test
    fun reserveRefusesASecondPendingRecord() {
        val ledger = newLedger()
        assertTrue(ledger.reserve(operation, publishIntent(), 0))
        val second = publishIntent()
        assertFalse(ledger.reserve(otherOperation, second, 0))
        assertNotNull(ledger.error)
        assertEquals(operation, requireNotNull(ledger.pending).getString("operation"))
    }

    @Test
    fun reserveRejectsOutOfRangeMediaCounts() {
        for (count in listOf(-1, MomentsPublish.MAX_IMAGES + 1)) {
            val journal = MemoryJournal()
            val ledger = newLedger(journal)
            assertFalse(ledger.reserve(operation, publishIntent(), count))
            assertNotNull(ledger.error)
            assertNull(ledger.pending)
            // 被拒绝时不应落盘任何 pending。
            assertNull(journal.pending())
            assertEquals(0, journal.writes)
        }
        val journal = MemoryJournal()
        val ledger = newLedger(journal)
        assertTrue(ledger.reserve(operation, publishIntent(), MomentsPublish.MAX_IMAGES))
        assertEquals(MomentsPublish.MAX_IMAGES, requireNotNull(ledger.pending).getInt("mediaCount"))
    }

    // ---- 阶段迁移 ----

    @Test
    fun markSubmittingAndFinishMoveThePhaseAndTrackThePostId() {
        val journal = MemoryJournal()
        val ledger = newLedger(journal)
        assertTrue(ledger.reserve(operation, publishIntent(), 1))
        assertTrue(ledger.markSubmitting())
        assertEquals("submitting", requireNotNull(ledger.pending).getString("phase"))
        assertEquals("submitting", requireNotNull(journal.pending()).getString("phase"))
        assertFalse(requireNotNull(ledger.pending).has("postId"))

        assertTrue(ledger.finish("accepted", "18446744073709551615"))
        assertEquals("accepted", requireNotNull(ledger.pending).getString("phase"))
        assertEquals("18446744073709551615", requireNotNull(ledger.pending).getString("postId"))
        assertEquals("18446744073709551615", requireNotNull(journal.pending()).getString("postId"))

        // needs_review + null：postId 必须被清除，避免下一次结果读到旧 postId。
        assertTrue(ledger.finish("needs_review", null))
        assertEquals("needs_review", requireNotNull(ledger.pending).getString("phase"))
        assertFalse(requireNotNull(ledger.pending).has("postId"))
        assertFalse(requireNotNull(journal.pending()).has("postId"))
        // 记录仍在：结果未知必须保留现场并保持锁定。
        assertTrue(ledger.hasPending)
    }

    @Test
    fun finishRejectsUnknownPhases() {
        val ledger = newLedger()
        assertTrue(ledger.reserve(operation, publishIntent(), 0))
        rejects { ledger.finish("surprise", null) }
        rejects { ledger.finish("prepared ", null) }
        // 被拒绝的迁移不改动现有记录。
        assertEquals("prepared", requireNotNull(ledger.pending).getString("phase"))
    }

    @Test
    fun transitionsAndClearReturnFalseWithoutAPendingRecord() {
        val ledger = newLedger()
        assertFalse(ledger.markSubmitting())
        assertFalse(ledger.finish("accepted", "42"))
        assertFalse(ledger.finish("needs_review", null))
        // 没有未决记录时 clear 视为成功（幂等）。
        assertTrue(ledger.clear())
        assertTrue(ledger.unlockConfirmed())
    }

    @Test
    fun clearAndUnlockRemoveThePendingRecord() {
        val journal = MemoryJournal()
        val ledger = newLedger(journal)
        assertTrue(ledger.reserve(operation, publishIntent(), 0))
        assertTrue(ledger.clear())
        assertNull(ledger.pending)
        assertFalse(ledger.hasPending)
        assertNull(journal.pending())
        assertEquals(0L, journal.clock())

        assertTrue(ledger.reserve(operation, publishIntent(), 0))
        assertTrue(ledger.unlockConfirmed())
        assertNull(ledger.pending)
        assertTrue(ledger.usable)
    }

    // ---- 重启语义 ----

    @Test
    fun restartDegradesSubmittingToNeedsReview() {
        val journal = MemoryJournal()
        journal.stored = seeded("submitting", "18446744073709551615", account, operation)
        val ledger = newLedger(journal)
        assertTrue(ledger.usable)
        assertEquals("needs_review", requireNotNull(ledger.pending).getString("phase"))
        assertEquals(account, requireNotNull(ledger.pending).getString("account"))
        // 降级结果必须立刻落盘，否则下次启动会重放同一条 submitting 记录。
        assertEquals("needs_review", requireNotNull(journal.pending()).getString("phase"))
        assertEquals(1, journal.writes)
        assertEquals(1_234L, ledger.clockSeconds)
        assertEquals(1_234L, journal.clock())
        // 降级后仍是锁定状态。
        assertTrue(ledger.hasPending)
    }

    @Test
    fun restartKeepsNeedsReviewAndRepairsNothing() {
        val journal = MemoryJournal()
        journal.stored = seeded("needs_review", null, account, operation)
        val ledger = newLedger(journal)
        assertTrue(ledger.usable)
        assertEquals("needs_review", requireNotNull(ledger.pending).getString("phase"))
        assertEquals(0, journal.writes)

        // prepared（还没走到 submitting）同样保持原状：用户可能只是没点发表就退出。
        val prepared = MemoryJournal()
        prepared.stored = seeded("prepared", null, account, operation)
        val second = newLedger(prepared)
        assertTrue(second.usable)
        assertEquals("prepared", requireNotNull(second.pending).getString("phase"))
        assertEquals(0, prepared.writes)
    }

    @Test
    fun restartDisablesTheLedgerForAForeignAccount() {
        val journal = MemoryJournal()
        journal.stored = seeded("prepared", null, "wxid_other", operation)
        val ledger = newLedger(journal)
        assertFalse(ledger.usable)
        assertNull(ledger.pending)
        assertNotNull(ledger.error)
    }

    @Test
    fun restartDisablesTheLedgerForANonCanonicalOperation() {
        for (bad in listOf("not-a-uuid", operation.uppercase(), operation.replace("-", ""))) {
            val journal = MemoryJournal()
            journal.stored = seeded("prepared", null, account, bad)
            val ledger = newLedger(journal)
            assertFalse(ledger.usable)
            assertNull(ledger.pending)
            assertNotNull(ledger.error)
        }
    }

    @Test
    fun restartDisablesTheLedgerForAMismatchedIntentOperation() {
        val journal = MemoryJournal()
        val stored = seededRecord("prepared", null, account, operation)
        stored.getJSONObject("pending").getJSONObject("intent").put("operation", otherOperation)
        journal.stored = stored.toString()
        val ledger = newLedger(journal)
        assertFalse(ledger.usable)
        assertNull(ledger.pending)
    }

    @Test
    fun restartDisablesTheLedgerWhenTheJournalIsOversized() {
        val journal = MemoryJournal()
        // 与 PreferencesMomentsPublishJournal.read 一致：超过 128 KiB 直接拒绝。
        journal.stored = JSONObject()
            .put("clock", 1L)
            .put("junk", "x".repeat(MomentsPublishLedger.MAX_JOURNAL_BYTES))
            .toString()
        val ledger = newLedger(journal)
        assertFalse(ledger.usable)
        assertNull(ledger.pending)
        assertNotNull(ledger.error)
    }

    @Test
    fun restartDisablesTheLedgerWhenTheJournalCannotBeRead() {
        val journal = MemoryJournal()
        journal.stored = "{\"clock\":1}"
        journal.failRead = true
        val ledger = newLedger(journal)
        assertFalse(ledger.usable)
        assertNotNull(ledger.error)
        // 停用后所有写入路径都必须拒绝。
        assertNull(ledger.reserveTime(1_000L))
        assertFalse(ledger.reserve(operation, publishIntent(), 0))
        assertFalse(ledger.clear())
    }

    // ---- fixtures ----

    /** 构造 {clock, pending:{account, operation, phase, mediaCount, intent}}，模拟上次进程留下的台账。 */
    private fun seededRecord(phase: String, postId: String?, owner: String, recordOperation: String): JSONObject {
        val record = JSONObject()
            .put("account", owner)
            .put("operation", recordOperation)
            .put("phase", phase)
            .put("mediaCount", 0)
            .put("intent", rawIntent(recordOperation))
        if (postId != null) record.put("postId", postId)
        return JSONObject().put("clock", 1_234L).put("pending", record)
    }

    private fun seeded(phase: String, postId: String?, owner: String, recordOperation: String): String =
        seededRecord(phase, postId, owner, recordOperation).toString()

    /** 故意不经过 MomentsPublish.intent 校验，用来构造「台账里有脏数据」的场景。 */
    private fun rawIntent(recordOperation: String): JSONObject = JSONObject()
        .put("account", account)
        .put("operation", recordOperation)
        .put("createdAt", 1_700_000_000L)
        .put("visibility", "friends")
        .put("content", "正文")
        .put("mediaKind", "none")

    private fun rejects(block: () -> Unit): Exception {
        try {
            block()
        } catch (failure: Exception) {
            return failure
        }
        throw AssertionError("未知的台账状态必须被拒绝")
    }
}
