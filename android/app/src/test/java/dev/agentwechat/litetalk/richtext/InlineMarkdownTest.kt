package dev.agentwechat.litetalk.richtext

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Host-JVM tests for the inline markdown subset used by RichMessageContentView
 * (bold / italic / code / strikethrough / link / autolink / escapes).
 */
class InlineMarkdownTest {

    private fun parse(s: String) = InlineMarkdownParser.parse(s)

    @Test
    fun plainTextIsPreservedWithNoSpans() {
        assertEquals("hello  world", parse("hello  world").text)
        assertEquals(emptyList<InlineMarkdownSpan>(), parse("hello  world").spans)
        assertEquals("line1\nline2", parse("line1\nline2").text)
        assertEquals(emptyList<InlineMarkdownSpan>(), parse("line1\nline2").spans)
        assertEquals("", parse("").text)
        assertEquals(emptyList<InlineMarkdownSpan>(), parse("").spans)
    }

    @Test
    fun boldWithDoubleAsterisks() {
        val r = parse("a **bold** b")
        assertEquals("a bold b", r.text)
        assertEquals(listOf(InlineMarkdownSpan(2, 6, bold = true)), r.spans)
    }

    @Test
    fun italicWithSingleAsterisk() {
        val r = parse("*em*")
        assertEquals("em", r.text)
        assertEquals(listOf(InlineMarkdownSpan(0, 2, italic = true)), r.spans)
    }

    @Test
    fun italicWithUnderscore() {
        val r = parse("_em_")
        assertEquals("em", r.text)
        assertEquals(listOf(InlineMarkdownSpan(0, 2, italic = true)), r.spans)
    }

    @Test
    fun tripleAsterisksAreBoldAndItalic() {
        val r = parse("***both***")
        assertEquals("both", r.text)
        assertEquals(listOf(InlineMarkdownSpan(0, 4, bold = true, italic = true)), r.spans)
    }

    @Test
    fun doubleUnderscoreIsBold() {
        val r = parse("__bold__")
        assertEquals("bold", r.text)
        assertEquals(listOf(InlineMarkdownSpan(0, 4, bold = true)), r.spans)
    }

    @Test
    fun doubleTildeIsStrikethrough() {
        val r = parse("~~gone~~")
        assertEquals("gone", r.text)
        assertEquals(listOf(InlineMarkdownSpan(0, 4, strikethrough = true)), r.spans)
    }

    @Test
    fun singleTildeIsNotStrikethrough() {
        val r = parse("~x~")
        assertEquals("~x~", r.text)
        assertEquals(emptyList<InlineMarkdownSpan>(), r.spans)
    }

    @Test
    fun inlineCodeSpan() {
        val r = parse("use `x + y` here")
        assertEquals("use x + y here", r.text)
        assertEquals(listOf(InlineMarkdownSpan(4, 9, code = true)), r.spans)
    }

    @Test
    fun inlineCodeHidesEmphasisMarkers() {
        val r = parse("`**no**`")
        assertEquals("**no**", r.text)
        assertEquals(listOf(InlineMarkdownSpan(0, 6, code = true)), r.spans)
    }

    @Test
    fun doubleBacktickCodeSpanMayContainSingleBacktick() {
        val r = parse("``a ` b``")
        assertEquals("a ` b", r.text)
        assertEquals(listOf(InlineMarkdownSpan(0, 5, code = true)), r.spans)
    }

    @Test
    fun link() {
        val r = parse("[site](https://example.com)")
        assertEquals("site", r.text)
        assertEquals(
            listOf(InlineMarkdownSpan(0, 4, link = "https://example.com")),
            r.spans,
        )
    }

    @Test
    fun linkLabelMayBeBold() {
        val r = parse("[**bold**](https://e.com)")
        assertEquals("bold", r.text)
        assertEquals(
            listOf(InlineMarkdownSpan(0, 4, bold = true, link = "https://e.com")),
            r.spans,
        )
    }

    @Test
    fun imageRendersAltText() {
        val r = parse("![alt](https://e.com/a.png)")
        assertEquals("alt", r.text)
        assertEquals(emptyList<InlineMarkdownSpan>(), r.spans)
    }

