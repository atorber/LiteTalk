package dev.agentwechat.litetalk.richtext

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Compose port of iOS MathFormulaView.
 *
 * The tree layout mirrors the SwiftUI view hierarchy (serif text, fraction
 * rules, sqrt overline, script offsets, big operators, accents, matrix
 * delimiters) using plain Text/Row/Column primitives only.
 */
@Composable
internal fun MathFormulaView(
    latex: String,
    displayMode: Boolean = false,
    fontSize: Float = 16f,
    modifier: Modifier = Modifier,
    color: Color = LocalContentColor.current,
) {
    val ast = remember(latex) { MathParser.parse(latex) }
    if (displayMode) {
        Box(
            modifier = modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            contentAlignment = Alignment.Center,
        ) {
            Box(modifier = Modifier.padding(vertical = 4.dp, horizontal = 6.dp)) {
                MathNodeView(ast, fontSize + 1f, displayMode = true, color = color)
            }
        }
    } else {
        Box(modifier = modifier) {
            MathNodeView(ast, fontSize, displayMode = false, color = color)
        }
    }
}

private const val SPACED_OPERATORS = "=≠≤≥≈≡+-×÷→⇒⇔∈⊂"

@Composable
private fun MathText(
    text: String,
    fontSize: Float,
    color: Color,
    italic: Boolean = false,
    fontWeight: FontWeight = FontWeight.Normal,
) {
    Text(
        text = text,
        style = TextStyle(
            color = color,
            fontSize = fontSize.sp,
            fontFamily = FontFamily.Serif,
            fontWeight = fontWeight,
            fontStyle = if (italic) FontStyle.Italic else FontStyle.Normal,
        ),
        softWrap = false,
    )
}

@Composable
private fun MathRule(color: Color) {
    Box(Modifier.fillMaxWidth().height(1.dp).background(color.copy(alpha = 0.85f)))
}

@Composable
private fun MathNodeView(
    node: MathNode,
    fontSize: Float,
    displayMode: Boolean,
    color: Color,
    fontWeight: FontWeight = FontWeight.Normal,
) {
    when (node) {
        is MathNode.Text -> MathText(node.text, fontSize, color, italic = node.italic, fontWeight = fontWeight)
        is MathNode.Number -> MathText(node.text, fontSize, color, fontWeight = fontWeight)
        is MathNode.Op -> {
            val symbol = if (SPACED_OPERATORS.contains(node.symbol)) " " + node.symbol + " " else node.symbol
            MathText(symbol, fontSize, color, fontWeight = fontWeight)
        }
        is MathNode.Row -> Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(1.5.dp),
        ) {
            for (child in node.children) MathNodeView(child, fontSize, displayMode, color, fontWeight)
        }
        is MathNode.Fraction -> {
            val childSize = maxOf(11f, fontSize * 0.84f)
            Column(
                modifier = Modifier.width(IntrinsicSize.Max),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                MathNodeView(node.numerator, childSize, displayMode = false, color = color, fontWeight = fontWeight)
                MathRule(color)
                MathNodeView(node.denominator, childSize, displayMode = false, color = color, fontWeight = fontWeight)
            }
        }
        is MathNode.Sqrt -> Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(1.dp),
        ) {
            node.index?.let { index ->
                Box(Modifier.offset(y = (-fontSize * 0.28f).dp)) {
                    MathNodeView(index, maxOf(9f, fontSize * 0.58f), false, color, fontWeight)
                }
            }
            MathText("√", fontSize * 1.18f, color, fontWeight = FontWeight.Light)
            Column(
                modifier = Modifier.width(IntrinsicSize.Max),
                verticalArrangement = Arrangement.spacedBy(1.dp),
            ) {
                MathRule(color)
                Box(Modifier.padding(horizontal = 2.dp)) {
                    MathNodeView(node.body, fontSize, displayMode = false, color = color, fontWeight = fontWeight)
                }
            }
        }
        is MathNode.Script -> Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(1.dp),
        ) {
            MathNodeView(node.base, fontSize, displayMode, color, fontWeight)
            Column(verticalArrangement = Arrangement.spacedBy(0.dp)) {
                node.sup?.let { sup ->
                    Box(Modifier.offset(y = (-fontSize * 0.18f).dp)) {
                        MathNodeView(sup, maxOf(9f, fontSize * 0.68f), false, color, fontWeight)
                    }
                }
                node.sub?.let { sub ->
                    Box(Modifier.offset(y = (fontSize * 0.16f).dp)) {
                        MathNodeView(sub, maxOf(9f, fontSize * 0.68f), false, color, fontWeight)
                    }
                }
            }
        }
        is MathNode.BigOp -> BigOpView(node, fontSize, displayMode, color, fontWeight)
        is MathNode.Accent -> AccentView(node, fontSize, displayMode, color, fontWeight)
        is MathNode.Styled -> {
            val weight = if (node.style == "mathbf" || node.style == "boldsymbol") FontWeight.Bold else FontWeight.Normal
            MathNodeView(node.body, fontSize, displayMode, color, weight)
        }
        is MathNode.Delimited -> Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            if (node.left.isNotEmpty()) MathText(node.left, fontSize * 1.2f, color, fontWeight = fontWeight)
            MathNodeView(node.body, fontSize, displayMode, color, fontWeight)
            if (node.right.isNotEmpty()) MathText(node.right, fontSize * 1.2f, color, fontWeight = fontWeight)
        }
        is MathNode.Matrix -> MatrixView(node, fontSize, displayMode, color, fontWeight)
    }
}

