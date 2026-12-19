package dev.agentwechat.litetalk.chat

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 长按菜单 / 多选 / 引用 / 自动加载的纯状态规则测试（无网络、无账号）。
 */
class MessageActionStateTest {
    private fun row(
        id: String = "1001",
        body: String = "hello",
        outgoing: Boolean = false,
        timestamp: Long = 1_700_000_000L,
        payload: String = "{}",
    ) = ChatRow(id = id, body = body, outgoing = outgoing, timestamp = timestamp, payload = payload)

    private fun sentRow() = row(
        id = "1001",
        outgoing = true,
        payload = """{"serverMessageID":"1001","operation":"op-123","client_id":42}""",
    )

    // ---- 选中集：toggle / 上限 / 切换会话清空 ----

    @Test
    fun toggleOpensSelectionOnFirstPick() {
        val selection = null.toggle("wxid_a", "m1")
        assertEquals(listOf("m1"), selection?.ids)
        assertEquals(1, selection?.count)
    }

    @Test
    fun toggleRemovesAndExitsWhenLastRemoved() {
        val selection = MessageSelection("wxid_a", listOf("m1", "m2"))
        assertEquals(listOf("m2"), selection.toggle("wxid_a", "m1")?.ids)
        assertNull(MessageSelection("wxid_a", listOf("m1")).toggle("wxid_a", "m1"))
    }

    @Test
    fun toggleIgnoresWhenSelectionBelongsToAnotherThread() {
        val selection = MessageSelection("wxid_a", listOf("m1"))
        // 会话不一致：以该条在目标会话重新开集，而不是混入旧会话的选中集。
        assertEquals(listOf("x1"), selection.toggle("wxid_b", "x1")?.ids)
    }

    @Test
    fun toggleCapsAtMaxSelectedMessages() {
        val ids = (1..MAX_SELECTED_MESSAGES).map { "m$it" }
        val full = MessageSelection("t", ids)
        assertTrue(full.full)
        val afterAdd = full.toggle("t", "extra")
        assertEquals(MAX_SELECTED_MESSAGES, afterAdd?.count)
        assertFalse(afterAdd?.ids?.contains("extra") == true)
    }

    @Test
    fun scopedToDropsSelectionFromAnotherThread() {
        val selection = MessageSelection("wxid_a", listOf("m1"))
        assertNull(selection.scopedTo("wxid_b"))
        assertEquals(selection, selection.scopedTo("wxid_a"))
        assertNull(selection.scopedTo(null))
    }

    @Test
    fun rowsReturnsSelectionInTimelineOrder() {
        val messages = listOf(
            row(id = "m1", timestamp = 1),
            row(id = "m2", timestamp = 2),
            row(id = "m3", timestamp = 3),
        )
        val selection = MessageSelection("t", listOf("m3", "m1"))
        assertEquals(listOf("m1", "m3"), selection.rows(messages).map { it.id })
        assertTrue(null.rows(messages).isEmpty())
    }

    // ---- 撤回：仅自己消息 / 时间窗 / 凭据 ----

    @Test
    fun recallRequiresOwnMessage() {
        val incoming = row(outgoing = false, payload = """{"serverMessageID":"1001","operation":"op","client_id":42}""")
        val verdict = MessageActionRules.canRecall(incoming, nowSeconds = 1_700_000_100L)
        assertFalse(verdict.enabled)
        assertEquals("只能撤回自己发出的消息", verdict.reason)
    }

    @Test
    fun recallWithinWindowSucceeds() {
        val own = sentRow()
        val now = 1_700_000_000L + RECALL_WINDOW_SECONDS / 2
        assertTrue(MessageActionRules.canRecall(own, nowSeconds = now).enabled)
    }

    @Test
    fun recallBeyondWindowIsDisabledWithReason() {
        val own = sentRow()
        val now = 1_700_000_000L + RECALL_WINDOW_SECONDS + 1
        val verdict = MessageActionRules.canRecall(own, nowSeconds = now)
        assertFalse(verdict.enabled)
        assertTrue(verdict.reason!!.contains("超出可撤回时间"))
    }

