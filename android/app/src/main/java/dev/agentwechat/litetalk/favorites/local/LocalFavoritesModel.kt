package dev.agentwechat.litetalk.favorites.local

import dev.agentwechat.litetalk.i18n.tr
import org.json.JSONArray
import org.json.JSONObject
import java.nio.charset.StandardCharsets

/** Kinds that can live in the account-scoped on-device favorites library. */
internal enum class LocalFavoriteKind(val wire: String) {
    TEXT("text"),
    LINK("link"),
    CHAT_RECORD("chat_record");

    val label: String
        get() = when (this) {
            TEXT -> tr("文字")
            LINK -> tr("链接")
            CHAT_RECORD -> tr("聊天记录")
        }

    companion object {
        fun fromWire(value: String?): LocalFavoriteKind? = entries.firstOrNull { it.wire == value }
    }
}

/**
 * A favorite that only lives on this device. [CHAT_RECORD] is deliberately local-only: the
 * protocol bridge has no cloud write for a multi-message chat record, so it must never be sent.
 */
internal data class LocalFavorite(
    val id: String,
    val kind: LocalFavoriteKind,
    val title: String,
    val text: String = "",
    val address: String = "",
    val record: ChatRecordDocument? = null,
    val revision: String,
    val createdAt: Long,
    val updatedAt: Long,
)

/** An account-scoped note draft. Never uploaded until the user confirms Publish. */
internal data class LocalNoteDraft(
    val id: String,
    val text: String,
    val revision: String,
    val createdAt: Long,
    val updatedAt: Long,
)

/**
 * One flattened line of a favorite chat record. [path] is the item's original position:
 * "0", "1", ... for the selected top-level messages, then "0/0", "0/1", ... for the items of a
 * forwarded record nested inside message 0. Different records never share a path.
 */
internal data class ChatRecordEntry(
    val path: String,
    val depth: Int,
    val messageId: String,
    val kind: String,
    val text: String,
    val detail: String = "",
    val linkUrl: String = "",
    val media: Boolean = false,
    val sender: String = "",
    val time: String = "",
    val timestamp: Long = 0L,
)

/** A direct (top-level) media item the user may explicitly choose to download. */
internal data class ChatRecordMedia(
    val messageId: String,
    val path: String,
    val kind: String,
    val label: String,
)

internal data class ChatRecordLink(val path: String, val title: String, val url: String)

internal data class ChatRecordDocument(
    val threadId: String,
    val threadTitle: String,
    val entries: List<ChatRecordEntry>,
) {
    /** Only top-level media. Nested record items never become download candidates. */
    val directMedia: List<ChatRecordMedia>
        get() = entries.filter { it.depth == 0 && it.media }.map {
            ChatRecordMedia(it.messageId, it.path, it.kind, it.text)
        }

    val links: List<ChatRecordLink>
        get() = entries.filter { it.linkUrl.isNotBlank() }.map { ChatRecordLink(it.path, it.text, it.linkUrl) }

    val messageCount: Int get() = entries.count { it.depth == 0 }
}

internal data class LocalFavoritesSnapshot(
    val account: String,
    val favorites: List<LocalFavorite>,
    val notes: List<LocalNoteDraft>,
)

/**
 * JSON snapshot codec. The snapshot is stored verbatim in an account-digest-keyed preference
 * file, so the document repeats its [account] and decoding refuses a mismatched payload.
 */
internal object LocalFavoritesCodec {
    const val FORMAT = 1
    const val MAX_FAVORITES = 1000
    const val MAX_BYTES = 4 * 1024 * 1024

    fun encode(account: String, favorites: List<LocalFavorite>, notes: List<LocalNoteDraft>): String {
        require(account.isNotBlank()) { tr("账号不可用") }
        require(favorites.size <= MAX_FAVORITES) { tr("本机收藏最多保存 1000 条") }
        val root = JSONObject()
            .put("format", FORMAT)
            .put("account", account)
            .put("favorites", JSONArray().also { array -> favorites.forEach { array.put(encodeFavorite(it)) } })
            .put("notes", JSONArray().also { array -> notes.forEach { array.put(encodeNote(it)) } })
        val text = root.toString()
        require(text.toByteArray(StandardCharsets.UTF_8).size <= MAX_BYTES) { tr("本机收藏数据超过 4 MiB 上限") }
        return text
    }

