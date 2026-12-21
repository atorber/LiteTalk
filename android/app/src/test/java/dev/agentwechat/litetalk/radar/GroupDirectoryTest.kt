package dev.agentwechat.litetalk.radar

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** 群聊目录：directory/directory_names 请求回执、分页加载、搜索与保存状态切换的宿主单测。 */
class GroupDirectoryTest {
    private fun keysOf(value: JSONObject): Set<String> {
        val result = HashSet<String>()
        val iterator = value.keys()
        while (iterator.hasNext()) result.add(iterator.next())
        return result
    }

    private fun strings(array: JSONArray): List<String> =
        (0 until array.length()).map { array.getString(it) }

    private fun groupJson(
        id: String,
        displayName: String? = "Group",
        saved: Boolean? = null,
        remark: String? = null,
        nickname: String? = null,
        alias: String? = null,
    ): JSONObject {
        val json = JSONObject().put("id", id)
        if (displayName != null) json.put("displayName", displayName)
        if (saved != null) json.put("savedToContacts", saved)
        if (remark != null) json.put("remark", remark)
        if (nickname != null) json.put("nickname", nickname)
        if (alias != null) json.put("alias", alias)
        return json
    }

    private fun namesReply(vararg groups: JSONObject): JSONObject = JSONObject()
        .put("kind", "directory_names")
        .put("directoryNames", JSONArray().apply { groups.forEach { put(it) } })

    private fun directoryReply(
        contacts: Long,
        rooms: Long,
        more: Boolean,
        identities: List<String>,
    ): JSONObject = JSONObject()
        .put("kind", "directory")
        .put(
            "directory",
            JSONObject()
                .put("contacts", contacts)
                .put("rooms", rooms)
                .put("more", more)
                .put("identities", JSONArray(identities)),
        )

    // ---- 请求 ----

    @Test
    fun directoryRequestsHaveTheExactWireShape() {
        val directory = GroupDirectoryRequests.directory(contacts = 3, rooms = 5)
        assertEquals(setOf("action", "contacts", "rooms"), keysOf(directory))
        assertEquals("directory", directory.getString("action"))
        assertEquals(3L, directory.getLong("contacts"))
        assertEquals(5L, directory.getLong("rooms"))

        val names = GroupDirectoryRequests.directoryNames(listOf("a@chatroom", "b@chatroom"))
        assertEquals(setOf("action", "peers"), keysOf(names))
        assertEquals("directory_names", names.getString("action"))
        assertEquals(listOf("a@chatroom", "b@chatroom"), strings(names.getJSONArray("peers")))

        val contact = GroupDirectoryRequests.contact("a@chatroom")
        assertEquals(setOf("action", "peer"), keysOf(contact))
        assertEquals("contact", contact.getString("action"))

        val saved = GroupDirectoryRequests.setSavedToContacts("a@chatroom", true)
        assertEquals(setOf("action", "room", "saved"), keysOf(saved))
        assertEquals("set_group_saved_to_contacts", saved.getString("action"))
        assertTrue(saved.getBoolean("saved"))
    }

    @Test
    fun nameBatchesAreDistinctOrderedAndAtMostTwo() {
        assertEquals(
            listOf(
                listOf("b@chatroom", "a@chatroom"),
                listOf("c@chatroom", "d@chatroom"),
                listOf("e@im.chatroom"),
            ),
            GroupDirectoryRequests.nameBatches(
                listOf("b@chatroom", "a@chatroom", "b@chatroom", "c@chatroom", "d@chatroom", "e@im.chatroom"),
            ),
        )
        assertTrue(GroupDirectoryRequests.nameBatches(emptyList()).isEmpty())
        assertEquals(2, GroupDirectoryRequests.MAX_NAMES_PER_REQUEST)
    }

