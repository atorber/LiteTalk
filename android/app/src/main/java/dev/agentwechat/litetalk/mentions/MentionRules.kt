package dev.agentwechat.litetalk.mentions

import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.workspace.conversationPeerFamily
import java.text.Normalizer
import java.util.Locale

/**
 * Group roster member used by the mention picker and validation. nickname/aliases are only
 * search hints; displayName is what a mention chip shows. role is null, "owner" or "admin".
 */
internal data class MentionMember(
    val id: String,
    val displayName: String,
    val nickname: String? = null,
    val role: String? = null,
    val displaysNickname: Boolean = false,
    val nameNotReported: Boolean = false,
    val aliases: List<String> = emptyList(),
) {
    val isOwnerOrAdmin: Boolean get() = role == "owner" || role == "admin"

    fun withAliases(extra: List<String>): MentionMember {
        if (extra.isEmpty()) return this
        return copy(aliases = (aliases + extra).map { it.trim() }.filter { it.isNotEmpty() }.distinct())
    }
}

internal data class MentionRoster(
    val room: String,
    val version: Long,
    val complete: Boolean,
    val members: List<MentionMember>,
) {
    fun member(id: String): MentionMember? = members.firstOrNull { it.id == id }

    fun choices(account: String): List<MentionMember> = MentionRules.mentionChoices(this, account)

    fun canOfferEveryone(account: String): Boolean = MentionRules.canOfferEveryone(this, account, room)

    fun withAliases(aliasesById: Map<String, List<String>>): MentionRoster {
        if (aliasesById.isEmpty()) return this
        return copy(members = members.map { member -> aliasesById[member.id]?.let { member.withAliases(it) } ?: member })
    }
}

internal data class MentionValidation(val ok: Boolean, val reason: String? = null) {
    companion object {
        val allowed = MentionValidation(true)
        fun denied(reason: String): MentionValidation = MentionValidation(false, reason)
    }
}

/**
 * Result of applying mention rules to composer text. On success [body] is the trimmed text
 * preceded by the iOS wire prefixes ("@name" + U+2005, or "@all" + U+2005 for everyone) and
 * [mentions]/[everyone] are the values to pass to MentionRequests.withMentions.
 */
internal data class MentionSendPlan(
    val ok: Boolean,
    val text: String,
    val body: String?,
    val mentions: List<String>,
    val everyone: Boolean,
    val reason: String?,
) {
    companion object {
        fun failed(text: String, reason: String): MentionSendPlan =
            MentionSendPlan(false, text, null, emptyList(), false, reason)
    }
}

/**
 * Pure JVM mention rules mirroring iOS DemoStore.permitsMentions, MentionScope and
 * enqueueText. No android.* dependencies so all of this is host-unit-testable.
 */
internal object MentionRules {
    const val MAX_MENTIONS = 128
    const val MAX_BODY_BYTES = 4096
    const val MAX_ROOM_BYTES = 256
    const val MAX_MEMBER_BYTES = 256
    const val MAX_ROSTER_MEMBERS = 10_000
    const val EVERYONE_ID = "notify@all"
    const val EVERYONE_PREFIX = "@all\u2005"
    const val MENTION_SUFFIX = "\u2005"
    const val BODY_PROBLEM = "文字不能为空，且 UTF-8 长度不能超过 4096 字节。"

    fun utf8Length(value: String): Int = value.toByteArray(Charsets.UTF_8).size

    /** iOS TextDelivery.validServerID: canonical unsigned decimal, greater than zero. */
    fun validServerID(id: String): Boolean {
        if (id.isEmpty() || id.length > 20) return false
        if (id.any { it !in '0'..'9' }) return false
        val value = id.toULongOrNull() ?: return false
        return value > 0uL && value.toString() == id
    }