    @Test
    fun recallNeedsTokens() {
        // 没有出站凭据（operation / client_id）的行不可撤回。
        val own = row(id = "1001", outgoing = true, payload = "{}")
        val verdict = MessageActionRules.canRecall(own, nowSeconds = 1_700_000_050L)
        assertFalse(verdict.enabled)
        assertTrue(verdict.reason!!.contains("发送凭据"))
    }

    @Test
    fun recallTokensParseFromOutboxPayload() {
        val own = row(
            id = "1001",
            outgoing = true,
            payload = """{"serverMessageID":"9876543210","operation":"op-xyz","client_id":7}""",
        )
        val tokens = recallTokens(own)
        assertEquals("9876543210", tokens?.serverID)
        assertEquals("op-xyz", tokens?.sourceOperation)
        assertEquals(7L, tokens?.localID)
        // client_id 超出 u32 或缺失都拿不到凭据。
        assertNull(
            recallTokens(
                row(outgoing = true, payload = """{"serverMessageID":"1001","operation":"o","client_id":4294967296}"""),
            ),
        )
    }

    @Test
    fun recalledRowBlocksEveryAction() {
        val recalled = row(payload = """{"recalled":true}""")
        listOf(
            MessageActionRules.canCopy(recalled),
            MessageActionRules.canReply(recalled, "wxid_a"),
            MessageActionRules.canFavorite(recalled),
            MessageActionRules.canForward(recalled, "wxid_a"),
            MessageActionRules.canSelect(recalled),
            MessageActionRules.canDownload(recalled),
        ).forEach { verdict ->
            assertFalse("expect disabled: $verdict", verdict.enabled)
            assertEquals("消息已撤回", verdict.reason)
        }
    }

    // ---- 复制 / 下载：仅纯文本 / 仅媒体文件 ----

    @Test
    fun copyRequiresPlainText() {
        assertTrue(MessageActionRules.canCopy(row()).enabled)
        val withImage = row(payload = """{"attachedImage":{"variants":["standard"]}}""")
        assertFalse(MessageActionRules.canCopy(withImage).enabled)
        val blank = row(body = "  ")
        assertFalse(MessageActionRules.canCopy(blank).enabled)
    }

    @Test
    fun downloadRequiresAttachment() {
        assertTrue(MessageActionRules.canDownload(row(payload = """{"attachedImage":{}}""")).enabled)
        assertTrue(MessageActionRules.canDownload(row(payload = """{"attachedVoice":{}}""")).enabled)
        assertTrue(MessageActionRules.canDownload(row(payload = """{"attachedFile":{}}""")).enabled)
        assertFalse(MessageActionRules.canDownload(row(payload = "{}")).enabled)
    }

    @Test
    fun plainTextDetectionIgnoresRichPayloadKeys() {
        assertTrue(isPlainTextMessage(row()))
        listOf(
            "attachedImage", "attachedVoice", "attachedVideo", "attachedFile", "attachedSticker",
            "attachedContact", "attachedLocation", "attachedLink", "attachedForward", "attachedGroupNote",
            "applicationMessage", "forwardRich", "callHistory", "systemNoticeType", "patNotice",
        ).forEach { key ->
            val rich = row(payload = """{"$key":{"any":"value"}}""")
            assertFalse("rich key $key should block plain text", isPlainTextMessage(rich))
        }
    }

    // ---- 引用：规则与待发引用条 ----

    @Test
    fun quoteAvailabilityForOwnMessage() {
        val own = row(id = "1001", outgoing = true)
        assertTrue(QuoteRules.availability(own, "wxid_peer", ownAccount = "wxid_me").enabled)
    }

    @Test
    fun quoteAvailabilityForDirectIncoming() {
        val incoming = row(id = "1001", outgoing = false)
        assertTrue(QuoteRules.availability(incoming, "wxid_peer", ownAccount = "wxid_me").enabled)
    }