    @Test
    fun angleBracketUrlAutolink() {
        val r = parse("<https://example.com>")
        assertEquals("https://example.com", r.text)
        assertEquals(
            listOf(InlineMarkdownSpan(0, 19, link = "https://example.com")),
            r.spans,
        )
    }

    @Test
    fun angleBracketEmailAutolinkAddsMailto() {
        val r = parse("<a@b.com>")
        assertEquals("a@b.com", r.text)
        assertEquals(
            listOf(InlineMarkdownSpan(0, 7, link = "mailto:a@b.com")),
            r.spans,
        )
    }

    @Test
    fun backslashEscapesPunctuation() {
        val r = parse("\\*not italic\\*")
        assertEquals("*not italic*", r.text)
        assertEquals(emptyList<InlineMarkdownSpan>(), r.spans)
        val d = parse("\\$5")
        assertEquals("$5", d.text)
        assertEquals(emptyList<InlineMarkdownSpan>(), d.spans)
    }

    @Test
    fun unmatchedBoldOpenerStaysLiteral() {
        val r = parse("**oops")
        assertEquals("**oops", r.text)
        assertEquals(emptyList<InlineMarkdownSpan>(), r.spans)
    }

    @Test
    fun asterisksSurroundedBySpacesAreLiteral() {
        val r = parse("2 * 3 * 4")
        assertEquals("2 * 3 * 4", r.text)
        assertEquals(emptyList<InlineMarkdownSpan>(), r.spans)
    }

    @Test
    fun multipleSpansAfterTextRemoval() {
        val r = parse("a **b** c *d* e")
        assertEquals("a b c d e", r.text)
        assertEquals(
            listOf(
                InlineMarkdownSpan(2, 3, bold = true),
                InlineMarkdownSpan(6, 7, italic = true),
            ),
            r.spans,
        )
    }

    @Test
    fun emphasisMayNest() {
        val r = parse("**bold _italic_**")
        assertEquals("bold italic", r.text)
        assertEquals(2, r.spans.size)
        assertTrue(r.spans[0].bold && !r.spans[0].italic)
        assertTrue(r.spans[1].bold && r.spans[1].italic)
        assertEquals("bold ", r.text.substring(r.spans[0].start, r.spans[0].end))
        assertEquals("italic", r.text.substring(r.spans[1].start, r.spans[1].end))
    }

    @Test
    fun intrawordUnderscoreIsNotEmphasis() {
        val r = parse("snake_case_name")
        assertEquals("snake_case_name", r.text)
        assertEquals(emptyList<InlineMarkdownSpan>(), r.spans)
    }

    @Test
    fun linkUrlMayContainBalancedParentheses() {
        val r = parse("[doc](https://en.wikipedia.org/wiki/A_(b))")
        assertEquals("doc", r.text)
        assertEquals(1, r.spans.size)
        assertEquals("https://en.wikipedia.org/wiki/A_(b)", r.spans[0].link)
    }

    @Test
    fun linkTitleIsStrippedFromUrl() {
        val r = parse("[label](https://a.com \"Title\")")
        assertEquals("label", r.text)
        assertEquals("https://a.com", r.spans[0].link)
    }

    @Test
    fun unmatchedBacktickIsLiteral() {
        val r = parse("`oops")
        assertEquals("`oops", r.text)
        assertEquals(emptyList<InlineMarkdownSpan>(), r.spans)
    }

    @Test
    fun unmatchedBracketIsLiteral() {
        val r = parse("text with [unclosed link")
        assertEquals("text with [unclosed link", r.text)
        assertEquals(emptyList<InlineMarkdownSpan>(), r.spans)
    }

    @Test
    fun codeAndBoldTogether() {
        val r = parse("`code` and **bold**")
        assertEquals("code and bold", r.text)
        assertEquals(
            listOf(
                InlineMarkdownSpan(0, 4, code = true),
                InlineMarkdownSpan(9, 13, bold = true),
            ),
            r.spans,
        )
    }

    @Test
    fun escapedBracketsAreLiteral() {
        val r = parse("\\[x\\]")
        assertEquals("[x]", r.text)
        assertEquals(emptyList<InlineMarkdownSpan>(), r.spans)
    }
}