    @Test
    fun groupIdsAndRoomIdsUseTheSameRulesAsIOS() {
        assertTrue(isGroupDirectoryId("abc@chatroom"))
        assertTrue(isGroupDirectoryId("abc@im.chatroom"))
        assertTrue(isGroupDirectoryId("abc@qy_g"))
        assertFalse(isGroupDirectoryId("wxid_abc"))
        assertFalse(isGroupDirectoryId("abc@chatroomx"))

        assertTrue(validGroupRoomId("abc@chatroom"))
        assertFalse(validGroupRoomId("abc@im.chatroom"))
        assertFalse(validGroupRoomId("@chatroom"))
        assertFalse(validGroupRoomId("a@b@chatroom"))
        assertFalse(validGroupRoomId("abc@chatroom\n"))
        assertFalse(validGroupRoomId(""))
        assertFalse(validGroupRoomId(null))
        assertFalse(validGroupRoomId("a".repeat(250) + "@chatroom"))

        assertTrue(validDirectoryIdentity("wxid_1"))
        assertFalse(validDirectoryIdentity(""))
        assertFalse(validDirectoryIdentity("has space"))
        assertFalse(validDirectoryIdentity("line\nbreak"))
        assertFalse(validDirectoryIdentity("x".repeat(513)))
        assertTrue(validDirectoryIdentity("x".repeat(512)))
    }

    // ---- directory 回执 ----

    @Test
    fun directoryReplyParsesPageAndU32Boundaries() {
        val page = GroupDirectoryResponses.directory(directoryReply(3, 25, true, listOf("wxid_1", "123@chatroom")))
        assertTrue(page is RadarCallResult.Ok)
        val value = (page as RadarCallResult.Ok).value
        assertEquals(3L, value.contacts)
        assertEquals(25L, value.rooms)
        assertTrue(value.more)
        assertEquals(listOf("wxid_1", "123@chatroom"), value.identities)

        assertEquals(4_294_967_295L, JSONObject().put("n", 4_294_967_295L).directoryU32("n"))
        assertEquals(0L, JSONObject().put("n", 0).directoryU32("n"))
        assertNull(JSONObject().put("n", -1).directoryU32("n"))
        assertNull(JSONObject().put("n", 4_294_967_296L).directoryU32("n"))
        assertNull(JSONObject().put("n", 1.5).directoryU32("n"))
        assertNull(JSONObject().put("n", "1").directoryU32("n"))
        assertNull(JSONObject().put("n", JSONObject.NULL).directoryU32("n"))
        assertNull(JSONObject().directoryU32("missing"))
    }

    @Test
    fun directoryReplyFailuresAreClassified() {
        val busy = JSONObject().put("kind", "error").put("error", "busy")
        assertEquals(RadarCallResult.Failure("busy"), GroupDirectoryResponses.directory(busy))
        assertEquals(
            RadarCallResult.Failure("unexpected_kind"),
            GroupDirectoryResponses.directory(JSONObject().put("kind", "contacts")),
        )
        assertEquals(
            RadarCallResult.Failure("malformed_reply"),
            GroupDirectoryResponses.directory(JSONObject().put("kind", "directory")),
        )

        val base = directoryReply(0, 0, false, emptyList()).getJSONObject("directory")
        fun without(key: String): JSONObject {
            val copy = JSONObject(base.toString())
            copy.remove(key)
            return JSONObject().put("kind", "directory").put("directory", copy)
        }
        for (key in listOf("contacts", "rooms", "more", "identities")) {
            assertEquals(RadarCallResult.Failure("malformed_reply"), GroupDirectoryResponses.directory(without(key)))
        }

        val stringMore = JSONObject(base.toString()).put("more", "false")
        assertEquals(
            RadarCallResult.Failure("malformed_reply"),
            GroupDirectoryResponses.directory(JSONObject().put("kind", "directory").put("directory", stringMore)),
        )

        val badIdentity = directoryReply(0, 0, false, listOf("bad identity"))
        assertEquals(RadarCallResult.Failure("invalid_page"), GroupDirectoryResponses.directory(badIdentity))

        val nonStringIdentity = directoryReply(0, 0, false, emptyList())
        nonStringIdentity.getJSONObject("directory").put("identities", JSONArray().put(3))
        assertEquals(RadarCallResult.Failure("malformed_reply"), GroupDirectoryResponses.directory(nonStringIdentity))
    }