@Composable
private fun BigOpView(
    node: MathNode.BigOp,
    fontSize: Float,
    displayMode: Boolean,
    color: Color,
    fontWeight: FontWeight,
) {
    if (displayMode) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(1.dp),
        ) {
            node.upper?.let { upper ->
                MathNodeView(upper, maxOf(10f, fontSize * 0.66f), false, color, fontWeight)
            }
            MathText(node.symbol, if (node.symbol == "lim") fontSize else fontSize * 1.45f, color, fontWeight = fontWeight)
            node.lower?.let { lower ->
                MathNodeView(lower, maxOf(10f, fontSize * 0.66f), false, color, fontWeight)
            }
        }
    } else {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(1.dp),
        ) {
            MathText(node.symbol, fontSize * 1.15f, color, fontWeight = fontWeight)
            Column {
                node.upper?.let { upper ->
                    MathNodeView(upper, maxOf(9f, fontSize * 0.62f), false, color, fontWeight)
                }
                node.lower?.let { lower ->
                    MathNodeView(lower, maxOf(9f, fontSize * 0.62f), false, color, fontWeight)
                }
            }
        }
    }
}

@Composable
private fun AccentView(
    node: MathNode.Accent,
    fontSize: Float,
    displayMode: Boolean,
    color: Color,
    fontWeight: FontWeight,
) {
    when (node.kind) {
        "underline" -> Column(
            modifier = Modifier.width(IntrinsicSize.Max),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(0.dp),
        ) {
            MathNodeView(node.body, fontSize, displayMode, color, fontWeight)
            MathRule(color)
        }
        "overline" -> Column(
            modifier = Modifier.width(IntrinsicSize.Max),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(0.dp),
        ) {
            MathRule(color)
            MathNodeView(node.body, fontSize, displayMode, color, fontWeight)
        }
        else -> Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(0.dp),
        ) {
            val mark = when (node.kind) {
                "vec" -> "→"
                "hat" -> "ˆ"
                "tilde" -> "˜"
                else -> "¯"
            }
            MathText(mark, maxOf(9f, fontSize * 0.65f), color, fontWeight = fontWeight)
            MathNodeView(node.body, fontSize, displayMode, color, fontWeight)
        }
    }
}

@Composable
private fun MatrixView(
    node: MathNode.Matrix,
    fontSize: Float,
    displayMode: Boolean,
    color: Color,
    fontWeight: FontWeight,
) {
    val left: String
    val right: String
    when (node.style) {
        "pmatrix" -> { left = "("; right = ")" }
        "bmatrix" -> { left = "["; right = "]" }
        "vmatrix" -> { left = "|"; right = "|" }
        "Bmatrix" -> { left = "{"; right = "}" }
        "cases" -> { left = "{"; right = "" }
        else -> { left = ""; right = "" }
    }
    val leading = node.style == "cases" || node.style == "aligned"
    val delimiterSize = fontSize * maxOf(1, node.rows.size) * 0.9f
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (left.isNotEmpty()) MathText(left, delimiterSize, color, fontWeight = FontWeight.ExtraLight)
        Column(
            horizontalAlignment = if (leading) Alignment.Start else Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            for (row in node.rows) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    for (cell in row) {
                        MathNodeView(cell, maxOf(12f, fontSize * 0.92f), false, color, fontWeight)
                    }
                }
            }
        }
        if (right.isNotEmpty()) MathText(right, delimiterSize, color, fontWeight = FontWeight.ExtraLight)
    }
}
