package dev.agentwechat.litetalk.richtext

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckBox
import androidx.compose.material.icons.filled.CheckBoxOutlineBlank
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.agentwechat.litetalk.i18n.tr
import dev.agentwechat.litetalk.pyui.PyTheme

/**
 * Compose port of iOS `RichMessageContentView`.
 *
 * The caller integrates this composable for message bodies that look rich. When the
 * source has no rich syntax at all (same heuristic as iOS `computeContainsRichSyntax`),
 * it degrades to a plain body-styled Text, which is byte-for-byte the old rendering.
 */
@Composable
internal fun RichMessageContentView(
    source: String,
    modifier: Modifier = Modifier,
    color: Color = LocalContentColor.current,
) {
    if (!RichMessageParser.containsRichSyntax(source)) {
        Text(text = source, modifier = modifier, color = color, style = PyTheme.type.body)
        return
    }
    val blocks = remember(source) { RichMessageParser.parseBlocks(source) }
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        for (block in blocks) {
            RichBlockView(block, color)
        }
    }
}

@Composable
private fun RichBlockView(block: RichBlock, color: Color) {
    when (block) {
        is RichBlock.Heading -> {
            val base = when (block.level) {
                1 -> PyTheme.type.headline.copy(fontSize = 20.sp, lineHeight = 25.sp, fontWeight = FontWeight.Bold)
                2 -> PyTheme.type.headline.copy(fontWeight = FontWeight.Bold)
                3 -> PyTheme.type.subheadline.copy(fontWeight = FontWeight.Bold)
                else -> PyTheme.type.footnote.copy(fontWeight = FontWeight.Bold)
            }
            InlineContent(block.text, base, color)
        }
        is RichBlock.Paragraph -> InlineContent(block.text, PyTheme.type.body, color)
        is RichBlock.CodeBlock -> CodeBlockView(block, color)
        is RichBlock.MathBlock -> MathBlockView(block.source, color)
        is RichBlock.Blockquote -> BlockquoteView(block, color)
        is RichBlock.ListBlock -> ListBlockView(block, color)
        is RichBlock.Table -> TableBlockView(block, color)
        RichBlock.ThematicBreak -> HorizontalDivider(
            color = color.copy(alpha = 0.18f),
            thickness = 0.5.dp,
        )
    }
}

// --------------------------------------------------------------------------- code block

@Composable
private fun CodeBlockView(block: RichBlock.CodeBlock, color: Color) {
    val type = PyTheme.type
    val accent = PyTheme.colors.accent
    val clipboard = LocalClipboardManager.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(color.copy(alpha = 0.06f))
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = block.language ?: "code",
                modifier = Modifier.weight(1f),
                style = type.caption2.copy(fontFamily = FontFamily.Monospace),
                color = color.copy(alpha = 0.6f),
            )
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(4.dp))
                    .clickable { clipboard.setText(AnnotatedString(block.code)) }
                    .padding(horizontal = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Icon(
                    imageVector = Icons.Filled.ContentCopy,
                    contentDescription = null,
                    tint = accent,
                    modifier = Modifier.size(11.dp),
                )
                Text(
                    text = tr("复制"),
                    style = type.caption2,
                    color = accent,
                )
            }
        }
        Box(modifier = Modifier.horizontalScroll(rememberScrollState())) {
            Text(
                text = block.code,
                style = type.caption.copy(fontFamily = FontFamily.Monospace),
                color = color,
            )
        }
    }
}

// --------------------------------------------------------------------------- math block

@Composable
private fun MathBlockView(source: String, color: Color) {
    Box(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .background(color.copy(alpha = 0.04f)),
        ) {
            MathFormulaView(
                latex = source,
                displayMode = true,
                fontSize = 16f,
                color = color,
            )
        }
    }
}

// --------------------------------------------------------------------------- blockquote

