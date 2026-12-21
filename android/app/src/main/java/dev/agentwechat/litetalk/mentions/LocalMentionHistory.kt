package dev.agentwechat.litetalk.mentions

import java.text.Normalizer
import java.util.Locale

/**
 * Local @me / @everyone query engine over a LocalMentionIndex snapshot. Mirrors the query
 * portion of iOS LocalMentionHistory (sorting, room filtering, content/sender matching,
 * preview length, unread flags, limit and count).
 *
 * The caller supplies the visible conversations (hidden threads are omitted), each with the
 * ids of its unread messages. MessageStore currently has no all-rows read API and only
 * exposes unreadCount per conversation, so the lead wires unreadMessageIDs explicitly.
 *
 * @param senderName resolves a row to the sender display name (nil if not verifiable)
 * @param senderSearchTerms extra local sender search names (nickname/remark/alias)
 * @param reloadMessage optional fresh read for permitsLocalMention; when null the index row is used
 */
internal class LocalMentionHistory(
    private val index: LocalMentionIndex,
    private val conversations: List<LocalMentionConversation>,
    private val senderName: (LocalMentionMessage) -> String? = { null },
    private val senderSearchTerms: (LocalMentionMessage) -> List<String> = { emptyList() },
    private val reloadMessage: ((String, String) -> LocalMentionMessage?)? = null,
) {
    /**
     * @param scope optional allowed thread ids. iOS' includeLocalNames only widens sender
     * matching when no scope is active; that exact condition is reproduced here.
     */
    fun query(
        query: String = "",
        kind: LocalMentionKind? = null,
        limit: Int = 30,
        scope: Set<String>? = null,
        includeLocalNames: Boolean = false,
    ): LocalMentionPage {
        val term = query.trim()
        if (MentionRules.utf8Length(term) > 512) {
            return LocalMentionPage(0, emptyList(), queryTooLong = true)
        }
        if (limit <= 0) return LocalMentionPage(0, emptyList(), queryTooLong = false)

        val visible = LinkedHashMap<String, LocalMentionConversation>()
        for (conversation in conversations) {
            if (scope != null && conversation.threadID !in scope) continue
            if (conversation.threadID in index.rooms) visible[conversation.threadID] = conversation
        }
        if (visible.isEmpty()) return LocalMentionPage(0, emptyList(), queryTooLong = false)

        val matchingRooms: Set<String> = if (term.isEmpty()) emptySet() else visible.values
            .filter { containsText(it.title, term) || it.searchDetails.any { detail -> containsText(detail, term) } }
            .mapTo(mutableSetOf()) { it.threadID }

        val items = ArrayList<LocalMentionHit>()
        var count = 0
        for (entry in index.entries) {
            if (kind != null && entry.kind != kind) continue
            val row = index.rows[entry.offset]
            val group = visible[row.threadID] ?: continue
            if (!row.readable) continue

            val sender = senderName(row)
            if (term.isNotEmpty() && row.threadID !in matchingRooms && !containsText(row.body, term)) {
                if (sender == null) continue
                val senderMatches = if (includeLocalNames && scope == null) {
                    containsText(sender, term) || senderSearchTerms(row).any { containsText(it, term) }
                } else {
                    containsText(sender, term)
                }
                if (!senderMatches) continue
            }

            count += 1
            if (items.size >= limit) continue
            items.add(
                LocalMentionHit(
                    account = index.account,
                    messageID = row.id,
                    threadID = row.threadID,
                    kind = entry.kind,
                    timestampMillis = row.timestampMillis,
                    chatTitle = group.title,
                    sender = sender,
                    preview = preview(row.body),
                    unread = group.unreadMessageIDs.contains(row.key),
                )
            )
        }
        return LocalMentionPage(count, items, queryTooLong = false)
    }

    /**
     * Mirrors iOS permitsLocalMention: the hit must belong to this account, its thread must
     * still be visible, the row must still exist and be readable, and reclassification must
     * yield the same kind. Supply reloadMessage to force the fresh local read.
     */
    fun permitsLocalMention(hit: LocalMentionHit): Boolean {
        if (hit.account != index.account) return false
        if (conversations.none { it.threadID == hit.threadID }) return false
        val row = if (reloadMessage != null) {
            reloadMessage.invoke(hit.threadID, hit.messageID) ?: return false
        } else {
            index.rows.firstOrNull { it.threadID == hit.threadID && it.id == hit.messageID } ?: return false
        }
        if (!row.readable) return false
        return LocalMentionKind.classify(row, index.account) == hit.kind
    }

    private fun preview(body: String): String {
        val first = firstCodePoints(body, PREVIEW_CODE_POINTS)
        val builder = StringBuilder(first.length)
        var pendingSpace = false
        for (c in first) {
            if (c.isWhitespace()) {
                if (builder.isNotEmpty()) pendingSpace = true
            } else {
                if (pendingSpace) builder.append(' ')
                builder.append(c)
                pendingSpace = false
            }
        }
        return builder.toString()
    }

    private fun firstCodePoints(value: String, count: Int): String {
        if (value.isEmpty()) return ""
        val total = value.codePointCount(0, value.length)
        if (total <= count) return value
        val end = value.offsetByCodePoints(0, count)
        return value.substring(0, end)
    }

    private fun containsText(haystack: String, needle: String): Boolean {
        if (needle.isEmpty()) return true
        return normalize(haystack).contains(normalize(needle))
    }

    private fun normalize(value: String): String =
        Normalizer.normalize(value, Normalizer.Form.NFD)
            .replace(combiningMarks, "")
            .lowercase(Locale.ROOT)

    companion object {
        private const val PREVIEW_CODE_POINTS = 200
        private val combiningMarks = Regex("\\p{M}+")
    }
}

