package dev.agentwechat.litetalk.richtext

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM tests for RichMessageParser (no android.* dependencies).
 * Expectations mirror iOS RichMessageParser.swift.
 */
class RichMessageParserTest {

    private fun text(s: String) = RichInlineSegment.Text(s)
    private fun math(s: String) = RichInlineSegment.Math(s)

    // ------------------------------------------------------------------ containsRichSyntax

    @Test
    fun containsRichSyntax_emptyAndPlainAreFalse() {
        assertFalse(RichMessageParser.containsRichSyntax(""))
        assertFalse(RichMessageParser.containsRichSyntax("hello"))
        assertFalse(RichMessageParser.containsRichSyntax("hello\nworld"))
        assertFalse(RichMessageParser.containsRichSyntax("price is 5 dollars"))
    }

    @Test
    fun containsRichSyntax_markdownMarkers() {
        assertTrue(RichMessageParser.containsRichSyntax("a **bold** b"))
        assertTrue(RichMessageParser.containsRichSyntax("__bold__"))
        assertTrue(RichMessageParser.containsRichSyntax("~~strike~~"))
        assertTrue(RichMessageParser.containsRichSyntax("`x`"))
        assertTrue(RichMessageParser.containsRichSyntax("[a](http://example.com)"))
        assertTrue(RichMessageParser.containsRichSyntax("\\(x\\)"))
        assertTrue(RichMessageParser.containsRichSyntax("\\[x\\]"))
        assertTrue(RichMessageParser.containsRichSyntax("\$\$x\$\$"))
    }

    @Test
    fun containsRichSyntax_headingDetectionOnlyCoversLevelsOneToFour() {
        assertTrue(RichMessageParser.containsRichSyntax("# H"))
        assertTrue(RichMessageParser.containsRichSyntax("## H"))
        assertTrue(RichMessageParser.containsRichSyntax("### H"))
        assertTrue(RichMessageParser.containsRichSyntax("#### H"))
        assertFalse(RichMessageParser.containsRichSyntax("##### H"))
        assertFalse(RichMessageParser.containsRichSyntax("###### H"))
        assertFalse(RichMessageParser.containsRichSyntax("#H"))
    }

    @Test
    fun containsRichSyntax_blockPrefixes() {
        assertTrue(RichMessageParser.containsRichSyntax("> quote"))
        assertTrue(RichMessageParser.containsRichSyntax("- item"))
        assertTrue(RichMessageParser.containsRichSyntax("* item"))
        assertTrue(RichMessageParser.containsRichSyntax("---"))
        assertTrue(RichMessageParser.containsRichSyntax("***"))
        assertTrue(RichMessageParser.containsRichSyntax("|a|b|"))
        assertFalse(RichMessageParser.containsRichSyntax(">quote"))
        // iOS marker list contains "__", so a thematic "___" line also trips detection.
        assertTrue(RichMessageParser.containsRichSyntax("___"))
    }

    @Test
    fun containsRichSyntax_orderedListNeedsDigitsDotSpace() {
        assertTrue(RichMessageParser.containsRichSyntax("1. one"))
        assertTrue(RichMessageParser.containsRichSyntax("10. ten"))
        assertFalse(RichMessageParser.containsRichSyntax("1.one"))
        assertFalse(RichMessageParser.containsRichSyntax("a. one"))
        assertFalse(RichMessageParser.containsRichSyntax("1."))
        assertFalse(RichMessageParser.containsRichSyntax("."))
    }

    @Test
    fun containsRichSyntax_leadingSpacesOnly() {
        assertTrue(RichMessageParser.containsRichSyntax("   # indented heading"))
        assertFalse(RichMessageParser.containsRichSyntax("\t# tabbed heading"))
    }

