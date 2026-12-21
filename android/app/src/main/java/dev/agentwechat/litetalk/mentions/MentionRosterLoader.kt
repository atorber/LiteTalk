package dev.agentwechat.litetalk.mentions

import dev.agentwechat.litetalk.i18n.tr
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

/**
 * Loads the group member roster used by the mention picker.
 *
 * Wire request (Do NOT add "account": roster does not take one; InboxController.featureCall
 * adds the generation lease itself because "roster" is outside ACTIONS_WITHOUT_GENERATION):
 *   {"action":"roster","room":"<group>@chatroom"}
 * Reply:
 *   {"kind":"roster","roster":{"room":"...","version":1,"complete":true,
 *    "members":[{"id":"...","displayName":"...","role":null|"owner"|"admin"}]}}
 *
 * [account] is accepted for the future/account-scoped caller signature only; it is not part
 * of the roster request. Pass the InboxController.featureCall lambda so errors are translated
 * and the generation lease is bound.
 */
@Suppress("UNUSED_PARAMETER")
internal suspend fun loadMentionCandidates(
    account: String,
    threadId: String,
    call: suspend (JSONObject) -> JSONObject,
): Result<MentionRoster> {
    if (!MentionRules.validRoom(threadId)) {
        return Result.failure(IllegalArgumentException(tr("此群类型暂不支持群成员读取")))
    }
    return try {
        val reply = call(MentionRosterLoader.request(threadId))
        Result.success(MentionRosterLoader.parse(reply, threadId))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        Result.failure(failure)
    }
}

internal object MentionRosterLoader {
    fun request(room: String): JSONObject =
        JSONObject().put("action", "roster").put("room", room)

    fun parse(response: JSONObject, expectedRoom: String): MentionRoster {
        require(MentionRules.validRoom(expectedRoom)) { tr("此群类型暂不支持群成员读取") }
        val kind = response.optString("kind")
        require(kind == "roster") { tr("通讯录响应类型异常：{0}", kind) }
        val data = response.optJSONObject("roster")
            ?: throw IllegalArgumentException(tr("群成员完整性字段无效"))
        require(data.optString("room") == expectedRoom) { tr("群成员返回了其他群聊") }

        val rawVersion = data.opt("version")
        require(
            rawVersion is Number &&
                rawVersion.toDouble() == rawVersion.toLong().toDouble() &&
                rawVersion.toLong() in 0..4_294_967_295L
        ) { tr("目录游标无效") }
        val version = rawVersion.toLong()
        val complete = data.opt("complete") as? Boolean
            ?: throw IllegalArgumentException(tr("群成员完整性字段无效"))
        val values = data.optJSONArray("members")
            ?: throw IllegalArgumentException(tr("群成员完整性字段无效"))
        require(values.length() <= MentionRules.MAX_ROSTER_MEMBERS) { tr("群成员超过 10000 人读取上限") }

        val seen = mutableSetOf<String>()
        val members = ArrayList<MentionMember>(values.length())
        for (i in 0 until values.length()) {
            val value = values.optJSONObject(i)
                ?: throw IllegalArgumentException(tr("群成员完整性字段无效"))
            val id = value.opt("id") as? String
                ?: throw IllegalArgumentException(tr("联系人账号标识无效"))
            require(MentionRules.validDirectoryID(id)) { tr("联系人账号标识无效") }
            val displayName = value.opt("displayName") as? String
                ?: throw IllegalArgumentException(tr("联系人显示名称无效"))
            require(MentionRules.utf8Length(displayName) in 1..512) { tr("联系人显示名称无效") }

            val rawRole = value.opt("role")
            val role: String? = when {
                rawRole == null || rawRole == JSONObject.NULL -> null
                rawRole is String && (rawRole == "owner" || rawRole == "admin") -> rawRole
                else -> throw IllegalArgumentException(tr("群成员重复或角色无效"))
            }
            require(seen.add(id) && (role == null || role == "owner" || role == "admin")) {
                tr("群成员重复或角色无效")
            }
            val nickname = when (val rawNickname = value.opt("nickname")) {
                null, JSONObject.NULL -> null
                is String -> rawNickname
                else -> throw IllegalArgumentException(tr("群成员完整性字段无效"))
            }
            members.add(
                MentionMember(
                    id = id,
                    displayName = displayName,
                    nickname = nickname,
                    role = role,
                    displaysNickname = value.optBoolean("displaysNickname", false),
                    nameNotReported = value.optBoolean("nameNotReported", false),
                )
            )
        }
        return MentionRoster(expectedRoom, version, complete, members)
    }
}

