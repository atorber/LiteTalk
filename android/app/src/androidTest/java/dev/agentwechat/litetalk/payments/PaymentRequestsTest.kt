package dev.agentwechat.litetalk.payments

import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/** 请求构造、回执解析与台账语义；不发起任何网络请求。 */
@RunWith(AndroidJUnit4::class)
class PaymentRequestsTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun packet(): String = Base64.encodeToString(ByteArray(32) { it.toByte() }, Base64.NO_WRAP)

    /** org.json 没有 keySet()，按插入顺序无关地收集键名。 */
    private fun keys(value: JSONObject): Set<String> {
        val out = mutableSetOf<String>()
        val iterator = value.keys()
        while (iterator.hasNext()) out += iterator.next()
        return out
    }

    private fun transferPayload(): JSONObject = JSONObject()
        .put("id", "m1")
        .put("threadID", "wxid_peer")
        .put("applicationMessage", JSONObject()
            .put("paymentKey", "a".repeat(64))
            .put("paymentCard", JSONObject()
                .put("kind", "transfer")
                .put("amountText", "¥1.00")
                .put("title", "转账")
                .put("subtitle", "请收款")
                .put("initialStatus", 2)
                .put("transferDirection", "received")
                .put("beginTime", 1700000000)
                .put("invalidTime", 1700600000)
                .put("protectedPacket", packet())))

    private fun redPacketPayload(): JSONObject = JSONObject()
        .put("id", "m2")
        .put("threadID", "wxid_peer")
        .put("applicationMessage", JSONObject()
            .put("paymentKey", "b".repeat(64))
            .put("paymentCard", JSONObject()
                .put("kind", "redPacket")
                .put("title", "恭喜发财")
                .put("subtitle", "查看红包")
                .put("invalidTime", 1700600000)
                .put("exclusiveReceiver", "")
                .put("protectedPacket", packet())))

    private fun groupAaPayload(): JSONObject = JSONObject()
        .put("id", "m3")
        .put("threadID", "12345@chatroom")
        .put("applicationMessage", JSONObject()
            .put("paymentRole", "payer")
            .put("paymentCard", JSONObject()
                .put("kind", "groupAA")
                .put("title", "群收款")
                .put("subtitle", "每人 ¥10")
                .put("groupAARole", "payer")
                .put("payerCount", 3)
                .put("protectedPacket", packet())))

    @Test fun validKeyRequiresSixtyFourLowercaseHex() {
        assertTrue(Payments.validKey("a".repeat(64)))
        assertFalse(Payments.validKey("A".repeat(64)))
        assertFalse(Payments.validKey("a".repeat(63)))
        assertFalse(Payments.validKey(null))
        assertFalse(Payments.validKey(""))
    }

    @Test fun packetProblemRejectsMissingOversizeAndNonStandardBase64() {
        assertNull(Payments.packetProblem(packet()))
        assertNotNull(Payments.packetProblem(null))
        assertNotNull(Payments.packetProblem(""))
        assertNotNull(Payments.packetProblem("not base64!!"))
        val oversize = Base64.encodeToString(ByteArray(Payments.MAX_PACKET_BYTES + 1), Base64.NO_WRAP)
        assertNotNull(Payments.packetProblem(oversize))
        // URL-safe 字母表不是标准 base64，Rust 侧会拒绝。
        val urlSafe = Base64.encodeToString(byteArrayOf(0xfb.toByte(), 0xff.toByte(), 0xbf.toByte()), Base64.NO_WRAP or Base64.URL_SAFE)
        assertNotNull(Payments.packetProblem(urlSafe))
    }

    @Test fun transferTargetReadsTheRustProjection() {
        val target = PaymentTarget.parse(transferPayload())!!
        assertTrue(target.isTransfer)
        assertFalse(target.outgoing)
        assertEquals("a".repeat(64), target.key)
        assertEquals(2, target.initialStatus)
        assertEquals(1700000000L, target.beginTime)
        assertEquals(1700600000L, target.invalidTime)
        assertNull(target.role)
        assertTrue(PaymentCards.interactive(target))
    }

    @Test fun redPacketAndGroupAaTargetsKeepTheirOwnFields() {
        val packet = PaymentTarget.parse(redPacketPayload())!!
        assertTrue(packet.isRedPacket)
        assertEquals("b".repeat(64), packet.key)
        assertEquals("恭喜发财", packet.title)
        val aa = PaymentTarget.parse(groupAaPayload())!!
        assertTrue(aa.isGroupAA)
        assertNull(aa.key)
        assertEquals("payer", aa.role)
        assertEquals(3, aa.payerCount)
    }

    @Test fun invalidPaymentKeyIsDroppedRatherThanSent() {
        val payload = transferPayload()
        (payload.getJSONObject("applicationMessage") as JSONObject).put("paymentKey", "ZZ")
        assertNull(PaymentTarget.parse(payload)!!.key)
    }

    @Test fun targetRequiresCardIdAndThread() {
        assertNull(PaymentTarget.parse(JSONObject().put("id", "m").put("threadID", "p")))
        val noId = transferPayload().also { it.remove("id") }
        assertNull(PaymentTarget.parse(noId))
        val noThread = transferPayload().also { it.remove("threadID") }
        assertNull(PaymentTarget.parse(noThread))
    }

    @Test fun recalledAndEmptyPayloadsHaveNoTarget() {
        assertNull(PaymentCards.target(""))
        assertNull(PaymentCards.target("{}"))
        assertNull(PaymentCards.target("not json"))
        assertNull(PaymentCards.target(transferPayload().put("recalled", true).toString()))
        assertNotNull(PaymentCards.target(transferPayload().toString()))
    }

    @Test fun redPacketRequestsCarryExactlyTheRustFields() {
        val check = PaymentRequests.redPacketCheck("wxid_peer", "m2", packet(), "b".repeat(64))
        assertEquals("red_packet", check.getString("action"))
        assertEquals("wxid_peer", check.getString("peer"))
        assertEquals("m2", check.getString("message_id"))
        assertEquals("b".repeat(64), check.getString("payment_key"))
        assertEquals("check", check.getJSONObject("command").getString("kind"))
        assertEquals(setOf("action", "peer", "message_id", "packet", "payment_key", "command"), keys(check))
        assertEquals(setOf("kind"), keys(check.getJSONObject("command")))

        val open = PaymentRequests.redPacketOpen("wxid_peer", "m2", packet(), null)
        assertTrue(open.isNull("payment_key"))
        assertEquals("open", open.getJSONObject("command").getString("kind"))

        val detail = PaymentRequests.redPacketDetail("wxid_peer", "m2", packet(), null, RedPacketPage(20, "1700000000"))
        val page = detail.getJSONObject("command").getJSONObject("page")
        assertEquals("detail", detail.getJSONObject("command").getString("kind"))
        assertEquals(20, page.getInt("offset"))
        assertEquals("1700000000", page.getString("beforeTimestamp"))

        val first = PaymentRequests.redPacketDetail("wxid_peer", "m2", packet(), null, null)
        assertEquals(setOf("kind"), keys(first.getJSONObject("command")))
    }

    @Test fun transferRequestsOmitAnEmptySigningKey() {
        val query = PaymentRequests.transferQuery("wxid_peer", "m1", packet(), "3ECA2F6FFA6D4952ABBACA5A7B067D23")
        assertEquals("transfer_query", query.getString("action"))
        assertEquals(setOf("action", "peer", "message_id", "packet", "signing_key"), keys(query))
        assertEquals(setOf("action", "peer", "message_id", "packet"), keys(PaymentRequests.transferQuery("p", "m", packet(), null)))
        val action = PaymentRequests.transferAction("p", "m", packet(), "refuse", null)
        assertEquals("transfer_action", action.getString("action"))
        assertEquals("refuse", action.getString("op"))
        try {
            PaymentRequests.transferAction("p", "m", packet(), "send", null)
            fail("Only confirm and refuse exist")
        } catch (_: IllegalArgumentException) { }
    }

    @Test fun groupAaDetailGoesThroughMobileFeature() {
        val request = PaymentRequests.groupAaDetail("12345@chatroom", "m3", packet())
        assertEquals("mobile_feature", request.getString("action"))
        assertEquals("group_aa_detail", request.getString("feature"))
        val params = request.getJSONObject("params")
        assertEquals(setOf("peer", "msg_id", "packet_base64"), keys(params))
        assertEquals("m3", params.getString("msg_id"))
    }

    @Test fun redPacketReplyParsesCoverAndDetail() {
        val key = "b".repeat(64)
        val cover = JSONObject()
            .put("kind", "payment_reply")
            .put("paymentKey", key)
            .put("redPacketReply", JSONObject()
                .put("outcome", "available")
                .put("sender", "wxid_sender")
                .put("wishing", "恭喜发财")
                .put("canViewDetail", false)
                .put("isSender", false)
                .put("hbStatus", 1)
                .put("receiveStatus", 1))
        val reply = PaymentReplies.redPacket(cover, key)
        assertTrue(reply is PaymentReply.RedPacket)
        val parsed = (reply as PaymentReply.RedPacket).reply
        assertEquals("available", parsed.outcome)
        assertEquals("wxid_sender", parsed.sender)
        assertEquals(1, parsed.hbStatus)
        assertTrue(parsed.records.isEmpty())
        assertNull(parsed.page)

        val detail = JSONObject()
            .put("kind", "payment_reply")
            .put("paymentKey", key)
            .put("redPacketReply", JSONObject()
                .put("outcome", "detail")
                .put("headTitle", "领取明细")
                .put("received", 2)
                .put("total", 5)
                .put("receivedAmount", 300)
                .put("totalAmount", 500)
                .put("records", JSONArray()
                    .put(JSONObject().put("name", "甲").put("amount", 100).put("time", "1700000000"))
                    .put(JSONObject().put("username", "wxid_b").put("amount", 200)))
                .put("page", JSONObject().put("offset", 2).put("beforeTimestamp", "1700000000")))
        val parsedDetail = (PaymentReplies.redPacket(detail, key) as PaymentReply.RedPacket).reply
        assertEquals("detail", parsedDetail.outcome)
        assertEquals(2, parsedDetail.records.size)
        assertEquals("甲", parsedDetail.records[0].name)
        assertEquals("wxid_b", parsedDetail.records[1].username)
        assertEquals(100L, parsedDetail.records[0].amount)
        assertEquals(2, parsedDetail.page!!.offset)
    }

    @Test fun redPacketReplyRejectsUnknownOutcomesAndMismatchedKeys() {
        val key = "b".repeat(64)
        val unknown = JSONObject()
            .put("kind", "payment_reply")
            .put("paymentKey", key)
            .put("redPacketReply", JSONObject().put("outcome", "exploded"))
        try {
            PaymentReplies.redPacket(unknown, key)
            fail("Unknown outcome must be rejected")
        } catch (_: IllegalArgumentException) { }

        val mismatch = JSONObject()
            .put("kind", "payment_reply")
            .put("paymentKey", "c".repeat(64))
            .put("redPacketReply", JSONObject().put("outcome", "available"))
        val reply = PaymentReplies.redPacket(mismatch, key)
        assertTrue(reply is PaymentReply.ServiceError)

        val notReply = JSONObject().put("kind", "page").put("redPacketReply", JSONObject().put("outcome", "available"))
        assertTrue(PaymentReplies.redPacket(notReply, key) is PaymentReply.ServiceError)
    }

    @Test fun transferReplyAcceptsStringAndNumericFields() {
        val key = "a".repeat(64)
        val reply = PaymentReplies.transfer(
            JSONObject()
                .put("kind", "payment_reply")
                .put("paymentKey", key)
                .put("paymentReply", JSONObject()
                    .put("retcode", 0)
                    .put("retmsg", "ok")
                    .put("trans_status", "2000")
                    .put("fee", "150")
                    .put("payer_name", "甲")
                    .put("receiver_name", "乙")),
            key,
        ) as PaymentReply.Transfer
        assertEquals(0, reply.reply.retcode)
        assertEquals(2000, reply.reply.transStatus)
        assertEquals(150L, reply.reply.fee)
        assertEquals("甲", reply.reply.payerName)
        assertEquals("乙", reply.reply.receiverName)
        assertNull(reply.reply.statusDesc)
    }

    @Test fun signingKeyAndServiceErrorsAreToldApart() {
        assertTrue(PaymentReplies.transfer(JSONObject().put("error", "signing_key_not_configured"), null) is PaymentReply.SigningKeyInvalid)
        assertTrue(PaymentReplies.transfer(JSONObject().put("error", "service_code_42"), null) is PaymentReply.ServiceError)
        val service = PaymentReplies.transfer(JSONObject().put("error", "service_code_42"), null) as PaymentReply.ServiceError
        assertEquals("service_code_42", service.reason)
        assertTrue(PaymentReplies.redPacket(JSONObject().put("error", "cancelled"), null) is PaymentReply.ServiceError)
    }

    @Test fun groupAaReplyParsesPayersAndPaymentKey() {
        val reply = PaymentReplies.groupAa(
            JSONObject()
                .put("kind", "mobileFeature")
                .put("mobileFeature", JSONObject()
                    .put("groupAaDetail", JSONObject()
                        .put("retcode", 0)
                        .put("retmsg", "")
                        .put("billNo", "bill-1")
                        .put("title", "群收款")
                        .put("planAmount", 1000)
                        .put("planNum", 2)
                        .put("paidAmount", 500)
                        .put("paidNum", 1)
                        .put("state", 1)
                        .put("role", 2)
                        .put("roleTotalAmount", 500)
                        .put("paymentKey", "d".repeat(64))
                        .put("payers", JSONArray().put(JSONObject()
                            .put("payerUsername", "wxid_me")
                            .put("totalPayAmount", 500)
                            .put("refundAmount", 0)
                            .put("payState", 2))))),
        ) as PaymentReply.GroupAa
        val detail = reply.detail
        assertEquals(0, detail.retcode)
        assertEquals(1000L, detail.planAmount)
        assertEquals(1, detail.paidNum)
        assertEquals("d".repeat(64), detail.paymentKey)
        assertEquals(1, detail.payers.size)
        assertEquals("wxid_me", detail.payers[0].payerUsername)
        assertEquals(2, detail.payers[0].payState)

        assertTrue(PaymentReplies.groupAa(JSONObject().put("kind", "page")) is PaymentReply.ServiceError)
        assertTrue(PaymentReplies.groupAa(JSONObject().put("kind", "mobileFeature").put("mobileFeature", JSONObject().put("ok", true))) is PaymentReply.ServiceError)
        assertTrue(PaymentReplies.groupAa(JSONObject().put("error", "无效的群收款报文")) is PaymentReply.ServiceError)
    }

    @Test fun detailReceiptOnlyPromotesTheCoverToOpenedOrSettled() {
        val cover = RedPacketReply(
            outcome = "available", sender = "wxid_sender", senderID = null, wishing = "恭喜发财", status = null,
            extraMessage = null, receiveStatus = 1, hbStatus = 1, showDetail = false, canViewDetail = false,
            isSender = false, headTitle = null, changeWording = null, amount = null, received = null,
            total = null, receivedAmount = null, totalAmount = null, records = emptyList(), page = null,
        )
        val opened = cover.copy(outcome = "opened", receiveStatus = 2)
        assertEquals("opened", applyReceipt(cover, opened)!!.outcome)
        val settled = cover.copy(outcome = "settled", hbStatus = 5)
        assertEquals("settled", applyReceipt(cover, settled)!!.outcome)
        assertEquals("available", applyReceipt(cover, cover.copy(outcome = "detail"))!!.outcome)
        assertNull(applyReceipt(null, opened))
        assertEquals("等待领取", redPacketSummary(cover))
        assertNull(redPacketSummary(null))
    }

    @Test fun labelsMatchTheIosWording() {
        assertEquals("待你确认收款", transferStatusLabel(2000, outgoing = false))
        assertEquals("待对方收款", transferStatusLabel(2000, outgoing = true))
        assertEquals("对方已收款", transferStatusLabel(2001, outgoing = true))
        assertEquals("已收款", transferStatusLabel(2001, outgoing = false))
        assertEquals("已退还", transferStatusLabel(2002, outgoing = false))
        assertEquals("已过期", transferStatusLabel(2003, outgoing = false))
        assertEquals("已收款（延迟到账）", transferStatusLabel(2004, outgoing = false))
        assertEquals("已关闭", transferStatusLabel(2005, outgoing = false))
        assertNull(transferStatusLabel(1999, outgoing = false))
        assertNull(transferStatusLabel(null, outgoing = false))
        assertEquals("已收齐", groupAaStateLabel(2))
        assertEquals("已停止收款", groupAaStateLabel(3))
        assertEquals("已过期", groupAaStateLabel(4))
        assertEquals("收款中", groupAaStateLabel(1))
        assertEquals("1.50", centsLabel(150))
        assertEquals("0.05", centsLabel(5))
        assertEquals("领取结果待核实，请刷新状态，不要重复领取。", redPacketOutcomeLabel("unknown"))
    }

    @Test fun journalReservesEachPaymentKeyOnlyOnce() {
        val journal = PaymentJournal(context, "journal-${UUID.randomUUID()}")
        val key = "e".repeat(64)
        assertFalse(journal.pending(key))
        assertTrue(journal.reserve(key))
        assertTrue(journal.pending(key))
        assertFalse(journal.reserve(key))
        journal.resolve(key)
        assertFalse(journal.pending(key))
        assertTrue(journal.reserve(key))
    }

    @Test fun journalTreatsAnUnusableKeyAsStillPending() {
        val journal = PaymentJournal(context, "journal-${UUID.randomUUID()}")
        assertTrue(journal.pending("not-a-key"))
        assertFalse(journal.reserve("not-a-key"))
        journal.resolve("not-a-key")
        assertTrue(journal.pending("not-a-key"))
    }

    @Test fun signingKeyValidationMatchesTheRustHexRule() {
        assertTrue(WcPaySignKey.valid("3ECA2F6FFA6D4952ABBACA5A7B067D23"))
        assertTrue(WcPaySignKey.valid(" 3eca2f6ffa6d4952abbaca5a7b067d23 "))
        assertFalse(WcPaySignKey.valid("3ECA2F6FFA6D4952ABBACA5A7B067D2"))
        assertFalse(WcPaySignKey.valid("3ECA2F6FFA6D4952ABBACA5A7B067D233"))
        assertFalse(WcPaySignKey.valid("ZECA2F6FFA6D4952ABBACA5A7B067D23"))
        assertFalse(WcPaySignKey.valid(""))
    }
}