    @Test
    fun containsRichSyntax_inlineDollarRules() {
        assertTrue(RichMessageParser.containsRichSyntax("\$x\$"))
        assertTrue(RichMessageParser.containsRichSyntax("before \$x\$ after"))
        assertFalse(RichMessageParser.containsRichSyntax("\$ x\$"))
        assertFalse(RichMessageParser.containsRichSyntax("\$x \$"))
        assertFalse(RichMessageParser.containsRichSyntax("\$x\ny\$"))
        assertFalse(RichMessageParser.containsRichSyntax("\$5"))
        assertFalse(RichMessageParser.containsRichSyntax("cost \$5 and \$10"))
    }

    @Test
    fun containsRichSyntax_detectsMarkerMidLine() {
        assertTrue(RichMessageParser.containsRichSyntax("prefix **unfinished"))
        assertTrue(RichMessageParser.containsRichSyntax("a stray backtick ` here"))
    }

    @Test
    fun containsRichSyntax_escapedDollarStillTriggersByIOSHeuristic() {
        // iOS hasInlineDollarMath knows nothing about backslash escapes; this mirrors it.
        assertTrue(RichMessageParser.containsRichSyntax("\\\$5 and \\\$6"))
        assertFalse(RichMessageParser.containsRichSyntax("\\\$5 only"))
    }

    // ------------------------------------------------------------------ parseBlocks

    @Test
    fun parseBlocks_emptyInput() {
        assertEquals(emptyList<RichBlock>(), RichMessageParser.parseBlocks(""))
        assertEquals(emptyList<RichBlock>(), RichMessageParser.parseBlocks("\n\n \n"))
    }

    @Test
    fun parseBlocks_headingsLevelsOneToFour() {
        val blocks = RichMessageParser.parseBlocks("# H1\n## H2\n### H3\n#### H4\n##### H5")
        assertEquals(
            listOf(
                RichBlock.Heading(1, "H1"),
                RichBlock.Heading(2, "H2"),
                RichBlock.Heading(3, "H3"),
                RichBlock.Heading(4, "H4"),
                RichBlock.Paragraph("##### H5"),
            ),
            blocks,
        )
    }

    @Test
    fun parseBlocks_paragraphsSplitOnBlankLines() {
        val blocks = RichMessageParser.parseBlocks("first line\nsecond line\n\nthird")
        assertEquals(
            listOf(
                RichBlock.Paragraph("first line\nsecond line"),
                RichBlock.Paragraph("third"),
            ),
            blocks,
        )
    }

    @Test
    fun parseBlocks_paragraphStopsAtHeading() {
        val blocks = RichMessageParser.parseBlocks("text\n# Head\nmore")
        assertEquals(
            listOf(
                RichBlock.Paragraph("text"),
                RichBlock.Heading(1, "Head"),
                RichBlock.Paragraph("more"),
            ),
            blocks,
        )
    }

    @Test
    fun parseBlocks_fencedCodeBlockWithLanguageThenParagraph() {
        val source = "```kotlin\nval a = 1\nval b = 2\n```\n\nAfter"
        val blocks = RichMessageParser.parseBlocks(source)
        assertEquals(
            listOf(
                RichBlock.CodeBlock("kotlin", "val a = 1\nval b = 2"),
                RichBlock.Paragraph("After"),
            ),
            blocks,
        )
    }

    @Test
    fun parseBlocks_fencedCodeWithoutLanguageAndUnclosedFence() {
        assertEquals(
            listOf(RichBlock.CodeBlock(null, "x")),
            RichMessageParser.parseBlocks("```\nx\n```"),
        )
        assertEquals(
            listOf(RichBlock.CodeBlock("py", "x\ny")),
            RichMessageParser.parseBlocks("```py\nx\ny"),
        )
    }

    @Test
    fun parseBlocks_fencePreservesIndentationAndBlankLines() {
        val source = "```\n  indented\n\nlast\n```"
        assertEquals(
            listOf(RichBlock.CodeBlock(null, "  indented\n\nlast")),
            RichMessageParser.parseBlocks(source),
        )
    }

    @Test
    fun parseBlocks_mathBlockSingleLine() {
        assertEquals(
            listOf(RichBlock.MathBlock("a^2")),
            RichMessageParser.parseBlocks("\$\$a^2\$\$"),
        )
    }

