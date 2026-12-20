package dev.agentwechat.litetalk.chat

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.json.JSONArray

/** 引用发送请求体与转发计划的纯构造测试（无网络、无账号）。 */
class ChatActionRequestsTest {
    private fun row(
        id: String = "1001",
        body: String = "hello",
        outgoing: Boolean = false,
        timestamp: Long = 1_700_000_000L,
        payload: String = "{}",
    ) = ChatRow(id = id, body = body, outgoing = outgoing, timestamp = timestamp, payload = payload)

    private fun quote(
        outgoing: Boolean = false,
        groupSender: String? = null,
    ) = QuoteTarget(
        threadID = "12345@chatroom",
        messageID = "1001",
        serverID = "1001",
        body = "被引用的内容",
        sentAt = 1_700_000_000L,
        outgoing = outgoing,
        groupSender = groupSender,
    )

    // ---- send_text + quote 请求体 ----

    @Test
    fun sendTextWithQuoteCarriesFullRequestShape() {
        val request = ChatRequests.sendTextWithQuote(
            recipient = "wxid_peer",
            body = "回复内容",
            operation = "uuid-1",
            clientID = 99L,
            createdAt = 1_700_000_200L,
            quote = QuoteTarget(
                threadID = "wxid_peer",
                messageID = "1001",
                serverID = "777",
                body = "原文",
                sentAt = 1_700_000_000L,
                outgoing = false,
            ),
        )
        assertEquals("send_text", request.getString("action"))
        assertEquals("uuid-1", request.getString("operation"))
        assertEquals("wxid_peer", request.getString("recipient"))
        assertEquals("wxid_peer", request.getString("confirmed_recipient"))
        assertEquals("回复内容", request.getString("body"))
        assertEquals(99L, request.getLong("client_id"))
        assertEquals(1_700_000_200L, request.getLong("created_at"))
        assertEquals(0, request.getJSONArray("mentions").length())
        assertFalse(request.getBoolean("mention_everyone"))
        val quoteJSON = request.getJSONObject("quote")
        assertEquals("wxid_peer", quoteJSON.getString("thread"))
        assertEquals("777", quoteJSON.getString("server_id"))
        assertEquals("原文", quoteJSON.getString("body"))
        assertEquals(1_700_000_000L, quoteJSON.getLong("sent_at"))
        assertFalse(quoteJSON.getBoolean("outgoing"))
        assertFalse(quoteJSON.has("group_sender"))
    }

    @Test
    fun quoteObjectOmitsGroupSenderForOwnMessage() {
        val own = quote(outgoing = true, groupSender = "wxid_friend")
        val json = ChatRequests.quoteObject(own)
        assertFalse(json.has("group_sender"))
    }

    @Test
    fun quoteObjectOmitsGroupSenderForDirectMessage() {
        val direct = quote(outgoing = false, groupSender = "wxid_friend")
        // 非群会话（此处 threadID 是群号也无妨）：outgoing=false 时保留 group_sender。
        val json = ChatRequests.quoteObject(direct)
        assertEquals("wxid_friend", json.optString("group_sender"))
    }

    @Test
    fun quoteObjectClampsSentAtIntoU32() {
        val target = quote(outgoing = true).copy(sentAt = 0L)
        assertEquals(1L, ChatRequests.quoteObject(target).getLong("sent_at"))
    }

    // ---- 转发条目与转发计划 ----

    @Test
    fun forwardItemRejectsRichRows() {
        val image = row(payload = """{"attachedImage":{}}""")
        assertNull(ChatRequests.forwardItem(image, "wxid_me", "wxid_peer", "标题"))
        val blank = row(body = " ")
        assertNull(ChatRequests.forwardItem(blank, "wxid_me", "wxid_peer", "标题"))
    }

    @Test
    fun forwardItemUsesGroupSenderForIncomingGroupRow() {
        val incoming = row(payload = """{"groupSenderID":"wxid_friend"}""")
        val item = ChatRequests.forwardItem(incoming, "wxid_me", "12345@chatroom", "群名")
        assertNotNull(item)
        assertEquals("wxid_friend", item!!.getString("sender"))
        assertEquals("wxid_friend", item.getString("name"))
        assertEquals("1001", item.getString("id"))
        assertEquals(19, item.getString("time_label").length)
        assertEquals("hello", item.getString("text"))
    }