    fun decode(account: String, raw: String): LocalFavoritesSnapshot {
        val root = try {
            JSONObject(raw)
        } catch (error: RuntimeException) {
            throw IllegalArgumentException(tr("本机收藏数据已损坏"), error)
        }
        require(root.optInt("format", -1) == FORMAT) { tr("本机收藏数据版本不受支持") }
        require(root.optString("account") == account) { tr("本机收藏数据属于其他账号，已拒绝读取") }
        val favoritesArray = root.optJSONArray("favorites")
            ?: throw IllegalArgumentException(tr("本机收藏数据已损坏"))
        val notesArray = root.optJSONArray("notes")
            ?: throw IllegalArgumentException(tr("本机收藏数据已损坏"))
        require(favoritesArray.length() <= MAX_FAVORITES) { tr("本机收藏最多保存 1000 条") }
        val favorites = ArrayList<LocalFavorite>(favoritesArray.length())
        for (index in 0 until favoritesArray.length()) {
            val item = favoritesArray.optJSONObject(index) ?: throw IllegalArgumentException(tr("本机收藏数据已损坏"))
            favorites += decodeFavorite(item)
        }
        val notes = ArrayList<LocalNoteDraft>(notesArray.length())
        for (index in 0 until notesArray.length()) {
            val item = notesArray.optJSONObject(index) ?: throw IllegalArgumentException(tr("本机收藏数据已损坏"))
            notes += decodeNote(item)
        }
        return LocalFavoritesSnapshot(account, favorites, notes)
    }

    private fun encodeFavorite(favorite: LocalFavorite): JSONObject {
        val item = JSONObject()
            .put("id", favorite.id)
            .put("kind", favorite.kind.wire)
            .put("title", favorite.title)
            .put("text", favorite.text)
            .put("address", favorite.address)
            .put("revision", favorite.revision)
            .put("createdAt", favorite.createdAt)
            .put("updatedAt", favorite.updatedAt)
        if (favorite.record != null) item.put("record", encodeRecord(favorite.record))
        return item
    }

    private fun decodeFavorite(item: JSONObject): LocalFavorite {
        val id = item.optString("id")
        val kind = LocalFavoriteKind.fromWire(item.optString("kind"))
            ?: throw IllegalArgumentException(tr("本机收藏数据已损坏"))
        val record = if (kind == LocalFavoriteKind.CHAT_RECORD) {
            val value = item.optJSONObject("record") ?: throw IllegalArgumentException(tr("本机收藏数据已损坏"))
            decodeRecord(value)
        } else {
            null
        }
        return LocalFavorite(
            id = id,
            kind = kind,
            title = item.optString("title"),
            text = item.optString("text"),
            address = item.optString("address"),
            record = record,
            revision = item.optString("revision"),
            createdAt = item.optLong("createdAt", 0L),
            updatedAt = item.optLong("updatedAt", 0L),
        ).also { require(it.id.isNotBlank() && it.revision.isNotBlank()) { tr("本机收藏数据已损坏") } }
    }

    private fun encodeNote(note: LocalNoteDraft): JSONObject = JSONObject()
        .put("id", note.id)
        .put("text", note.text)
        .put("revision", note.revision)
        .put("createdAt", note.createdAt)
        .put("updatedAt", note.updatedAt)

    private fun decodeNote(item: JSONObject): LocalNoteDraft = LocalNoteDraft(
        id = item.optString("id"),
        text = item.optString("text"),
        revision = item.optString("revision"),
        createdAt = item.optLong("createdAt", 0L),
        updatedAt = item.optLong("updatedAt", 0L),
    ).also { require(it.id.isNotBlank() && it.revision.isNotBlank()) { tr("本机收藏数据已损坏") } }

    private fun encodeRecord(record: ChatRecordDocument): JSONObject {
        val entries = JSONArray()
        for (entry in record.entries) {
            entries.put(
                JSONObject()
                    .put("path", entry.path)
                    .put("depth", entry.depth)
                    .put("messageId", entry.messageId)
                    .put("kind", entry.kind)
                    .put("text", entry.text)
                    .put("detail", entry.detail)
                    .put("linkUrl", entry.linkUrl)
                    .put("media", entry.media)
                    .put("sender", entry.sender)
                    .put("time", entry.time)
                    .put("timestamp", entry.timestamp),
            )
        }
        return JSONObject()
            .put("threadId", record.threadId)
            .put("threadTitle", record.threadTitle)
            .put("entries", entries)
    }

    private fun decodeRecord(record: JSONObject): ChatRecordDocument {
        val entriesArray = record.optJSONArray("entries") ?: throw IllegalArgumentException(tr("本机收藏数据已损坏"))
        val entries = ArrayList<ChatRecordEntry>(entriesArray.length())
        for (index in 0 until entriesArray.length()) {
            val entry = entriesArray.optJSONObject(index) ?: throw IllegalArgumentException(tr("本机收藏数据已损坏"))
            entries += ChatRecordEntry(
                path = entry.optString("path"),
                depth = entry.optInt("depth", 0),
                messageId = entry.optString("messageId"),
                kind = entry.optString("kind"),
                text = entry.optString("text"),
                detail = entry.optString("detail"),
                linkUrl = entry.optString("linkUrl"),
                media = entry.optBoolean("media", false),
                sender = entry.optString("sender"),
                time = entry.optString("time"),
                timestamp = entry.optLong("timestamp", 0L),
            )
        }
        return ChatRecordDocument(
            threadId = record.optString("threadId"),
            threadTitle = record.optString("threadTitle"),
            entries = entries,
        )
    }
}
