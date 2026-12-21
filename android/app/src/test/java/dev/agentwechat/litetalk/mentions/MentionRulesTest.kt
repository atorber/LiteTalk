package dev.agentwechat.litetalk.mentions

import dev.agentwechat.litetalk.i18n.AppLocale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class MentionRulesTest {
    private val room = "1001@chatroom"
    private val me = "wxid_me"
    private val alice = "wxid_alice"
    private val bob = "wxid_bob"

    @Before
    fun resetLocale() {
        AppLocale.reset()
    }

    private fun member(
        id: String,
        displayName: String = id,
        role: String? = null,
        nickname: String? = null,
        aliases: List<String> = emptyList(),
    ) = MentionMember(
        id = id,
        displayName = displayName,
        nickname = nickname,
        role = role,
        aliases = aliases,
    )

    private fun roster(
        complete: Boolean = true,
        role: String? = "owner",
        includeMe: Boolean = true,
    ): MentionRoster {
        val members = mutableListOf<MentionMember>()
        if (includeMe) members.add(member(me, "Me", role = role))
        members.add(member(alice, "Alice"))
        members.add(member(bob, "Bob"))
        return MentionRoster(room, 7, complete, members)
    }

    @Test
    fun serverIdsMustBeCanonicalPositiveUnsignedDecimals() {
        assertTrue(MentionRules.validServerID("1"))
        assertTrue(MentionRules.validServerID("18446744073709551615"))
        assertFalse(MentionRules.validServerID("0"))
        assertFalse(MentionRules.validServerID("01"))
        assertFalse(MentionRules.validServerID("-1"))
        assertFalse(MentionRules.validServerID(" 1"))
        assertFalse(MentionRules.validServerID("1 "))
        assertFalse(MentionRules.validServerID("1.0"))
        assertFalse(MentionRules.validServerID("abc"))
        assertFalse(MentionRules.validServerID("18446744073709551616"))
        assertFalse(MentionRules.validServerID(""))
        assertFalse(MentionRules.validServerID("123456789012345678901"))
    }

    @Test
    fun mentionIdValidityMirrorsIosMentionScopeValidID() {
        assertTrue(MentionRules.validMentionID(alice))
        assertTrue(MentionRules.validMentionID("a.b-c_1@x"))
        assertFalse(MentionRules.validMentionID(MentionRules.EVERYONE_ID))
        assertFalse(MentionRules.validMentionID(room))
        assertFalse(MentionRules.validMentionID("123@im.chatroom"))
        // iOS MentionScope.validID only rejects family 0/2; builtin family 1 passes the id
        // shape test, and mentionChoices/permitsMentions still restrict @ targets to the roster.
        assertTrue(MentionRules.validMentionID("weixin"))
        assertFalse(MentionRules.validMentionID(""))
        assertFalse(MentionRules.validMentionID("bad id"))
        assertFalse(MentionRules.validMentionID("foo/bar"))
        assertFalse(MentionRules.validMentionID("a".repeat(257)))
        assertTrue(MentionRules.validMentionID("a".repeat(256)))
    }

    @Test
    fun roomIdsRequireChatroomSuffixAndSafeDirectoryShapedPrefix() {
        assertTrue(MentionRules.validRoom(room))
        assertTrue(MentionRules.validRoom("abc_123@chatroom"))
        assertFalse(MentionRules.validRoom("@chatroom"))
        assertFalse(MentionRules.validRoom("a@b@chatroom"))
        assertFalse(MentionRules.validRoom("abc@im.chatroom"))
        assertFalse(MentionRules.validRoom("abc@chatroom\n"))
        assertFalse(MentionRules.validRoom("abc @chatroom"))
        assertFalse(MentionRules.validRoom("\u202Eabc@chatroom"))
        assertFalse(MentionRules.validRoom("a".repeat(248) + "@chatroom"))
        assertTrue(MentionRules.validRoom("a".repeat(247) + "@chatroom"))
    }

    @Test
    fun directoryIdsHaveBoundsAndNoWhitespaceOrControl() {
        assertTrue(MentionRules.validDirectoryID("wxid_a"))
        assertTrue(MentionRules.validDirectoryID("a".repeat(512)))
        assertFalse(MentionRules.validDirectoryID("a".repeat(513)))
        assertFalse(MentionRules.validDirectoryID(""))
        assertFalse(MentionRules.validDirectoryID("a b"))
        assertFalse(MentionRules.validDirectoryID("a\nb"))
        assertFalse(MentionRules.validDirectoryID("a\u0000b"))
        assertFalse(MentionRules.validDirectoryID("a\u00A0b"))
    }

    @Test
    fun displayNameFallsBackToIdForUnsafeOrBlankNames() {
        assertEquals("Alice", MentionRules.displayName(MentionMember(alice, " Alice ")))
        assertEquals(alice, MentionRules.displayName(MentionMember(alice, "")))
        assertEquals(alice, MentionRules.displayName(MentionMember(alice, "A\u2005B")))
        assertEquals(alice, MentionRules.displayName(MentionMember(alice, "A\u0007B")))
        assertEquals("Bob Smith", MentionRules.displayName(MentionMember(bob, "Bob Smith")))
    }

    @Test
    fun searchDetailsPreserveOnlyNewTrimmedNames() {
        val withAliases = MentionMember(
            id = alice,
            displayName = "Alice",
            nickname = "Alice",
            aliases = listOf("Ali", " 小艾 ", "Ali"),
        )
        assertEquals(listOf("Ali", "小艾"), MentionRules.memberSearchDetails(withAliases))
        assertEquals(emptyList<String>(), MentionRules.memberSearchDetails(MentionMember(alice, "Alice")))
    }

    @Test
    fun choicesExcludeSelfInvalidIdsAndSortByFoldedDisplayName() {
        val full = MentionRoster(
            room = room,
            version = 1,
            complete = true,
            members = listOf(
                member(me, "Me", role = "owner"),
                member("wxid_z", "bob"),
                member(alice, "Élodie"),
                member(bob, "Alice"),
                member("notify@all", "Notify"),
                member("1002@chatroom", "Other Group"),
                member("weixin", "WeChat"),
            ),
        )
        val choices = MentionRules.mentionChoices(full, me)
        assertEquals(listOf(bob, "wxid_z", alice, "weixin"), choices.map { it.id })
        assertEquals(listOf("Alice", "bob", "Élodie", "WeChat"), choices.map { it.displayName })
        assertTrue(choices.none { it.id == me })
        assertTrue(choices.all { MentionRules.validMentionID(it.id) })
        assertEquals(choices, full.choices(me))

        assertTrue(MentionRules.mentionChoices(null, me).isEmpty())
        assertTrue(MentionRules.mentionChoices(roster(complete = false), me).isEmpty())
        assertTrue(MentionRules.mentionChoices(roster(includeMe = false), me).isEmpty())
        assertTrue(MentionRules.mentionChoices(full.copy(room = "wxid_not_a_room"), me).isEmpty())
    }

    @Test
    fun everyoneOnlyForVerifiedOwnerOrAdmin() {
        assertTrue(MentionRules.canOfferEveryone(roster(role = "owner"), me, room))
        assertTrue(MentionRules.canOfferEveryone(roster(role = "admin"), me, room))
        assertFalse(MentionRules.canOfferEveryone(roster(role = null), me, room))
        assertFalse(MentionRules.canOfferEveryone(roster(role = "member"), me, room))
        assertFalse(MentionRules.canOfferEveryone(roster(complete = false), me, room))
        assertFalse(MentionRules.canOfferEveryone(roster().copy(room = "1002@chatroom"), me, room))
        assertFalse(MentionRules.canOfferEveryone(roster(includeMe = false), me, room))
        assertFalse(MentionRules.canOfferEveryone(null, me, room))
        assertFalse(MentionRules.canOfferEveryone(roster(), me, "wxid_bob"))
        assertTrue(roster(role = "admin").canOfferEveryone(me))
    }

    @Test
    fun emptyMentionListNeedsNoRosterAndIsAlwaysAllowed() {
        assertTrue(MentionRules.validateMentions(emptyList(), "wxid_bob", me, null).ok)
        assertTrue(MentionRules.validateMentions(emptyList(), room, me, null).ok)
        assertTrue(MentionRules.validateMentions(emptyList(), room, me, roster()).ok)
    }

    @Test
    fun everyoneCannotCombineWithMembersAndOnlyWorksInGroups() {
        assertEquals(
            "「@所有人」不能与单个成员同时选择。",
            MentionRules.validateMentions(listOf(alice), room, me, roster(), everyone = true).reason,
        )
        assertEquals(
            "只能在群聊中 @ 成员。",
            MentionRules.validateMentions(listOf(alice), "wxid_bob", me, null).reason,
        )
        assertEquals(
            "只能在群聊中 @ 成员。",
            MentionRules.validateMentions(emptyList(), "wxid_bob", me, roster(), everyone = true).reason,
        )
    }

    @Test
    fun everyoneNeedsCompleteRosterAndPrivilegedSelf() {
        assertTrue(MentionRules.validateMentions(emptyList(), room, me, roster(role = "owner"), everyone = true).ok)
        assertTrue(MentionRules.validateMentions(emptyList(), room, me, roster(role = "admin"), everyone = true).ok)

        val memberOnly = MentionRules.validateMentions(emptyList(), room, me, roster(role = null), everyone = true)
        assertFalse(memberOnly.ok)
        assertEquals("仅群主或管理员可以使用 @所有人。", memberOnly.reason)

        val rosterProblem = "群成员名单尚未核实，暂时无法使用 @所有人。"
        assertEquals(rosterProblem, MentionRules.validateMentions(emptyList(), room, me, null, everyone = true).reason)
        assertEquals(
            rosterProblem,
            MentionRules.validateMentions(emptyList(), room, me, roster(complete = false), everyone = true).reason,
        )
        assertEquals(
            rosterProblem,
            MentionRules.validateMentions(
                emptyList(), room, me, roster().copy(room = "1002@chatroom"), everyone = true,
            ).reason,
        )
        assertEquals(
            rosterProblem,
            MentionRules.validateMentions(emptyList(), room, me, roster(includeMe = false), everyone = true).reason,
        )
    }

    @Test
    fun directMentionsEnforceCapUniquenessValidityAndRosterMembership() {
        assertTrue(MentionRules.validateMentions(listOf(alice, bob), room, me, roster()).ok)
        assertTrue(MentionRules.permitsMentions(listOf(bob), room, me, roster()))
        assertFalse(MentionRules.permitsMentions(listOf("wxid_ghost"), room, me, roster()))

        assertEquals(
            "提及名单中有重复成员，请重新选择。",
            MentionRules.validateMentions(listOf(alice, alice), room, me, roster()).reason,
        )
        assertEquals(
            "提及名单中有无效成员，请重新选择。",
            MentionRules.validateMentions(listOf("notify@all"), room, me, roster()).reason,
        )
        assertEquals(
            "提及名单中有无效成员，请重新选择。",
            MentionRules.validateMentions(listOf("1002@chatroom"), room, me, roster()).reason,
        )

        val rosterProblem = "群成员名单尚未核实，请更新群成员后再试。"
        assertEquals(rosterProblem, MentionRules.validateMentions(listOf(alice), room, me, null).reason)
        assertEquals(
            rosterProblem,
            MentionRules.validateMentions(listOf(alice), room, me, roster(complete = false)).reason,
        )
        assertEquals(
            rosterProblem,
            MentionRules.validateMentions(
                listOf(alice), room, me, roster().copy(room = "1002@chatroom"),
            ).reason,
        )
        assertEquals(
            rosterProblem,
            MentionRules.validateMentions(listOf(alice), room, me, roster(includeMe = false)).reason,
        )

        val stale = "提及对象已不在本群成员名单中，请重新选择。"
        assertEquals(stale, MentionRules.validateMentions(listOf("wxid_ghost"), room, me, roster()).reason)
        assertEquals(stale, MentionRules.validateMentions(listOf(me), room, me, roster()).reason)

        val manyIds = List(128) { "wxid_member_$it" }
        val manyRoster = MentionRoster(
            room = room,
            version = 1,
            complete = true,
            members = listOf(member(me, "Me", role = "owner")) + manyIds.map { member(it, "M$it") },
        )
        assertTrue(MentionRules.validateMentions(manyIds, room, me, manyRoster).ok)
        assertEquals(
            "一次最多 @ 128 位群成员。",
            MentionRules.validateMentions(manyIds + "wxid_member_extra", room, me, manyRoster).reason,
        )
    }

    @Test
    fun planSendAddsPrefixesInSelectionOrderAndUsesTrimmedText() {
        val plan = MentionRules.planSend("  hi team  ", room, me, listOf(bob, alice), roster = roster())
        assertTrue(plan.ok)
        assertEquals("hi team", plan.text)
        assertEquals("@Bob\u2005@Alice\u2005hi team", plan.body)
        assertEquals(listOf(bob, alice), plan.mentions)
        assertFalse(plan.everyone)
        assertNull(plan.reason)

        val plain = MentionRules.planSend("  plain  ", room, me, roster = roster())
        assertTrue(plain.ok)
        assertEquals("plain", plain.body)
        assertTrue(plain.mentions.isEmpty())

        val everyone = MentionRules.planSend(" hi ", room, me, roster = roster(), everyone = true)
        assertTrue(everyone.ok)
        assertEquals("@all\u2005hi", everyone.body)
        assertTrue(everyone.mentions.isEmpty())
        assertTrue(everyone.everyone)
        assertEquals("hi", everyone.text)
    }

    @Test
    fun planSendReportsValidationFailureWithoutPartiallySucceeding() {
        val stale = MentionRules.planSend(" hi ", room, me, listOf("wxid_ghost"), roster = roster())
        assertFalse(stale.ok)
        assertEquals("提及对象已不在本群成员名单中，请重新选择。", stale.reason)
        assertNull(stale.body)
        assertEquals("hi", stale.text)
        assertTrue(stale.mentions.isEmpty())
        assertFalse(stale.everyone)

        val blank = MentionRules.planSend(" \n ", room, me, roster = roster())
        assertFalse(blank.ok)
        assertEquals(MentionRules.BODY_PROBLEM, blank.reason)
        assertTrue(blank.text.isEmpty())
        assertNull(blank.body)

        val nul = MentionRules.planSend("hi\u0000there", room, me, roster = roster())
        assertFalse(nul.ok)
        assertEquals(MentionRules.BODY_PROBLEM, nul.reason)
    }

    @Test
    fun planSendEnforcesThe4096Utf8ByteBodyLimitAfterPrefixes() {
        val plainOk = MentionRules.planSend("a".repeat(4096), room, me, roster = roster())
        assertTrue(plainOk.ok)
        assertEquals(4096, MentionRules.utf8Length(plainOk.body!!))
        val plainTooLong = MentionRules.planSend("a".repeat(4097), room, me, roster = roster())
        assertFalse(plainTooLong.ok)
        assertEquals(MentionRules.BODY_PROBLEM, plainTooLong.reason)

        val prefix = "@Bob\u2005"
        assertEquals(7, MentionRules.utf8Length(prefix))
        val exact = "a".repeat(4096 - MentionRules.utf8Length(prefix))
        val okPlan = MentionRules.planSend(exact, room, me, listOf(bob), roster = roster())
        assertTrue(okPlan.ok)
        assertEquals(prefix + exact, okPlan.body)
        assertEquals(4096, MentionRules.utf8Length(okPlan.body!!))

        val tooLong = MentionRules.planSend("a".repeat(4097 - MentionRules.utf8Length(prefix)), room, me, listOf(bob), roster = roster())
        assertFalse(tooLong.ok)
        assertEquals("加入 @ 提醒后内容过长，请精简后再发送。", tooLong.reason)
        assertNull(tooLong.body)
    }
}