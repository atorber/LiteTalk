package dev.agentwechat.litetalk.contacts

import dev.agentwechat.litetalk.chat.ChatRequests
import org.json.JSONArray
import org.json.JSONObject
import dev.agentwechat.litetalk.i18n.tr

/** 群管理快照中的成员。role 为 owner / admin / null，其余字段只在 Rust 确实投影时出现。 */
internal data class GroupMemberView(
    val id: String,
    val displayName: String,
    val role: String? = null,
    val nickname: String? = null,
    val displaysNickname: Boolean = false,
    val nameNotReported: Boolean = false,
) {
    val isOwner: Boolean get() = role == "owner"
    val isAdmin: Boolean get() = role == "admin"
}

/** groupManagement.snapshot 的只读投影；所有写操作必须使用这里的 version。 */
internal data class GroupSnapshot(
    val room: String,
    val version: String,
    val title: String?,
    val remark: String?,
    val savedToContacts: Boolean?,
    val myName: String?,
    val announcement: String?,
    val announcementDetail: JSONObject?,
    val rosterComplete: Boolean,
    val canRemove: Boolean,
    val members: List<GroupMemberView>,
) {
    val displayTitle: String get() = title?.takeIf { it.isNotBlank() } ?: room
    val memberIds: Set<String> get() = members.asSequence().map { it.id }.toSet()
    fun member(id: String): GroupMemberView? = members.firstOrNull { it.id == id }

    /** 与 Rust Snapshot.permits 的 RemoveMembers 分支同向的候选；最终仍由 Rust 校验。 */
    fun removableMembers(own: String): List<GroupMemberView> {
        if (!canRemove) return emptyList()
        val self = member(own)
        val owner = members.firstOrNull { it.isOwner }
        return members.filter { candidate ->
            candidate.id != own &&
                if (self?.isOwner == true) true
                else candidate.role == null && (owner == null || owner.id != candidate.id)
        }
    }

    /** 可被邀请的候选：不能是已在群里的成员或自己；好友资格仍由宿主提供的通讯录决定。 */
    fun addableChoices(choices: List<dev.agentwechat.litetalk.chat.ContactCardChoice>, own: String): List<dev.agentwechat.litetalk.chat.ContactCardChoice> =
        choices.filter { it.username != own && it.username !in memberIds }.distinctBy { it.username }
}

internal data class GroupOpenResult(val snapshot: GroupSnapshot?, val departedRoom: String?)

internal data class GroupEditResult(
    val operation: String,
    val status: String,
    val approvalRequired: Boolean,
    val observed: GroupSnapshot? = null,
    val departedRoom: String? = null,
) {
    val confirmed: Boolean get() = status == "confirmed"
    val stale: Boolean get() = status == "stale"
}

internal data class GroupQrCode(
    val room: String,
    val imageBase64: String,
    val footerWording: String?,
    val revokeWording: String?,
    val revokeId: String?,
)

/**
 * 群管理协议适配（session_ffi.rs Request::OpenGroupManagement / EditGroup / GroupQrCode /
 * SetGroupRemark / SetGroupSavedToContacts）。纯构造，不派发请求。
 *
 * account / generation 的注入由 InboxController.bindFeatureRequest 完成：edit_group、
 * open_group_management 不带顶层 account；表单里 intent.account 自行写自己。
 * `generation` 由 host 注入 group_qrcode / set_group_remark / set_group_saved_to_contacts。
 */
internal object GroupRequests {
    const val MAX_MEMBERS = 40
    const val MAX_DISPLAY_BYTES = 512
    const val MAX_ANNOUNCEMENT_CHARS = 2000
    const val MAX_ANNOUNCEMENT_BYTES = 16_384
    const val MAX_REMARK_BYTES = 256

    fun open(room: String, checkDeparture: Boolean = false): JSONObject = JSONObject()
        .put("action", "open_group_management")
        .put("room", room)
        .put("check_departure", checkDeparture)

    fun edit(account: String, operation: String, expectedVersion: String, change: JSONObject): JSONObject = JSONObject()
        .put("action", "edit_group")
        .put(
            "intent",
            JSONObject()
                .put("account", account)
                .put("operation", operation)
                .put("expected_version", expectedVersion)
                .put("change", change),
        )

    fun changeRename(room: String, name: String): JSONObject = change(room, "rename").put("name", name)

    fun changeMyName(room: String, displayName: String): JSONObject =
        change(room, "my_name").put("displayName", displayName)

    fun changeSetAnnouncement(room: String, text: String): JSONObject =
        change(room, "set_announcement").put("text", text)

    fun changeClearAnnouncement(room: String): JSONObject = change(room, "clear_announcement")

    fun changeAddMembers(room: String, members: List<String>): JSONObject =
        change(room, "add_members").put("members", JSONArray(members))

    fun changeRemoveMembers(room: String, members: List<String>): JSONObject =
        change(room, "remove_members").put("members", JSONArray(members))

    fun changeLeave(room: String): JSONObject = change(room, "leave")

    fun qrCode(room: String): JSONObject = JSONObject()
        .put("action", "group_qrcode")
        .put("room", room)

    /** 独立的群备注写入口；不接受 account（与 group_management 的 intent 不同）。 */
    fun setRemark(room: String, remark: String): JSONObject = JSONObject()
        .put("action", "set_group_remark")
        .put("room", room)
        .put("remark", remark)

    fun setSavedToContacts(room: String, saved: Boolean): JSONObject = JSONObject()
        .put("action", "set_group_saved_to_contacts")
        .put("room", room)
        .put("saved", saved)

    private fun change(room: String, action: String): JSONObject =
        JSONObject().put("action", action).put("groupId", room)

    fun newOperation(): String = ChatRequests.newOperation()

