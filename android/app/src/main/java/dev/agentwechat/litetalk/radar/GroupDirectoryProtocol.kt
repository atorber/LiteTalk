package dev.agentwechat.litetalk.radar

import org.json.JSONArray
import org.json.JSONObject

/** 一页 directory 回执：{contacts, rooms, more, identities}。 */
internal data class DirectoryPage(
    val contacts: Long,
    val rooms: Long,
    val more: Boolean,
    val identities: List<String>,
)

internal fun isGroupDirectoryId(id: String): Boolean =
    id.endsWith("@chatroom") || id.endsWith("@im.chatroom") || id.endsWith("@qy_g")

internal fun validDirectoryIdentity(id: String): Boolean {
    if (id.toByteArray().size !in 1..512) return false
    return id.none { it.isWhitespace() || it.isISOControl() }
}

/** 与 contacts.FriendRequests 的 GroupCreation.validRoom 相同的群聊账号校验。 */
internal fun validGroupRoomId(value: String?): Boolean {
    if (value.isNullOrBlank()) return false
    if (value.length !in 1..256) return false
    if (!value.endsWith("@chatroom")) return false
    val prefix = value.removeSuffix("@chatroom")
    return prefix.isNotEmpty() && !prefix.contains('@') && !value.any { it.isISOControl() }
}

/** directory_names 返回的群聊资料里本面板用到的字段。savedToContacts 仅 @chatroom 有值。 */
internal data class DirectoryGroup(
    val id: String,
    val displayName: String,
    val remark: String? = null,
    val nickname: String? = null,
    val alias: String? = null,
    val nicknamePinyin: String? = null,
    val remarkPinyin: String? = null,
    val savedToContacts: Boolean? = null,
) {
    /** 与 ContactRow.title 一致：备注优先，否则显示名。 */
    val title: String get() = remark?.takeIf { it.isNotBlank() } ?: displayName

    fun matches(rawQuery: String): Boolean {
        val terms = rawQuery.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (terms.isEmpty()) return true
        val fields = listOf(
            id, displayName, remark.orEmpty(), nickname.orEmpty(), alias.orEmpty(),
            nicknamePinyin.orEmpty(), remarkPinyin.orEmpty(),
        )
        return terms.all { term -> fields.any { it.contains(term, ignoreCase = true) } }
    }
}

internal object GroupDirectoryRequests {
    const val MAX_NAMES_PER_REQUEST = 2
    const val MAX_DIRECTORY_ENTRIES = 10_000
    const val MAX_DIRECTORY_PAGES = 200

    fun directory(contacts: Long, rooms: Long): JSONObject = JSONObject()
        .put("action", "directory")
        .put("contacts", contacts)
        .put("rooms", rooms)

    /** Rust valid_name_peers 硬限制：一次最多两个群聊账号，且必须互不重复。 */
    fun directoryNames(peers: List<String>): JSONObject = JSONObject()
        .put("action", "directory_names")
        .put("peers", JSONArray(peers))

    fun contact(peer: String): JSONObject = JSONObject()
        .put("action", "contact")
        .put("peer", peer)

    fun setSavedToContacts(room: String, saved: Boolean): JSONObject = JSONObject()
        .put("action", "set_group_saved_to_contacts")
        .put("room", room)
        .put("saved", saved)

    /** 保持原顺序，按 2 个一批（Rust 对普通群聊账号批次的上限）。 */
    fun nameBatches(ids: List<String>): List<List<String>> = ids.distinct().chunked(MAX_NAMES_PER_REQUEST)
}

internal object GroupDirectoryResponses {
    fun directory(reply: JSONObject): RadarCallResult<DirectoryPage> {
        radarReplyFailure(reply)?.let { return it }
        if (reply.optString("kind") != "directory") return RadarCallResult.Failure("unexpected_kind")
        val value = reply.optJSONObject("directory") ?: return RadarCallResult.Failure("malformed_reply")
        val contacts = value.directoryU32("contacts") ?: return RadarCallResult.Failure("malformed_reply")
        val rooms = value.directoryU32("rooms") ?: return RadarCallResult.Failure("malformed_reply")
        val more = value.opt("more") as? Boolean ?: return RadarCallResult.Failure("malformed_reply")
        val array = value.optJSONArray("identities") ?: return RadarCallResult.Failure("malformed_reply")
        if (array.length() > GroupDirectoryRequests.MAX_DIRECTORY_ENTRIES) {
            return RadarCallResult.Failure("invalid_page")
        }
        val identities = ArrayList<String>(array.length())
        for (index in 0 until array.length()) {
            val id = array.opt(index) as? String ?: return RadarCallResult.Failure("malformed_reply")
            if (!validDirectoryIdentity(id)) return RadarCallResult.Failure("invalid_page")
            identities.add(id)
        }
        return RadarCallResult.Ok(DirectoryPage(contacts, rooms, more, identities))
    }