    @Test
    fun parseBlocks_mathBlockMultiline() {
        assertEquals(
            listOf(RichBlock.MathBlock("x = 1")),
            RichMessageParser.parseBlocks("\$\$\nx = 1\n\$\$"),
        )
    }

    @Test
    fun parseBlocks_mathBlockBracketForm() {
        assertEquals(
            listOf(RichBlock.MathBlock("a + b")),
            RichMessageParser.parseBlocks("\\[\na + b\n\\]"),
        )
        assertEquals(
            listOf(RichBlock.MathBlock("a + b")),
            RichMessageParser.parseBlocks("\\[a + b\\]"),
        )
    }

    @Test
    fun parseBlocks_mathBlockConsumesTrailingTextAfterCloseToken() {
        assertEquals(
            listOf(RichBlock.MathBlock("x")),
            RichMessageParser.parseBlocks("\$\$x\$\$ trailing"),
        )
    }

    @Test
    fun parseBlocks_emptyMathBlockIgnored() {
        assertEquals(
            listOf(RichBlock.Paragraph("after")),
            RichMessageParser.parseBlocks("\$\$\$\$\nafter"),
        )
    }

    @Test
    fun parseBlocks_thematicBreaks() {
        val blocks = RichMessageParser.parseBlocks("a\n\n---\n\n***\n\n___\n\nb")
        assertEquals(
            listOf(
                RichBlock.Paragraph("a"),
                RichBlock.ThematicBreak,
                RichBlock.ThematicBreak,
                RichBlock.ThematicBreak,
                RichBlock.Paragraph("b"),
            ),
            blocks,
        )
    }

    @Test
    fun parseBlocks_underscoreBreakIsSwallowedByPrecedingParagraphLikeIOS() {
        assertEquals(
            listOf(RichBlock.Paragraph("a\n___")),
            RichMessageParser.parseBlocks("a\n___"),
        )
    }

    @Test
    fun parseBlocks_blockquoteIsParsedRecursively() {
        val blocks = RichMessageParser.parseBlocks("> para\n>\n> - a\n> - b")
        assertEquals(
            listOf(
                RichBlock.Blockquote(
                    listOf(
                        RichBlock.Paragraph("para"),
                        RichBlock.ListBlock(
                            false,
                            listOf(RichListItem(0, null, "a"), RichListItem(0, null, "b")),
                        ),
                    ),
                ),
            ),
            blocks,
        )
    }

    @Test
    fun parseBlocks_nestedBlockquote() {
        assertEquals(
            listOf(RichBlock.Blockquote(listOf(RichBlock.Blockquote(listOf(RichBlock.Paragraph("inner")))))),
            RichMessageParser.parseBlocks("> > inner"),
        )
    }

    @Test
    fun parseBlocks_blockquoteEndsAtBlankLine() {
        assertEquals(
            listOf(RichBlock.Blockquote(listOf(RichBlock.Paragraph("q"))), RichBlock.Paragraph("after")),
            RichMessageParser.parseBlocks("> q\n\nafter"),
        )
    }

    @Test
    fun parseBlocks_unorderedListFlattensNestedIndentLikeIOS() {
        val blocks = RichMessageParser.parseBlocks("- a\n- b\n  - nested")
        assertEquals(
            listOf(
                RichBlock.ListBlock(
                    false,
                    listOf(
                        RichListItem(0, null, "a"),
                        RichListItem(0, null, "b"),
                        RichListItem(0, null, "nested"),
                    ),
                ),
            ),
            blocks,
        )
    }

    @Test
    fun parseBlocks_taskListItems() {
        val blocks = RichMessageParser.parseBlocks("- [ ] todo\n- [x] done\n- [X] DONE")
        assertEquals(
            listOf(
                RichBlock.ListBlock(
                    false,
                    listOf(
                        RichListItem(0, false, "todo"),
                        RichListItem(0, true, "done"),
                        RichListItem(0, true, "DONE"),
                    ),
                ),
            ),
            blocks,
        )
    }

