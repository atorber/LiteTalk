package dev.agentwechat.litetalk.composer

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/** 草稿持久化的最小接口，便于宿主单测替换成内存实现。 */
internal interface ComposerDraftStorage {
    fun load(account: String, threadId: String): ComposerDraft
    fun save(account: String, threadId: String, draft: ComposerDraft)
    fun remove(account: String, threadId: String)
}

/** 每账号 + 每会话独立 key：对两段 id 都取 SHA-256，避免跨账号/跨会话串草稿。 */
internal fun composerDraftStorageKey(account: String, threadId: String): String =
    "draft:" + sha256Hex(account) + ":" + sha256Hex(threadId)

internal fun sha256Hex(value: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
    val out = StringBuilder(digest.size * 2)
    for (byte in digest) out.append(String.format("%02x", byte.toInt() and 0xff))
    return out.toString()
}

/** 草稿 JSON 编解码（纯 JVM，org.json）。undo 是瞬时 UI 状态，不落盘。 */
internal object ComposerDraftCodec {
    private const val VERSION = 1

    fun encode(draft: ComposerDraft): String {
        val root = JSONObject()
        root.put("version", VERSION)
        root.put("revision", draft.revision)
        val array = JSONArray()
        for (item in draft.items) {
            val json = JSONObject()
            json.put("id", item.id)
            json.put("kind", item.kind.wire)
            json.put("uri", item.uri)
            json.put("displayName", item.displayName)
            json.put("size", item.size)
            json.put("mime", item.mime)
            item.durationSeconds?.let { json.put("durationSeconds", it) }
            array.put(json)
        }
        root.put("items", array)
        return root.toString()
    }

    fun decode(raw: String?): ComposerDraft? {
        if (raw.isNullOrBlank()) return null
        return try {
            val root = JSONObject(raw)
            if (root.optInt("version", -1) != VERSION) return null
            val array = root.optJSONArray("items") ?: return null
            if (array.length() > MAX_DRAFT_ATTACHMENTS) return null
            val seen = HashSet<String>()
            val items = ArrayList<DraftAttachment>(array.length())
            for (index in 0 until array.length()) {
                val json = array.optJSONObject(index) ?: return null
                val id = json.optString("id", "")
                val kind = AttachmentKind.fromWire(json.optString("kind", "")) ?: return null
                val uri = json.optString("uri", "")
                val displayName = json.optString("displayName", "")
                val mime = json.optString("mime", "")
                if (id.isBlank() || uri.isBlank()) return null
                if (!json.has("size") || json.isNull("size")) return null
                val size = json.optLong("size", -1L)
                if (size < 0L) return null
                if (!seen.add(id)) return null
                val duration = if (json.has("durationSeconds") && !json.isNull("durationSeconds")) {
                    val value = json.optInt("durationSeconds", -1)
                    if (value < 0) return null
                    value
                } else {
                    null
                }
                items += DraftAttachment(id, kind, uri, displayName, size, mime, duration)
            }
            val revision = root.optLong("revision", 0L).coerceAtLeast(0L)
            ComposerDraft(items = items, revision = revision, undo = null)
        } catch (error: Exception) {
            null
        }
    }
}

/** 设备上的草稿：SharedPreferences 文件 composer-drafts，每账号+会话一条记录。 */
internal class SharedPreferencesComposerDraftStorage(context: Context) : ComposerDraftStorage {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun load(account: String, threadId: String): ComposerDraft =
        ComposerDraftCodec.decode(prefs.getString(composerDraftStorageKey(account, threadId), null)) ?: ComposerDraft()

    override fun save(account: String, threadId: String, draft: ComposerDraft) {
        val key = composerDraftStorageKey(account, threadId)
        if (draft.items.isEmpty()) {
            prefs.edit().remove(key).apply()
        } else {
            prefs.edit().putString(key, ComposerDraftCodec.encode(draft)).apply()
        }
    }

    override fun remove(account: String, threadId: String) {
        prefs.edit().remove(composerDraftStorageKey(account, threadId)).apply()
    }

    companion object {
        internal const val PREFS_NAME = "composer-drafts"
    }
}

/** 测试/预览用内存存储，行为与 SharedPreferences 版一致。 */
internal class InMemoryComposerDraftStorage : ComposerDraftStorage {
    private val values = LinkedHashMap<String, String>()

    override fun load(account: String, threadId: String): ComposerDraft =
        ComposerDraftCodec.decode(values[composerDraftStorageKey(account, threadId)]) ?: ComposerDraft()

    override fun save(account: String, threadId: String, draft: ComposerDraft) {
        val key = composerDraftStorageKey(account, threadId)
        if (draft.items.isEmpty()) values.remove(key) else values[key] = ComposerDraftCodec.encode(draft)
    }

    override fun remove(account: String, threadId: String) {
        values.remove(composerDraftStorageKey(account, threadId))
    }

    internal fun storedCount(): Int = values.size
}