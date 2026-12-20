package dev.agentwechat.litetalk.contacts

import dev.agentwechat.litetalk.chat.ContactCardChoice
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Group management request shapes, reply parsing, and local guards mirroring group_management.rs. */
class GroupManagementRequestsTest {
    private val room = "10001@chatroom"
    private val version = "0123456789abcdef".repeat(4)
    private val account = "wxid_me"

    private fun member(id: String, name: String = id, role: String? = null): JSONObject =
        JSONObject().put("id", id).put("displayName", name).apply { if (role != null) put("role", role) }

    private fun jsonMembers(): JSONArray = JSONArray()
        .put(member("wxid_owner", "群主", "owner"))
        .put(member("wxid_admin", "管理员", "admin"))
        .put(member("wxid_member", "成员"))

    private fun snapshotJson(): JSONObject = JSONObject()
        .put("room", room)
        .put("version", version)
        .put("title", "项目群")
        .put("remark", JSONObject.NULL)
        .put("savedToContacts", JSONObject.NULL)
        .put("myName", JSONObject.NULL)
        .put("announcement", JSONObject.NULL)
        .put("announcementDetail", JSONObject.NULL)
        .put("canRemove", true)
        .put("roster", JSONObject().put("room", room).put("complete", true).put("members", jsonMembers()))

    private fun snapshotWithMembers(members: List<GroupMemberView>, canRemove: Boolean = true) = GroupSnapshot(
        room = room,
        version = version,
        title = "项目群",
        remark = null,
        savedToContacts = null,
        myName = null,
        announcement = null,
        announcementDetail = null,
        rosterComplete = true,
        canRemove = canRemove,
        members = members,
    )

    @Test
    fun openCarriesRoomAndDepartureFlagWithoutHostBindings() {
        val plain = GroupRequests.open(room)
        assertEquals(setOf("action", "room", "check_departure"), plain.keys().asSequence().toSet())
        assertEquals("open_group_management", plain.getString("action"))
        assertEquals(room, plain.getString("room"))
        assertFalse(plain.getBoolean("check_departure"))
        assertFalse(plain.has("generation"))
        assertFalse(plain.has("account"))
        assertTrue(GroupRequests.open(room, checkDeparture = true).getBoolean("check_departure"))
    }

    @Test
    fun editIntentKeepsAccountInsideAndUsesSnakeCaseVersionField() {
        val req = GroupRequests.edit(account, "op-1", version, GroupRequests.changeRename(room, "新群名"))
        assertEquals(setOf("action", "intent"), req.keys().asSequence().toSet())
        assertEquals("edit_group", req.getString("action"))
        assertFalse(req.has("account"))
        assertFalse(req.has("generation"))
        val intent = req.getJSONObject("intent")
        assertEquals(setOf("account", "operation", "expected_version", "change"), intent.keys().asSequence().toSet())
        assertEquals(account, intent.getString("account"))
        assertEquals("op-1", intent.getString("operation"))
        assertEquals(version, intent.getString("expected_version"))
        assertFalse(intent.has("expectedVersion"))
    }

    @Test
    fun groupChangesUseWireCamelCaseFieldNames() {
        val rename = GroupRequests.changeRename(room, "新群名")
        assertEquals(setOf("action", "groupId", "name"), rename.keys().asSequence().toSet())
        assertEquals("rename", rename.getString("action"))
        assertEquals(room, rename.getString("groupId"))
        assertEquals("新群名", rename.getString("name"))
        val myName = GroupRequests.changeMyName(room, "我在群里")
        assertEquals("my_name", myName.getString("action"))
        assertEquals("我在群里", myName.getString("displayName"))
        assertFalse(myName.has("display_name"))
        val announcement = GroupRequests.changeSetAnnouncement(room, "公告")
        assertEquals(setOf("action", "groupId", "text"), announcement.keys().asSequence().toSet())
        val clear = GroupRequests.changeClearAnnouncement(room)
        assertEquals(setOf("action", "groupId"), clear.keys().asSequence().toSet())
        val add = GroupRequests.changeAddMembers(room, listOf("a", "b"))
        assertEquals(listOf("a", "b"), add.getJSONArray("members").let { a -> (0 until a.length()).map { a.getString(it) } })
        assertEquals("add_members", add.getString("action"))
        assertEquals("remove_members", GroupRequests.changeRemoveMembers(room, listOf("c")).getString("action"))
        assertEquals("leave", GroupRequests.changeLeave(room).getString("action"))
    }

    @Test
    fun readAndSimpleWritesUseGenerationBoundActionNames() {
        val qr = GroupRequests.qrCode(room)
        assertEquals("group_qrcode", qr.getString("action"))
        assertEquals(setOf("action", "room"), qr.keys().asSequence().toSet())
        val remark = GroupRequests.setRemark(room, "老同学")
        assertEquals("set_group_remark", remark.getString("action"))
        assertEquals(setOf("action", "room", "remark"), remark.keys().asSequence().toSet())
        val saved = GroupRequests.setSavedToContacts(room, true)
        assertEquals("set_group_saved_to_contacts", saved.getString("action"))
        assertEquals(setOf("action", "room", "saved"), saved.keys().asSequence().toSet())
        assertTrue(saved.getBoolean("saved"))
        for (request in listOf(qr, remark, saved)) {
            assertFalse(request.has("generation"))
            assertFalse(request.has("account"))
        }
    }

