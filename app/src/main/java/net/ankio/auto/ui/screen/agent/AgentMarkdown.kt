/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.agent

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import java.net.URI
import net.ankio.auto.R
import net.ankio.theme.AnkioTheme
import net.ankio.theme.DesignColors
import net.ankio.theme.compat.ThemeText

internal sealed interface MarkdownBlock {
    data class Paragraph(val value: String) : MarkdownBlock
    data class Heading(val level: Int, val value: String) : MarkdownBlock
    data class ListItem(val marker: String, val value: String) : MarkdownBlock
    data class Quote(val value: String) : MarkdownBlock
    data object Divider : MarkdownBlock
    data class Code(val value: String) : MarkdownBlock
    data class Chart(val json: String, val complete: Boolean) : MarkdownBlock
    data class Table(val rows: List<List<String>>, val alignments: List<TextAlign>) : MarkdownBlock
}

private val heading = Regex("""(#{1,3})\s+(.+)""")
private val listItem = Regex("""([-+*]|\d+[.)])\s+(.+)""")
private val tableRule = Regex(""":?-+:?""")
private fun cells(line: String) = line.trim().removePrefix("|").removeSuffix("|").split('|').map { it.trim() }

/** 仅由完整的分隔行启动表格。保留未写完的普通段落，下一次增量到达再解析。 */
internal fun parseMarkdown(value: String): List<MarkdownBlock> = buildList {
    val lines = value.lines()
    val paragraph = mutableListOf<String>()
    fun flush() {
        if (paragraph.isNotEmpty()) {
            add(MarkdownBlock.Paragraph(paragraph.joinToString("\n")))
            paragraph.clear()
        }
    }
    var i = 0
    while (i < lines.size) {
        val line = lines[i++].trim()
        val next = lines.getOrNull(i).orEmpty()
        val title = heading.matchEntire(line)
        val item = listItem.matchEntire(line)
        val rules = if ('|' in line && '|' in next) cells(next) else emptyList()
        val table = rules.isNotEmpty() && rules.all(tableRule::matches) && cells(line).size == rules.size
        val block = when {
            line.isBlank() -> null
            line.startsWith("```") -> {
                val start = i
                while (i < lines.size && lines[i].trim() != "```") i++
                val data = lines.subList(start, i).joinToString("\n")
                val closed = i < lines.size
                if (closed) i++
                if (line.drop(3).trim().equals("chart", ignoreCase = true)) MarkdownBlock.Chart(data, closed)
                else MarkdownBlock.Code(data)
            }
            table -> {
                i++
                val rows = mutableListOf(cells(line))
                while (i < lines.size && '|' in lines[i]) {
                    val row = cells(lines[i])
                    if (row.size != rules.size) break
                    rows.add(row)
                    i++
                }
                MarkdownBlock.Table(rows, rules.map {
                    when {
                        it.startsWith(':') && it.endsWith(':') -> TextAlign.Center
                        it.endsWith(':') -> TextAlign.End
                        else -> TextAlign.Start
                    }
                })
            }
            line == "---" -> MarkdownBlock.Divider
            line.startsWith('>') -> MarkdownBlock.Quote(line.drop(1).trimStart())
            title != null -> MarkdownBlock.Heading(title.groupValues[1].length, title.groupValues[2])
            item != null -> MarkdownBlock.ListItem(item.groupValues[1].let { if (it.length == 1) "•" else it }, item.groupValues[2])
            else -> {
                paragraph.add(lines[i - 1])
                continue
            }
        }
        flush()
        if (block != null) add(block)
    }
    flush()
}

private val inlineMarkup = Regex("""`([^`\n]+)`|\*\*([^*\n]+)\*\*|(?<!\*)\*([^*\n]+)\*(?!\*)|~~([^~\n]+)~~|\[([^\]\n]+)\]\(([^)\s]+)\)""")

private fun webLink(url: String): Boolean {
    val uri = runCatching { URI(url) }.getOrNull() ?: return false
    return (uri.scheme.equals("https", true) || uri.scheme.equals("http", true)) &&
        !uri.host.isNullOrBlank() && uri.rawUserInfo == null
}