@Composable
private fun BlockquoteView(block: RichBlock.Blockquote, color: Color) {
    val barColor = PyTheme.colors.tintTeal
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(color.copy(alpha = 0.04f))
            .drawBehind {
                val barWidth = 3.dp.toPx()
                val barTop = 4.dp.toPx()
                val barHeight = (size.height - 8.dp.toPx()).coerceAtLeast(0f)
                drawRoundRect(
                    color = barColor.copy(alpha = 0.6f),
                    topLeft = Offset(6.dp.toPx(), barTop),
                    size = Size(barWidth, barHeight),
                    cornerRadius = CornerRadius(2.dp.toPx()),
                )
            }
            .padding(start = 17.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        for (child in block.children) {
            RichBlockView(child, color)
        }
    }
}

// --------------------------------------------------------------------------- list

@Composable
private fun ListBlockView(block: RichBlock.ListBlock, color: Color) {
    val type = PyTheme.type
    val colors = PyTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        for (item in block.items) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (item.checked != null) {
                    Icon(
                        imageVector = if (item.checked) Icons.Filled.CheckBox else Icons.Filled.CheckBoxOutlineBlank,
                        contentDescription = null,
                        tint = if (item.checked) colors.tintTeal else color.copy(alpha = 0.6f),
                        modifier = Modifier.padding(top = 3.dp).size(15.dp),
                    )
                } else {
                    Text(
                        text = if (block.ordered) item.index.toString() + "." else "\u2022",
                        style = type.subheadline.copy(fontWeight = FontWeight.SemiBold),
                        color = color.copy(alpha = 0.6f),
                    )
                }
                Box(modifier = Modifier.weight(1f)) {
                    InlineContent(item.text, type.body, color)
                }
            }
        }
    }
}

// --------------------------------------------------------------------------- table

@Composable
private fun TableBlockView(block: RichBlock.Table, color: Color) {
    val type = PyTheme.type
    val shape = RoundedCornerShape(8.dp)
    val dividerColor = color.copy(alpha = 0.14f)
    Box(modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
        Column(
            modifier = Modifier
                .clip(shape)
                .border(1.dp, dividerColor, shape),
        ) {
            Row {
                for (header in block.headers) {
                    Box(
                        modifier = Modifier
                            .defaultMinSize(minWidth = 72.dp)
                            .background(color.copy(alpha = 0.08f))
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                    ) {
                        InlineContent(header, type.caption.copy(fontWeight = FontWeight.Bold), color)
                    }
                }
            }
            block.rows.forEachIndexed { rowIndex, row ->
                HorizontalDivider(color = dividerColor, thickness = 0.5.dp)
                Row {
                    for (cell in row) {
                        Box(
                            modifier = Modifier
                                .defaultMinSize(minWidth = 72.dp)
                                .background(
                                    if (rowIndex % 2 == 1) color.copy(alpha = 0.03f) else Color.Transparent,
                                )
                                .padding(horizontal = 8.dp, vertical = 5.dp),
                        ) {
                            InlineContent(cell, type.caption, color)
                        }
                    }
                }
            }
        }
    }
}

// --------------------------------------------------------------------------- inline

@Composable
private fun InlineContent(raw: String, style: TextStyle, color: Color) {
    val segments = remember(raw) { RichMessageParser.splitInlineMath(raw) }
    val onlyText = segments.size == 1 && segments[0] is RichInlineSegment.Text
    if (segments.isEmpty() || onlyText) {
        InlineMarkdownText(
            raw = (segments.firstOrNull() as? RichInlineSegment.Text)?.text ?: raw,
            style = style,
            color = color,
        )
        return
    }
    FlowInlineLayout(
        spacing = 2.dp,
        lineSpacing = 4.dp,
        modifier = Modifier.fillMaxWidth(),
    ) {
        for (segment in segments) {
            when (segment) {
                is RichInlineSegment.Text -> InlineMarkdownText(segment.text, style, color)
                is RichInlineSegment.Math -> MathFormulaView(
                    latex = segment.source,
                    displayMode = false,
                    fontSize = 15f,
                    modifier = Modifier.padding(horizontal = 2.dp),
                    color = color,
                )
            }
        }
    }
}