    @Test
    fun snapshotParsesRosterRolesAndKeepsUnknownFieldsNull() {
        val parsed = GroupRequests.parseSnapshot(snapshotJson())
        assertNotNull(parsed)
        parsed!!
        assertEquals("项目群", parsed.title)
        assertEquals(version, parsed.version)
        assertNull(parsed.remark)
        assertNull(parsed.savedToContacts)
        assertNull(parsed.myName)
        assertNull(parsed.announcement)
        assertNull(parsed.announcementDetail)
        assertTrue(parsed.rosterComplete)
        assertTrue(parsed.canRemove)
        assertEquals(3, parsed.members.size)
        assertTrue(parsed.members[0].isOwner)
        assertTrue(parsed.members[1].isAdmin)
        assertNull(parsed.members[2].role)
        assertEquals("群主", parsed.member("wxid_owner")!!.displayName)
    }

    @Test
    fun explicitlyClearedFieldsAreNotEmptyOrUnknown() {
        val raw = snapshotJson()
            .put("title", "")
            .put("remark", "")
            .put("savedToContacts", false)
            .put("myName", "")
            .put("announcement", "")
        val parsed = GroupRequests.parseSnapshot(raw)!!
        assertEquals("", parsed.title)
        assertEquals(room, parsed.displayTitle)
        assertEquals("", parsed.myName)
        assertEquals("", parsed.announcement)
        assertEquals(false, parsed.savedToContacts)
    }

    @Test
    fun snapshotRejectsMissingRoomOrVersion() {
        assertNull(GroupRequests.parseSnapshot(JSONObject().put("version", version)))
        assertNull(GroupRequests.parseSnapshot(JSONObject().put("room", room)))
        assertNull(GroupRequests.parseSnapshot(JSONObject().put("room", " " ).put("version", version)))
    }

    @Test
    fun openRepliesParseSnapshotAndDepartureVariants() {
        val joined = GroupRequests.parseOpen(
            JSONObject().put("kind", "groupManagement").put("groupManagement", JSONObject().put("snapshot", snapshotJson())),
        )
        assertNotNull(joined?.snapshot)
        assertNull(joined?.departedRoom)
        val departed = GroupRequests.parseOpen(
            JSONObject().put("kind", "groupManagement").put("groupManagement", JSONObject().put("departedRoom", room)),
        )
        assertNull(departed?.snapshot)
        assertEquals(room, departed?.departedRoom)
        assertNull(GroupRequests.parseOpen(JSONObject().put("kind", "error").put("error", "invalid_page")))
    }

    @Test
    fun editRepliesParseObservedSnapshotAndDeparture() {
        val staleBody = JSONObject()
            .put("operation", "op-1")
            .put("status", "stale")
            .put("approvalRequired", false)
            .put("observed", snapshotJson())
        val stale = GroupRequests.parseEdit(JSONObject().put("kind", "group_edit").put("groupEdit", staleBody))
        assertNotNull(stale)
        assertEquals("op-1", stale!!.operation)
        assertEquals("stale", stale.status)
        assertTrue(stale.stale)
        assertFalse(stale.confirmed)
        assertNotNull(stale.observed)
        assertNull(stale.departedRoom)
        val leftBody = JSONObject()
            .put("operation", "op-2")
            .put("status", "confirmed")
            .put("approvalRequired", false)
            .put("departedRoom", room)
        val left = GroupRequests.parseEdit(JSONObject().put("kind", "group_edit").put("groupEdit", leftBody))!!
        assertTrue(left.confirmed)
        assertNull(left.observed)
        assertEquals(room, left.departedRoom)
        val approval = GroupRequests.parseEdit(
            JSONObject().put("kind", "group_edit").put("groupEdit", JSONObject().put("status", "needs_review").put("approvalRequired", true)),
        )!!
        assertTrue(approval.approvalRequired)
        assertNull(approval.observed)
    }

    @Test
    fun qrCodeParsesDataAndTreatsJsonNullOptionalWordsAsAbsent() {
        val reply = JSONObject().put("kind", "groupQRCode").put(
            "groupQRCode",
            JSONObject()
                .put("room", room)
                .put("imageBase64", "aGVsbG8=")
                .put("footerWording", JSONObject.NULL)
                .put("revokeWording", JSONObject.NULL)
                .put("revokeId", JSONObject.NULL),
        )
        val qr = GroupRequests.parseQrCode(reply)
        assertNotNull(qr)
        assertEquals("aGVsbG8=", qr!!.imageBase64)
        assertNull(qr.footerWording)
        assertNull(qr.revokeWording)
        assertNull(qr.revokeId)
        val withWords = JSONObject().put("kind", "groupQRCode").put(
            "groupQRCode",
            JSONObject().put("room", room).put("imageBase64", "aA==").put("footerWording", "7天内有效"),
        )
        assertEquals("7天内有效", GroupRequests.parseQrCode(withWords)!!.footerWording)
        val blank = JSONObject().put("kind", "groupQRCode").put("groupQRCode", JSONObject().put("room", room).put("imageBase64", " "))
        assertNull(GroupRequests.parseQrCode(blank))
        assertNull(GroupRequests.parseQrCode(JSONObject().put("kind", "error").put("error", "terminal")))
    }