    @Test
    fun forwardItemUsesOwnAccountForOutgoingRow() {
        val own = row(outgoing = true)
        val item = ChatRequests.forwardItem(own, "wxid_me", "wxid_peer", "标题")
        assertEquals("wxid_me", item!!.getString("sender"))
        assertEquals("我", item.getString("name"))
    }

    @Test
    fun forwardItemUsesSourceThreadForIncomingDirectRow() {
        val incoming = row(outgoing = false)
        val item = ChatRequests.forwardItem(incoming, "wxid_me", "wxid_peer", "标题")
        assertEquals("wxid_peer", item!!.getString("sender"))
        assertEquals("标题", item.getString("name"))
    }

    @Test
    fun forwardItemRejectsInvalidGroupMemberIdentity() {
        // 群成员用户名必须满足 member_identity：不能是 notify@all、不能以 @chatroom 结尾。
        val badSender = row(payload = """{"groupSenderID":"notify@all"}""")
        assertNull(ChatRequests.forwardItem(badSender, "wxid_me", "12345@chatroom", "群名"))
        val chatroomSender = row(payload = """{"groupSenderID":"12345@chatroom"}""")
        assertNull(ChatRequests.forwardItem(chatroomSender, "wxid_me", "12345@chatroom", "群名"))
        val withSpace = row(payload = """{"groupSenderID":"wx id"}""")
        assertNull(ChatRequests.forwardItem(withSpace, "wxid_me", "12345@chatroom", "群名"))
    }

    @Test
    fun forwardPlanSingleTextRowUsesSendForwardText() {
        val own = row(id = "1001", body = "single", outgoing = true)
        val plan = ChatRequests.forwardPlan(listOf(own), "wxid_me", "wxid_peer", "wxid_target")
        assertEquals(1, plan?.size)
        val request = plan!!.single()
        assertEquals("send_forward_text", request.getString("action"))
        val draft = request.getJSONObject("draft")
        assertEquals("wxid_me", draft.getString("account"))
        assertEquals("wxid_peer", draft.getString("source"))
        assertEquals("wxid_target", draft.getString("recipient"))
        assertEquals(1, draft.getInt("count"))
        assertEquals(0, draft.getInt("part"))
        assertEquals("single", draft.getString("body"))
        assertEquals("1001", draft.getString("source_id"))
        assertTrue(draft.getLong("client_id") in 1..0xffff_ffffL)
    }

    @Test
    fun forwardPlanMultipleRowsUseCombinedForward() {
        val rows = listOf(
            row(id = "1001", outgoing = true),
            row(id = "1002", outgoing = false),
        )
        val plan = ChatRequests.forwardPlan(rows, "wxid_me", "wxid_peer", "wxid_target", "会话名")
        val request = plan!!.single()
        assertEquals("send_combined_forward", request.getString("action"))
        val draft = request.getJSONObject("draft")
        assertEquals("wxid_me", draft.getString("account"))
        assertEquals("wxid_peer", draft.getString("source"))
        assertEquals("wxid_target", draft.getString("recipient"))
        assertEquals("会话名", draft.getString("title"))
        val items = draft.getJSONArray("items")
        assertEquals(2, items.length())
        assertEquals("1001", items.getJSONObject(0).getString("id"))
        assertEquals("1002", items.getJSONObject(1).getString("id"))
    }

    @Test
    fun forwardPlanRejectsInvalidRecipientOrRows() {
        val own = row(outgoing = true)
        // 目标 == 来源会话、目标 == 自己、空集、超上限都拒绝。
        assertNull(ChatRequests.forwardPlan(listOf(own), "wxid_me", "wxid_peer", "wxid_peer"))
        assertNull(ChatRequests.forwardPlan(listOf(own), "wxid_me", "wxid_peer", "wxid_me"))
        assertNull(ChatRequests.forwardPlan(emptyList(), "wxid_me", "wxid_peer", "wxid_target"))
        assertNull(
            ChatRequests.forwardPlan(
                (1..101).map { row(id = "$it") },
                "wxid_me", "wxid_peer", "wxid_target",
            ),
        )
        // 非文本行拒绝。
        assertNull(
            ChatRequests.forwardPlan(
                listOf(row(outgoing = true), row(payload = """{"attachedImage":{}}""")),
                "wxid_me", "wxid_peer", "wxid_target",
            ),
        )
    }

