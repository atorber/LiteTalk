package dev.agentwechat.litetalk.mentions

import dev.agentwechat.litetalk.i18n.AppLocale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class MentionRosterLoaderTest {
    private val room = "1001@chatroom"
    private val me = "wxid_me"

    @Before
    fun resetLocale() {
        AppLocale.reset()
    }

    private fun validResponse(): JSONObject = JSONObject()
        .put("kind", "roster")
        .put(
            "roster",
            JSONObject()
                .put("room", room)
                .put("version", 7L)
                .put("complete", true)
                .put(
                    "members",
                    JSONArray()
                        .put(JSONObject().put("id", "wxid_owner").put("displayName", "群主").put("role", "owner"))
                        .put(
                            JSONObject()
                                .put("id", "wxid_bob")
                                .put("displayName", "Bob")
                                .put("role", JSONObject.NULL)
                                .put("nickname", "Bobby")
                                .put("displaysNickname", true)
                                .put("nameNotReported", false),
                        ),
                ),
        )

    private fun parseError(response: JSONObject, expectedRoom: String = room): String? {
        val failure = runCatching { MentionRosterLoader.parse(response, expectedRoom) }.exceptionOrNull()
        assertNotNull(failure)
        return failure?.message
    }

    private fun rosterOf(response: JSONObject): JSONObject = response.getJSONObject("roster")

    @Test
    fun requestHasExactlyTheTwoRustRosterFields() {
        val request = MentionRosterLoader.request(room)
        assertEquals(setOf("action", "room"), request.keys().asSequence().toSet())
        assertEquals("roster", request.getString("action"))
        assertEquals(room, request.getString("room"))
        assertFalse(request.has("account"))
        assertFalse(request.has("generation"))
    }

    @Test
    fun parseReadsRoomVersionCompleteMembersAndOptionalFields() {
        val parsed = MentionRosterLoader.parse(validResponse(), room)
        assertEquals(room, parsed.room)
        assertEquals(7L, parsed.version)
        assertTrue(parsed.complete)
        assertEquals(2, parsed.members.size)

        val owner = parsed.member("wxid_owner")!!
        assertEquals("群主", owner.displayName)
        assertEquals("owner", owner.role)
        assertTrue(owner.isOwnerOrAdmin)
        assertFalse(owner.displaysNickname)
        assertFalse(owner.nameNotReported)
        assertNull(owner.nickname)

        val bob = parsed.member("wxid_bob")!!
        assertNull(bob.role)
        assertFalse(bob.isOwnerOrAdmin)
        assertEquals("Bobby", bob.nickname)
        assertTrue(bob.displaysNickname)
        assertFalse(bob.nameNotReported)
        assertTrue(bob.aliases.isEmpty())
        assertNull(parsed.member("missing"))

        val maxVersion = validResponse().also { rosterOf(it).put("version", 4_294_967_295L) }
        assertEquals(4_294_967_295L, MentionRosterLoader.parse(maxVersion, room).version)
        val zeroVersion = validResponse().also { rosterOf(it).put("version", 0) }
        assertEquals(0L, MentionRosterLoader.parse(zeroVersion, room).version)
        val incomplete = validResponse().also { rosterOf(it).put("complete", false) }
        assertFalse(MentionRosterLoader.parse(incomplete, room).complete)
    }

    @Test
    fun loadMentionCandidatesSendsOnlyActionAndRoomAndParsesTheReply() = runBlocking {
        var captured: JSONObject? = null
        var calls = 0
        val result = loadMentionCandidates(me, room) { request ->
            captured = request
            calls += 1
            validResponse()
        }
        assertTrue(result.isSuccess)
        assertEquals(1, calls)
        val request = captured!!
        assertEquals(setOf("action", "room"), request.keys().asSequence().toSet())
        assertEquals("roster", request.getString("action"))
        assertEquals(room, request.getString("room"))
        assertFalse(request.has("account"))
        assertEquals(2, result.getOrThrow().members.size)
    }

    @Test
    fun nonGroupRoomIsRejectedBeforeCallingTheHost() = runBlocking {
        var called = false
        val result = loadMentionCandidates(me, "wxid_bob") {
            called = true
            validResponse()
        }
        assertTrue(result.isFailure)
        assertFalse(called)
        assertEquals("此群类型暂不支持群成员读取", result.exceptionOrNull()?.message)
        assertEquals("此群类型暂不支持群成员读取", parseError(validResponse(), "wxid_bob"))
        assertEquals("此群类型暂不支持群成员读取", parseError(validResponse(), ""))
    }

    @Test
    fun loaderWrapsHostAndParseFailuresButRethrowsCancellation() = runBlocking {
        val boom = IllegalStateException("boom")
        val failed = loadMentionCandidates(me, room) { throw boom }
        assertTrue(failed.isFailure)
        assertSame(boom, failed.exceptionOrNull())

        val malformed = loadMentionCandidates(me, room) { JSONObject().put("kind", "other") }
        assertTrue(malformed.isFailure)
        assertEquals("通讯录响应类型异常：other", malformed.exceptionOrNull()?.message)

        var caught = false
        try {
            loadMentionCandidates(me, room) { throw CancellationException("cancelled") }
        } catch (cancelled: CancellationException) {
            caught = true
            assertEquals("cancelled", cancelled.message)
        }
        assertTrue(caught)
    }

    @Test
    fun parseRejectsWrongKindsMissingRosterAndOtherRoom() {
        assertEquals("通讯录响应类型异常：directory", parseError(validResponse().put("kind", "directory")))
        assertEquals("群成员完整性字段无效", parseError(validResponse().also { it.remove("roster") }))
        assertEquals(
            "群成员返回了其他群聊",
            parseError(validResponse().also { rosterOf(it).put("room", "1002@chatroom") }),
        )
    }

    @Test
    fun parseRejectsInvalidCursorAndCompletenessTypes() {
        for (bad in listOf<Any>("1", 1.5, -1L, 4_294_967_296L)) {
            val response = validResponse().also { rosterOf(it).put("version", bad) }
            assertEquals("目录游标无效", parseError(response))
        }
        assertEquals("目录游标无效", parseError(validResponse().also { rosterOf(it).remove("version") }))

        assertEquals(
            "群成员完整性字段无效",
            parseError(validResponse().also { rosterOf(it).put("complete", "yes") }),
        )
        assertEquals(
            "群成员完整性字段无效",
            parseError(validResponse().also { rosterOf(it).remove("complete") }),
        )
        assertEquals(
            "群成员完整性字段无效",
            parseError(validResponse().also { rosterOf(it).remove("members") }),
        )
        assertEquals(
            "群成员完整性字段无效",
            parseError(validResponse().also { rosterOf(it).put("members", JSONObject()) }),
        )
        assertEquals(
            "群成员完整性字段无效",
            parseError(validResponse().also { rosterOf(it).put("members", JSONArray().put("not-an-object")) }),
        )
    }

    @Test
    fun parseRejectsInvalidMemberIdsAndDisplayNames() {
        var response = validResponse()
        rosterOf(response).getJSONArray("members").getJSONObject(0).put("id", "bad id")
        assertEquals("联系人账号标识无效", parseError(response))

        response = validResponse()
        rosterOf(response).getJSONArray("members").getJSONObject(0).remove("id")
        assertEquals("联系人账号标识无效", parseError(response))

        response = validResponse()
        rosterOf(response).getJSONArray("members").getJSONObject(0).put("displayName", "")
        assertEquals("联系人显示名称无效", parseError(response))

        response = validResponse()
        rosterOf(response).getJSONArray("members").getJSONObject(0).put("displayName", "a".repeat(513))
        assertEquals("联系人显示名称无效", parseError(response))

        response = validResponse()
        rosterOf(response).getJSONArray("members").getJSONObject(0).remove("displayName")
        assertEquals("联系人显示名称无效", parseError(response))
    }

    @Test
    fun parseRejectsInvalidRolesDuplicatesAndMalformedNicknames() {
        val invalidRole = validResponse().also {
            rosterOf(it).getJSONArray("members").getJSONObject(0).put("role", "member")
        }
        assertEquals("群成员重复或角色无效", parseError(invalidRole))

        val duplicate = validResponse()
        val members = rosterOf(duplicate).getJSONArray("members")
        members.put(members.getJSONObject(0))
        assertEquals("群成员重复或角色无效", parseError(duplicate))

        val badNickname = validResponse().also {
            rosterOf(it).getJSONArray("members").getJSONObject(1).put("nickname", 42)
        }
        assertEquals("群成员完整性字段无效", parseError(badNickname))
    }

    @Test
    fun parseCapsRosterSizeAt10000Members() {
        val many = JSONArray()
        for (i in 0 until 10_001) {
            many.put(JSONObject().put("id", "wxid_$i").put("displayName", "M$i"))
        }
        val response = validResponse().also { rosterOf(it).put("members", many) }
        assertEquals("群成员超过 10000 人读取上限", parseError(response))
    }
}