@Composable
private fun InlineMarkdownText(raw: String, style: TextStyle, color: Color) {
    val accent = PyTheme.colors.accent
    val parsed = remember(raw) { InlineMarkdownParser.parse(raw) }
    val annotated = remember(parsed, accent, color) { buildInlineAnnotated(parsed, accent, color) }
    Text(text = annotated, style = style, color = color)
}

private fun buildInlineAnnotated(result: InlineMarkdownResult, accent: Color, textColor: Color): AnnotatedString {
    val builder = AnnotatedString.Builder(result.text)
    for (span in result.spans) {
        val decorations = ArrayList<TextDecoration>(2)
        if (span.strikethrough) decorations.add(TextDecoration.LineThrough)
        if (span.link != null) decorations.add(TextDecoration.Underline)
        val decoration = if (decorations.isEmpty()) null else TextDecoration.combine(decorations)
        val spanStyle = SpanStyle(
            color = if (span.link != null) accent else Color.Unspecified,
            fontWeight = if (span.bold) FontWeight.Bold else null,
            fontStyle = if (span.italic) FontStyle.Italic else null,
            fontFamily = if (span.code) FontFamily.Monospace else null,
            textDecoration = decoration,
            background = if (span.code) textColor.copy(alpha = 0.08f) else Color.Unspecified,
        )
        builder.addStyle(spanStyle, span.start, span.end)
        val link = span.link
        if (link != null) {
            builder.addLink(LinkAnnotation.Url(link), span.start, span.end)
        }
    }
    return builder.toAnnotatedString()
}

/**
 * iOS `FlowInlineLayout`: lays inline children out left-to-right, wrapping when the
 * next child would overflow the available width (the trailing spacing counts), then
 * vertically centers each child inside its row.
 */
@Composable
private fun FlowInlineLayout(
    spacing: Dp,
    lineSpacing: Dp,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Layout(content = content, modifier = modifier) { measurables, constraints ->
        val hSpacing = spacing.roundToPx()
        val vSpacing = lineSpacing.roundToPx()
        val maxWidth = constraints.maxWidth
        val placeables = measurables.map { it.measure(Constraints(maxWidth = maxWidth)) }

        val rowIndices = ArrayList<MutableList<Int>>()
        val rowWidths = ArrayList<Int>()
        val rowHeights = ArrayList<Int>()
        var current = ArrayList<Int>()
        var currentWidth = 0
        var currentHeight = 0
        for (i in placeables.indices) {
            val p = placeables[i]
            if (current.isNotEmpty() && maxWidth != Constraints.Infinity && currentWidth + p.width > maxWidth) {
                rowIndices.add(current)
                rowWidths.add(currentWidth)
                rowHeights.add(currentHeight)
                current = ArrayList()
                currentWidth = 0
                currentHeight = 0
            }
            current.add(i)
            currentWidth += p.width + hSpacing
            if (p.height > currentHeight) currentHeight = p.height
        }
        if (current.isNotEmpty()) {
            rowIndices.add(current)
            rowWidths.add(currentWidth)
            rowHeights.add(currentHeight)
        }

        var widest = 0
        for (w in rowWidths) if (w > widest) widest = w
        val contentWidth = if (maxWidth != Constraints.Infinity) widest.coerceAtMost(maxWidth) else widest
        var totalHeight = 0
        for (r in rowIndices.indices) {
            totalHeight += rowHeights[r]
            if (r != rowIndices.lastIndex) totalHeight += vSpacing
        }
        val layoutWidth = contentWidth.coerceIn(constraints.minWidth, constraints.maxWidth)
        val layoutHeight = totalHeight.coerceIn(constraints.minHeight, constraints.maxHeight)
        layout(layoutWidth, layoutHeight) {
            var y = 0
            for (r in rowIndices.indices) {
                var x = 0
                val rowHeight = rowHeights[r]
                for (i in rowIndices[r]) {
                    val p = placeables[i]
                    val dy = y + (rowHeight - p.height) / 2
                    p.placeRelative(x, dy)
                    x += p.width + hSpacing
                }
                y += rowHeight + vSpacing
            }
        }
    }
}
