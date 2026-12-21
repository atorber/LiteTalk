package dev.agentwechat.litetalk.mentions

import dev.agentwechat.litetalk.i18n.AppLocale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class MentionTriggerTest {
    private val alice = MentionMember(id = "wxid_alice", displayName = "Alice")
    private val bob = MentionMember(id = "wxid_bob", displayName = "Bob")

    @Before
    fun resetLocale() {
        AppLocale.reset()
    }

    @Test
    fun findLocatesTheLastAtBeforeCursorAndExposesItsQuery() {
        val text = "hello @Ali"
        val trigger = MentionTrigger.find(text)
        assertNotNull(trigger)
        trigger!!
        assertEquals(6, trigger.atIndex)
        assertEquals(6, trigger.start)
        assertEquals(10, trigger.cursor)
        assertEquals(10, trigger.end)
        assertEquals("Ali", trigger.query)
        assertEquals("hello @Alice\u2005", trigger.replace("@Alice\u2005"))
        assertEquals("hello @Alice\u2005", MentionTrigger.apply(text, trigger, alice))
    }

    @Test
    fun findUsesTheCursorSoEditsPreserveTheTrailingText() {
        val text = "hello @Ali"
        val mid = MentionTrigger.find(text, cursor = 8)!!
        assertEquals("A", mid.query)
        assertEquals("hello @Alice\u2005li", MentionTrigger.apply(text, mid, alice))

        val beforeSpace = MentionTrigger.find("@Ali Bob", cursor = 4)
        assertNotNull(beforeSpace)
        assertEquals("Ali", beforeSpace!!.query)
        assertEquals("@Alice\u2005 Bob", beforeSpace.replace("@Alice\u2005"))
    }

    @Test
    fun findRejectsWhitespaceControlAndEmailLikeAtSigns() {
        assertNull(MentionTrigger.find("hello @Ali Bob"))
        assertNull(MentionTrigger.find("hello @Ali\nnext"))
        assertNull(MentionTrigger.find("@Ali Bob", cursor = 5))
        assertNull(MentionTrigger.find("mail foo@bar"))
        assertNull(MentionTrigger.find("123@Ali"))
        assertNull(MentionTrigger.find("no mention here"))
        assertEquals("Ali", MentionTrigger.find("(@Ali")!!.query)
        assertEquals("Ali", MentionTrigger.find("_@Ali")!!.query)
    }

    @Test
    fun findSupportsEmptyFullwidthAndRepeatedAtQueries() {
        val pending = MentionTrigger.find("hi @")
        assertNotNull(pending)
        assertEquals("", pending!!.query)
        assertEquals("hi @Alice\u2005", pending.replace("@Alice\u2005"))

        val fullwidth = MentionTrigger.find("你好＠小明")
        assertNotNull(fullwidth)
        assertEquals(2, fullwidth!!.atIndex)
        assertEquals("小明", fullwidth.query)

        val repeated = MentionTrigger.find("@Al@Bo")
        assertNotNull(repeated)
        assertEquals(3, repeated!!.atIndex)
        assertEquals("Bo", repeated.query)
        assertEquals("@Al@Bob\u2005", repeated.replace("@Bob\u2005"))

        assertNull(MentionTrigger.find("hello", cursor = 0))
        assertNull(MentionTrigger.find("@Ali", cursor = -2))
        assertEquals("Ali", MentionTrigger.find("@Ali", cursor = 99)!!.query)
        assertEquals(4, MentionTrigger.find("@Ali", cursor = 99)!!.cursor)
    }

    @Test
    fun matchesFoldsCaseAccentsAndSearchesAllMemberLabels() {
        val member = MentionMember(
            id = "wxid_elodie",
            displayName = "Élodie Durand",
            nickname = "小伊",
            aliases = listOf("老伊", "Elodie"),
        )
        assertTrue(MentionTrigger.matches(member, "elodie"))
        assertTrue(MentionTrigger.matches(member, "DURAND"))
        assertTrue(MentionTrigger.matches(member, "小伊"))
        assertTrue(MentionTrigger.matches(member, "老伊"))
        assertTrue(MentionTrigger.matches(member, "@老伊"))
        assertTrue(MentionTrigger.matches(member, "＠elodie"))
        assertTrue(MentionTrigger.matches(member, "wxid_elo"))
        assertTrue(MentionTrigger.matches(member, ""))
        assertTrue(MentionTrigger.matches(member, "   "))
        assertFalse(MentionTrigger.matches(member, "nobody"))
    }

    @Test
    fun filterKeepsAllMembersForABlankQuery() {
        val members = listOf(alice, bob)
        assertEquals(members, MentionTrigger.filter(members, " "))
        assertEquals(listOf(alice), MentionTrigger.filter(members, "ali"))
        assertEquals(listOf(bob), MentionTrigger.filter(members, "@BOB"))
        assertEquals(emptyList<MentionMember>(), MentionTrigger.filter(members, "nobody"))
    }

    @Test
    fun insertionUsesTheSafeDisplayNameAndUnicodeSeparator() {
        assertEquals("@Alice\u2005", MentionTrigger.mentionInsertion(alice))
        assertEquals(
            "@wxid_unsafe\u2005",
            MentionTrigger.mentionInsertion(MentionMember("wxid_unsafe", " A\u2005B ")),
        )
        val text = "please @Al"
        val trigger = MentionTrigger.find(text)!!
        assertEquals("please @Alice\u2005", MentionTrigger.apply(text, trigger, alice))
    }
}