    @Test
    fun forwardPlanKeepsTimelineOrderForSelection() {
        val rows = listOf(
            row(id = "1002", timestamp = 2),
            row(id = "1001", timestamp = 1),
            row(id = "1003", timestamp = 3),
        )
        val plan = ChatRequests.forwardPlan(rows, "wxid_me", "wxid_peer", "wxid_target")
        val items = plan!!.single().getJSONObject("draft").getJSONArray("items")
        assertEquals(listOf("1001", "1002", "1003"), (0 until items.length()).map { items.getJSONObject(it).getString("id") })
    }

    // ---- 工具函数 ----

    @Test
    fun forwardTimeLabelIs19Chars() {
        // 形状固定为 `yyyy-MM-dd HH:mm:ss`，按本机时区渲染（与气泡时间戳同口径）。
        val label = forwardTimeLabel(1_700_000_000L)
        assertEquals(19, label.length)
        assertTrue(label.matches(Regex("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}")))
        assertEquals(
            java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
                .format(java.util.Date(1_700_000_000L * 1_000)),
            label,
        )
        assertEquals("", forwardTimeLabel(0L))
    }

    @Test
    fun normalizeSecondsHandlesSecondsAndMillis() {
        assertEquals(1_700_000_000L, normalizeSeconds(1_700_000_000L))
        assertEquals(1_700_000_000L, normalizeSeconds(1_700_000_000_000L))
    }

    @Test
    fun memberIdentityFollowsRustRules() {
        assertTrue(isMemberIdentity("wxid_friend"))
        assertTrue(isMemberIdentity("user@chatroom.member"))
        assertFalse(isMemberIdentity(null))
        assertFalse(isMemberIdentity(""))
        assertFalse(isMemberIdentity("notify@all"))
        assertFalse(isMemberIdentity("12345@chatroom"))
        assertFalse(isMemberIdentity("wx id"))
        assertFalse(isMemberIdentity("中文"))
    }

    @Test
    fun groupThreadDetectionMatchesRust() {
        assertTrue(isGroupThread("12345@chatroom"))
        assertTrue(isGroupThread("12345@im.chatroom"))
        // peer_identity.rs:41-45 —— 串里出现 @openim / @kefu.openim 就不算群。
        assertFalse(isGroupThread("12345@im.chatroom@openim"))
        assertFalse(isGroupThread("12345@kefu.openim"))
        assertFalse(isGroupThread("wxid_plain"))
        assertTrue(isGroupThread("qy_g@qy_g"))
    }

    @Test
    fun canonicalServerIDRejectsLeadingZerosAndOverflow() {
        // Rust 口径：parse::<u64>() 成功、> 0、且 to_string() 与原串完全一致。
        assertTrue(isCanonicalServerID("18446744073709551615"))
        assertFalse(isCanonicalServerID("18446744073709551616"))
        assertFalse(isCanonicalServerID("9223372036854775808 "))
        assertFalse(isCanonicalServerID("01"))
        assertFalse(isCanonicalServerID("0"))
        assertFalse(isCanonicalServerID("abc"))
        assertFalse(isCanonicalServerID(null))
    }

    @Test
    fun operationsHaveRequiredShapes() {
        assertEquals(32, ChatRequests.newFavoriteOperation().length)
        assertTrue(ChatRequests.newFavoriteOperation().all { it.isDigit() || it in 'a'..'f' })
        assertEquals(36, ChatRequests.newOperation().length)
        assertTrue(ChatRequests.newOperation().contains('-'))
        assertTrue(ChatRequests.newClientID() in 1..0xffff_ffffL)
    }

    @Test
    fun quoteRulesMaxLimits() {
        assertEquals(16 * 1024, QuoteRules.MAX_BODY_BYTES)
        assertEquals(128 * 1024, QuoteRules.MAX_CONTENT_BYTES)
        assertEquals(Int.MAX_VALUE.toLong(), QuoteRules.MAX_SENT_AT)
    }

    @Test
    fun quoteTextValidation() {
        assertTrue(isQuoteTextValid("正常文本", 1024, allowEmpty = false))
        assertTrue(isQuoteTextValid("", 1024, allowEmpty = true))
        assertFalse(isQuoteTextValid("", 1024, allowEmpty = false))
        assertFalse(isQuoteTextValid("a\u0001b", 1024, allowEmpty = false))
        assertTrue(isQuoteTextValid("a\tb\nc", 1024, allowEmpty = false))
        assertFalse(isQuoteTextValid("a\uFFFEb", 1024, allowEmpty = false))
        assertFalse(isQuoteTextValid("x".repeat(1025), 1024, allowEmpty = false))
    }

