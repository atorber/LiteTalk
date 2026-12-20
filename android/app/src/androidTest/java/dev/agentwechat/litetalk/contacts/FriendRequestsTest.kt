package dev.agentwechat.litetalk.contacts

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Friend request / group creation request shapes and reply mapping, matched to friends.rs, friend_inbox.rs and group_creation.rs. */
class FriendRequestsTest {
    private val account = "wxid_me"
    private val peer = "wxid_peer"
    private val operation = "11111111-2222-3333-4444-555555555555"
    private val serverID = "1234567890123456789"
    private val packet = "cGFja2V0"

    private fun keys(value: JSONObject) = value.keys().asSequence().toSet()

    @Test
    fun discoverCarriesOnlyActionAndQuery() {
        val request = FriendRequests.discover("wxid_target")
        assertEquals(setOf("action", "query"), keys(request))
        assertEquals("discover_friend", request.getString("action"))
        assertEquals("wxid_target", request.getString("query"))
    }

    @Test
    fun validQueryFollowsTheRustAlphabetAndLength() {
        assertTrue(FriendRequests.validQuery("abc"))
        assertTrue(FriendRequests.validQuery("+8613800138000"))
        assertTrue(FriendRequests.validQuery("a_b-c9"))
        assertTrue(FriendRequests.validQuery("a".repeat(512)))
        assertFalse(FriendRequests.validQuery(""))
        assertFalse(FriendRequests.validQuery("a".repeat(513)))
        assertFalse(FriendRequests.validQuery("+"))
        assertFalse(FriendRequests.validQuery("a b"))
        assertFalse(FriendRequests.validQuery("a@b"))
        assertFalse(FriendRequests.validQuery("中文"))
    }

    @Test
    fun greetingAndReplyLimitsMatchTheWireContract() {
        assertNull(FriendRequests.greetingProblem("你好"))
        assertNull(FriendRequests.greetingProblem("a".repeat(4096)))
        assertNotNull(FriendRequests.greetingProblem("a".repeat(4097)))
        assertNotNull(FriendRequests.greetingProblem("a\u0000b"))
        assertNull(FriendRequests.replyProblem("  你好  "))
        assertNotNull(FriendRequests.replyProblem("   "))
        assertNotNull(FriendRequests.replyProblem("a".repeat(1025)))
        assertNotNull(FriendRequests.replyProblem("a\u0007b"))
        assertNotNull(FriendRequests.replyProblem("a\nb"))
        assertNotNull(FriendRequests.replyProblem("a\tb"))
        assertNotNull(FriendRequests.greetingProblem("a\u200eb"))
        assertNotNull(FriendRequests.replyProblem("a\u2066b"))
    }

    @Test
    fun sendIntentUsesSnakeCaseKeysAndOmitsEmptyPrivacy() {
        val request = FriendRequests.sendFriendRequest(account, peer, "ref-1", operation, "你好")
        assertEquals(setOf("action", "intent"), keys(request))
        assertEquals("send_friend_request", request.getString("action"))
        val intent = request.getJSONObject("intent")
        assertEquals(setOf("account", "peer", "reference", "operation", "greeting"), keys(intent))
        assertEquals(account, intent.getString("account"))
        assertEquals(peer, intent.getString("peer"))
        assertEquals("ref-1", intent.getString("reference"))
        assertEquals(operation, intent.getString("operation"))
        assertEquals("你好", intent.getString("greeting"))
    }

    @Test
    fun privacyIsWrittenWithSnakeCaseFieldsOnlyWhenSet() {
        val none = FriendRequests.sendFriendRequest(account, peer, "r", operation, "hi", FriendPrivacy())
        assertFalse(none.getJSONObject("intent").has("privacy"))
        val request = FriendRequests.sendFriendRequest(
            account,
            peer,
            "r",
            operation,
            "hi",
            FriendPrivacy(chatsOnly = true, hideMyPosts = true),
        )
        val privacy = request.getJSONObject("intent").getJSONObject("privacy")
        assertEquals(setOf("chats_only", "hide_my_posts", "hide_their_posts"), keys(privacy))
        assertTrue(privacy.getBoolean("chats_only"))
        assertTrue(privacy.getBoolean("hide_my_posts"))
        assertFalse(privacy.getBoolean("hide_their_posts"))
    }

    @Test
    fun acceptIntentCarriesServerIdAndPacket() {
        val request = FriendRequests.acceptIncoming(account, peer, serverID, operation, packet)
        assertEquals("accept_incoming_friend", request.getString("action"))
        val intent = request.getJSONObject("intent")
        assertEquals(setOf("account", "peer", "server_id", "operation", "packet"), keys(intent))
        assertEquals(serverID, intent.getString("server_id"))
        assertEquals(packet, intent.getString("packet"))
    }

    @Test
    fun rejectIntentHasNoPrivacyOrReplyText() {
        val request = FriendRequests.rejectIncoming(account, peer, serverID, operation, packet)
        assertEquals("reject_incoming_friend", request.getString("action"))
        val intent = request.getJSONObject("intent")
        assertEquals(setOf("account", "peer", "server_id", "operation", "packet"), keys(intent))
    }

