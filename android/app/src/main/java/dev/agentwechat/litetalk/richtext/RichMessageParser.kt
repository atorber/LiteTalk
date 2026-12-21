package dev.agentwechat.litetalk.richtext

/**
 * Block-level rich message model, ported from iOS `RichBlock`.
 *
 * Note: the Swift case `list` is exposed as [ListBlock] because `List` would
 * shadow kotlin.collections.List inside this sealed hierarchy. `mathBlock`
 * carries its source in [MathBlock.source].
 */
internal sealed interface RichBlock {
    data class Heading(val level: Int, val text: String) : RichBlock
    data class Paragraph(val text: String) : RichBlock
    data class CodeBlock(val language: String?, val code: String) : RichBlock
    data class MathBlock(val source: String) : RichBlock
    data class Blockquote(val children: List<RichBlock>) : RichBlock
    data class ListBlock(val ordered: Boolean, val items: List<RichListItem>) : RichBlock
    data class Table(val headers: List<String>, val rows: List<List<String>>) : RichBlock
    data object ThematicBreak : RichBlock
}

internal data class RichListItem(val index: Int, val checked: Boolean?, val text: String)

internal sealed interface RichInlineSegment {
    data class Text(val text: String) : RichInlineSegment
    data class Math(val source: String) : RichInlineSegment
}

/**
 * Pure-Kotlin port of iOS `RichMessageParser`.
 *
 * Block grammar, `containsRichSyntax` heuristics and `splitInlineMath` all follow
 * the Swift implementation line by line. No android.* dependency: host JVM unit
 * tests exercise this object directly.
 */
internal object RichMessageParser {

    // ------------------------------------------------------------------ rich check

    fun containsRichSyntax(source: String): Boolean {
        if (source.isEmpty()) return false
        val markers = listOf("```", "**", "__", "~~", "$$", "\\(", "\\[", "`", "](http")
        for (marker in markers) {
            if (source.contains(marker)) return true
        }
        if (hasInlineDollarMath(source)) return true

        var lineStart = 0
        while (lineStart < source.length) {
            val newline = source.indexOf('\n', lineStart)
            val lineEnd = if (newline < 0) source.length else newline
            val line = source.substring(lineStart, lineEnd)
            // Swift: line.drop(while: { $0 == " " }) -- only ASCII spaces are dropped.
            val trimmed = line.trimStart(' ')
            if (trimmed.startsWith("# ") || trimmed.startsWith("## ") || trimmed.startsWith("### ") ||
                trimmed.startsWith("#### ") || trimmed.startsWith("> ") ||
                trimmed.startsWith("- ") || trimmed.startsWith("* ") ||
                trimmed == "---" || trimmed == "***" || trimmed.startsWith("|")
            ) {
                return true
            }
            val dot = trimmed.indexOf('.')
            if (dot > 0) {
                val before = trimmed.substring(0, dot)
                if (before.all { it.isDigit() } && trimmed.substring(dot + 1).startsWith(" ")) {
                    return true
                }
            }
            if (newline < 0) break
            lineStart = newline + 1
        }
        return false
    }

    /** Port of the Swift `hasInlineDollarMath` helper (no escape handling there either). */
    private fun hasInlineDollarMath(s: String): Boolean {
        var i = 0
        while (i < s.length) {
            if (s[i] == '$') {
                val next = i + 1
                if (next < s.length && s[next] != '$' && !s[next].isWhitespace()) {
                    val close = s.indexOf('$', next)
                    if (close > next) {
                        val beforeClose = s[close - 1]
                        if (!beforeClose.isWhitespace() && s.substring(next, close).indexOf('\n') < 0) {
                            return true
                        }
                    }
                }
            }
            i += 1
        }
        return false
    }

    // ------------------------------------------------------------------ block parse