internal fun markdownInline(text: String, accent: Color, codeBackground: Color): AnnotatedString =
    buildAnnotatedString {
        var start = 0
        for (match in inlineMarkup.findAll(text)) {
            append(text, start, match.range.first)
            val groups = match.groupValues
            when (match.value.first()) {
                '`' -> withStyle(SpanStyle(fontFamily = FontFamily.Monospace, fontSize = 0.92.em, background = codeBackground)) {
                    append(groups[1])
                }
                '~' -> withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) { append(groups[4]) }
                '*' -> if (groups[2].isNotEmpty()) withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(groups[2]) }
                    else withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { append(groups[3]) }
                '[' -> {
                    val url = groups[6]
                    if (webLink(url)) {
                        val link = SpanStyle(color = accent, textDecoration = TextDecoration.Underline)
                        withLink(LinkAnnotation.Url(url, TextLinkStyles(style = link))) { append(groups[5]) }
                    } else append(match.value)
                }
            }
            start = match.range.last + 1
        }
        append(text, start, text.length)
    }

private val DesignColors.inlineCodeBackground: Color
    get() = if (card.luminance() < 0.5f) Color.White.copy(alpha = 0.09f) else Color.Black.copy(alpha = 0.06f)

@Composable
private fun RichText(value: String, style: TextStyle, color: Color, modifier: Modifier = Modifier) {
    val colors = AnkioTheme.design.colors
    val rich = remember(value, colors) { markdownInline(value, colors.accent, colors.inlineCodeBackground) }
    ThemeText(rich, style, color, modifier)
}

@Composable
internal fun AgentMarkdownText(
    value: String,
    style: TextStyle = AnkioTheme.design.type.body,
    color: Color = AnkioTheme.design.colors.text,
    modifier: Modifier = Modifier,
    assistant: Boolean = false,
) {
    val d = AnkioTheme.design
    val blocks = remember(value) { parseMarkdown(value) }
    val plain = blocks.singleOrNull() as? MarkdownBlock.Paragraph
    if (!assistant && plain != null) {
        RichText(plain.value, style, color, modifier)
        return
    }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for ((index, block) in blocks.withIndex()) {
            if (index == 0 && assistant && (block is MarkdownBlock.Paragraph || block is MarkdownBlock.Heading)) {
                Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                    AssistantMark()
                    if (block is MarkdownBlock.Paragraph) {
                        RichText(block.value, style, color, Modifier.weight(1f).padding(vertical = 5.dp))
                    } else {
                        block as MarkdownBlock.Heading
                        RichText(block.value, headingStyle(block.level), color, Modifier.weight(1f).padding(top = 3.dp))
                    }
                }
                continue
            }
            when (block) {
                is MarkdownBlock.Paragraph -> RichText(block.value, style, color)
                is MarkdownBlock.Heading -> RichText(block.value, headingStyle(block.level), color)
                is MarkdownBlock.ListItem -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ThemeText(block.marker, style, d.colors.accent)
                    RichText(block.value, style, color, Modifier.weight(1f))
                }
                is MarkdownBlock.Quote -> RichText(block.value, style, color, Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(6.dp)).background(d.colors.tonal).drawBehind {
                        drawLine(d.colors.accent, Offset.Zero, Offset(0f, size.height), 4.dp.toPx())
                    }.padding(horizontal = 12.dp, vertical = 8.dp))
                MarkdownBlock.Divider -> Box(Modifier.fillMaxWidth().height(1.dp).background(d.colors.line))
                is MarkdownBlock.Code -> ThemeText(block.value, d.type.body.copy(fontFamily = FontFamily.Monospace),
                    d.colors.text, Modifier.fillMaxWidth().background(d.colors.tonalLow, RoundedCornerShape(14.dp))
                        .testTag("agent:code").horizontalScroll(rememberScrollState()).padding(12.dp))
                is MarkdownBlock.Table -> {
                    // 同一分析的表与图共用一张卡片，各自保留独立的横向滚动区。
                    val chart = blocks.getOrNull(index + 1) as? MarkdownBlock.Chart
                    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(d.dimens.cardRadius)).background(d.colors.card)) {
                        val data = chart?.let { rememberChart(it.json, it.complete) }
                        MarkdownTable(block, data)
                        if (chart != null) ChartContent(data, chart.complete)
                    }
                }
                is MarkdownBlock.Chart -> if (blocks.getOrNull(index - 1) !is MarkdownBlock.Table) {
                    AgentChartCard(block.json, block.complete)
                }
            }
        }
    }
}

@Composable
private fun headingStyle(level: Int): TextStyle = when (level) {
    1 -> AnkioTheme.design.type.subPageTitle
    2 -> AnkioTheme.design.type.cardTitle
    else -> AnkioTheme.design.type.rowTitle.copy(fontWeight = FontWeight.Bold)
}