    // ---- directory_names / contact ----

    @Test
    fun directoryNamesParsesProfilesAndOnlyReadsSavedForChatroom() {
        val reply = namesReply(
            groupJson("a@chatroom", "Alpha", saved = false, remark = "Alpha Room", nickname = "al", alias = "a_alias"),
            groupJson("b@im.chatroom", "Beta", saved = true),
        )
        val expected = listOf("a@chatroom", "b@im.chatroom")
        val parsed = GroupDirectoryResponses.directoryNames(reply, expected)
        assertTrue(parsed is RadarCallResult.Ok)
        val groups = (parsed as RadarCallResult.Ok).value
        assertEquals(2, groups.size)

        val alpha = groups[0]
        assertEquals("Alpha Room", alpha.title)
        assertEquals("Alpha", alpha.displayName)
        assertEquals("al", alpha.nickname)
        assertEquals("a_alias", alpha.alias)
        assertEquals(false, alpha.savedToContacts)
        assertNull(groups[1].savedToContacts)
    }

    @Test
    fun directoryNamesRejectsBadBatchesAndUnexpectedRows() {
        val reply = namesReply(groupJson("a@chatroom", "Alpha"))
        assertEquals(
            RadarCallResult.Failure("invalid_request"),
            GroupDirectoryResponses.directoryNames(reply, emptyList()),
        )
        assertEquals(
            RadarCallResult.Failure("invalid_request"),
            GroupDirectoryResponses.directoryNames(reply, listOf("a@chatroom", "b@chatroom", "c@chatroom")),
        )
        assertEquals(
            RadarCallResult.Failure("invalid_request"),
            GroupDirectoryResponses.directoryNames(reply, listOf("a@chatroom", "a@chatroom")),
        )
        assertEquals(
            RadarCallResult.Failure("unexpected_kind"),
            GroupDirectoryResponses.directoryNames(JSONObject().put("kind", "directory"), listOf("a@chatroom")),
        )
        assertEquals(
            RadarCallResult.Failure("malformed_reply"),
            GroupDirectoryResponses.directoryNames(
                namesReply(groupJson("other@chatroom", "Other")),
                listOf("a@chatroom"),
            ),
        )
        assertEquals(
            RadarCallResult.Failure("malformed_reply"),
            GroupDirectoryResponses.directoryNames(
                namesReply(groupJson("a@chatroom", "A"), groupJson("a@chatroom", "A2")),
                listOf("a@chatroom", "b@chatroom"),
            ),
        )
        assertEquals(
            RadarCallResult.Failure("malformed_reply"),
            GroupDirectoryResponses.directoryNames(namesReply(groupJson("a@chatroom", null)), listOf("a@chatroom")),
        )
        val shorter = GroupDirectoryResponses.directoryNames(
            namesReply(groupJson("a@chatroom", "Alpha")),
            listOf("a@chatroom", "b@chatroom"),
        )
        assertTrue(shorter is RadarCallResult.Ok)
        assertEquals(listOf("a@chatroom"), (shorter as RadarCallResult.Ok).value.map { it.id })
    }

    @Test
    fun contactReplyMustMatchTheRequestedId() {
        val reply = JSONObject().put("kind", "contact").put("contact", groupJson("a@chatroom", "Alpha", saved = true))
        val parsed = GroupDirectoryResponses.contact(reply, "a@chatroom")
        assertTrue(parsed is RadarCallResult.Ok)
        assertEquals("Alpha", (parsed as RadarCallResult.Ok).value.displayName)
        assertEquals(true, parsed.value.savedToContacts)
        assertEquals(RadarCallResult.Failure("malformed_reply"), GroupDirectoryResponses.contact(reply, "b@chatroom"))
        assertEquals(
            RadarCallResult.Failure("unexpected_kind"),
            GroupDirectoryResponses.contact(JSONObject().put("kind", "directory"), "a@chatroom"),
        )
    }