    @Test
    fun quoteRulesCanBuildQuoteRequiresRecipientMatch() {
        val incoming = row(id = "1001")
        assertTrue(QuoteRules.canBuildQuote(incoming, "wxid_peer", "wxid_me", recipient = "wxid_peer"))
        assertFalse(QuoteRules.canBuildQuote(incoming, "wxid_peer", "wxid_me", recipient = "wxid_other"))
    }

    @Test
    fun availabilityForGroupOwnMessageDoesNotNeedSender() {
        // 自己在群里发的消息：outgoing ⇒ group_sender 必须缺失，无需发送者字段。
        val own = row(id = "1001", outgoing = true)
        assertTrue(QuoteRules.availability(own, "12345@chatroom", "wxid_me").enabled)
    }

    @Test
    fun directIncomingWithoutSenderFieldIsQuotable() {
        val incoming = row(id = "1001", outgoing = false, payload = "{}")
        assertTrue(QuoteRules.availability(incoming, "wxid_peer", "wxid_me").enabled)
    }

    @Test
    fun payloadObjectToleratesCorruptJson() {
        val corrupt = row(payload = "not json {{")
        assertEquals(0, corrupt.payloadObject().length())
    }

    // ---- batch-a：拍一拍 / 群接龙 / 名片 / 链接与音乐卡片 ----

    @Test
    fun sendPatCarriesBothUsernamesAndNoBindingFields() {
        val request = ChatRequests.sendPat("12345@chatroom", "wxid_member")
        assertEquals("send_pat", request.getString("action"))
        assertEquals("12345@chatroom", request.getString("chat_username"))
        assertEquals("wxid_member", request.getString("patted_username"))
        assertFalse(request.has("generation"))
        assertFalse(request.has("account"))
        assertEquals(3, request.length())
    }

    @Test
    fun sendGroupNoteUsesTupleEntriesAndOmitsEmptyOptionals() {
        val request = ChatRequests.sendGroupNote(
            chatUsername = "12345@chatroom",
            title = "周末爬山",
            entries = listOf(Triple("wxid_me", "1700000001", "第一项")),
        )
        assertEquals("send_group_note", request.getString("action"))
        val entries = request.getJSONArray("entries")
        assertEquals(1, entries.length())
        assertEquals("wxid_me", entries.getJSONArray(0).getString(0))
        assertEquals("1700000001", entries.getJSONArray(0).getString(1))
        assertEquals("第一项", entries.getJSONArray(0).getString(2))
        assertFalse(request.has("format"))
        assertFalse(request.has("extra"))
        assertFalse(request.has("note_id"))
        assertFalse(request.has("author"))
    }

    @Test
    fun sendGroupNoteCarriesContinuationFields() {
        val request = ChatRequests.sendGroupNote(
            chatUsername = "12345@chatroom",
            title = "周末爬山",
            entries = listOf(Triple("wxid_me", "1700000001", "第二项")),
            format = "1. 姓名",
            extra = "备注",
            noteID = "solitaire_1",
            author = "wxid_author",
        )
        assertEquals("1. 姓名", request.getString("format"))
        assertEquals("备注", request.getString("extra"))
        assertEquals("solitaire_1", request.getString("note_id"))
        assertEquals("wxid_author", request.getString("author"))
    }

    @Test
    fun sendContactCardCarriesIDsAndUsesWireNames() {
        val request = ChatRequests.sendContactCard("wxid_peer", "wxid_contact", 77L, 1_700_000_000L)
        assertEquals("send_contact_card", request.getString("action"))
        assertEquals("wxid_peer", request.getString("recipient"))
        assertEquals("wxid_contact", request.getString("contact_username"))
        assertEquals(77L, request.getLong("client_id"))
        assertEquals(1_700_000_000L, request.getLong("created_at"))
        assertFalse(request.has("generation"))
    }

    @Test
    fun sendShareCarriesCardAndConfirmsRecipient() {
        val request = ChatRequests.sendShare(
            recipient = "wxid_peer",
            operation = "op-1",
            clientID = 88L,
            createdAt = 1_700_000_000L,
            title = "链接标题",
            url = "https://example.com/a",
            summary = null,
            thumbnailUrl = "https://example.com/a.jpg",
        )
        assertEquals("send_share", request.getString("action"))
        assertEquals("wxid_peer", request.getString("confirmed_recipient"))
        assertFalse(request.has("account"))
        val card = request.getJSONObject("card")
        assertEquals("链接标题", card.getString("title"))
        assertEquals("https://example.com/a", card.getString("url"))
        assertEquals("https://example.com/a.jpg", card.getString("thumbnail_url"))
        assertFalse(card.has("summary"))
    }

