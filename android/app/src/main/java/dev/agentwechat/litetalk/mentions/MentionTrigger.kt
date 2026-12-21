package dev.agentwechat.litetalk.mentions

import java.util.Locale

/**
 * Additive Android affordance: iOS only offers its @ button, while Android also recognizes
 * a typed "@" query in the composer. [atIndex]..[cursor] is the replaceable range in the
 * UTF-16 text (same unit as BasicTextField selection).
 */
internal data class MentionTrigger(
    val text: String,
    val atIndex: Int,
    val cursor: Int,
) {
    /** What the user typed after "@" up to the cursor (may be empty). */
    val query: String get() = text.substring(atIndex + 1, cursor)

    val start: Int get() = atIndex
    val end: Int get() = cursor

    /** Replace "@query" with a chosen member insertion, preserving text after the cursor. */
    fun replace(replacement: String): String = text.replaceRange(atIndex, cursor, replacement)

    companion object {
        private const val ASCII_AT = '@'
        private const val FULLWIDTH_AT = '\uFF20'

        /**
         * Finds the active trigger at [cursor]: the last ASCII/fullwidth @ before the cursor,
         * with no whitespace/control after it. An @ inside an e-mail-like token (an ASCII
         * letter/digit before it, without an earlier @ that starts the token) is ignored;
         * consecutive queries such as "@Al@Bo" still trigger on the last @. Returns null
         * when no trigger applies.
         */
        fun find(text: String, cursor: Int = text.length): MentionTrigger? {
            val end = cursor.coerceIn(0, text.length)
            var index = -1
            for (i in end - 1 downTo 0) {
                if (text[i] == ASCII_AT || text[i] == FULLWIDTH_AT) {
                    index = i
                    break
                }
            }
            if (index < 0) return null
            if (index > 0) {
                val previous = text[index - 1]
                if (previous in 'A'..'Z' || previous in 'a'..'z' || previous in '0'..'9') {
                    var tokenStart = index - 1
                    while (tokenStart > 0) {
                        val before = text[tokenStart - 1]
                        if (before.isWhitespace() || before.isISOControl()) break
                        tokenStart -= 1
                    }
                    val startsPreviousMention = text[tokenStart] == ASCII_AT || text[tokenStart] == FULLWIDTH_AT
                    if (!startsPreviousMention) return null
                }
            }
            for (i in index + 1 until end) {
                val c = text[i]
                if (c.isWhitespace() || c.isISOControl()) return null
            }
            return MentionTrigger(text, index, end)
        }

        private fun fold(value: String): String = MentionRules.searchFold(value.trim()).lowercase(Locale.ROOT)

        /**
         * Matches a member by display name, id, nickname or aliases using case- and
         * accent-insensitive containment. An empty query matches everyone.
         */
        fun matches(member: MentionMember, query: String): Boolean {
            val needle = fold(query.trim().removePrefix("@").removePrefix("＠"))
            if (needle.isEmpty()) return true
            val fields = buildList {
                add(member.displayName)
                add(member.id)
                member.nickname?.let { add(it) }
                addAll(member.aliases)
            }
            return fields.any { fold(it).contains(needle) }
        }

        fun filter(members: List<MentionMember>, query: String): List<MentionMember> {
            if (query.isBlank()) return members
            return members.filter { matches(it, query) }
        }

        /** The typed-@ insertion, mirroring iOS body prefix "@name" + U+2005. */
        fun mentionInsertion(member: MentionMember): String =
            "@" + MentionRules.displayName(member) + MentionRules.MENTION_SUFFIX

        /** Replace the active trigger range with the chosen member's mention insertion. */
        fun apply(text: String, trigger: MentionTrigger, member: MentionMember): String =
            trigger.replace(mentionInsertion(member))
    }
}