    // ---- 保存状态回执 ----

    @Test
    fun savedToContactsRequiresAcceptedTrueAndSavesTheReturnedFlag() {
        fun reply(accepted: Boolean, saved: Boolean) = JSONObject()
            .put("kind", "group_saved_set")
            .put("accepted", accepted)
            .put("saved", saved)

        assertEquals(RadarCallResult.Ok(false), GroupDirectoryResponses.savedToContacts(reply(true, false)))
        assertEquals(RadarCallResult.Ok(true), GroupDirectoryResponses.savedToContacts(reply(true, true)))
        assertEquals(RadarCallResult.Failure("not_accepted"), GroupDirectoryResponses.savedToContacts(reply(false, false)))
        assertEquals(
            RadarCallResult.Failure("busy"),
            GroupDirectoryResponses.savedToContacts(JSONObject().put("kind", "error").put("error", "busy")),
        )
        assertEquals(
            RadarCallResult.Failure("unexpected_kind"),
            GroupDirectoryResponses.savedToContacts(JSONObject().put("kind", "group_saved")),
        )
        assertEquals(
            RadarCallResult.Failure("malformed_reply"),
            GroupDirectoryResponses.savedToContacts(JSONObject().put("kind", "group_saved_set").put("accepted", true)),
        )
        assertEquals(
            RadarCallResult.Failure("malformed_reply"),
            GroupDirectoryResponses.savedToContacts(JSONObject().put("kind", "group_saved_set").put("saved", true)),
        )
    }

    // ---- 搜索 ----

    @Test
    fun searchMatchesAllTermsAcrossAliasesPinyinAndRemark() {
        val group = DirectoryGroup(
            id = "123@chatroom",
            displayName = "Team Alpha",
            remark = "My APAC Team",
            nickname = "teamnick",
            alias = "teamalias",
            nicknamePinyin = "tuandui",
            remarkPinyin = "wode tuandui",
        )
        assertEquals("My APAC Team", group.title)
        assertTrue(group.matches(""))
        assertTrue(group.matches("   "))
        assertTrue(group.matches("apac"))
        assertTrue(group.matches("ALPHA"))
        assertTrue(group.matches("tuandui"))
        assertTrue(group.matches("my team"))
        assertTrue(group.matches("teamnick"))
        assertTrue(group.matches("teamalias"))
        assertFalse(group.matches("team missing"))
        assertFalse(group.matches("nonexistent"))
        assertEquals("Team Alpha", DirectoryGroup(id = "123@chatroom", displayName = "Team Alpha", remark = " ").title)
    }

    // ---- 状态 ----

    private val alpha = DirectoryGroup("a@chatroom", "Alpha Team", savedToContacts = false)
    private val beta = DirectoryGroup("b@chatroom", "Beta Team", savedToContacts = true)
    private val gamma = DirectoryGroup("c@chatroom", "Gamma", savedToContacts = null)

    @Test
    fun loadingAndSearchTransitionsKeepVisibleCountsCorrect() {
        val started = GroupDirectoryState().loadingStarted()
        assertTrue(started.loading)
        assertFalse(started.loaded)
        assertNull(started.errorMessage)

        val loaded = started.loaded(listOf(alpha, beta, gamma))
        assertFalse(loaded.loading)
        assertTrue(loaded.loaded)
        assertNull(loaded.errorMessage)
        assertEquals(3, loaded.visibleGroups.size)
        assertEquals(1, loaded.unsavedCount)
        assertNotNull(loaded.summary)
        assertTrue(loaded.summary!!.contains("3") && loaded.summary!!.contains("1"))

        val filtered = loaded.queryChanged("team")
        assertEquals(listOf(alpha, beta), filtered.visibleGroups)
        assertEquals(1, filtered.unsavedCount)
        assertEquals(groupDirectorySummary(listOf(alpha, beta)), filtered.summary)
        assertTrue(filtered.summary!!.contains("2"))
        val noMatch = loaded.queryChanged("not-in-any-group")
        assertTrue(noMatch.visibleGroups.isEmpty())
        assertNull(noMatch.summary)

        val failed = loaded.loadingStarted().loadFailed("失败")
        assertFalse(failed.loading)
        assertTrue(failed.loaded)
        assertEquals("失败", failed.errorMessage)
        assertEquals(listOf(alpha, beta, gamma), failed.groups)
    }

