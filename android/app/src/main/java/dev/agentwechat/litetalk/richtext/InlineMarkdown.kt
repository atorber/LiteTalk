package dev.agentwechat.litetalk.richtext

/**
 * A small, dependency-free inline markdown parser tailored to the iOS
 * `AttributedString(markdown:interpretedSyntax: .inlineOnlyPreservingWhitespace)`
 * behaviour used by RichMessageContentView.
 *
 * Supported: **bold**, *italic* / _italic_, ***both***, `code`, ~~strike~~,
 * [label](url), ![alt](url) (alt text), <https://autolinks> and backslash escapes.
 * Unmatched markers stay literal. Output is plain text plus [InlineMarkdownSpan]
 * ranges over that text.
 */
internal data class InlineMarkdownSpan(
    val start: Int,
    val end: Int,
    val bold: Boolean = false,
    val italic: Boolean = false,
    val strikethrough: Boolean = false,
    val code: Boolean = false,
    val link: String? = null,
)

internal data class InlineMarkdownResult(
    val text: String,
    val spans: List<InlineMarkdownSpan>,
)

internal object InlineMarkdownParser {
    fun parse(source: String): InlineMarkdownResult {
        val builder = Builder(source)
        builder.parseRange(0, source.length, Style())
        return InlineMarkdownResult(builder.out.toString(), builder.spans.toList())
    }

    private data class Style(
        val bold: Boolean = false,
        val italic: Boolean = false,
        val strikethrough: Boolean = false,
        val code: Boolean = false,
        val link: String? = null,
    )

    private data class ClosingRun(val start: Int, val length: Int)
    private data class LinkMatch(val labelStart: Int, val labelEnd: Int, val url: String, val end: Int)
    private data class AutoLink(val text: String, val url: String, val end: Int)

    private const val ESCAPABLE = "!\"#$%&'()*+,-./:;<=>?@[\\]^_`{|}~"

    private class Builder(private val source: String) {
        val out = StringBuilder()
        val spans = mutableListOf<InlineMarkdownSpan>()

        private fun emit(text: String, style: Style) {
            if (text.isEmpty()) return
            val start = out.length
            out.append(text)
            val end = out.length
            if (style != Style()) {
                spans.add(
                    InlineMarkdownSpan(
                        start = start,
                        end = end,
                        bold = style.bold,
                        italic = style.italic,
                        strikethrough = style.strikethrough,
                        code = style.code,
                        link = style.link,
                    )
                )
            }
        }

        fun parseRange(from: Int, to: Int, style: Style) {
            var i = from
            var plainStart = from

            fun flush(upTo: Int) {
                if (upTo > plainStart) emit(source.substring(plainStart, upTo), style)
            }

            while (i < to) {
                val c = source[i]
                if (c == '\\') {
                    if (i + 1 < to && ESCAPABLE.indexOf(source[i + 1]) >= 0) {
                        flush(i)
                        emit(source.substring(i + 1, i + 2), style)
                        i += 2
                        plainStart = i
                    } else {
                        i += 1
                    }
                } else if (c == '`') {
                    var run = 0
                    while (i + run < to && source[i + run] == '`') run += 1
                    val close = findCodeSpanClose(i + run, to, run)
                    if (close >= 0) {
                        flush(i)
                        var content = source.substring(i + run, close)
                        if (content.length >= 2 && content.first() == ' ' && content.last() == ' ' &&
                            content.any { it != ' ' }
                        ) {
                            content = content.substring(1, content.length - 1)
                        }
                        emit(content, style.copy(code = true))
                        i = close + run
                        plainStart = i
                    } else {
                        i += run
                    }
                } else if (c == '[') {
                    val link = parseLink(i, to)
                    if (link != null) {
                        flush(i)
                        parseRange(link.labelStart, link.labelEnd, style.copy(link = link.url))
                        i = link.end
                        plainStart = i
                    } else {
                        i += 1
                    }
                } else if (c == '!' && i + 1 < to && source[i + 1] == '[') {
                    val link = parseLink(i + 1, to)
                    if (link != null) {
                        flush(i)
                        parseRange(link.labelStart, link.labelEnd, style)
                        i = link.end
                        plainStart = i
                    } else {
                        i += 1
                    }
                } else if (c == '<') {
                    val auto = parseAutolink(i, to)
                    if (auto != null) {
                        flush(i)
                        emit(auto.text, style.copy(link = auto.url))
                        i = auto.end
                        plainStart = i
                    } else {
                        i += 1
                    }
                } else if (c == '*' || c == '_' || c == '~') {
                    var fullRun = 0
                    while (i + fullRun < to && source[i + fullRun] == c) fullRun += 1
                    val run = if (c == '~') fullRun.coerceAtMost(2) else fullRun.coerceAtMost(3)
                    if (c == '~' && run < 2) {
                        i += fullRun
                        continue
                    }
                    val after = i + run
                    val precededByWord = i > from && source[i - 1].isLetterOrDigit()
                    val canOpen = after < to && !source[after].isWhitespace() &&
                        (c != '_' || !precededByWord)
                    if (!canOpen) {
                        i += run
                        continue
                    }
                    val closing = findClosingEmphasis(after, to, c, run)
                    if (closing == null) {
                        i += run
                        continue
                    }
                    flush(i)
                    val contentEnd = closing.start + (closing.length - run)
                    val child = when (c) {
                        '~' -> style.copy(strikethrough = true)
                        else -> when {
                            run >= 3 -> style.copy(bold = true, italic = true)
                            run == 2 -> style.copy(bold = true)
                            else -> style.copy(italic = true)
                        }
                    }
                    parseRange(after, contentEnd, child)
                    i = closing.start + closing.length
                    plainStart = i
                } else {
                    i += 1
                }
            }
            flush(to)
        }