    fun parseBlocks(source: String): List<RichBlock> {
        val lines = source.split("\n")
        val blocks = mutableListOf<RichBlock>()
        var i = 0

        while (i < lines.size) {
            val line = lines[i]
            val trimmed = line.trim()

            if (trimmed.isEmpty()) {
                i += 1
                continue
            }

            // Fenced code block.
            if (trimmed.startsWith("```")) {
                val lang = trimmed.drop(3).trim().ifEmpty { null }
                val codeLines = mutableListOf<String>()
                i += 1
                while (i < lines.size) {
                    if (lines[i].trim().startsWith("```")) {
                        i += 1
                        break
                    }
                    codeLines.add(lines[i])
                    i += 1
                }
                blocks.add(RichBlock.CodeBlock(lang, codeLines.joinToString("\n")))
                continue
            }

            // Display math block: $$...$$ or \[...\].
            if (trimmed.startsWith("$$") || trimmed.startsWith("\\[")) {
                val isBracket = trimmed.startsWith("\\[")
                val openToken = if (isBracket) "\\[" else "$$"
                val closeToken = if (isBracket) "\\]" else "$$"
                val afterOpen = trimmed.drop(openToken.length)
                val endIndex = afterOpen.indexOf(closeToken)
                if (endIndex >= 0) {
                    val latex = afterOpen.substring(0, endIndex).trim()
                    if (latex.isNotEmpty()) blocks.add(RichBlock.MathBlock(latex))
                    i += 1
                    continue
                }
                val mathLines = mutableListOf<String>()
                if (afterOpen.isNotEmpty()) mathLines.add(afterOpen)
                i += 1
                while (i < lines.size) {
                    val cur = lines[i]
                    val closeIndex = cur.indexOf(closeToken)
                    if (closeIndex >= 0) {
                        val tail = cur.substring(0, closeIndex)
                        if (tail.isNotEmpty()) mathLines.add(tail)
                        i += 1
                        break
                    }
                    mathLines.add(cur)
                    i += 1
                }
                val latex = mathLines.joinToString("\n").trim()
                if (latex.isNotEmpty()) blocks.add(RichBlock.MathBlock(latex))
                continue
            }

            // Thematic break.
            if (trimmed == "---" || trimmed == "***" || trimmed == "___") {
                blocks.add(RichBlock.ThematicBreak)
                i += 1
                continue
            }

            // Heading (iOS parseHeading recognises levels 1...4 only).
            val heading = parseHeading(trimmed)
            if (heading != null) {
                blocks.add(heading)
                i += 1
                continue
            }

            // Blockquote: consecutive ">" lines, stripped and parsed recursively.
            if (trimmed.startsWith(">")) {
                val quoteLines = mutableListOf<String>()
                while (i < lines.size) {
                    val q = lines[i].trim()
                    if (!q.startsWith(">")) break
                    quoteLines.add(q.drop(1).trim())
                    i += 1
                }
                blocks.add(RichBlock.Blockquote(parseBlocks(quoteLines.joinToString("\n"))))
                continue
            }

            // Table: "| header |" followed by a separator line.
            if (trimmed.startsWith("|") && i + 1 < lines.size && isTableSeparator(lines[i + 1])) {
                val headers = splitTableRow(trimmed)
                i += 2
                val rows = mutableListOf<List<String>>()
                while (i < lines.size) {
                    val r = lines[i].trim()
                    if (!r.startsWith("|")) break
                    rows.add(splitTableRow(r))
                    i += 1
                }
                blocks.add(RichBlock.Table(headers, rows))
                continue
            }

            // List (unordered or ordered).
            val firstItem = parseListLine(trimmed)
            if (firstItem != null) {
                val items = mutableListOf(firstItem.item)
                val ordered = firstItem.ordered
                i += 1
                while (i < lines.size) {
                    val next = parseListLine(lines[i].trim()) ?: break
                    if (next.ordered != ordered) break
                    items.add(next.item)
                    i += 1
                }
                blocks.add(RichBlock.ListBlock(ordered, items))
                continue
            }

            // Paragraph: swallow lines until a blank line or another block starts.
            val paraLines = mutableListOf<String>()
            while (i < lines.size) {
                val p = lines[i]
                val pt = p.trim()
                if (pt.isEmpty() || pt.startsWith("```") || pt.startsWith("$$") || pt.startsWith("\\[") ||
                    pt.startsWith(">") || parseHeading(pt) != null || parseListLine(pt) != null ||
                    pt == "---" || pt == "***"
                ) {
                    break
                }
                paraLines.add(p)
                i += 1
            }
            if (paraLines.isNotEmpty()) {
                blocks.add(RichBlock.Paragraph(paraLines.joinToString("\n")))
            } else {
                i += 1
            }
        }
        return blocks
    }