    @Test
    fun summaryIsShownOnlyWhenVisibleRowsContainAnUnsavedChat() {
        assertNull(groupDirectorySummary(listOf(beta, gamma)))
        assertNull(groupDirectorySummary(emptyList()))
        val text = groupDirectorySummary(listOf(alpha, gamma))
        assertNotNull(text)
        assertTrue(text!!.contains("2") && text.contains("1"))
    }

    @Test
    fun togglingSavedStateMutatesOnlyTheTargetAndClearsPending() {
        val loaded = GroupDirectoryState().loaded(listOf(alpha, beta, gamma))
        val started = loaded.toggleStarted("a@chatroom")
        assertEquals(setOf("a@chatroom"), started.toggling)
        assertEquals(started, started.toggleStarted("a@chatroom"))

        val done = started.toggleSucceeded("a@chatroom", true)
        assertTrue(done.toggling.isEmpty())
        assertEquals(true, done.groups.first { it.id == "a@chatroom" }.savedToContacts)
        assertEquals(beta, done.groups.first { it.id == "b@chatroom" })

        val failed = started.toggleFailed("a@chatroom", "不好使")
        assertTrue(failed.toggling.isEmpty())
        assertEquals("不好使", failed.dialogMessage)
        assertEquals(started.groups, failed.groups)
        assertNull(failed.dismissDialog().dialogMessage)
    }

    @Test
    fun onlySavedChatroomRowsAreTogglable() {
        assertTrue(canToggleGroupSaved(alpha))
        assertTrue(canToggleGroupSaved(beta))
        assertFalse(canToggleGroupSaved(gamma))
        assertFalse(canToggleGroupSaved(DirectoryGroup("x@im.chatroom", "X", savedToContacts = true)))
    }

    // ---- 加载器 ----

    @Test
    fun loaderFollowsAllDirectoryPagesThenNamesGroupsInBatches() = runBlocking {
        val requests = mutableListOf<JSONObject>()
        val call: suspend (JSONObject) -> JSONObject = { request ->
            requests.add(JSONObject(request.toString()))
            when (request.getString("action")) {
                "directory" -> when (request.getLong("contacts") to request.getLong("rooms")) {
                    0L to 0L -> directoryReply(3, 5, true, listOf("wxid_1", "a@chatroom", "b@im.chatroom"))
                    3L to 5L -> directoryReply(3, 5, false, listOf("c@chatroom", "wxid_2", "a@chatroom"))
                    else -> error("unexpected directory cursor")
                }
                "directory_names" -> {
                    val peers = strings(request.getJSONArray("peers"))
                    assertEquals(peers.size, peers.distinct().size)
                    assertTrue(peers.size in 1..2)
                    when (peers) {
                        listOf("a@chatroom", "b@im.chatroom") ->
                            namesReply(groupJson("a@chatroom", "Alpha", saved = false))
                        listOf("c@chatroom") ->
                            namesReply(groupJson("c@chatroom", "Gamma", saved = true))
                        else -> error("unexpected peers: " + peers)
                    }
                }
                else -> error("unexpected action")
            }
        }

        val result = GroupDirectoryLoader(call).load()
        assertTrue(result is RadarCallResult.Ok)
        val groups = (result as RadarCallResult.Ok).value
        assertEquals(listOf("a@chatroom", "b@im.chatroom", "c@chatroom"), groups.map { it.id })
        assertEquals("Alpha", groups[0].displayName)
        assertEquals(false, groups[0].savedToContacts)
        assertEquals("b@im.chatroom", groups[1].displayName)
        assertEquals("b@im.chatroom", groups[1].title)
        assertNull(groups[1].savedToContacts)
        assertEquals("Gamma", groups[2].displayName)
        assertEquals(true, groups[2].savedToContacts)

        assertEquals(4, requests.size)
        assertEquals(listOf("directory", "directory", "directory_names", "directory_names"), requests.map { it.getString("action") })
        assertEquals(0L, requests[0].getLong("contacts"))
        assertEquals(3L, requests[1].getLong("contacts"))
        assertEquals(5L, requests[1].getLong("rooms"))
        assertEquals(listOf("a@chatroom", "b@im.chatroom"), strings(requests[2].getJSONArray("peers")))
        assertEquals(listOf("c@chatroom"), strings(requests[3].getJSONArray("peers")))
    }

