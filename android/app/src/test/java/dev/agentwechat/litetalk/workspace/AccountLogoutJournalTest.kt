package dev.agentwechat.litetalk.workspace

import java.util.UUID
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 退出记录（AccountLogoutJournal）的宿主单测：意图先落盘、只接受同一次操作的已验证回执、
 * 任何记录（已结算或未结算）都阻止自动恢复。
 */
class AccountLogoutJournalTest {
    private val account = "wxid_abc"

    private fun reply(outcome: String, operation: String, serviceCode: Int? = null, cleared: Boolean = true): JSONObject {
        val logout = JSONObject().put("account", account).put("operation", operation)
            .put("outcome", outcome).put("credentialsCleared", cleared)
        if (serviceCode != null) logout.put("serviceCode", serviceCode)
        return JSONObject().put("kind", "logout").put("logout", logout)
    }

    @Test
    fun beginPersistsSubmittingIntentBeforeAnyRequest() {
        val journal = AccountLogoutJournal.memory(account)
        val intent = journal.begin()
        assertEquals(LogoutOutcome.SUBMITTING, intent.outcome)
        assertFalse(intent.settled)
        val loaded = journal.load()
        assertEquals(intent, loaded)
        assertEquals("已断开本机，服务器退出结果未确认。", loaded!!.title)
    }

    @Test
    fun settleStoresVerifiedReceipt() {
        val journal = AccountLogoutJournal.memory(account)
        val intent = journal.begin(UUID.fromString("00000000-0000-0000-0000-0000000000ab"))
        val receipt = AccountLogoutJournal.receiptOf(reply("confirmed", intent.operation, 0))
        assertNotNull(receipt)
        assertTrue(receipt!!.verifiedShape)
        val settled = journal.settle(intent, receipt)
        assertNotNull(settled)
        assertEquals(LogoutOutcome.CONFIRMED, settled!!.outcome)
        assertTrue(settled.credentialsCleared)
        assertEquals("微信已确认退出。", settled.title)
        assertEquals(settled, journal.load())
    }

    @Test
    fun settleRecordsUnknownForForeignOrUnverifiedReceipts() {
        val foreignJournal = AccountLogoutJournal.memory(account)
        val foreignIntent = foreignJournal.begin()
        val foreign = AccountLogoutJournal.receiptOf(reply("confirmed", UUID.randomUUID().toString(), 0))
        assertEquals(LogoutOutcome.UNKNOWN, foreignJournal.settle(foreignIntent, foreign)!!.outcome)

        val shapeJournal = AccountLogoutJournal.memory(account)
        val shapeIntent = shapeJournal.begin()
        val unverified = AccountLogoutJournal.receiptOf(reply("confirmed", shapeIntent.operation, 5))
        assertNotNull(unverified)
        assertFalse(unverified!!.verifiedShape)
        assertEquals(LogoutOutcome.UNKNOWN, shapeJournal.settle(shapeIntent, unverified)!!.outcome)

        val failedJournal = AccountLogoutJournal.memory(account)
        val failedIntent = failedJournal.begin()
        assertEquals(LogoutOutcome.UNKNOWN, failedJournal.settle(failedIntent, null)!!.outcome)
        assertEquals("已断开本机，服务器退出结果未确认。", failedJournal.load()!!.title)
    }

    @Test
    fun settleIgnoresAStaleIntent() {
        val journal = AccountLogoutJournal.memory(account)
        val intent = journal.begin()
        assertTrue(journal.allowNewRecord(intent))
        assertNull(journal.load())
        assertNull(journal.settle(intent, null))
    }

    @Test
    fun localSignOutKeepsEarlierRecord() {
        val journal = AccountLogoutJournal.memory(account)
        val first = journal.signOutLocally(retained = true)
        assertEquals(LogoutOutcome.LOCAL_ONLY, first.outcome)
        assertFalse(first.credentialsCleared)
        assertEquals("已在本机退出，未向微信发送退出请求。", first.title)
        assertEquals(first, journal.signOutLocally(retained = false))

        val cleared = AccountLogoutJournal.memory(account).signOutLocally(retained = false)
        assertTrue(cleared.credentialsCleared)
    }

    @Test
    fun allowNewRecordOnlyDropsTheMatchingRecord() {
        val journal = AccountLogoutJournal.memory(account)
        val intent = journal.begin()
        assertFalse(journal.allowNewRecord(intent.copy(operation = "other-operation")))
        assertEquals(intent, journal.load())
        assertTrue(journal.allowNewRecord(intent))
        assertNull(journal.load())
    }

    @Test
    fun clearAfterReapprovalRemovesRecord() {
        val journal = AccountLogoutJournal.memory(account)
        journal.begin()
        journal.clearAfterReapproval()
        assertNull(journal.load())
        // 只带版本与账号、没有任何记录的信封读出来是「无退出记录」。
        val envelope = AccountLogoutJournal.memory(account, "{\"version\":1,\"account\":\"wxid_abc\"}".toByteArray())
        assertNull(envelope.load())
    }

    @Test
    fun unreadableRecordsAreRejected() {
        assertThrows(AccountLogoutJournal.Unreadable::class.java) {
            AccountLogoutJournal.memory(account, "garbage".toByteArray()).load()
        }
        assertThrows(AccountLogoutJournal.Unreadable::class.java) {
            AccountLogoutJournal.memory(account, "{\"version\":2,\"account\":\"wxid_abc\"}".toByteArray()).load()
        }
        assertThrows(AccountLogoutJournal.Unreadable::class.java) {
            AccountLogoutJournal.memory(
                account,
                "{\"version\":1,\"account\":\"wxid_other\",\"record\":{\"account\":\"wxid_other\",\"operation\":\"op\",\"outcome\":\"confirmed\",\"credentialsCleared\":true}}".toByteArray(),
            ).load()
        }
        assertThrows(AccountLogoutJournal.Unreadable::class.java) {
            AccountLogoutJournal.memory(
                account,
                "{\"version\":1,\"account\":\"wxid_abc\",\"record\":{\"account\":\"wxid_abc\",\"operation\":\"bad op!\",\"outcome\":\"confirmed\",\"credentialsCleared\":true}}".toByteArray(),
            ).load()
        }
        val oversized = "{\"version\":1,\"account\":\"wxid_abc\",\"pad\":\"" + "x".repeat(5_000) + "\"}"
        assertThrows(AccountLogoutJournal.Unreadable::class.java) {
            AccountLogoutJournal.memory(account, oversized.toByteArray()).load()
        }
    }

    @Test
    fun receiptShapeRulesFollowTheRustOutcome() {
        assertTrue(AccountLogoutJournal.receiptOf(reply("confirmed", "op", 0))!!.verifiedShape)
        assertFalse(AccountLogoutJournal.receiptOf(reply("confirmed", "op", 1))!!.verifiedShape)
        assertTrue(AccountLogoutJournal.receiptOf(reply("rejected", "op", 3))!!.verifiedShape)
        assertFalse(AccountLogoutJournal.receiptOf(reply("rejected", "op", 0))!!.verifiedShape)
        assertTrue(AccountLogoutJournal.receiptOf(reply("not_submitted", "op"))!!.verifiedShape)
        assertTrue(AccountLogoutJournal.receiptOf(reply("unknown", "op"))!!.verifiedShape)
        assertFalse(AccountLogoutJournal.receiptOf(reply("submitting", "op"))!!.verifiedShape)
        assertNull(AccountLogoutJournal.receiptOf(JSONObject().put("kind", "saved")))
        assertNull(AccountLogoutJournal.receiptOf(JSONObject().put("kind", "logout")))
    }
}