    @Test
    fun quoteAvailabilityForGroupIncomingNeedsMemberIdentity() {
        val group = "12345@chatroom"
        val withoutSender = row(id = "1001", outgoing = false, payload = "{}")
        val verdict = QuoteRules.availability(withoutSender, group, ownAccount = "wxid_me")
        assertFalse(verdict.enabled)
        assertEquals("群聊消息缺少发送者用户名，无法引用", verdict.reason)

        val withSender = row(id = "1001", outgoing = false, payload = """{"groupSenderID":"wxid_friend"}""")
        assertTrue(QuoteRules.availability(withSender, group, ownAccount = "wxid_me").enabled)

        // 发送者是自己：Rust 侧 member_identity 要求 != 自己账号。
        val selfSent = row(id = "1001", outgoing = false, payload = """{"groupSenderID":"wxid_me"}""")
        assertFalse(QuoteRules.availability(selfSent, group, ownAccount = "wxid_me").enabled)
    }

    @Test
    fun quoteAvailabilityRejectsNonCanonicalServerID() {
        val bad = row(id = "outbox:abc")
        assertFalse(QuoteRules.availability(bad, "wxid_peer", null).enabled)
    }

    @Test
    fun quoteAvailabilityRejectsControlCharactersAndBadTime() {
        val control = row(id = "1001", body = "bad\u0002char")
        assertFalse(QuoteRules.availability(control, "wxid_peer", null).enabled)
        val zero = row(id = "1001", timestamp = 0L)
        assertFalse(QuoteRules.availability(zero, "wxid_peer", null).enabled)
    }

    @Test
    fun quoteTargetOfBuildsPendingQuote() {
        val groupIncoming = row(id = "1001", outgoing = false, payload = """{"groupSenderID":"wxid_friend"}""")
        val target = quoteTargetOf(groupIncoming, "12345@chatroom", "wxid_me")
        assertNotNull(target)
        assertEquals("1001", target?.serverID)
        assertEquals("wxid_friend", target?.groupSender)
        assertEquals("wxid_friend", target?.senderLabel("群名"))

        val own = quoteTargetOf(row(id = "1002", outgoing = true), "wxid_peer", "wxid_me")
        assertEquals("我", own?.senderLabel("任何标题"))
    }

    @Test
    fun quoteTargetOfReturnsNullForUnquotableRow() {
        assertNull(quoteTargetOf(row(id = "outbox:1"), "wxid_peer"))
        assertNull(quoteTargetOf(row(id = "1001", body = ""), "wxid_peer"))
        assertNull(quoteTargetOf(row(id = "1001", payload = """{"recalled":true}"""), "wxid_peer"))
    }

    @Test
    fun quoteSummaryCollapsesWhitespaceAndTruncates() {
        assertEquals("a b c", quoteSummary("a\n b\t c"))
        val long = "x".repeat(80)
        assertEquals(61, quoteSummary(long).length)
        assertTrue(quoteSummary(long).endsWith("…"))
        assertEquals("消息", quoteSummary("  "))
    }

    // ---- 自动加载：三重保护与结算 ----

    @Test
    fun autoLoadRequiresAllGuards() {
        val args = listOf(
            listOf(false, "c1", null, true, false, false, true), // hasOlder=false
            listOf(true, null, null, true, false, false, true), // cursor=null
            listOf(true, "c1", "c1", true, false, false, true), // lastAutoCursor==cursor
            listOf(true, "c1", "c2", false, false, false, true), // atOldest=false
            listOf(true, "c1", "c2", true, true, false, true), // inFlight
            listOf(true, "c1", "c2", true, false, true, true), // failed
            listOf(true, "c1", "c2", true, false, false, false), // not armed
        )
        args.forEach { a ->
            val trigger = HistoryAutoLoad.shouldTrigger(
                hasOlder = a[0] as Boolean,
                cursor = a[1] as String?,
                lastAutoCursor = a[2] as String?,
                atOldest = a[3] as Boolean,
                inFlight = a[4] as Boolean,
                failed = a[5] as Boolean,
                armed = a[6] as Boolean,
            )
            assertFalse("expect no trigger for $a", trigger)
        }
        assertTrue(
            HistoryAutoLoad.shouldTrigger(
                hasOlder = true, cursor = "c1", lastAutoCursor = "c2",
                atOldest = true, inFlight = false, failed = false, armed = true,
            ),
        )
    }