    private fun parseHeading(line: String): RichBlock.Heading? {
        for (level in 4 downTo 1) {
            val prefix = "#".repeat(level) + " "
            if (line.startsWith(prefix)) {
                return RichBlock.Heading(level, line.substring(prefix.length))
            }
        }
        return null
    }

    private fun isTableSeparator(line: String): Boolean {
        val t = line.trim()
        return t.startsWith("|") && t.contains("---") &&
            t.all { it == '|' || it == ':' || it == '-' || it == ' ' }
    }

    private fun splitTableRow(line: String): List<String> {
        var s = line.trim()
        if (s.startsWith("|")) s = s.substring(1)
        if (s.endsWith("|")) s = s.dropLast(1)
        return s.split("|").map { it.trim() }
    }

    private data class ParsedListItem(val ordered: Boolean, val item: RichListItem)

    private fun parseListLine(line: String): ParsedListItem? {
        if (line.startsWith("- [ ] ")) {
            return ParsedListItem(false, RichListItem(0, false, line.substring(6)))
        }
        if (line.startsWith("- [x] ") || line.startsWith("- [X] ")) {
            return ParsedListItem(false, RichListItem(0, true, line.substring(6)))
        }
        if (line.startsWith("- ") || line.startsWith("* ")) {
            return ParsedListItem(false, RichListItem(0, null, line.substring(2)))
        }
        val dot = line.indexOf('.')
        if (dot > 0) {
            val num = line.substring(0, dot).toIntOrNull()
            if (num != null && line.substring(dot + 1).startsWith(" ")) {
                return ParsedListItem(true, RichListItem(num, null, line.substring(dot + 2)))
            }
        }
        return null
    }

    // ------------------------------------------------------------- inline math split

    /**
     * Splits inline math the same way iOS does, with one deliberate addition from
     * the Android brief: a backslash-escaped dollar (`\$`) never opens math.
     * The escaped pair stays in the text segment so the inline-markdown pass can
     * unescape it to a literal dollar.
     */
    fun splitInlineMath(text: String): List<RichInlineSegment> {
        val result = mutableListOf<RichInlineSegment>()
        val buffer = StringBuilder()
        var i = 0
        while (i < text.length) {
            // Escaped dollar: keep both characters in the text buffer; do not
            // consider the dollar as a delimiter.
            if (text[i] == '\\' && i + 1 < text.length && text[i + 1] == '$') {
                buffer.append('\\').append('$')
                i += 2
                continue
            }
            // \( ... \)
            if (text[i] == '\\' && i + 1 < text.length && text[i + 1] == '(') {
                val close = text.indexOf("\\)", i + 2)
                if (close >= 0) {
                    if (buffer.isNotEmpty()) {
                        result.add(RichInlineSegment.Text(buffer.toString()))
                        buffer.clear()
                    }
                    result.add(RichInlineSegment.Math(text.substring(i + 2, close)))
                    i = close + 2
                    continue
                }
            }
            // $ ... $
            if (text[i] == '$') {
                val after = i + 1
                if (after < text.length && text[after] != '$' && !text[after].isWhitespace()) {
                    val close = text.indexOf('$', after)
                    if (close > after && !text[close - 1].isWhitespace() &&
                        text.substring(after, close).indexOf('\n') < 0
                    ) {
                        if (buffer.isNotEmpty()) {
                            result.add(RichInlineSegment.Text(buffer.toString()))
                            buffer.clear()
                        }
                        result.add(RichInlineSegment.Math(text.substring(after, close)))
                        i = close + 1
                        continue
                    }
                }
            }
            buffer.append(text[i])
            i += 1
        }
        if (buffer.isNotEmpty()) result.add(RichInlineSegment.Text(buffer.toString()))
        return result
    }
}
