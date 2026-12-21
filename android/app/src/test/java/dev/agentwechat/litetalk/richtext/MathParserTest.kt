package dev.agentwechat.litetalk.richtext

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Host-JVM tests for the MathParser port. Covers the AST classes, every command
 * family supported by the iOS parser, environments and malformed-input fallbacks.
 */
class MathParserTest {

    private fun t(s: String, italic: Boolean = true) = MathNode.Text(s, italic)
    private fun n(s: String) = MathNode.Number(s)
    private fun o(s: String) = MathNode.Op(s)
    private fun r(vararg xs: MathNode) = MathNode.Row(xs.toList())

    private fun env(style: String, body: String): String =
        "\\begin{" + style + "}" + body + "\\end{" + style + "}"

    @Test
    fun emptySourceIsEmptyRow() {
        assertEquals(MathNode.Row(emptyList()), MathParser.parse(""))
        assertEquals(MathNode.Row(emptyList()), MathParser.parse("   \n  "))
    }

    @Test
    fun plainLettersBecomeItalicText() {
        assertEquals(t("x"), MathParser.parse("x"))
        assertTrue((MathParser.parse("x") as MathNode.Text).italic)
        assertEquals(r(t("a"), t("b")), MathParser.parse("ab"))
    }

    @Test
    fun numbersConsumeDigitsAndDots() {
        assertEquals(n("42"), MathParser.parse("42"))
        assertEquals(n("3.14"), MathParser.parse("3.14"))
        assertEquals(r(n("1"), o("+"), n("2")), MathParser.parse("1+2"))
    }

    @Test
    fun asciiOperatorsAreOpNodes() {
        assertEquals(o("+"), MathParser.parse("+"))
        assertEquals(o("-"), MathParser.parse("-"))
        assertEquals(o("="), MathParser.parse("="))
        assertEquals(o("<"), MathParser.parse("<"))
        assertEquals(o(","), MathParser.parse(","))
        assertEquals(o("("), MathParser.parse("("))
        assertEquals(o(")"), MathParser.parse(")"))
        assertEquals(o("|"), MathParser.parse("|"))
    }

    @Test
    fun relationWithSpaces() {
        assertEquals(r(t("x"), o("="), n("1")), MathParser.parse("x = 1"))
    }

    @Test
    fun bracedGroupIsJustGrouping() {
        assertEquals(t("x"), MathParser.parse("{x}"))
        assertEquals(r(t("x"), o("+"), t("y")), MathParser.parse("{x+y}"))
    }

    @Test
    fun fractionVariants() {
        assertEquals(MathNode.Fraction(n("1"), n("2")), MathParser.parse("\\frac{1}{2}"))
        assertEquals(MathNode.Fraction(t("a"), t("b")), MathParser.parse("\\dfrac{a}{b}"))
        assertEquals(MathNode.Fraction(t("a"), t("b")), MathParser.parse("\\tfrac{a}{b}"))
    }

    @Test
    fun nestedFraction() {
        assertEquals(
            MathNode.Fraction(MathNode.Fraction(n("1"), n("2")), n("3")),
            MathParser.parse("\\frac{\\frac{1}{2}}{3}"),
        )
    }

    @Test
    fun sqrtWithoutIndex() {
        assertEquals(MathNode.Sqrt(null, t("x")), MathParser.parse("\\sqrt{x}"))
        assertEquals(
            MathNode.Sqrt(null, r(t("x"), o("+"), n("1"))),
            MathParser.parse("\\sqrt{x+1}"),
        )
    }

    @Test
    fun sqrtWithOptionalIndex() {
        assertEquals(MathNode.Sqrt(n("3"), t("x")), MathParser.parse("\\sqrt[3]{x}"))
        assertEquals(MathNode.Sqrt(t("n"), t("x")), MathParser.parse("\\sqrt[n]{x}"))
    }