    /** 回执必须只包含请求批内的账号，且不能重复；少返回视为部分名称缺失（由调用方回退显示 id）。 */
    fun directoryNames(
        reply: JSONObject,
        expected: List<String>,
    ): RadarCallResult<List<DirectoryGroup>> {
        radarReplyFailure(reply)?.let { return it }
        if (expected.isEmpty() || expected.size > GroupDirectoryRequests.MAX_NAMES_PER_REQUEST ||
            expected.distinct().size != expected.size
        ) {
            return RadarCallResult.Failure("invalid_request")
        }
        if (reply.optString("kind") != "directory_names") return RadarCallResult.Failure("unexpected_kind")
        val values = reply.optJSONArray("directoryNames") ?: return RadarCallResult.Failure("malformed_reply")
        if (values.length() > expected.size) return RadarCallResult.Failure("malformed_reply")
        val wanted = expected.toSet()
        val returned = HashSet<String>()
        val groups = ArrayList<DirectoryGroup>(values.length())
        for (index in 0 until values.length()) {
            val value = values.optJSONObject(index) ?: return RadarCallResult.Failure("malformed_reply")
            val group = parseGroup(value) ?: return RadarCallResult.Failure("malformed_reply")
            if (group.id !in wanted || !returned.add(group.id)) {
                return RadarCallResult.Failure("malformed_reply")
            }
            groups.add(group)
        }
        return RadarCallResult.Ok(groups)
    }

    fun contact(reply: JSONObject, expectedId: String): RadarCallResult<DirectoryGroup> {
        radarReplyFailure(reply)?.let { return it }
        if (reply.optString("kind") != "contact") return RadarCallResult.Failure("unexpected_kind")
        val value = reply.optJSONObject("contact") ?: return RadarCallResult.Failure("malformed_reply")
        val group = parseGroup(value) ?: return RadarCallResult.Failure("malformed_reply")
        if (group.id != expectedId) return RadarCallResult.Failure("malformed_reply")
        return RadarCallResult.Ok(group)
    }

    /** group_saved_set：{kind:"group_saved_set", accepted:true, saved:<bool>}。 */
    fun savedToContacts(reply: JSONObject): RadarCallResult<Boolean> {
        radarReplyFailure(reply)?.let { return it }
        if (reply.optString("kind") != "group_saved_set") return RadarCallResult.Failure("unexpected_kind")
        val accepted = reply.opt("accepted") as? Boolean
            ?: return RadarCallResult.Failure("malformed_reply")
        if (!accepted) return RadarCallResult.Failure("not_accepted")
        val saved = reply.opt("saved") as? Boolean ?: return RadarCallResult.Failure("malformed_reply")
        return RadarCallResult.Ok(saved)
    }

    internal fun parseGroup(value: JSONObject): DirectoryGroup? {
        val id = value.radarText("id") ?: return null
        if (!validDirectoryIdentity(id)) return null
        val displayName = value.radarText("displayName") ?: return null
        val rawSaved = value.opt("savedToContacts")
        val saved = if (id.endsWith("@chatroom") && rawSaved is Boolean) rawSaved else null
        return DirectoryGroup(
            id = id,
            displayName = displayName,
            remark = value.radarText("remark"),
            nickname = value.radarText("nickname"),
            alias = value.radarText("alias"),
            nicknamePinyin = value.radarText("nicknamePinyin"),
            remarkPinyin = value.radarText("remarkPinyin"),
            savedToContacts = saved,
        )
    }
}

/** u32 严格读取：JSON 数字必须是非负整数且不超过 u32 上限。 */
internal fun JSONObject.directoryU32(key: String): Long? {
    val raw = opt(key) ?: return null
    if (raw == JSONObject.NULL) return null
    val number = raw as? Number ?: return null
    val long = number.toLong()
    if (long < 0 || long > 4_294_967_295L) return null
    if (number.toDouble() != long.toDouble()) return null
    return long
}
