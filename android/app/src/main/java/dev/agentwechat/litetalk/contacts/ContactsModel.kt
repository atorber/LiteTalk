package dev.agentwechat.litetalk.contacts

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import dev.agentwechat.litetalk.workspace.DirectoryNamePeers
import org.json.JSONArray
import org.json.JSONObject

/** Authenticated, read-only protocol projections. Unknown business types stay explicitly unknown. */
internal enum class ContactCategory(val title: String) {
    ALL("全部"), DIRECT("联系人"), GROUP("群聊"), WECOM("企业微信"),
    SERVICE("服务号"), OFFICIAL("公众号"), OTHER("其他／待识别")
}

internal data class ContactRow(val id: String, val profile: JSONObject? = null) {
    val title: String get() = profile?.text("remark") ?: profile?.text("displayName") ?: id
    val category: ContactCategory get() = when {
        id.endsWith("@chatroom") || id.endsWith("@im.chatroom") || id.endsWith("@qy_g") -> ContactCategory.GROUP
        id.endsWith("@openim") || profile?.optBoolean("isOpenIM") == true -> ContactCategory.WECOM
        profile?.text("businessKind") == "service" -> ContactCategory.SERVICE
        profile?.text("businessKind") == "official" -> ContactCategory.OFFICIAL
        id.startsWith("gh_") || profile?.text("businessKind") != null || id.contains('@') -> ContactCategory.OTHER
        else -> ContactCategory.DIRECT
    }
    private val searchInitials: String? by lazy(LazyThreadSafetyMode.NONE) {
        val candidate = listOfNotNull(title, profile?.text("nickname"))
            .distinct()
            .mapNotNull { text ->
                runCatching { dev.agentwechat.litetalk.native.XmNative.contactSearchInitials(text) }
                    .getOrNull()
                    ?.takeIf { it.isNotBlank() }
            }
            .joinToString(" ")
        candidate.takeIf { it.isNotBlank() }
    }

    fun matches(query: String): Boolean {
        if (query.toByteArray().size > 512) return false
        val fields = listOfNotNull(
            id,
            title,
            profile?.text("nickname"),
            profile?.text("alias"),
            profile?.text("corpName"),
            profile?.text("nicknamePinyin"),
            profile?.text("remarkPinyin"),
            searchInitials,
        )
        return query.trim().split(Regex("\\s+")).all { term -> fields.any { it.contains(term, ignoreCase = true) } }
    }
}

internal fun JSONObject.text(key: String): String? = (opt(key) as? String)?.takeIf { it.isNotBlank() }

internal data class ContactLabel(val id: Long, val name: String)
internal data class ContactMember(val id: String, val displayName: String, val nickname: String?, val role: String?)
internal data class ContactRoster(val room: String, val version: Long, val complete: Boolean, val members: List<ContactMember>)

/**
 * Screen-lifetime state only: the host must key ContactsScreen by account + connection lease.
 * [call] must use the host's existing connected session/serial wire and inject its active
 * foreground generation for directory_names, avatar_preview, contact_labels, sync_openim_contacts,
 * and roster (also recommended for directory).
 * This class never opens a session or activates/retires a generation. Every request is read-only.
 * Directory is {kind:directory,directory:{contacts:u32,rooms:u32,more:bool,identities:[id]}};
 * names is {kind:directory_names,directoryNames:[profile]}, contact is {kind:contact,contact:profile}.
 */