private fun numericCell(value: String): Double? =
    value.replace('−', '-').filterNot { it.isWhitespace() || it in ",¥￥\$€£元%" }.toDoubleOrNull()

@Composable
private fun MarkdownTable(table: MarkdownBlock.Table, chart: ChartData?) {
    val d = AnkioTheme.design
    val body = d.type.pageSubtitle.copy(fontFeatureSettings = "tnum", fontWeight = FontWeight.Normal)
    val header = body.copy(fontWeight = FontWeight.Bold)
    val rows = remember(table, d.colors) {
        val background = d.colors.inlineCodeBackground
        table.rows.map { row -> row.map { markdownInline(it, d.colors.accent, background) } }
    }
    val alignments = remember(rows, table.alignments) {
        table.alignments.mapIndexed { col, alignment ->
            val values = rows.drop(1).map { it[col].text }.filter { it.isNotBlank() }
            if (alignment == TextAlign.Start && values.isNotEmpty() && values.all { numericCell(it) != null || it == "—" }) TextAlign.End
            else alignment
        }
    }
    // 表图可能并非同一组数据，只有标签与金额都一致时才标记峰值。
    val peak = remember(chart, rows) {
        if (chart?.type == "bar" && chart.series.size == 1) {
            val max = chart.values.max()
            if (max <= 0.0) return@remember 0
            val label = chart.labels[chart.values.indexOf(max)]
            rows.drop(1).indexOfFirst { row ->
                row.first().text == label && row.drop(1).any { numericCell(it.text) == max }
            } + 1
        } else 0
    }
    val measurer = rememberTextMeasurer()
    // 以实际渲染的富文本而非 Markdown 源码长度分配列宽。过长的正文在单元格内换行。
    val measured = remember(rows, measurer, body, header, peak) {
        alignments.indices.map { col ->
            rows.indices.maxOf { i ->
                measurer.measure(rows[i][col], if (i == 0 || i == peak) header else body, softWrap = false).size.width
            }
        }
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val density = LocalDensity.current
        val widths = with(density) { measured.map { it.coerceIn(24.dp.roundToPx(), 224.dp.roundToPx()) } }
        val padding = with(density) {
            if (widths.sum() + 2 * 8.dp.roundToPx() * widths.size <= constraints.maxWidth) 8.dp else 4.dp
        }
        val paddingPx = with(density) { padding.roundToPx() }
        val padded = widths.map { it + 2 * paddingPx }
        val minimum = padded.sum()
        val viewport = maxWidth
        val scroll = if (minimum > constraints.maxWidth) rememberScrollState() else null
        Column {
            // 首次测量前 maxValue 为 Int.MAX_VALUE，只有实际可滚动时才提示。
            if (scroll != null && scroll.maxValue in 1 until Int.MAX_VALUE) ThemeText(
                stringResource(R.string.agent_table_swipe), d.type.caption.copy(textAlign = TextAlign.End),
                d.colors.muted, Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 5.dp).testTag("agent:table:hint"),
            )
            val pan = if (scroll == null) Modifier else Modifier.horizontalScroll(scroll)
            Box(Modifier.fillMaxWidth().testTag("agent:table").then(pan)) {
                // 横滚容器内按整张表的宽度分配列权重；短表仍铺满卡片。
                Column(Modifier.widthIn(min = viewport).width(with(density) { minimum.toDp() })) {
                    rows.forEachIndexed { index, row ->
                        val background = when {
                            index == 0 -> d.colors.tonal
                            index == peak -> d.colors.accentSoft
                            index % 2 == 0 -> d.colors.tonalLow.copy(alpha = .6f)
                            else -> d.colors.card
                        }
                        Row(Modifier.fillMaxWidth().background(background), verticalAlignment = Alignment.CenterVertically) {
                            row.forEachIndexed { col, text ->
                                val style = if (index == 0 || index == peak) header else body
                                val tint = when {
                                    index == 0 -> d.colors.muted
                                    index == peak -> d.colors.accent
                                    else -> d.colors.text
                                }
                                ThemeText(text, style.copy(textAlign = alignments[col]), tint,
                                    Modifier.weight(padded[col].toFloat()).padding(horizontal = padding, vertical = 6.dp))
                            }
                        }
                    }
                }
            }
        }
    }
}
