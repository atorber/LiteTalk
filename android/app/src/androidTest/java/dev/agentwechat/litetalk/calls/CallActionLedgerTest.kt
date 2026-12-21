package dev.agentwechat.litetalk.calls

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CallActionLedgerTest {

    private class MemoryJournal : CallActionJournal {
        var stored: JSONObject? = JSONObject().put("consumed", JSONObject()).put("outcomes", JSONObject()).put("terminal", JSONObject())
        var failWrite = false
        override fun read(): JSONObject? = stored
        override fun write(value: JSONObject) {
            if (failWrite) throw IllegalStateException("disk full")
            stored = JSONObject(value.toString())
        }
    }

    private fun ledger(journal: MemoryJournal, now: Long = 1000) = CallActionLedger(journal, { now })

    @Test
    fun reserveBlocksDuplicateId() {
        val ledger = ledger(MemoryJournal())
        assertTrue(ledger.reserve("a".repeat(64), trackOutcome = true))
        assertFalse(ledger.reserve("a".repeat(64)))
    }

    @Test
    fun failedJournalBlocksEverything() {
        val journal = MemoryJournal()
        journal.failWrite = true
        val ledger = ledger(journal)
        assertFalse(ledger.reserve("a".repeat(64)))
        assertTrue(ledger.failedJournal)
    }

    @Test
    fun recordTracksOutcomeLifecycle() {
        val ledger = ledger(MemoryJournal())
        ledger.reserve("b".repeat(64), trackOutcome = true)
        ledger.record("b".repeat(64), "unconfirmed")
        ledger.record("b".repeat(64), "settled")
        ledger.record("b".repeat(64), "settled")
        assertTrue(ledger.hasUnconfirmed() == false)
    }

    @Test
    fun acknowledgeInterruptedMarksPendingUnread() {
        val ledger = ledger(MemoryJournal())
        ledger.reserve("c".repeat(64), trackOutcome = true)
        ledger.recordTerminal("c".repeat(64), CallTerminalReceipt("exit", "unconfirmed"))
        val receipt = ledger.acknowledgeInterrupted()
        assertNotNull(receipt)
        assertEquals("exit", receipt!!.action)
        assertEquals("unconfirmed", receipt.evidence)
        assertNull(ledger.acknowledgeInterrupted())
    }

    @Test
    fun recordTerminalRejectsInvalidReceipt() {
        val ledger = ledger(MemoryJournal())
        ledger.reserve("d".repeat(64), trackOutcome = true)
        ledger.recordTerminal("d".repeat(64), CallTerminalReceipt("end", "confirmed"))
        assertTrue(ledger.hasUnconfirmed())
        ledger.recordTerminal("d".repeat(64), CallTerminalReceipt("exit", "confirmed"))
        // 终态回执只记录结果，不清除 outcome（与 iOS CallDeclineJournal 一致）。
        assertTrue(ledger.hasUnconfirmed())
        ledger.record("d".repeat(64), "settled")
        assertFalse(ledger.hasUnconfirmed())
    }
}