    @Test
    fun replyIntentAddsReplyText() {
        val request = FriendRequests.replyIncoming(account, peer, serverID, operation, packet, "你好")
        assertEquals("reply_incoming_friend", request.getString("action"))
        val intent = request.getJSONObject("intent")
        assertEquals(setOf("account", "peer", "server_id", "operation", "packet", "reply_text"), keys(intent))
        assertEquals("你好", intent.getString("reply_text"))
    }

    @Test
    fun createChatroomWritesMembersArrayAndOptionalName() {
        val request = FriendRequests.createChatroom(account, operation, listOf("a", "b"))
        assertEquals("create_chatroom", request.getString("action"))
        val intent = request.getJSONObject("intent")
        assertEquals(setOf("account", "operation", "members"), keys(intent))
        val members = intent.getJSONArray("members")
        assertEquals(2, members.length())
        assertEquals("a", members.getString(0))
        val named = FriendRequests.createChatroom(account, operation, listOf("a", "b"), "群名").getJSONObject("intent")
        assertEquals("群名", named.getString("name"))
    }

    @Test
    fun discoveryParsesPrimaryAndCandidates() {
        val primary = JSONObject()
            .put("query", "wxid_target")
            .put("peer", "wxid_target")
            .put("reference", "ref-1")
            .put("validForSeconds", 600)
            .put("nickname", "目标")
            .put("scene", 3)
        val reply = JSONObject().put("kind", "discovery").put("discovery", primary)
        val discovery = FriendRequests.parseDiscovery(reply)
        assertNotNull(discovery)
        assertEquals(1, discovery!!.candidates.size)
        assertTrue(discovery.candidates[0].canRequest)
        assertEquals("目标", discovery.candidates[0].displayName)

        val rich = JSONObject(primary.toString())
        val second = JSONObject(primary.toString()).put("peer", "wxid_two")
        rich.put("candidates", JSONArray().put(JSONObject(primary.toString())).put(second))
        val richReply = JSONObject().put("kind", "discovery").put("discovery", rich)
        assertEquals(2, FriendRequests.parseDiscovery(richReply)!!.candidates.size)
    }

    @Test
    fun discoveryWithoutReferenceCannotBeRequested() {
        val value = JSONObject()
            .put("peer", "wxid_x")
            .put("reference", JSONObject.NULL)
            .put("validForSeconds", 0)
        val candidate = FriendDiscoveryCandidate.parse(value)
        assertNotNull(candidate)
        assertFalse(candidate!!.canRequest)
        assertNull(candidate.reference)
    }

    @Test
    fun discoveryRejectsWrongKindOrMissingBody() {
        assertNull(FriendRequests.parseDiscovery(JSONObject().put("kind", "page")))
        assertNull(FriendRequests.parseDiscovery(JSONObject().put("kind", "discovery")))
    }

    @Test
    fun outcomeMappingCoversEveryWireKind() {
        assertEquals(FriendRequestOutcome.ACCEPTED, FriendRequests.parseOutcome(JSONObject().put("kind", "friend_request_accepted"))!!.outcome)
        assertEquals(FriendRequestOutcome.ADDED, FriendRequests.parseOutcome(JSONObject().put("kind", "friend_request_added"))!!.outcome)
        assertEquals(FriendRequestOutcome.REJECTED, FriendRequests.parseOutcome(JSONObject().put("kind", "rejected"))!!.outcome)
        assertEquals(FriendRequestOutcome.NOT_SUBMITTED, FriendRequests.parseOutcome(JSONObject().put("kind", "not_submitted"))!!.outcome)
        assertEquals(FriendRequestOutcome.NEEDS_REVIEW, FriendRequests.parseOutcome(JSONObject().put("kind", "needs_review"))!!.outcome)
        val approval = FriendRequests.parseOutcome(JSONObject().put("kind", "error").put("error", "approval_required"))
        assertNotNull(approval)
        assertTrue(approval!!.approvalRequired)
        assertNull(FriendRequests.parseOutcome(JSONObject().put("kind", "error").put("error", "invalid_page")))
    }

    @Test
    fun blockingOutcomesMatchIosJournal() {
        val blockers = FriendRequestOutcome.values().filter { it.blocks }.map { it.wire }.toSet()
        assertEquals(setOf("submitting", "accepted", "added", "needs_review"), blockers)
    }