    @Test
    fun loaderSkipsNameLookupWhenThereAreNoGroupIdentities() = runBlocking {
        val actions = mutableListOf<String>()
        val call: suspend (JSONObject) -> JSONObject = { request ->
            actions.add(request.getString("action"))
            directoryReply(1, 0, false, listOf("wxid_1", "wxid_2"))
        }
        val result = GroupDirectoryLoader(call).load()
        assertEquals(RadarCallResult.Ok(emptyList<DirectoryGroup>()), result)
        assertEquals(listOf("directory"), actions)
    }

    @Test
    fun loaderRejectsRepeatedDirectoryCursorAndPropagatesErrors() = runBlocking {
        var calls = 0
        val cursorLoop: suspend (JSONObject) -> JSONObject = { request ->
            calls++
            assertEquals("directory", request.getString("action"))
            directoryReply(1, 1, true, listOf("a@chatroom"))
        }
        assertEquals(RadarCallResult.Failure("invalid_page"), GroupDirectoryLoader(cursorLoop).load())
        assertEquals(2, calls)

        val busy: suspend (JSONObject) -> JSONObject = { JSONObject().put("kind", "error").put("error", "busy") }
        assertEquals(RadarCallResult.Failure("busy"), GroupDirectoryLoader(busy).load())

        val down: suspend (JSONObject) -> JSONObject = { throw IllegalStateException("offline") }
        assertEquals(RadarCallResult.Failure("transport_unavailable"), GroupDirectoryLoader(down).load())

        val unexpectedNames: suspend (JSONObject) -> JSONObject = { request ->
            when (request.getString("action")) {
                "directory" -> directoryReply(0, 1, false, listOf("a@chatroom"))
                else -> namesReply(groupJson("other@chatroom", "Other"))
            }
        }
        assertEquals(RadarCallResult.Failure("malformed_reply"), GroupDirectoryLoader(unexpectedNames).load())
    }

    @Test
    fun loaderRethrowsCancellation() = runBlocking {
        val cancel: suspend (JSONObject) -> JSONObject = { throw CancellationException("cancelled") }
        try {
            GroupDirectoryLoader(cancel).load()
            fail("expected cancellation")
        } catch (expected: CancellationException) {
            assertEquals("cancelled", expected.message)
        }
    }

    @Test
    fun loaderPropagatesNameLookupTransportFailure() = runBlocking {
        var calls = 0
        val call: suspend (JSONObject) -> JSONObject = { request ->
            calls++
            if (request.getString("action") == "directory") {
                directoryReply(0, 1, false, listOf("a@chatroom"))
            } else {
                throw IllegalStateException("offline")
            }
        }
        assertEquals(RadarCallResult.Failure("transport_unavailable"), GroupDirectoryLoader(call).load())
        assertEquals(2, calls)
    }
}
