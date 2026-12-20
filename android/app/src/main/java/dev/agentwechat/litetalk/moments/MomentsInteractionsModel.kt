package dev.agentwechat.litetalk.moments

import org.json.JSONArray
import org.json.JSONObject

/**
 * Moments interaction inbox model. The interaction list is client-side accumulated from
 * moments_sync replies; the ledger blob is persisted via MessageStore and advances only
 * together with the moments sync key. Pure Kotlin, no Android dependencies.
 */
internal object MomentsInteractionsModel {
    internal const val MAX_INTERACTIONS = 300
    internal const val MAX_SYNC_KEY_BYTES = 4096

    internal data class Interaction(
        val id: String,
        val postID: String,
        val fromUsername: String,
        val fromNickname: String,
        val toUsername: String,
        val toNickname: String,
        val kind: Int,
        val category: String,
        val content: String,
        val createdAt: Long,
        val commentID: Int?,
        val replyCommentID: Int?,
        val commentID2: String?,
        val replyCommentID2: String?,
        val refContent: String?,
    )

    internal data class SyncReply(
        val nextKey: ByteArray?,
        val hasMore: Boolean,
        val interactions: List<Interaction>,
        val moments: JSONObject?,
    )

    internal data class State(
        val syncKey: ByteArray?,
        val interactions: List<Interaction>,
        val unreadIds: Set<String>,
        val readThrough: Long,
        val appliedReadReset: Set<String>,
    ) {
        val hasUnread: Boolean get() = unreadIds.isNotEmpty()
    }

    /** Parse a moments_sync reply; throws IllegalArgumentException when the shape is invalid. */
    internal fun parseSync(reply: JSONObject, account: String): SyncReply {
        require(reply.optString("kind") == "moments_sync") { "Not a moments_sync reply" }
        require(reply.optString("account") == account) { "Reply account mismatch" }
        val body = reply.optJSONObject("momentsSync") ?: throw IllegalArgumentException("Missing momentsSync")
        val nextKey = decodeSyncKey(body.optString("next_key"))
        val raw = body.optJSONArray("interactions") ?: JSONArray()
        val items = (0 until raw.length()).map { parseInteraction(raw.getJSONObject(it)) }
        return SyncReply(nextKey, body.optBoolean("has_more"), items, body.optJSONObject("moments"))
    }

    internal fun decodeSyncKey(encoded: String): ByteArray? {
        if (encoded.isEmpty()) return null
        val bytes = try {
            android.util.Base64.decode(encoded, android.util.Base64.DEFAULT)
        } catch (error: IllegalArgumentException) {
            throw IllegalArgumentException("Invalid moments sync key")
        }
        require(bytes.isNotEmpty() && bytes.size <= MAX_SYNC_KEY_BYTES) { "Invalid moments sync key size" }
        return bytes
    }

    private fun parseInteraction(row: JSONObject): Interaction = Interaction(
        id = row.optString("id"),
        postID = row.optString("post_id"),
        fromUsername = row.optString("from_username"),
        fromNickname = row.optString("from_nickname"),
        toUsername = row.optString("to_username"),
        toNickname = row.optString("to_nickname"),
        kind = row.optInt("kind"),
        category = row.optString("category"),
        content = row.optString("content"),
        createdAt = row.optLong("created_at"),
        commentID = row.optIntOrNull("comment_id"),
        replyCommentID = row.optIntOrNull("reply_comment_id"),
        commentID2 = row.optStringOrNull("comment_id2"),
        replyCommentID2 = row.optStringOrNull("reply_comment_id2"),
        refContent = row.optStringOrNull("ref_content"),
    ).also { require(it.id.isNotBlank()) { "Interaction without id" } }

    private fun JSONObject.optIntOrNull(key: String): Int? =
        if (has(key) && !isNull(key)) optInt(key) else null

    private fun JSONObject.optStringOrNull(key: String): String? =
        if (has(key) && !isNull(key)) optString(key).takeIf { it.isNotEmpty() } else null