internal class ContactsModel(
    private val store: ContactDirectoryStore? = null,
    private val account: String? = null,
    private val call: suspend (JSONObject) -> JSONObject,
) {
    var rows: List<ContactRow> by mutableStateOf(emptyList()); private set
    var loading by mutableStateOf(false); private set
    var more by mutableStateOf(true); private set
    var started by mutableStateOf(false); private set
    var notice: String? by mutableStateOf(null); private set
    var labels: List<ContactLabel> by mutableStateOf(emptyList()); private set
    var labelsCachedAt: Long? by mutableStateOf(null); private set
    var cachedAt: Long? by mutableStateOf(null); private set
    var showingCache by mutableStateOf(false); private set
    private val inventory = linkedSetOf<String>()
    private var contacts = 0L
    private var rooms = 0L
    private val seenCursors = mutableSetOf(0L to 0L)
    private val attemptedNames = mutableSetOf<String>()
    private val wire = Mutex()

    suspend fun loadCache() {
        val snapshot = withContext(Dispatchers.IO) { store?.snapshot() } ?: return
        rows = snapshot.rows; cachedAt = snapshot.updatedAt; showingCache = rows.isNotEmpty()
        loadCachedLabels()
    }

    suspend fun loadCachedLabels() {
        try {
            val cached = withContext(Dispatchers.IO) { store?.let { it.labels() to it.labelsUpdatedAt() } } ?: return
            labels = cached.first; labelsCachedAt = cached.second
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { notice = "本机标签缓存无效，请联网刷新。" }
    }
    suspend fun cachedRoster(room: String): ContactDirectoryStore.CachedRoster? = withContext(Dispatchers.IO) { store?.members(room) }

    suspend fun readPages() = operation {
        if (started && !more) {
            // Full re-read replaces the inventory incrementally, never preserves deleted IDs forever.
            contacts = 0; rooms = 0; seenCursors.clear(); seenCursors.add(0L to 0L)
            attemptedNames.clear()
            inventory.clear(); more = true
        }
        repeat(4) {
            if (!more) return@repeat
            val reply = request(JSONObject().put("action", "directory").put("contacts", contacts).put("rooms", rooms), "directory")
            val page = reply.getJSONObject("directory")
            val nextContacts = page.u32("contacts")
            val nextRooms = page.u32("rooms")
            val hasMore = page.get("more") as? Boolean ?: error("目录 more 字段无效")
            val ids = page.getJSONArray("identities")
            require(ids.length() <= 10_000) { "单页目录超过 10000 条上限" }
            val incoming = (0 until ids.length()).map { ids.getString(it).also(::validateID) }
            require(!hasMore || (nextContacts to nextRooms) !in seenCursors) { "目录分页游标重复，已停止读取" }
            val existing = rows.associateBy { it.id }
            require((inventory + incoming).size <= 10_000) { "通讯录超过 10000 条读取上限" }
            val all = (inventory + incoming + existing.keys).distinct().take(10_000)
            currentCoroutineContext().ensureActive()
            inventory.addAll(incoming)
            rows = all.map { existing[it] ?: ContactRow(it) }
            contacts = nextContacts; rooms = nextRooms; more = hasMore; started = true
            seenCursors.add(contacts to rooms)
            if (!more) {
                val complete = rows.filter { it.id in inventory }
                withContext(Dispatchers.IO) { store?.replaceComplete(complete) }
                rows = rows.filter { it.id in inventory || it.id.endsWith("@openim") }
                showingCache = false; cachedAt = System.currentTimeMillis()
            }
        }
    }

    /**
     * At most 12 names per gesture; at most 2 per wire request. Rust `valid_name_peers` also rejects
     * built-in accounts and suffixes outside openim/kefu.openim/app/chatroom/im.chatroom/qy_g, and
     * requires OpenIM/kefu/app peers to be sent alone. Ineligible ids are skipped instead of failing
     * the whole batch with `invalid_page`.
     */
    suspend fun readNames(ids: List<String>) = operation {
        val unique = ids.distinct()
        val fresh = unique.filter { it !in attemptedNames }
        if (fresh.isEmpty()) attemptedNames.clear()
        val candidates = (if (fresh.isEmpty()) unique else fresh)
            .filter { DirectoryNamePeers.eligible(it, account) }
            .take(12)
        for (batch in DirectoryNamePeers.batches(candidates, account)) {
            attemptedNames.addAll(batch)
            val reply = request(JSONObject().put("action", "directory_names").put("peers", JSONArray(batch)), "directory_names")
            val values = reply.getJSONArray("directoryNames")
            require(values.length() <= batch.size) { "联系人名称响应数量异常" }
            val returned = mutableSetOf<String>()
            val profiles = (0 until values.length()).map { index ->
                checkedProfile(values.getJSONObject(index)).also {
                    require(it.getString("id") in batch && returned.add(it.getString("id"))) { "联系人名称响应账号不匹配" }
                }
            }
            currentCoroutineContext().ensureActive()
            withContext(Dispatchers.IO) { store?.mergeProfiles(profiles, "directory_names") }
            profiles.forEach(::remember)
            if (returned.size < batch.size) notice = "部分联系人未返回名称，保留账号标识，可稍后重试。"
        }
    }

    suspend fun detail(id: String): JSONObject = wire.withLock {
        validateID(id)
        val profile = checkedProfile(request(JSONObject().put("action", "contact").put("peer", id), "contact").getJSONObject("contact"))
        require(profile.getString("id") == id) { "联系人详情返回了其他账号" }
        currentCoroutineContext().ensureActive()
        withContext(Dispatchers.IO) { store?.mergeProfiles(listOf(profile), "contact_detail") }
        remember(profile)
        profile
    }

    /** Labels are inventory only; membership comes from authenticated profile.labelIds. */
    suspend fun readLabels() = operation {
        val values = request(JSONObject().put("action", "contact_labels"), "contact_labels").getJSONArray("labels")
        require(values.length() <= 4096) { "标签数量超过 4096 上限" }
        val seen = mutableSetOf<Long>()
        val parsed = (0 until values.length()).map {
            val row = values.getJSONObject(it)
            val id = row.u32("id")
            val name = row.getString("name")
            require(id > 0 && seen.add(id) && name.toByteArray().size in 1..512 && name.none { it.isISOControl() }) { "标签资料无效或重复" }
            ContactLabel(id, name)
        }
        currentCoroutineContext().ensureActive()
        withContext(Dispatchers.IO) { store?.replaceLabels(parsed) }
        labels = parsed
        labelsCachedAt = System.currentTimeMillis()
    }

    /** Missing message_cursor intentionally selects Rust's bounded legacy OpenIM inventory read.
     * Host may inject its real cursor to enable the modern stream; no empty cursor is fabricated.
     * Rust does not expose completion/deletion evidence here, so results merge without claiming completeness.
     */
    suspend fun readOpenIM() = operation {
        val values = request(JSONObject().put("action", "sync_openim_contacts"), "openim_contacts").getJSONArray("directoryNames")
        require(values.length() <= 10_000) { "企业微信联系人超过读取上限" }
        val seen = mutableSetOf<String>()
        val parsed = (0 until values.length()).map {
            checkedProfile(values.getJSONObject(it)).also { row ->
                val id = row.getString("id")
                require(id.endsWith("@openim") && seen.add(id)) { "企业微信响应账号无效或重复" }
            }
        }
        val merged = rows.associateBy { it.id }.toMutableMap()
        parsed.forEach { merged[it.getString("id")] = ContactRow(it.getString("id"), it) }
        require(merged.size <= 10_000) { "通讯录超过 10000 条读取上限" }
        currentCoroutineContext().ensureActive()
        withContext(Dispatchers.IO) { store?.mergeProfiles(parsed, "openim_partial") }
        rows = merged.values.toList()
        notice = "企业微信读取返回 ${parsed.size} 条资料；协议未提供完整性标志，本页不代表完整企业通讯录。"
    }

    fun membersOfLabel(id: Long): List<ContactRow> = rows.filter { row ->
        val ids = row.profile?.optJSONArray("labelIds")
        ids != null && (0 until ids.length()).any { ids.optLong(it, -1) == id }
    }

    fun missingLabelPeers(): List<String> = rows.filter {
        it.category == ContactCategory.DIRECT && it.profile?.has("labelIds") != true
    }.map { it.id }

    /** Read-only roster requires exact room identity; partial rosters never prove complete membership. */
    suspend fun roster(room: String): ContactRoster = wire.withLock {
        validateID(room)
        require(room.endsWith("@chatroom")) { "此群类型暂不支持群成员读取" }
        val data = request(JSONObject().put("action", "roster").put("room", room), "roster").getJSONObject("roster")
        require(data.getString("room") == room) { "群成员返回了其他群聊" }
        val version = data.u32("version")
        val complete = data.get("complete") as? Boolean ?: error("群成员完整性字段无效")
        val values = data.getJSONArray("members")
        require(values.length() <= 10_000) { "群成员超过 10000 人读取上限" }
        val seen = mutableSetOf<String>()
        val members = (0 until values.length()).map {
            val value = checkedProfile(values.getJSONObject(it))
            val id = value.getString("id")
            val role = value.text("role")
            require(seen.add(id) && (role == null || role == "owner" || role == "admin")) { "群成员重复或角色无效" }
            ContactMember(id, value.getString("displayName"), value.text("nickname"), role)
        }
        currentCoroutineContext().ensureActive()
        val roster = ContactRoster(room, version, complete, members)
        withContext(Dispatchers.IO) { store?.mergeRoster(roster) }
        withContext(Dispatchers.IO) { store?.members(room)?.roster } ?: roster
    }

    /** Avatar requires host approval; decode bounded verified pixels only, never fetch raw URLs. */
    suspend fun avatar(id: String): Bitmap = wire.withLock {
        val data = request(JSONObject().put("action", "avatar_preview").put("peer", id), "avatar_preview").getJSONObject("avatar")
        require(data.getString("peer") == id && data.isNull("room")) { "头像响应账号不匹配" }
        val encoded = data.getString("pixels")
        require(encoded.length <= 180_000) { "头像超过大小上限" }
        val bytes = Base64.decode(encoded, Base64.DEFAULT)
        require(bytes.size in 1..131_072) { "头像超过大小上限" }
        withContext(Dispatchers.Default) {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            require(bounds.outWidth in 1..256 && bounds.outHeight in 1..256) { "头像尺寸无效" }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: error("无法解码头像")
        }
    }

    private suspend fun operation(block: suspend () -> Unit) {
        if (loading) return
        loading = true; notice = null
        try { wire.withLock { block() } }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { notice = failure.message ?: "读取通讯录失败，请重试" }
        finally { loading = false }
    }

    private suspend fun request(command: JSONObject, expected: String): JSONObject {
        currentCoroutineContext().ensureActive()
        val reply = call(command)
        currentCoroutineContext().ensureActive()
        val error = reply.text("error")
        if (error != null) throw IllegalStateException(readError(error))
        require(reply.optString("kind") == expected) { "通讯录响应类型异常：${reply.optString("kind")}" }
        return reply
    }

    private fun remember(profile: JSONObject) { rows = rows.map { if (it.id == profile.getString("id")) ContactRow(it.id, profile) else it } }
    private fun checkedProfile(profile: JSONObject): JSONObject {
        validateID(profile.getString("id"))
        require(profile.getString("displayName").toByteArray().size in 1..512) { "联系人显示名称无效" }
        return profile
    }

    private fun JSONObject.u32(key: String): Long {
        val raw = get(key)
        require(raw is Number && raw.toDouble() == raw.toLong().toDouble() && raw.toLong() in 0..4_294_967_295L) { "目录游标无效" }
        return raw.toLong()
    }
    private fun validateID(id: String) {
        require(id.toByteArray().size in 1..512 && id.none { it.isWhitespace() || it.isISOControl() }) { "联系人账号标识无效" }
    }
}

internal fun readError(code: String): String = when (code) {
    "cancelled", "invalid_state", "terminal" -> "连接已变化或已断开，请返回后重新连接。($code)"
    "busy", "transport_unavailable" -> "通讯录服务暂时繁忙，请稍后重试。($code)"
    "not_approved", "approval_required" -> "当前连接未获准读取此资料。($code)"
    "media_unavailable" -> "暂时没有可读取的头像。($code)"
    else -> "读取失败：$code"
}
