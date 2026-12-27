/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.agent

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import java.net.URI
import net.ankio.theme.AnkioTheme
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
                '`' -> withStyle(SpanStyle(fontFamily = FontFamily.Monospace, background = codeBackground)) { append(groups[1]) }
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

@Composable
private fun RichText(value: String, style: TextStyle, color: Color, modifier: Modifier = Modifier) {
    val colors = AnkioTheme.design.colors
    val rich = remember(value, colors) { markdownInline(value, colors.accent, colors.accentSoft) }
    ThemeText(rich, style, color, modifier)
}

@Composable
internal fun AgentMarkdownText(
    value: String,
    style: TextStyle = AnkioTheme.design.type.body,
    color: Color = AnkioTheme.design.colors.text,
    modifier: Modifier = Modifier,
) {
    val d = AnkioTheme.design
    val blocks = remember(value) { parseMarkdown(value) }
    val plain = blocks.singleOrNull() as? MarkdownBlock.Paragraph
    if (plain != null) {
        RichText(plain.value, style, color, modifier)
        return
    }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (block in blocks) {
            when (block) {
                is MarkdownBlock.Paragraph -> RichText(block.value, style, color)
                is MarkdownBlock.Heading -> {
                    val title = when (block.level) {
                        1 -> d.type.subPageTitle
                        2 -> d.type.cardTitle
                        else -> d.type.rowTitle.copy(fontWeight = FontWeight.Bold)
                    }
                    RichText(block.value, title, color)
                }
                is MarkdownBlock.ListItem -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ThemeText(block.marker, style, d.colors.accent)
                    RichText(block.value, style, color, Modifier.weight(1f))
                }
                is MarkdownBlock.Quote -> RichText(block.value, style, color, Modifier.fillMaxWidth()
                    .background(d.colors.accentSoft).drawBehind {
                        drawLine(d.colors.accent, Offset.Zero, Offset(0f, size.height), 4.dp.toPx())
                    }.padding(horizontal = 12.dp, vertical = 8.dp))
                MarkdownBlock.Divider -> Box(Modifier.fillMaxWidth().height(1.dp).background(d.colors.line))
                is MarkdownBlock.Code -> ThemeText(block.value, d.type.body.copy(fontFamily = FontFamily.Monospace),
                    d.colors.text, Modifier.fillMaxWidth().background(d.colors.bg, RoundedCornerShape(12.dp))
                        .testTag("agent:code").horizontalScroll(rememberScrollState()).padding(12.dp))
                is MarkdownBlock.Table -> MarkdownTable(block)
                is MarkdownBlock.Chart -> AgentChartCard(block.json, block.complete)
            }
        }
    }
}

@Composable
private fun MarkdownTable(table: MarkdownBlock.Table) {
    val d = AnkioTheme.design
    // 各行共用列宽，长文在单元格内换行。整张表共用一个水平滚动位置。
    val widths = remember(table) {
        table.alignments.indices.map { col ->
            (table.rows.maxOf { it[col].length } * 14 + 24).coerceIn(88, 224).dp
        }
    }
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
        .testTag("agent:table").horizontalScroll(rememberScrollState()).width(widths.sumOf { it.value.toInt() }.dp)) {
        table.rows.forEachIndexed { index, row ->
            val background = when {
                index == 0 -> d.colors.accentSoft
                index % 2 == 1 -> d.colors.card
                else -> d.colors.bg
            }
            if (index > 0) Box(Modifier.fillMaxWidth().height(1.dp).background(d.colors.line))
            Row(Modifier.fillMaxWidth().background(background)) {
                row.forEachIndexed { column, text ->
                    val style = d.type.body.copy(textAlign = table.alignments[column],
                        fontWeight = if (index == 0) FontWeight.Bold else FontWeight.Normal)
                    RichText(text, style, d.colors.text, Modifier.width(widths[column]).padding(10.dp))
                }
            }
        }
    }
}