        private fun findCodeSpanClose(start: Int, to: Int, run: Int): Int {
            var j = start
            while (j < to) {
                if (source[j] == '`') {
                    var len = 0
                    while (j + len < to && source[j + len] == '`') len += 1
                    if (len == run) return j
                    j += len
                } else {
                    j += 1
                }
            }
            return -1
        }

        /**
         * Pick the first closing run whose length equals the opener, else fall back to
         * the first longer run (taking its trailing [run] chars as the delimiter).
         */
        private fun findClosingEmphasis(start: Int, to: Int, ch: Char, run: Int): ClosingRun? {
            var firstLonger: ClosingRun? = null
            var j = start
            while (j < to) {
                if (source[j] == ch) {
                    var len = 0
                    while (j + len < to && source[j + len] == ch) len += 1
                    val prevOk = j > start && !source[j - 1].isWhitespace()
                    val nextOk = ch != '_' || j + len >= to || !source[j + len].isLetterOrDigit()
                    if (prevOk && nextOk && len >= run) {
                        if (len == run) return ClosingRun(j, len)
                        if (firstLonger == null) firstLonger = ClosingRun(j, len)
                    }
                    j += len
                } else {
                    j += 1
                }
            }
            return firstLonger
        }

        private fun parseLink(bracket: Int, to: Int): LinkMatch? {
            if (bracket >= to || source[bracket] != '[') return null
            var depth = 0
            var j = bracket
            while (j < to) {
                val c = source[j]
                if (c == '\\' && j + 1 < to) {
                    j += 2
                    continue
                }
                if (c == '[') {
                    depth += 1
                } else if (c == ']') {
                    depth -= 1
                    if (depth == 0) break
                }
                j += 1
            }
            if (j >= to || source[j] != ']') return null
            if (j + 1 >= to || source[j + 1] != '(') return null
            var k = j + 2
            var parenDepth = 1
            while (k < to) {
                val c = source[k]
                if (c == '\\' && k + 1 < to) {
                    k += 2
                    continue
                }
                if (c == '(') {
                    parenDepth += 1
                } else if (c == ')') {
                    parenDepth -= 1
                    if (parenDepth == 0) break
                }
                k += 1
            }
            if (k >= to || source[k] != ')') return null
            val raw = source.substring(j + 2, k).trim()
            val url: String
            if (raw.startsWith("<")) {
                val close = raw.indexOf('>')
                url = if (close > 0) raw.substring(1, close) else raw
            } else {
                val space = raw.indexOfFirst { it == ' ' || it == '\t' || it == '\n' }
                url = if (space >= 0) raw.substring(0, space) else raw
            }
            return LinkMatch(bracket + 1, j, unescape(url), k + 1)
        }

        private fun parseAutolink(start: Int, to: Int): AutoLink? {
            val close = source.indexOf('>', start + 1)
            if (close < 0 || close >= to) return null
            val inner = source.substring(start + 1, close)
            if (inner.isEmpty() || inner.any { it.isWhitespace() || it == '<' }) return null
            if (inner.contains('@') && !inner.contains(':')) {
                return AutoLink(inner, "mailto:" + inner, close + 1)
            }
            val colon = inner.indexOf(':')
            if (colon < 2) return null
            val scheme = inner.substring(0, colon)
            if (!scheme.first().isLetter()) return null
            if (!scheme.all { it.isLetterOrDigit() || it == '+' || it == '-' || it == '.' }) return null
            return AutoLink(inner, inner, close + 1)
        }
    }

    private fun unescape(text: String): String {
        if (!text.contains('\\')) return text
        val sb = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == '\\' && i + 1 < text.length && ESCAPABLE.indexOf(text[i + 1]) >= 0) {
                sb.append(text[i + 1])
                i += 2
            } else {
                sb.append(c)
                i += 1
            }
        }
        return sb.toString()
    }
}
