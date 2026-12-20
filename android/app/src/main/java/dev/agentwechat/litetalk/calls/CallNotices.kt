package dev.agentwechat.litetalk.calls

import org.json.JSONArray

/**
 * 前台同步页 callEvents 投影（Rust 已净化输出；本类只做窗口 / 去重 / 上限判定，绝不主动拉取）。
 *
 * 对照 iOS ForegroundCallNotices.apply：直连窗口 58 秒、群会议 35 秒；同 id 重放被 consumed 集合
 * 挡住（保留到 deadline 之后 10 秒）；cancelled / conference_cancelled 要求 caller 为空；
 * active 最多一条、conferences 最多 8 条；consumed 两个集合各最多 64 条。
 */
internal class CallNotices {
    data class Notice(
        val id: String,
        val caller: String,
        val video: Boolean,
        val canDecline: Boolean,
        val canAnswer: Boolean,
        val deadlineSeconds: Long,
    )

    data class Conference(
        val id: String,
        val caller: String,
        val groupId: String,
        val canJoin: Boolean,
        val deadlineSeconds: Long,
    )

    data class State(val active: Notice?, val conferences: List<Conference>)

    /** 真正赢得展示的新横幅（用于响铃）；没有新横幅时为 null。 */
    data class Ringtone(val conference: Boolean, val id: String, val thread: String)

    private var active: Notice? = null
    private val conferences = mutableListOf<Conference>()
    private val consumed = mutableMapOf<String, Long>()
    private val consumedConferences = mutableMapOf<String, Long>()

    fun state(): State = State(active, conferences.toList())

    fun expire(nowSeconds: Long) {
        if (active != null && active!!.deadlineSeconds <= nowSeconds) active = null
        conferences.removeAll { it.deadlineSeconds <= nowSeconds }
        consumed.entries.removeAll { it.value <= nowSeconds }
        consumedConferences.entries.removeAll { it.value <= nowSeconds }
    }

    fun hide(id: String) {
        if (active?.id == id) active = null
    }

    fun hideConference(id: String) {
        conferences.removeAll { it.id == id }
    }

    /** 应用一批事件；返回这一批里真正新出现、可以响铃的横幅。 */
    fun apply(events: JSONArray?, nowSeconds: Long): Ringtone? {
        if (events == null || events.length() == 0) return null
        val previousActive = active?.id
        val previousConferences = conferences.map { it.id }.toSet()
        expire(nowSeconds)
        for (index in 0 until events.length()) {
            val event = events.optJSONObject(index) ?: continue
            val id = event.optString("id")
            val expiresAt = event.optLong("expiresAt", 0L)
            val kind = event.optString("kind")
            if (!CallRequests.validCallId(id)) continue
            val direct = kind != "conference" && kind != "conference_cancelled"
            val window = if (direct) DIRECT_WINDOW_SECONDS else CONFERENCE_WINDOW_SECONDS
            // 过期与超窗事件一律丢弃：远端时间戳不能用来复活旧邀请。
            if (nowSeconds >= expiresAt || expiresAt - nowSeconds > window) continue
            if (kind == "conference_cancelled") {
                if (hasText(event, "caller") || hasText(event, "groupId")) continue
                conferences.removeAll { it.id == id }
                val seen = consumedConferences[id]
                if (seen != null) {
                    consumedConferences[id] = maxOf(seen, expiresAt)
                } else if (consumedConferences.size < MAX_CONSUMED) {
                    consumedConferences[id] = expiresAt
                }
                continue
            }
            if (kind == "conference") {
                val group = event.optString("groupId").ifEmpty { null } ?: continue
                val caller = event.optString("caller").ifEmpty { null } ?: continue
                if (!validRoom(group) || !validCaller(caller)) continue
                if (consumedConferences.containsKey(id) || consumedConferences.size >= MAX_CONSUMED) continue
                consumedConferences[id] = expiresAt
                conferences.removeAll { it.id == id }
                if (conferences.size < MAX_CONFERENCES) {
                    conferences.add(Conference(id, caller, group, event.optBoolean("canJoin"), expiresAt))
                }
                continue
            }
            if (hasText(event, "groupId")) continue
            val retainUntil = expiresAt + RETAIN_AFTER_DEADLINE_SECONDS
            if (kind == "cancelled") {
                if (hasText(event, "caller")) continue
                if (active?.id == id) active = null
                val seen = consumed[id]
                if (seen != null) {
                    consumed[id] = maxOf(seen, retainUntil)
                } else if (consumed.size < MAX_CONSUMED) {
                    consumed[id] = retainUntil
                }
                continue
            }
            if (kind != "voice" && kind != "video") continue
            val caller = event.optString("caller").ifEmpty { null } ?: continue
            if (!validCaller(caller)) continue
            if (consumed.containsKey(id) || consumed.size >= MAX_CONSUMED) continue
            consumed[id] = retainUntil
            if (active == null) {
                val canDecline = event.optBoolean("canDecline")
                active = Notice(
                    id = id,
                    caller = caller,
                    video = kind == "video",
                    canDecline = canDecline,
                    // 语音来电默认可接听（与 iOS canAnswer ?? (voice && canDecline) 一致）。
                    canAnswer = event.optBoolean("canAnswer", kind == "voice" && canDecline),
                    deadlineSeconds = expiresAt,
                )
            }
        }
        val direct = active
        if (direct != null) {
            return if (direct.id != previousActive) Ringtone(false, direct.id, direct.caller) else null
        }
        val conference = conferences.firstOrNull() ?: return null
        return if (previousConferences.contains(conference.id)) null else Ringtone(true, conference.id, conference.groupId)
    }

    private fun hasText(event: org.json.JSONObject, key: String): Boolean =
        !event.isNull(key) && event.optString(key).isNotEmpty()

    companion object {
        private const val DIRECT_WINDOW_SECONDS = 58L
        private const val CONFERENCE_WINDOW_SECONDS = 35L
        private const val MAX_CONSUMED = 64
        private const val MAX_CONFERENCES = 8
        private const val RETAIN_AFTER_DEADLINE_SECONDS = 10L

        internal fun validRoom(group: String): Boolean =
            group.endsWith("@chatroom") && group.length in 1..128 && group.none { it.isISOControl() }

        internal fun validCaller(caller: String): Boolean =
            caller.length in 1..128 && caller.none { it.isISOControl() }
    }
}