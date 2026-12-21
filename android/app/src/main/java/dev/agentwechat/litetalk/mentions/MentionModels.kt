package dev.agentwechat.litetalk.mentions

import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.workspace.conversationPeerFamily
import org.json.JSONObject

/**
 * Where a local read receipt for a group mention came from. Mirrors iOS LocalMentionKind.
 */
internal enum class LocalMentionKind(val wireValue: String) {
    Direct("direct"),
    Everyone("everyone");

    val title: String
        get() = when (this) {
            Direct -> tr("@我")
            Everyone -> tr("@所有人")
        }

    companion object {
        fun fromWire(value: String): LocalMentionKind? = entries.firstOrNull { it.wireValue == value }

        /**
         * Mirrors iOS LocalMentionKind.classify. Only a real server id, an incoming group
         * message whose mentionIDs name this account (direct), or notify@all (everyone)
         * qualifies. A direct mention wins when both ids are present.
         */
        fun classify(message: LocalMentionMessage, account: String): LocalMentionKind? {
            if (message.local || message.outgoing) return null
            if (!MentionRules.validServerID(message.id)) return null
            if (conversationPeerFamily(message.threadID) != 2) return null
            val ids = message.mentionIDs ?: return null
            if (ids.contains(account)) return Direct
            if (ids.contains(MentionRules.EVERYONE_ID)) return Everyone
            return null
        }
    }
}

/** MessageStore rows use seconds, while some callers hand over milliseconds. */
internal fun mentionTimestampMillis(raw: Long): Long =
    if (raw in 1 until 10_000_000_000L) raw * 1000L else raw

/**
 * A locally stored message row needed by the @me index. It deliberately carries only fields
 * that are meaningful for local mention classification.
 */
internal data class LocalMentionMessage(
    val id: String,
    val threadID: String,
    val timestampMillis: Long,
    val outgoing: Boolean,
    val mentionIDs: List<String>? = null,
    val senderID: String? = null,
    val body: String = "",
    val local: Boolean = id.startsWith("local-") || id.startsWith("outbox:"),
    val recalled: Boolean = false,
) {
    val readable: Boolean get() = !local && !recalled
    val key: String get() = threadID + "\u0000" + id

    companion object {
        /**
         * Reads one MessageStore message payload (JSONObject). A recalled payload has lost
         * mentionIDs and carries the redacted body; SQLite's recalled column is not part of
         * the payload, so both the explicit flag and the redacted body are recognized.
         */
        fun fromJson(row: JSONObject): LocalMentionMessage {
            val id = row.optString("id")
            val body = row.optString("body")
            val recalled = row.optBoolean("recalled", false) ||
                body == "消息已撤回" || body == tr("消息已撤回")
            val local = id.startsWith("local-") || id.startsWith("outbox:") || row.optBoolean("local", false)
            val idsArray = row.optJSONArray("mentionIDs")
            val mentionIDs: List<String>? = idsArray?.let { array ->
                buildList {
                    for (i in 0 until array.length()) {
                        val value = array.optString(i)
                        if (value.isNotEmpty()) add(value)
                    }
                }
            }
            val senderID = row.optString("groupSenderID").ifBlank { row.optString("senderID") }.ifBlank { null }
            return LocalMentionMessage(
                id = id,
                threadID = row.optString("threadID"),
                timestampMillis = mentionTimestampMillis(row.optLong("timestamp", 0L)),
                outgoing = row.optBoolean("outgoing", false),
                mentionIDs = mentionIDs,
                senderID = senderID,
                body = body,
                local = local,
                recalled = recalled,
            )
        }
    }
}

/**
 * Local, snapshot-based @me index. Matches iOS LocalMentionIndex: qualifying rows are kept
 * (duplicates in the snapshot are not collapsed here), sorted by (timestamp, threadID, id)
 * descending. Index is immutable after construction.
 */
internal class LocalMentionIndex(val account: String, rows: List<LocalMentionMessage>) {
    val rows: List<LocalMentionMessage> = rows.toList()

    data class Entry(val offset: Int, val kind: LocalMentionKind)

    val entries: List<Entry>
    val rooms: Set<String>

    init {
        val found = mutableListOf<Entry>()
        val roomSet = linkedSetOf<String>()
        this.rows.forEachIndexed { offset, row ->
            val kind = LocalMentionKind.classify(row, account)
            if (kind != null) {
                found.add(Entry(offset, kind))
                roomSet.add(row.threadID)
            }
        }
        entries = found.sortedWith(
            compareByDescending<Entry> { this.rows[it.offset].timestampMillis }
                .thenByDescending { this.rows[it.offset].threadID }
                .thenByDescending { this.rows[it.offset].id }
        )
        rooms = roomSet
    }

    fun message(entry: Entry): LocalMentionMessage = rows[entry.offset]

    companion object {
        fun fromJson(account: String, rows: List<JSONObject>): LocalMentionIndex =
            LocalMentionIndex(account, rows.map(LocalMentionMessage::fromJson))
    }
}

/**
 * A visible conversation joined into the local mention index. Hidden threads are simply not
 * supplied by the caller. unreadMessageIDs is computed from the messages table
 * (unread = 1, unread timestamp > read cutoff) because conversations() only exposes counts.
 */
internal data class LocalMentionConversation(
    val threadID: String,
    val title: String,
    val unreadMessageIDs: Set<String> = emptySet(),
    val searchDetails: List<String> = emptyList(),
)

internal data class LocalMentionHit(
    val account: String,
    val messageID: String,
    val threadID: String,
    val kind: LocalMentionKind,
    val timestampMillis: Long,
    val chatTitle: String,
    val sender: String?,
    val preview: String,
    val unread: Boolean,
)

internal data class LocalMentionPage(
    val count: Int,
    val items: List<LocalMentionHit>,
    val queryTooLong: Boolean = false,
)