    fun parseOpen(reply: JSONObject): GroupOpenResult? {
        if (reply.optString("kind") != "groupManagement") return null
        val body = reply.optJSONObject("groupManagement") ?: return null
        return GroupOpenResult(
            snapshot = body.optJSONObject("snapshot")?.let(::parseSnapshot),
            departedRoom = body.optString("departedRoom").takeIf { it.isNotBlank() },
        )
    }

    fun parseEdit(reply: JSONObject): GroupEditResult? {
        if (reply.optString("kind") != "group_edit") return null
        val body = reply.optJSONObject("groupEdit") ?: return null
        return GroupEditResult(
            operation = body.optString("operation"),
            status = body.optString("status"),
            approvalRequired = body.optBoolean("approvalRequired"),
            observed = body.optJSONObject("observed")?.let(::parseSnapshot),
            departedRoom = body.optString("departedRoom").takeIf { it.isNotBlank() },
        )
    }

    fun parseSnapshot(value: JSONObject): GroupSnapshot? {
        val room = value.optString("room").takeIf { it.isNotBlank() } ?: return null
        val version = value.optString("version").takeIf { it.isNotBlank() } ?: return null
        val roster = value.optJSONObject("roster")
        val array = roster?.optJSONArray("members")
        val members = buildList {
            if (array != null) for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val id = item.optString("id").takeIf { it.isNotBlank() } ?: continue
                add(
                    GroupMemberView(
                        id = id,
                        displayName = item.optString("displayName").takeIf { it.isNotBlank() } ?: id,
                        role = item.optString("role").takeIf { it == "owner" || it == "admin" },
                        nickname = item.optString("nickname").takeIf { it.isNotBlank() },
                        displaysNickname = item.optBoolean("displaysNickname"),
                        nameNotReported = item.optBoolean("nameNotReported"),
                    ),
                )
            }
        }
        return GroupSnapshot(
            room = room,
            version = version,
            title = value.opt("title") as? String,
            remark = value.opt("remark") as? String,
            savedToContacts = if (value.has("savedToContacts") && !value.isNull("savedToContacts")) value.optBoolean("savedToContacts") else null,
            myName = value.opt("myName") as? String,
            announcement = value.opt("announcement") as? String,
            announcementDetail = value.optJSONObject("announcementDetail"),
            rosterComplete = roster?.optBoolean("complete") == true,
            canRemove = value.optBoolean("canRemove"),
            members = members,
        )
    }

    fun parseQrCode(reply: JSONObject): GroupQrCode? {
        if (reply.optString("kind") != "groupQRCode") return null
        val value = reply.optJSONObject("groupQRCode") ?: return null
        val image = value.optString("imageBase64")
        if (image.isBlank()) return null
        return GroupQrCode(
            room = value.optString("room"),
            imageBase64 = image,
            // Rust serializes these Options as JSON null. Android org.json's
            // optString turns that into the non-empty literal "null".
            footerWording = (value.opt("footerWording") as? String)?.takeIf { it.isNotBlank() },
            revokeWording = (value.opt("revokeWording") as? String)?.takeIf { it.isNotBlank() },
            revokeId = (value.opt("revokeId") as? String)?.takeIf { it.isNotBlank() },
        )
    }

    /** 与 group_management.rs valid_input 对齐的本地提示；不是权限判定，Rust 仍会复核。 */
    fun displayProblem(value: String, allowEmpty: Boolean = false): String? {
        if (value.isEmpty()) return if (allowEmpty) null else tr("名称不能为空")
        if (value.toByteArray().size > MAX_DISPLAY_BYTES) return tr("名称过长")
        if (value.trim() != value) return tr("名称首尾不能有空白")
        if (value.any { it.isISOControl() || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' }) return tr("名称包含不可用字符")
        return null
    }

    fun announcementProblem(value: String): String? {
        if (value.isEmpty()) return tr("公告不能为空")
        if (value.trimEnd(' ', '\n', '\r') != value || value.trimStart(' ', '\n', '\r') != value) return tr("公告首尾不能有空格或换行")
        if (value.codePointCount(0, value.length) > MAX_ANNOUNCEMENT_CHARS) return tr("公告最多 {0} 字", MAX_ANNOUNCEMENT_CHARS)
        if (value.any { it.isISOControl() && it != '\n' }) return tr("公告只能包含普通换行")
        if (value.toByteArray().size > MAX_ANNOUNCEMENT_BYTES) return tr("公告内容过长")
        if (value.any { it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' }) return tr("公告包含不可用字符")
        return null
    }

    fun remarkProblem(value: String): String? {
        if (value.toByteArray().size > MAX_REMARK_BYTES) return tr("群备注最多 {0} 字节", MAX_REMARK_BYTES)
        if (value.trim() != value) return tr("群备注首尾不能有空白")
        if (value.any { it.isISOControl() }) return tr("群备注不能包含控制字符")
        return null
    }

    fun membersProblem(members: List<String>, own: String): String? {
        if (members.isEmpty()) return tr("请选择成员")
        if (members.size > MAX_MEMBERS) return tr("一次最多选择 {0} 人", MAX_MEMBERS)
        if (members.any { it == own || it.contains("@") || it.isBlank() }) return tr("成员选择无效")
        if (members.map { it.lowercase() }.toSet().size != members.size) return tr("成员不能重复")
        return null
    }

    fun statusLabel(status: String): String = when (status) {
        "confirmed" -> tr("已确认")
        "stale" -> tr("资料已变化，已刷新；请确认后重试")
        "rejected" -> tr("服务端未接受")
        "not_submitted" -> tr("未提交（请先刷新后再试）")
        "needs_review" -> tr("结果待确认，请刷新后查看，勿重复发送")
        else -> status.ifBlank { tr("未知结果") }
    }
}