    @Test
    fun superscriptAndSubscript() {
        assertEquals(MathNode.Script(t("x"), n("2"), null), MathParser.parse("x^2"))
        assertEquals(MathNode.Script(t("x"), null, t("i")), MathParser.parse("x_i"))
        assertEquals(MathNode.Script(t("x"), n("2"), t("i")), MathParser.parse("x_i^2"))
        assertEquals(MathNode.Script(t("x"), n("2"), t("i")), MathParser.parse("x^2_i"))
    }

    @Test
    fun bracedScriptArgument() {
        assertEquals(
            MathNode.Script(t("x"), r(n("2"), t("n")), null),
            MathParser.parse("x^{2n}"),
        )
    }

    @Test
    fun sumWithLimitsBecomesBigOp() {
        val expected = MathNode.BigOp(
            symbol = "∑",
            lower = r(t("i"), o("="), n("1")),
            upper = t("n"),
        )
        assertEquals(expected, MathParser.parse("\\sum_{i=1}^{n}"))
        assertEquals(expected, MathParser.parse("\\sum^n_{i=1}"))
    }

    @Test
    fun sumWithInlineFollowingTerm() {
        assertEquals(
            r(
                MathNode.BigOp("∑", r(t("i"), o("="), n("1")), t("n")),
                t("i"),
            ),
            MathParser.parse("\\sum_{i=1}^{n} i"),
        )
    }

    @Test
    fun integralWithLimitsBecomesBigOp() {
        assertEquals(
            MathNode.BigOp("∫", n("0"), n("1")),
            MathParser.parse("\\int_0^1"),
        )
    }

    @Test
    fun bigOpWithoutScriptsStaysOp() {
        assertEquals(o("∑"), MathParser.parse("\\sum"))
        assertEquals(o("∫"), MathParser.parse("\\int"))
    }

    @Test
    fun everyBigOpSymbolIsMapped() {
        val ops = mapOf(
            "sum" to "∑", "prod" to "∏", "coprod" to "∐",
            "int" to "∫", "iint" to "∬", "iiint" to "∭", "oint" to "∮",
            "bigcup" to "⋃", "bigcap" to "⋂", "bigoplus" to "⨁", "bigotimes" to "⨂",
        )
        for ((name, symbol) in ops) assertEquals(o(symbol), MathParser.parse("\\" + name))
    }

    @Test
    fun limScriptBecomesBigOp() {
        assertEquals(
            MathNode.BigOp("lim", r(t("x"), o("→"), n("0")), null),
            MathParser.parse("\\lim_{x \\to 0}"),
        )
        assertEquals(MathNode.BigOp("lim", null, t("n")), MathParser.parse("\\lim^{n}"))
    }

    @Test
    fun otherFunctionNamesAreUprightText() {
        assertEquals(MathNode.Script(t("max", false), null, t("i")), MathParser.parse("\\max_i"))
        assertEquals(r(t("sin", false), t("x")), MathParser.parse("\\sin x"))
        assertEquals(t("lim", false), MathParser.parse("\\lim"))
    }

    @Test
    fun namedSymbols() {
        assertEquals(o("α"), MathParser.parse("\\alpha"))
        assertEquals(o("Γ"), MathParser.parse("\\Gamma"))
        assertEquals(o("≤"), MathParser.parse("\\le"))
        assertEquals(o("≤"), MathParser.parse("\\leq"))
        assertEquals(o("∞"), MathParser.parse("\\infty"))
        assertEquals(o("→"), MathParser.parse("\\to"))
        assertEquals(o("⇒"), MathParser.parse("\\Rightarrow"))
        assertEquals(o("∈"), MathParser.parse("\\in"))
        assertEquals(o("∅"), MathParser.parse("\\emptyset"))
        assertEquals(o("⋯"), MathParser.parse("\\cdots"))
        assertEquals(o("ℓ"), MathParser.parse("\\ell"))
    }

    @Test
    fun spacingCommands() {
        assertEquals(o("  "), MathParser.parse("\\quad"))
        assertEquals(o("    "), MathParser.parse("\\qquad"))
        assertEquals(o(" "), MathParser.parse("\\,"))
        assertEquals(o(" "), MathParser.parse("\\;"))
        assertEquals(o(""), MathParser.parse("\\!"))
    }