    @Test
    fun incomingRequestDerivesDirectionAndActionability() {
        val incoming = IncomingFriendRequest.parse(
            JSONObject()
                .put("peer", "wxid_a@stranger")
                .put("serverID", serverID)
                .put("timestamp", 1700000000)
                .put("greeting", "你好")
                .put("incoming", true)
                .put("eligible", true)
                .put("msgFromMe", false)
                .put("opcode", 2)
                .put("protectedPacket", packet)
                .put("scene", 3),
        )
        assertTrue(incoming.effectiveIncoming)
        assertTrue(incoming.actionable)
        assertEquals("对方 · 搜索微信号", incoming.sourceDescription)

        val outgoing = IncomingFriendRequest.parse(
            JSONObject()
                .put("peer", "wxid_b@stranger")
                .put("serverID", serverID)
                .put("incoming", true)
                .put("eligible", true)
                .put("opcode", 5)
                .put("msgFromMe", true)
                .put("protectedPacket", packet),
        )
        assertFalse(outgoing.effectiveIncoming)
        assertEquals("其他来源", outgoing.sourceDescription)

        val fromGroup = IncomingFriendRequest.parse(
            JSONObject().put("peer", "wxid_f@stranger").put("incoming", true).put("scene", 8).put("sourceNickname", "群名"),
        )
        assertEquals("对方 · 群聊：群名", fromGroup.sourceDescription)

        val protectedOnly = IncomingFriendRequest.parse(
            JSONObject().put("peer", "wxid_c@stranger").put("eligible", true).put("incoming", true),
        )
        assertFalse(protectedOnly.actionable)

        // msgFromMe 缺失（或为 null）时按 incoming 取反，与 iOS isMessageSentByMe 的缺省一致。
        val fallback = IncomingFriendRequest.parse(
            JSONObject().put("peer", "wxid_d").put("incoming", false).put("msgFromMe", JSONObject.NULL),
        )
        assertTrue(fallback.isMessageSentByMe)

        // 对方发来的 opcode 6 表示我的申请已被处理，不算新的入站申请。
        val acceptedMine = IncomingFriendRequest.parse(
            JSONObject().put("peer", "wxid_e@stranger").put("msgFromMe", false).put("opcode", 6),
        )
        assertFalse(acceptedMine.effectiveIncoming)
    }

    @Test
    fun weComRequestIsRecognisedByPeerSuffixOrAppId() {
        assertTrue(IncomingFriendRequest.parse(JSONObject().put("peer", "zhangsan@openim")).isWeCom)
        assertTrue(IncomingFriendRequest.parse(JSONObject().put("peer", "wxid_d").put("openIMAppId", "ww1234")).isWeCom)
        assertFalse(IncomingFriendRequest.parse(JSONObject().put("peer", "wxid_e")).isWeCom)
    }

    @Test
    fun targetKeyStripsStrangerAndKeepsOpenIMSuffix() {
        assertEquals("wxid_a", friendTargetKey("wxid_a@stranger"))
        assertEquals("wxid_a", friendTargetKey("WXID_A"))
        assertEquals("zhangsan@openim", friendTargetKey("ZhangSan@openim"))
        assertNull(friendTargetKey(""))
        assertNull(friendTargetKey("a b"))
        assertNull(friendTargetKey("a\u200eb"))
        assertNull(friendTargetKey("a".repeat(513)))
        assertNull(friendTargetKey("p@other@openim"))
        assertNull(friendTargetKey("@openim"))
        assertNull(friendTargetKey("ZhangSan@openIM"))
        assertNull(friendTargetKey("a@b"))
        assertNull(friendTargetKey("@stranger"))
    }

    @Test
    fun groupCreationResultParsesCreatedAndReview() {
        val created = JSONObject()
            .put("operation", operation)
            .put("status", "created")
            .put("approvalRequired", false)
            .put("roomID", "12345@chatroom")
            .put("name", "新群")
            .put("reportedMembers", 3)
        val reply = JSONObject().put("kind", "group_creation").put("groupCreation", created)
        val parsed = GroupCreation.parse(reply)
        assertNotNull(parsed)
        assertTrue(parsed!!.created)
        assertEquals("12345@chatroom", parsed.roomID)
        assertEquals(3, parsed.reportedMembers)
        assertEquals("群聊已创建：12345@chatroom", GroupCreation.statusLabel(parsed))

        val review = JSONObject()
            .put("operation", operation)
            .put("status", "needs_review")
            .put("approvalRequired", true)
        val reviewParsed = GroupCreation.parse(JSONObject().put("kind", "group_creation").put("groupCreation", review))
        assertNotNull(reviewParsed)
        assertTrue(reviewParsed!!.needsReview)
        assertTrue(reviewParsed.approvalRequired)
        assertNull(GroupCreation.parse(JSONObject().put("kind", "group_creation").put("groupCreation", JSONObject().put("status", "weird"))))
    }

    @Test
    fun roomValidationAndNameRules() {
        assertTrue(GroupCreation.validRoom("12345@chatroom"))
        assertFalse(GroupCreation.validRoom(null))
        assertFalse(GroupCreation.validRoom("@chatroom"))
        assertFalse(GroupCreation.validRoom("12@34@chatroom"))
        assertFalse(GroupCreation.validRoom("plain"))
        assertNull(GroupCreation.nameProblem("新群"))
        assertNotNull(GroupCreation.nameProblem(" 新群"))
        assertNotNull(GroupCreation.nameProblem("  "))
        assertNotNull(GroupCreation.nameProblem("a\u202eb"))
        assertNotNull(GroupCreation.nameProblem("a\u2066b"))
        assertEquals(
            "建群需要重新验证身份；结果待确认",
            GroupCreation.statusLabel(
                GroupCreationResult(operation = operation, status = "not_submitted", approvalRequired = true),
            ),
        )
    }
}
