package dev.agentwechat.litetalk.radar

import kotlinx.coroutines.CancellationException
import org.json.JSONObject

/**
 * 群聊目录加载器：按 directory 游标翻完所有页 → 仅保留群聊账号 → 以 directory_names（每批最多 2 个）
 * 补显示名。返回结果保持目录顺序，未返回名称的账号回退显示 id（savedToContacts 未知，不显示开关）。
 * 纯 Kotlin + org.json，由宿主单测直接驱动。
 */
internal class GroupDirectoryLoader(private val call: suspend (JSONObject) -> JSONObject) {
    suspend fun load(): RadarCallResult<List<DirectoryGroup>> {
        val identities = linkedSetOf<String>()
        var contacts = 0L
        var rooms = 0L
        var more = true
        var pages = 0
        val seenCursors = mutableSetOf(0L to 0L)
        while (more) {
            if (pages >= GroupDirectoryRequests.MAX_DIRECTORY_PAGES) {
                return RadarCallResult.Failure("invalid_page")
            }
            pages++
            val reply = try {
                call(GroupDirectoryRequests.directory(contacts, rooms))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return RadarCallResult.Failure("transport_unavailable")
            }
            val page = when (val parsed = GroupDirectoryResponses.directory(reply)) {
                is RadarCallResult.Ok -> parsed.value
                is RadarCallResult.Failure -> return parsed
            }
            if (identities.size + page.identities.size > GroupDirectoryRequests.MAX_DIRECTORY_ENTRIES) {
                return RadarCallResult.Failure("invalid_page")
            }
            identities.addAll(page.identities)
            contacts = page.contacts
            rooms = page.rooms
            more = page.more
            if (more) {
                if (!seenCursors.add(contacts to rooms)) return RadarCallResult.Failure("invalid_page")
            }
        }
        val groupIds = identities.filter(::isGroupDirectoryId)
        val named = HashMap<String, DirectoryGroup>()
        for (batch in GroupDirectoryRequests.nameBatches(groupIds)) {
            val reply = try {
                call(GroupDirectoryRequests.directoryNames(batch))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return RadarCallResult.Failure("transport_unavailable")
            }
            when (val parsed = GroupDirectoryResponses.directoryNames(reply, batch)) {
                is RadarCallResult.Ok -> parsed.value.forEach { named[it.id] = it }
                is RadarCallResult.Failure -> return parsed
            }
        }
        return RadarCallResult.Ok(
            groupIds.map { id -> named[id] ?: DirectoryGroup(id = id, displayName = id) }
        )
    }
}