    @Test
    fun escapedSpecialCharacters() {
        assertEquals(o("%"), MathParser.parse("\\%"))
        assertEquals(o("{"), MathParser.parse("\\{"))
        assertEquals(o("}"), MathParser.parse("\\}"))
        assertEquals(o("_"), MathParser.parse("\\_"))
        assertEquals(o("$"), MathParser.parse("\\$"))
        assertEquals(o("&"), MathParser.parse("\\&"))
        assertEquals(o("#"), MathParser.parse("\\#"))
    }

    @Test
    fun parenthesisCommandsAreOps() {
        assertEquals(o("("), MathParser.parse("\\("))
        assertEquals(o(")"), MathParser.parse("\\)"))
        assertEquals(o("["), MathParser.parse("\\["))
        assertEquals(o("]"), MathParser.parse("\\]"))
    }

    @Test
    fun doubleBackslashCommandIsNewlineText() {
        assertEquals(t("\n", false), MathParser.parse("\\\\"))
    }

    @Test
    fun unknownCommandBecomesPlainText() {
        assertEquals(t("unknown", false), MathParser.parse("\\unknown"))
        assertEquals(r(t("unknown", false), t("x")), MathParser.parse("\\unknown x"))
    }

    @Test
    fun accentCommands() {
        for (kind in listOf("vec", "hat", "bar", "tilde", "overline", "underline")) {
            assertEquals(MathNode.Accent(kind, t("x")), MathParser.parse("\\" + kind + "{x}"))
        }
    }

    @Test
    fun accentBodyMayBeMultiCharacter() {
        assertEquals(
            MathNode.Accent("vec", r(t("A"), t("B"))),
            MathParser.parse("\\vec{AB}"),
        )
        assertEquals(
            MathNode.Accent("hat", MathNode.Accent("vec", t("x"))),
            MathParser.parse("\\hat{\\vec{x}}"),
        )
    }

    @Test
    fun styledCommands() {
        val styles = listOf("mathrm", "mathbf", "boldsymbol", "mathbb", "mathcal", "mathsf", "mathtt")
        for (style in styles) {
            assertEquals(MathNode.Styled(style, t("x")), MathParser.parse("\\" + style + "{x}"))
        }
        assertEquals(
            MathNode.Styled("mathbf", MathNode.Script(t("x"), n("2"), null)),
            MathParser.parse("\\mathbf{x^2}"),
        )
    }

    @Test
    fun textCommandReadsRawBracedText() {
        assertEquals(t("hello world", false), MathParser.parse("\\text{hello world}"))
        assertEquals(t("a+b", false), MathParser.parse("\\textrm{a+b}"))
        assertEquals(t("a {b} c", false), MathParser.parse("\\text{a {b} c}"))
    }

    @Test
    fun leftRightDelimited() {
        assertEquals(
            MathNode.Delimited("(", ")", t("x")),
            MathParser.parse("\\left( x \\right)"),
        )
        assertEquals(
            MathNode.Delimited("(", ")", MathNode.Fraction(n("1"), n("2"))),
            MathParser.parse("\\left(\\frac{1}{2}\\right)"),
        )
        assertEquals(
            MathNode.Delimited("(", ")", r(t("x"), o("+"), n("1"))),
            MathParser.parse("\\left( x + 1 \\right)"),
        )
        assertEquals(
            MathNode.Delimited("[", "]", t("x")),
            MathParser.parse("\\left[ x \\right]"),
        )
    }

    @Test
    fun leftRightBracesAndInvisibleDotDelimiter() {
        assertEquals(
            MathNode.Delimited("{", "}", t("x")),
            MathParser.parse("\\left\\{ x \\right\\}"),
        )
        assertEquals(
            MathNode.Delimited("", "|", t("x")),
            MathParser.parse("\\left. x \\right|"),
        )
    }

    @Test
    fun leftWithoutRightFallsBackToEmptyDelimiter() {
        assertEquals(
            MathNode.Delimited("(", "", t("x")),
            MathParser.parse("\\left( x"),
        )
    }