    @Test
    fun parseBlocks_orderedList() {
        val blocks = RichMessageParser.parseBlocks("1. one\n2. two\n10. ten")
        assertEquals(
            listOf(
                RichBlock.ListBlock(
                    true,
                    listOf(
                        RichListItem(1, null, "one"),
                        RichListItem(2, null, "two"),
                        RichListItem(10, null, "ten"),
                    ),
                ),
            ),
            blocks,
        )
    }

    @Test
    fun parseBlocks_listsSplitWhenOrderedFlagChanges() {
        val blocks = RichMessageParser.parseBlocks("1. one\n- a\n* b\n2. two")
        assertEquals(
            listOf(
                RichBlock.ListBlock(true, listOf(RichListItem(1, null, "one"))),
                RichBlock.ListBlock(
                    false,
                    listOf(RichListItem(0, null, "a"), RichListItem(0, null, "b")),
                ),
                RichBlock.ListBlock(true, listOf(RichListItem(2, null, "two"))),
            ),
            blocks,
        )
    }

    @Test
    fun parseBlocks_listStopsAtParagraph() {
        assertEquals(
            listOf(
                RichBlock.ListBlock(false, listOf(RichListItem(0, null, "a"))),
                RichBlock.Paragraph("plain"),
            ),
            RichMessageParser.parseBlocks("- a\nplain"),
        )
    }

    @Test
    fun parseBlocks_table() {
        val source = "| Name | Score |\n| --- | ---: |\n| Ada | 10 |\n| Bob | 7 |\n\ntail"
        assertEquals(
            listOf(
                RichBlock.Table(
                    headers = listOf("Name", "Score"),
                    rows = listOf(listOf("Ada", "10"), listOf("Bob", "7")),
                ),
                RichBlock.Paragraph("tail"),
            ),
            RichMessageParser.parseBlocks(source),
        )
    }

    @Test
    fun parseBlocks_tableTrimsCells() {
        val source = "|  A | B  |\n| :--- | ---: |\n| x |  |"
        assertEquals(
            listOf(RichBlock.Table(listOf("A", "B"), listOf(listOf("x", "")))),
            RichMessageParser.parseBlocks(source),
        )
    }

    @Test
    fun parseBlocks_tableNeedsSeparatorRow() {
        assertEquals(
            listOf(RichBlock.Paragraph("| A | B |\n| C | D |")),
            RichMessageParser.parseBlocks("| A | B |\n| C | D |"),
        )
    }

    @Test
    fun parseBlocks_mixedDocument() {
        val source = listOf(
            "# Title",
            "Hello **world**.",
            "",
            "- one",
            "- [x] two",
            "",
            "```kt",
            "val x = 1",
            "```",
            "",
            "\$\$",
            "x^2",
            "\$\$",
            "",
            "> quote",
            "",
            "| A | B |",
            "| --- | --- |",
            "| 1 | 2 |",
            "",
            "---",
            "after",
        ).joinToString("\n")
        assertEquals(
            listOf(
                RichBlock.Heading(1, "Title"),
                RichBlock.Paragraph("Hello **world**."),
                RichBlock.ListBlock(
                    false,
                    listOf(RichListItem(0, null, "one"), RichListItem(0, true, "two")),
                ),
                RichBlock.CodeBlock("kt", "val x = 1"),
                RichBlock.MathBlock("x^2"),
                RichBlock.Blockquote(listOf(RichBlock.Paragraph("quote"))),
                RichBlock.Table(listOf("A", "B"), listOf(listOf("1", "2"))),
                RichBlock.ThematicBreak,
                RichBlock.Paragraph("after"),
            ),
            RichMessageParser.parseBlocks(source),
        )
    }

    @Test
    fun parseBlocks_trailingNewlinesIgnored() {
        assertEquals(listOf(RichBlock.Paragraph("a")), RichMessageParser.parseBlocks("a\n\n\n"))
    }