    /**
     * iOS MentionScope.validID: a real (non-group, non-builtin) peer identity, <= 256 bytes,
     * not reserved notify@all, ASCII letters/digits plus "_-.@".
     */
    fun validMentionID(id: String): Boolean {
        if (id.isEmpty() || utf8Length(id) > MAX_MEMBER_BYTES) return false
        if (id == EVERYONE_ID) return false
        val family = conversationPeerFamily(id)
        if (family == 0 || family == 2) return false
        return id.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '_' || it == '.' || it == '@' || it == '-' }
    }

    /** iOS DirectoryCache.validID: non-empty, <= 512 bytes, no whitespace/control. */
    fun validDirectoryID(id: String): Boolean {
        if (id.isEmpty() || utf8Length(id) > 512) return false
        var i = 0
        while (i < id.length) {
            val cp = id.codePointAt(i)
            if (Character.isWhitespace(cp) || Character.isSpaceChar(cp) || Character.isISOControl(cp)) return false
            i += Character.charCount(cp)
        }
        return true
    }

    private fun hasControlOrBidi(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            if (Character.isISOControl(cp)) return true
            if (cp in 0x202A..0x202E || cp in 0x2066..0x2069) return true
            i += Character.charCount(cp)
        }
        return false
    }

    /**
     * iOS GroupCreationDraft.validRoom / DirectoryCache.validLabel: ending in @chatroom,
     * non-empty room id (so a bare "@chatroom" is not valid), no extra "@" in the prefix,
     * <= 256 bytes, no whitespace/control, no bidi controls.
     */
    fun validRoom(room: String): Boolean {
        if (utf8Length(room) > MAX_ROOM_BYTES) return false
        if (!room.endsWith("@chatroom")) return false
        if (!validDirectoryID(room)) return false
        if (hasControlOrBidi(room)) return false
        val prefix = room.dropLast("@chatroom".length)
        return prefix.isNotEmpty() && !prefix.contains('@')
    }

    /** iOS MentionScope.displayName: fall back to the id for blank/control/separator names. */
    fun displayName(member: MentionMember): String {
        val trimmed = member.displayName.trim()
        if (trimmed.isEmpty()) return member.id
        if (trimmed.contains('\u2005')) return member.id
        if (trimmed.any { Character.isISOControl(it) }) return member.id
        return trimmed
    }

    internal fun searchFold(text: String): String =
        Normalizer.normalize(text, Normalizer.Form.NFD)
            .replace(Regex("\\p{M}+"), "")
            .lowercase(Locale.ROOT)

    /**
     * iOS memberSearchDetails: nicknames/friend remarks that are not already the id or
     * display name, preserving order and removing duplicates.
     */
    fun memberSearchDetails(member: MentionMember): List<String> {
        val seen = linkedSetOf(member.id, member.displayName, member.displayName.trim())
        val details = mutableListOf<String>()
        val candidates = buildList {
            member.nickname?.let { add(it) }
            addAll(member.aliases)
        }
        candidates.forEach { raw ->
            val value = raw.trim()
            if (value.isNotEmpty() && seen.add(value)) details.add(value)
        }
        return details
    }

    /**
     * iOS DemoStore.mentionChoices: only a complete roster that contains the bound account
     * yields candidates; self is excluded; invalid ids are dropped. iOS sorts with
     * directory memberSortKey (locale/phonetic aware); we approximate with case-folded
     * displayName then id (documented parity gap).
     */
    fun mentionChoices(roster: MentionRoster?, account: String): List<MentionMember> {
        if (roster == null || !roster.complete) return emptyList()
        if (!roster.room.endsWith("@chatroom")) return emptyList()
        if (roster.members.none { it.id == account }) return emptyList()
        return roster.members
            .filter { it.id != account && validMentionID(it.id) }
            .sortedWith(compareBy<MentionMember> { searchFold(displayName(it)) }.thenBy { it.id })
    }

    /**
     * iOS DemoStore.canOfferMentionEveryone in its roster-only part. iOS additionally requires
     * workspace.source == nil and canMessageIdentity(room); the Android caller must enforce
     * those two conditions where it has workspace state.
     */
    fun canOfferEveryone(roster: MentionRoster?, account: String, room: String): Boolean {
        if (roster == null || roster.room != room || !roster.complete) return false
        if (!validRoom(room)) return false
        val own = roster.member(account) ?: return false
        return own.role == "owner" || own.role == "admin"
    }

    /**
     * Returns a readable Chinese failure reason. Mirrors iOS permitsMentions:
     * - everyone: mentions must be empty and the account may offer everyone;
     * - direct: <= 128, no duplicates, every id in mentionChoices;
     * - only group chats may carry mentions; no mentions is always allowed.
     */
    fun validateMentions(
        mentions: List<String>,
        room: String,
        account: String,
        roster: MentionRoster?,
        everyone: Boolean = false,
    ): MentionValidation {
        if (everyone && mentions.isNotEmpty()) return MentionValidation.denied(tr("「@所有人」不能与单个成员同时选择。"))
        if (!everyone && mentions.isEmpty()) return MentionValidation.allowed
        if (conversationPeerFamily(room) != 2) return MentionValidation.denied(tr("只能在群聊中 @ 成员。"))

        if (everyone) {
            if (roster == null || roster.room != room || !roster.complete || roster.member(account) == null) {
                return MentionValidation.denied(tr("群成员名单尚未核实，暂时无法使用 @所有人。"))
            }
            val own = roster.member(account)
            if (own?.role != "owner" && own?.role != "admin") {
                return MentionValidation.denied(tr("仅群主或管理员可以使用 @所有人。"))
            }
            return MentionValidation.allowed
        }

        if (mentions.size > MAX_MENTIONS) return MentionValidation.denied(tr("一次最多 @ 128 位群成员。"))
        if (mentions.toSet().size != mentions.size) return MentionValidation.denied(tr("提及名单中有重复成员，请重新选择。"))
        if (mentions.any { !validMentionID(it) }) return MentionValidation.denied(tr("提及名单中有无效成员，请重新选择。"))
        if (roster == null || roster.room != room || !roster.complete || roster.member(account) == null) {
            return MentionValidation.denied(tr("群成员名单尚未核实，请更新群成员后再试。"))
        }
        val allowed = mentionChoices(roster, account).mapTo(hashSetOf()) { it.id }
        if (mentions.any { it !in allowed }) {
            return MentionValidation.denied(tr("提及对象已不在本群成员名单中，请重新选择。"))
        }
        return MentionValidation.allowed
    }

    fun permitsMentions(
        mentions: List<String>,
        room: String,
        account: String,
        roster: MentionRoster?,
        everyone: Boolean = false,
    ): Boolean = validateMentions(mentions, room, account, roster, everyone).ok

    /**
     * Applies validation and builds the wire body exactly like iOS DemoStore.enqueueText:
     * every direct mention becomes "@<displayName>" + U+2005 in the caller's selection order;
     * everyone becomes "@all" + U+2005 (and mentions is empty); the trimmed text follows.
     */
    fun planSend(
        input: String,
        room: String,
        account: String,
        mentions: List<String> = emptyList(),
        everyone: Boolean = false,
        roster: MentionRoster? = null,
    ): MentionSendPlan {
        val text = input.trim()
        if (text.isEmpty()) return MentionSendPlan.failed(text, tr(BODY_PROBLEM))
        val validation = validateMentions(mentions, room, account, roster, everyone)
        if (!validation.ok) return MentionSendPlan.failed(text, validation.reason ?: tr(BODY_PROBLEM))

        val prefix = when {
            everyone -> EVERYONE_PREFIX
            mentions.isEmpty() -> ""
            else -> {
                val byId = mentionChoices(roster, account).associateBy { it.id }
                mentions.joinToString("") { id ->
                    val member = byId[id]
                    if (member == null) "" else "@" + displayName(member) + MENTION_SUFFIX
                }
            }
        }
        val body = prefix + text
        if (body.contains('\u0000')) return MentionSendPlan.failed(text, tr(BODY_PROBLEM))
        if (utf8Length(body) > MAX_BODY_BYTES) {
            val reason = if (everyone || mentions.isNotEmpty()) tr("加入 @ 提醒后内容过长，请精简后再发送。") else tr(BODY_PROBLEM)
            return MentionSendPlan.failed(text, reason)
        }
        val wireMentions = if (everyone) emptyList() else mentions.toList()
        return MentionSendPlan(true, text, body, wireMentions, everyone, null)
    }
}