    internal fun encode(state: State): ByteArray = JSONObject().apply {
        put("syncKey", state.syncKey?.let { android.util.Base64.encodeToString(it, android.util.Base64.NO_WRAP) } ?: "")
        put("interactions", JSONArray(state.interactions.map { encodeInteraction(it) }))
        put("unreadIds", JSONArray(state.unreadIds))
        put("readThrough", state.readThrough)
        put("appliedReadReset", JSONArray(state.appliedReadReset))
    }.toString().toByteArray(Charsets.UTF_8)

    private fun encodeInteraction(it: Interaction): JSONObject = JSONObject().apply {
        put("id", it.id).put("post_id", it.postID).put("from_username", it.fromUsername)
        put("from_nickname", it.fromNickname).put("to_username", it.toUsername)
        put("to_nickname", it.toNickname).put("kind", it.kind).put("category", it.category)
        put("content", it.content).put("created_at", it.createdAt)
        put("comment_id", it.commentID ?: JSONObject.NULL)
        put("reply_comment_id", it.replyCommentID ?: JSONObject.NULL)
        put("comment_id2", it.commentID2 ?: JSONObject.NULL)
        put("reply_comment_id2", it.replyCommentID2 ?: JSONObject.NULL)
        put("ref_content", it.refContent ?: JSONObject.NULL)
    }

    internal fun decode(blob: ByteArray): State {
        val json = JSONObject(String(blob, Charsets.UTF_8))
        val syncKey = json.optString("syncKey").takeIf { it.isNotEmpty() }?.let { decodeSyncKey(it) }
        val raw = json.optJSONArray("interactions") ?: JSONArray()
        val items = (0 until raw.length()).map { parseInteraction(raw.getJSONObject(it)) }
        val unread = json.optJSONArray("unreadIds") ?: JSONArray()
        val resets = json.optJSONArray("appliedReadReset") ?: JSONArray()
        return State(
            syncKey = syncKey,
            interactions = items,
            unreadIds = buildSet { for (i in 0 until unread.length()) add(unread.getString(i)) },
            readThrough = json.optLong("readThrough"),
            appliedReadReset = buildSet { for (i in 0 until resets.length()) add(resets.getString(i)) },
        )
    }

    /** Merge a fresh sync reply into state; returns the new state (list stays newest-first, <=300). */
    internal fun merge(state: State, reply: SyncReply, owner: String): State {
        val existing = state.interactions.associateBy { it.id }
        val fresh = reply.interactions.filter { it.id !in existing }
        val merged = (fresh.sortedByDescending { it.createdAt } + state.interactions).take(MAX_INTERACTIONS)
        val unread = merged.filter {
            it.id in state.unreadIds ||
                (it.fromUsername != owner && it.createdAt > state.readThrough && it.id !in state.unreadIds)
        }.map { it.id }.toSet()
        return State(reply.nextKey ?: state.syncKey, merged, unread, state.readThrough, state.appliedReadReset)
    }

    /** Local-first mark-all-read; returns null when there was nothing unread to advance. */
    internal fun markAllRead(state: State): State? {
        val newestUnread = state.interactions.filter { it.id in state.unreadIds }.maxOfOrNull { it.createdAt } ?: return null
        if (newestUnread <= state.readThrough) {
            return State(state.syncKey, state.interactions, emptySet(), state.readThrough, state.appliedReadReset)
        }
        return State(state.syncKey, state.interactions, emptySet(), newestUnread, state.appliedReadReset)
    }

    internal fun clearLocal(state: State): State =
        State(state.syncKey, emptyList(), emptySet(), state.readThrough, state.appliedReadReset)

    internal fun markRead(state: State, interactionId: String): State {
        if (interactionId !in state.unreadIds) return state
        return State(state.syncKey, state.interactions, state.unreadIds - interactionId, state.readThrough, state.appliedReadReset)
    }
}