    @Test
    fun sendMusicCardCarriesOptionalFieldsAndDropsZeroDuration() {
        val request = ChatRequests.sendMusicCard(
            recipient = "wxid_peer",
            operation = "op-2",
            clientID = 89L,
            createdAt = 1_700_000_000L,
            fields = MusicShareFields(
                title = "歌曲",
                url = "https://example.com/song",
                singer = "歌手",
                lyric = "歌词",
                durationMs = 0,
            ),
        )
        assertEquals("send_music_card", request.getString("action"))
        val card = request.getJSONObject("card")
        assertEquals("歌手", card.getString("singer"))
        assertEquals("歌词", card.getString("lyric"))
        assertFalse(card.has("duration_ms"))
        assertFalse(card.has("subtype"))
        assertFalse(card.has("cover_url"))
    }

    @Test
    fun messageActionOutcomesHonorReplyKinds() {
        assertEquals(
            ChatSendOutcome.Accepted,
            ChatRequests.patOutcome(JSONObject().put("kind", "pat_sent").put("patReply", JSONObject().put("accepted", true))),
        )
        assertEquals(
            ChatSendOutcome.Rejected,
            ChatRequests.patOutcome(JSONObject().put("kind", "pat_sent").put("patReply", JSONObject().put("accepted", false))),
        )
        assertEquals(
            ChatSendOutcome.Accepted,
            ChatRequests.groupNoteOutcome(
                JSONObject().put("kind", "group_note_sent").put("groupNoteReply", JSONObject().put("accepted", true)),
            ),
        )
        assertEquals(ChatSendOutcome.Accepted, ChatRequests.contactCardOutcome(JSONObject().put("kind", "contact_card_sent")))
        assertEquals(ChatSendOutcome.Rejected, ChatRequests.contactCardOutcome(JSONObject().put("kind", "contact_card_rejected")))
        assertEquals(
            ChatSendOutcome.NeedsReview,
            ChatRequests.contactCardOutcome(JSONObject().put("kind", "contact_card_needs_review")),
        )
    }

    @Test
    fun groupNoteSeedReadsExistingEntriesAndDefaultsSenderAndTime() {
        val payload = JSONObject().put(
            "attachedGroupNote",
            JSONObject()
                .put("noteId", "solitaire_1")
                .put("title", "周末爬山")
                .put("format", "1. 姓名")
                .put("extra", "备注")
                .put("authorId", "wxid_author")
                .put("entries", JSONArray().put(JSONObject().put("senderId", "wxid_a").put("createdAt", "1700000000").put("text", "张三"))),
        )
        val seed = groupNoteSeed(row(payload = payload.toString()), "wxid_me", 1_700_000_100L)
        assertNotNull(seed)
        assertEquals("solitaire_1", seed!!.noteID)
        assertEquals("周末爬山", seed.title)
        assertEquals("1. 姓名", seed.format)
        assertEquals("备注", seed.extra)
        assertEquals("wxid_author", seed.author)
        assertEquals(true, seed.existing)
        assertEquals(1, seed.entries.size)
        assertEquals(Triple("wxid_a", "1700000000", "张三"), seed.entries[0])
    }

    @Test
    fun groupNoteSeedDefaultsMissingSenderAndTimestamp() {
        val payload = JSONObject().put(
            "attachedGroupNote",
            JSONObject()
                .put("noteId", "solitaire_1")
                .put("title", "接龙")
                .put("entries", JSONArray().put(JSONObject().put("text", "第一项"))),
        )
        val seed = groupNoteSeed(row(payload = payload.toString()), "wxid_me", 1_700_000_100L)
        assertEquals(Triple("wxid_me", "1700000100", "第一项"), seed?.entries?.firstOrNull())
    }

    @Test
    fun groupNoteSeedRejectsIncompleteProjection() {
        assertNull(groupNoteSeed(row(payload = "{}"), "wxid_me", 1_700_000_100L))
        val missingNote = JSONObject().put("attachedGroupNote", JSONObject().put("title", "无 noteId"))
        assertNull(groupNoteSeed(row(payload = missingNote.toString()), "wxid_me", 1_700_000_100L))
    }
}