    @Test
    fun autoLoadCursorSkipsOutboxRows() {
        val rows = listOf(row(id = "m1"), row(id = "outbox:pending", outgoing = true), row(id = "m2"))
        assertEquals("m2", HistoryAutoLoad.cursor(rows))
        assertNull(HistoryAutoLoad.cursor(listOf(row(id = "outbox:x", outgoing = true))))
    }

    @Test
    fun autoLoadOutcomeClassifiesProgress() {
        assertEquals(AutoLoadOutcome.Pending, autoLoadOutcome(null, "c2", true))
        assertEquals(AutoLoadOutcome.Advanced, autoLoadOutcome("c1", "c2", true))
        assertEquals(AutoLoadOutcome.Advanced, autoLoadOutcome("c1", "c1", false))
        assertEquals(AutoLoadOutcome.Stalled, autoLoadOutcome("c1", "c1", true))
    }

    // ---- 撤回请求体与回执词 ----

    @Test
    fun recallRequestCarriesIntentFields() {
        val tokens = RecallTokens("9876543210", "op-xyz", 42L)
        val request = ChatRequests.recall("wxid_me", "wxid_peer", tokens, createdAt = 1_700_000_123L)
        assertEquals("recall", request.getString("action"))
        val intent = request.getJSONObject("intent")
        assertEquals("wxid_me", intent.getString("account"))
        assertEquals("wxid_peer", intent.getString("recipient"))
        assertEquals("wxid_peer", intent.getString("confirmed_recipient"))
        assertEquals("9876543210", intent.getString("server_id"))
        assertEquals("op-xyz", intent.getString("source_operation"))
        assertEquals(42L, intent.getLong("local_id"))
        assertEquals(1_700_000_123L, intent.getLong("created_at"))
    }

    @Test
    fun outcomesParseFromReplyKinds() {
        assertEquals(ChatSendOutcome.Accepted, ChatSendOutcome.of("accepted"))
        assertEquals(ChatSendOutcome.Rejected, ChatSendOutcome.of("rejected"))
        assertEquals(ChatSendOutcome.NotSubmitted, ChatSendOutcome.of("not_submitted"))
        assertEquals(ChatSendOutcome.NeedsReview, ChatSendOutcome.of("needs_review"))
        assertEquals(ChatSendOutcome.Unknown, ChatSendOutcome.of("whatever"))
        assertEquals(
            ChatSendOutcome.Accepted,
            ChatRequests.recallOutcome(JSONObject("""{"kind":"recall_accepted"}""")),
        )
        assertEquals(
            ChatSendOutcome.Accepted,
            ChatRequests.forwardOutcome(JSONObject("""{"kind":"combined_forward_accepted"}""")),
        )
        assertEquals(
            ChatSendOutcome.NeedsReview,
            ChatRequests.forwardOutcome(JSONObject("""{"kind":"combined_forward_unconfirmed"}""")),
        )
        assertEquals(
            ChatSendOutcome.NeedsReview,
            ChatRequests.favoriteOutcome(JSONObject("""{"kind":"cloud_favorite_write","cloudFavoriteWrite":{"outcome":"needs_review"}}""")),
        )
        assertEquals(ChatSendOutcome.Unknown, ChatRequests.favoriteOutcome(JSONObject("""{"kind":"other"}""")))
    }

    @Test
    fun uncertainOutcomeNoticeForbidsRetry() {
        assertTrue(ChatSendOutcome.NeedsReview.notice("撤回").contains("不要重试"))
        assertTrue(ChatSendOutcome.Unknown.notice("收藏").contains("请先核对"))
    }

    // ---- 收藏请求体 ----

    @Test
    fun favoriteRequestUsesSaveTextKind() {
        val request = ChatRequests.saveFavoriteText(ChatRequests.newFavoriteOperation(), "keep me")
        assertEquals("cloud_favorite_write", request.getString("action"))
        val command = request.getJSONObject("command")
        assertEquals("save_text", command.getString("kind"))
        assertEquals("keep me", command.getString("text"))
        assertEquals(32, command.getString("operation").length)
    }
}