    @Test
    fun matrixEnvironmentsProduceMatrixWithStyle() {
        val body = " a & b \\\\ c & d "
        val rows = listOf(listOf(t("a"), t("b")), listOf(t("c"), t("d")))
        for (style in listOf("pmatrix", "bmatrix", "vmatrix", "Bmatrix", "cases", "aligned")) {
            assertEquals(MathNode.Matrix(rows, style), MathParser.parse(env(style, body)))
        }
        assertEquals(MathNode.Matrix(rows, "myEnv"), MathParser.parse(env("myEnv", body)))
    }

    @Test
    fun pmatrixWithNumbers() {
        val ast = MathParser.parse(env("pmatrix", "1 & 2 \\\\ 3 & 4"))
        assertEquals(
            MathNode.Matrix(listOf(listOf(n("1"), n("2")), listOf(n("3"), n("4"))), "pmatrix"),
            ast,
        )
    }

    @Test
    fun emptyEnvironmentProducesEmptyMatrix() {
        assertEquals(MathNode.Matrix(emptyList(), "pmatrix"), MathParser.parse(env("pmatrix", "")))
    }

    @Test
    fun casesWithConditions() {
        val ast = MathParser.parse(env("cases", " x & x > 0 \\\\ -x & x \\le 0 "))
        val expected = MathNode.Matrix(
            listOf(
                listOf(t("x"), r(t("x"), o(">"), n("0"))),
                listOf(r(o("-"), t("x")), r(t("x"), o("≤"), n("0"))),
            ),
            "cases",
        )
        assertEquals(expected, ast)
    }

    @Test
    fun alignedWithAlignmentMarkers() {
        val ast = MathParser.parse(env("aligned", "a &= b \\\\ c &= d"))
        val expected = MathNode.Matrix(
            listOf(
                listOf(t("a"), r(o("="), t("b"))),
                listOf(t("c"), r(o("="), t("d"))),
            ),
            "aligned",
        )
        assertEquals(expected, ast)
    }

    @Test
    fun malformedInputsNeverThrow() {
        val inputs = listOf(
            "\\frac", "\\frac{1", "\\sqrt", "\\sqrt[3", "\\sqrt[3{x}",
            "\\left", "\\left(", "\\left( x", "\\right)", "\\begin", "\\begin{pmatrix}",
            "\\end{pmatrix}", "\\text", "\\mathbf", "\\mathbf{", "\\begin{pmatrix} a & b",
            "\\frac{1}{2", "{", "}", "{{", "x^", "x_", "^", "_", "\\", "\\\\",
            "x^{", "\\quad", "&", "\\begin{cases} a & b", "a \\end{pmatrix}",
        )
        for (src in inputs) {
            val ast = MathParser.parse(src)
            assertNotNull(ast)
        }
    }

    @Test
    fun malformedFallbacksMatchSwiftSemantics() {
        assertEquals(
            MathNode.Fraction(t("", false), t("", false)),
            MathParser.parse("\\frac"),
        )
        assertEquals(MathNode.Sqrt(null, t("", false)), MathParser.parse("\\sqrt"))
        assertEquals(MathNode.Matrix(emptyList(), "pmatrix"), MathParser.parse("\\begin{pmatrix}"))
        assertEquals(MathNode.Delimited("(", "", t("x")), MathParser.parse("\\left( x"))
        assertEquals(MathNode.Row(emptyList()), MathParser.parse("{"))
        assertEquals(MathNode.Row(emptyList()), MathParser.parse("}"))
        assertEquals(MathNode.Script(t("x"), t("", false), null), MathParser.parse("x^"))
        assertEquals(t("\\", false), MathParser.parse("\\"))
    }

    @Test
    fun dotAloneIsPlainText() {
        assertEquals(t(".", false), MathParser.parse("."))
    }

    @Test
    fun deeplyNestedConstructFinishes() {
        val ast = MathParser.parse("\\frac{\\sqrt{x^{2}+1}}{\\sum_{i=1}^{n} i}")
        assertTrue(ast is MathNode.Fraction)
        assertTrue((ast as MathNode.Fraction).numerator is MathNode.Sqrt)
    }
}