    @Test
    fun displayAndRemarkValidatorsMatchRustLimits() {
        assertEquals("名称不能为空", GroupRequests.displayProblem(""))
        assertNull(GroupRequests.displayProblem("", allowEmpty = true))
        assertNotNull(GroupRequests.displayProblem(" 群 "))
        assertNotNull(GroupRequests.displayProblem("a".repeat(513)))
        assertNotNull(GroupRequests.displayProblem("群\u0001"))
        assertNotNull(GroupRequests.displayProblem("群\u202e"))
        assertNull(GroupRequests.displayProblem("新群名"))
        assertNull(GroupRequests.remarkProblem("a".repeat(256)))
        assertNotNull(GroupRequests.remarkProblem("a".repeat(257)))
        assertNotNull(GroupRequests.remarkProblem(" 群备注"))
        assertNotNull(GroupRequests.remarkProblem("a\tb"))
        assertNull(GroupRequests.remarkProblem(""))
    }

    @Test
    fun announcementValidatesLengthsTrimBidiAndAllowedNewline() {
        assertNull(GroupRequests.announcementProblem("公告\n第二行"))
        assertNull(GroupRequests.announcementProblem("公".repeat(2000)))
        assertNotNull(GroupRequests.announcementProblem(" 公告"))
        assertNotNull(GroupRequests.announcementProblem("公告 "))
        assertNotNull(GroupRequests.announcementProblem("公".repeat(2001)))
        assertNotNull(GroupRequests.announcementProblem("公告\t附言"))
        assertNotNull(GroupRequests.announcementProblem("公告\u202e"))
        assertNotNull(GroupRequests.announcementProblem(""))
    }

    @Test
    fun memberListValidationMirrorsWireConstraints() {
        assertNotNull(GroupRequests.membersProblem(emptyList(), account))
        assertNotNull(GroupRequests.membersProblem((1..41).map { "wxid_$it" }, account))
        assertNotNull(GroupRequests.membersProblem(listOf(account), account))
        assertNotNull(GroupRequests.membersProblem(listOf("a@chatroom"), account))
        assertNotNull(GroupRequests.membersProblem(listOf("a", "A"), account))
        assertNotNull(GroupRequests.membersProblem(listOf(" "), account))
        assertNull(GroupRequests.membersProblem((1..40).map { "wxid_$it" }, account))
        assertNull(GroupRequests.membersProblem(listOf("a", "b"), account))
    }

    @Test
    fun removableMembersRespectRoleAndCoarseCanRemoveFlag() {
        val members = listOf(
            GroupMemberView("owner", "群主", "owner"),
            GroupMemberView("admin", "管理员", "admin"),
            GroupMemberView("peer", "成员"),
            GroupMemberView("me", "我"),
        )
        val ownerSnapshot = snapshotWithMembers(members.map { if (it.id == "me") it.copy(role = "owner") else it })
        val ownerCandidates = ownerSnapshot.removableMembers("me").map { it.id }
        assertEquals(setOf("owner", "admin", "peer"), ownerCandidates.toSet())
        assertFalse("me" in ownerCandidates)
        val adminCandidates = snapshotWithMembers(members.map { if (it.id == "me") it.copy(role = "admin") else it })
            .removableMembers("me").map { it.id }
        assertEquals(listOf("peer"), adminCandidates)
        assertTrue(snapshotWithMembers(members, canRemove = false).removableMembers("me").isEmpty())
    }

    @Test
    fun addableChoicesExcludeSelfExistingAndDuplicates() {
        val snapshot = snapshotWithMembers(listOf(GroupMemberView("member", "成员")))
        val choices = listOf(
            ContactCardChoice("wxid_me", "我"),
            ContactCardChoice("member", "成员"),
            ContactCardChoice("new1", "新人"),
            ContactCardChoice("new1", "重复"),
            ContactCardChoice("new2", "新人二"),
        )
        assertEquals(listOf("new1", "new2"), snapshot.addableChoices(choices, "wxid_me").map { it.username })
    }

    @Test
    fun operationIdsAreFreshLowercaseUuids() {
        val first = GroupRequests.newOperation()
        val second = GroupRequests.newOperation()
        assertTrue(first != second)
        assertEquals(36, first.length)
        assertEquals(first.lowercase(), first)
        assertTrue(first.matches(Regex("[0-9a-f-]{36}")))
    }
}