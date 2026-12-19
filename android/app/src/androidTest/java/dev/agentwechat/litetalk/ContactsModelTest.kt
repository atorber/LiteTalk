package dev.agentwechat.litetalk

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.agentwechat.litetalk.contacts.ContactCategory
import dev.agentwechat.litetalk.contacts.ContactsModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Protocol-contract tests inject JSON responses; no account, network, or remote mutation is used. */
@RunWith(AndroidJUnit4::class)
class ContactsModelTest {
    private fun page(cursor: Long, more: Boolean, vararg peers: String) = JSONObject()
        .put("kind", "directory").put("directory", JSONObject().put("contacts", cursor)
            .put("rooms", 0).put("more", more).put("identities", JSONArray(peers.toList())))

    @Test fun directoryStopsAfterFourPagesAndResumesExactCursor() = runBlocking {
        val cursors = mutableListOf<Long>()
        val model = ContactsModel { command ->
            val cursor = command.getLong("contacts")
            cursors += cursor
            page(cursor + 1, cursor < 5, "peer$cursor")
        }
        model.readPages()
        assertEquals(listOf(0L, 1L, 2L, 3L), cursors)
        assertTrue(model.more)
        model.readPages()
        assertEquals(listOf(0L, 1L, 2L, 3L, 4L, 5L), cursors)
        assertEquals(6, model.rows.size)
        assertFalse(model.more)
    }

    @Test fun directoryRejectsRepeatedCursorAndRetainsAcceptedPage() = runBlocking {
        var index = 0
        val model = ContactsModel { if (index++ == 0) page(1, true, "alice") else page(1, true, "bob") }
        model.readPages()
        assertEquals(listOf("alice"), model.rows.map { it.id })
        assertTrue(model.notice!!.contains("游标重复"))
    }

    @Test fun namesRespectPairLimitAndOpenIMSingleAndRejectWrongIdentity() = runBlocking {
        val batches = mutableListOf<List<String>>()
        val model = ContactsModel { command ->
            when (command.getString("action")) {
                "directory" -> page(1, false, "alice", "bob", "corp@openim", "carol")
                else -> {
                    val peers = command.getJSONArray("peers")
                    val ids = (0 until peers.length()).map { peers.getString(it) }
                    batches += ids
                    JSONObject().put("kind", "directory_names").put("directoryNames", JSONArray(ids.map {
                        JSONObject().put("id", it).put("displayName", "Name $it")
                    }))
                }
            }
        }
        model.readPages()
        model.readNames(model.rows.map { it.id })
        assertEquals(listOf(listOf("alice", "bob"), listOf("corp@openim"), listOf("carol")), batches)
        assertEquals(ContactCategory.WECOM, model.rows.first { it.id == "corp@openim" }.category)
        val invalid = ContactsModel {
            JSONObject().put("kind", "directory_names").put("directoryNames", JSONArray().put(JSONObject().put("id", "intruder").put("displayName", "Wrong")))
        }
        invalid.readNames(listOf("alice"))
        assertTrue(invalid.notice!!.contains("账号不匹配"))
    }

    @Test fun labelsUseOnlyAuthenticatedProfileMembership() = runBlocking {
        val model = ContactsModel { command -> when (command.getString("action")) {
            "directory" -> page(1, false, "alice", "bob")
            "contact_labels" -> JSONObject("""{"kind":"contact_labels","account":"self","labels":[{"id":7,"name":"同事"}]}""")
            "contact" -> JSONObject("""{"kind":"contact","contact":{"id":"alice","displayName":"Alice","labelIds":[7]}}""")
            else -> error("Unexpected action")
        } }
        model.readPages(); model.readLabels(); model.detail("alice")
        assertEquals("同事", model.labels.single().name)
        assertEquals(listOf("alice"), model.membersOfLabel(7).map { it.id })
        assertEquals(listOf("bob"), model.missingLabelPeers())
    }

    @Test fun rosterPreservesPartialFlagAndValidatesRoom() = runBlocking {
        var wrongRoom = false
        val model = ContactsModel { JSONObject().put("kind", "roster").put("roster", JSONObject()
            .put("room", if (wrongRoom) "other@chatroom" else "room@chatroom").put("version", 4294967295L)
            .put("complete", false).put("members", JSONArray("""[{"id":"alice","displayName":"群内名","nickname":"昵称","role":"owner"}]"""))) }
        val roster = model.roster("room@chatroom")
        assertFalse(roster.complete)
        assertEquals(4294967295L, roster.version)
        assertEquals("owner", roster.members.single().role)
        wrongRoom = true
        try { model.roster("room@chatroom"); fail("Wrong room accepted") } catch (_: IllegalArgumentException) { }
    }

    @Test fun rosterRejectsDuplicateMembers() = runBlocking {
        val model = ContactsModel { JSONObject("""{"kind":"roster","roster":{"room":"room@chatroom","version":1,"complete":true,"members":[{"id":"alice","displayName":"Alice"},{"id":"alice","displayName":"Again"}]}}""") }
        try { model.roster("room@chatroom"); fail("Duplicate member accepted") } catch (_: IllegalArgumentException) { }
    }

    @Test fun openIMDoesNotRequireFabricatedCursorAndRejectsForeignRows() = runBlocking {
        var invalid = false
        val model = ContactsModel { command ->
            assertEquals("sync_openim_contacts", command.getString("action"))
            assertFalse(command.has("message_cursor"))
            JSONObject().put("kind", "openim_contacts").put("directoryNames", JSONArray().put(JSONObject()
                .put("id", if (invalid) "alice" else "corp@openim").put("displayName", "Corp")))
        }
        model.readOpenIM()
        assertEquals("corp@openim", model.rows.single().id)
        invalid = true
        model.readOpenIM()
        assertEquals("corp@openim", model.rows.single().id)
        assertTrue(model.notice!!.contains("企业微信响应账号无效"))
    }

    @Test fun cancellationPropagatesAndLoadingResets() = runBlocking {
        val model = ContactsModel { throw CancellationException("lease ended") }
        try { model.readPages(); fail("Cancellation swallowed") } catch (_: CancellationException) { }
        assertFalse(model.loading)
        assertTrue(model.rows.isEmpty())
        assertNull(model.notice)
    }

    @Test fun malformedCursorAndReadErrorsDoNotPublishRows() = runBlocking {
        val malformed = ContactsModel { page(-1, false, "alice") }
        malformed.readPages()
        assertTrue(malformed.rows.isEmpty())
        assertNotNull(malformed.notice)
        val denied = ContactsModel { JSONObject("""{"kind":"error","error":"not_approved"}""") }
        denied.readLabels()
        assertTrue(denied.labels.isEmpty())
        assertTrue(denied.notice!!.contains("未获准"))
    }
}