    @Test
    fun parseBlocks_malformedInputsDoNotThrow() {
        val inputs = listOf("```", "\$\$", "\\[", ">", "|", "| --- |", "-", "1.", "\n\n\n")
        for (s in inputs) {
            RichMessageParser.parseBlocks(s)
        }
        assertEquals(listOf(RichBlock.CodeBlock(null, "")), RichMessageParser.parseBlocks("```"))
    }

    // ------------------------------------------------------------------ splitInlineMath

    @Test
    fun splitInlineMath_emptyInputIsEmptyList() {
        assertEquals(emptyList<RichInlineSegment>(), RichMessageParser.splitInlineMath(""))
    }

    @Test
    fun splitInlineMath_plainTextIsSingleTextSegment() {
        assertEquals(listOf(text("hello")), RichMessageParser.splitInlineMath("hello"))
    }

    @Test
    fun splitInlineMath_basicDollar() {
        assertEquals(
            listOf(text("before "), math("x^2"), text(" after")),
            RichMessageParser.splitInlineMath("before \$x^2\$ after"),
        )
    }

    @Test
    fun splitInlineMath_multipleSegments() {
        assertEquals(
            listOf(math("a"), text(" and "), math("b")),
            RichMessageParser.splitInlineMath("\$a\$ and \$b\$"),
        )
    }

    @Test
    fun splitInlineMath_parenthesisDelimiters() {
        assertEquals(
            listOf(text("A "), math("x + 1"), text(" B")),
            RichMessageParser.splitInlineMath("A \\(x + 1\\) B"),
        )
    }

    @Test
    fun splitInlineMath_parenthesisDelimitersMaySpanNewlines() {
        assertEquals(
            listOf(math("a\nb")),
            RichMessageParser.splitInlineMath("\\(a\nb\\)"),
        )
    }

    @Test
    fun splitInlineMath_unclosedIsText() {
        assertEquals(listOf(text("a \$b")), RichMessageParser.splitInlineMath("a \$b"))
        assertEquals(listOf(text("a \\(x")), RichMessageParser.splitInlineMath("a \\(x"))
    }

    @Test
    fun splitInlineMath_rejectsWhitespaceAdjacentToDollar() {
        assertEquals(listOf(text("\$ x\$")), RichMessageParser.splitInlineMath("\$ x\$"))
        assertEquals(listOf(text("\$x \$")), RichMessageParser.splitInlineMath("\$x \$"))
    }

    @Test
    fun splitInlineMath_rejectsAcrossNewline() {
        assertEquals(
            listOf(text("a \$x\ny\$ b")),
            RichMessageParser.splitInlineMath("a \$x\ny\$ b"),
        )
    }

    @Test
    fun splitInlineMath_doubleDollarSplitsIntoTwoDelimiters() {
        assertEquals(
            listOf(text("\$"), math("x"), text("\$")),
            RichMessageParser.splitInlineMath("\$\$x\$\$"),
        )
    }

    @Test
    fun splitInlineMath_escapedDollarDoesNotOpenMath() {
        assertEquals(
            listOf(text("\\\$5 and \\\$6")),
            RichMessageParser.splitInlineMath("\\\$5 and \\\$6"),
        )
        assertEquals(
            listOf(text("\\\$5 and "), math("x")),
            RichMessageParser.splitInlineMath("\\\$5 and \$x\$"),
        )
    }

    @Test
    fun splitInlineMath_emptyAndLoneDollarNeverMatch() {
        assertEquals(listOf(text("\$\$")), RichMessageParser.splitInlineMath("\$\$"))
        assertEquals(listOf(text("\$")), RichMessageParser.splitInlineMath("\$"))
    }

    @Test
    fun splitInlineMath_adjacentTextAndMath() {
        assertEquals(
            listOf(text("a"), math("x"), text("b")),
            RichMessageParser.splitInlineMath("a\$x\$b"),
        )
    }
}
