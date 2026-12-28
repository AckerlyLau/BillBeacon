/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.agent

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.google.gson.JsonElement
import com.google.gson.JsonParser
import java.math.BigDecimal
import java.util.Locale
import net.ankio.auto.R
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeText
import kotlin.math.max
import kotlin.math.min

internal data class ChartSeries(val name: String, val values: List<Double>)
internal data class ChartData(
    val type: String,
    val title: String,
    val labels: List<String>,
    val series: List<ChartSeries>,
    val unit: String,
) {
    val values get() = series.first().values
    fun amount(number: Double) = BigDecimal.valueOf(number).stripTrailingZeros().toPlainString() + unit
}

internal fun parseChart(json: String): ChartData? = runCatching {
    val chart = JsonParser.parseString(json).asJsonObject
    val type = chart.get("type").asString
    require(type in setOf("pie", "bar", "line", "rank"))
    val labels = chart.getAsJsonArray("labels").map {
        require(it.isJsonPrimitive && (it.asJsonPrimitive.isString || it.asJsonPrimitive.isNumber))
        it.asString.also { label -> require(label.isNotBlank()) }
    }
    require(labels.size in 1..366)
    fun numbers(element: JsonElement): List<Double> {
        val values = element.asJsonArray
        require(values.size() == labels.size)
        return values.map {
            require(it.asJsonPrimitive.isNumber)
            it.asDouble.also { value -> require(value.isFinite()) }
        }
    }
    require(chart.has("series") != chart.has("values"))
    val series = if (chart.has("series")) {
        chart.getAsJsonArray("series").map {
            val item = it.asJsonObject
            val name = item.get("name").asString
            require(name.isNotBlank())
            ChartSeries(name, numbers(item.get("values")))
        }
    } else listOf(ChartSeries("", numbers(chart.get("values"))))
    require(series.size in 1..2)
    if (type == "pie" || type == "rank") {
        val values = series.single().values
        val total = values.sum()
        require(total.isFinite() && total > 0 && values.all { it >= 0 })
    } else {
        val values = series.flatMap { it.values }
        require((values.max() - values.min()).isFinite())
    }
    ChartData(type, chart.get("title")?.asString.orEmpty(), labels, series, chart.get("unit")?.asString.orEmpty())
}.getOrNull()

@Composable
internal fun rememberChart(json: String, complete: Boolean): ChartData? =
    remember(json, complete) { if (complete) parseChart(json) else null }

@Composable
internal fun AgentChartCard(json: String, complete: Boolean) {
    ChartContent(rememberChart(json, complete), complete)
}

@Composable
internal fun ChartContent(chart: ChartData?, complete: Boolean) {
    val d = AnkioTheme.design
    val tag = if (complete) chart?.type ?: "invalid" else "loading"
    Column(Modifier.fillMaxWidth().testTag("agent:chart:$tag")
        .background(d.colors.card, RoundedCornerShape(d.dimens.cardRadius)).padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (chart == null) {
            ThemeText(stringResource(if (complete) R.string.agent_chart_invalid else R.string.agent_chart_loading),
                d.type.body, d.colors.muted)
            return@Column
        }
        if (chart.title.isNotBlank()) ThemeText(chart.title, d.type.cardTitle, d.colors.text)
        val palette = List(8, d.colors::chartColor)
        when (chart.type) {
            "pie" -> PieChart(chart, palette)
            "rank" -> Ranking(chart)
            else -> TrendChart(chart, palette)
        }
    }
}

private fun percentage(value: Double, total: Double) = String.format(Locale.getDefault(), "%.1f%%", value / total * 100)

@Composable
private fun PieChart(chart: ChartData, palette: List<Color>) {
    val d = AnkioTheme.design
    val total = chart.values.sumOf { BigDecimal.valueOf(it) }.toDouble()
    val amount = chart.amount(total)
    val totalLabel = stringResource(R.string.agent_chart_total)
    val measurer = rememberTextMeasurer()
    val fits = with(LocalDensity.current) {
        val width = 96.dp.roundToPx()
        val title = measurer.measure(totalLabel, d.type.caption).size
        val value = measurer.measure(amount, d.type.amount).size
        max(title.width, value.width) <= width && title.height + value.height <= 62.dp.roundToPx()
    }
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Canvas(Modifier.padding(10.dp).size(132.dp)) {
            var start = -90f
            chart.values.forEachIndexed { i, value ->
                val sweep = (value / total * 360).toFloat()
                drawArc(palette[i % palette.size], start, sweep, false, style = Stroke(16.dp.toPx()))
                start += sweep
            }
        }
        if (fits) Column(horizontalAlignment = Alignment.CenterHorizontally) {
            ThemeText(totalLabel, d.type.caption, d.colors.muted)
            ThemeText(amount, d.type.amount, d.colors.text)
        }
    }
    if (!fits) Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        ThemeText(totalLabel, d.type.caption, d.colors.muted)
        ThemeText(amount, d.type.amount.copy(textAlign = TextAlign.Center), d.colors.text)
    }
    chart.values.forEachIndexed { i, value ->
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.size(10.dp).background(palette[i % palette.size], CircleShape))
            ThemeText(chart.labels[i], d.type.body, d.colors.text, Modifier.weight(1f))
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.End) {
                ThemeText(chart.amount(value), d.type.amount.copy(textAlign = TextAlign.End), d.colors.text)
                ThemeText(percentage(value, total), d.type.rowSub, d.colors.muted)
            }
        }
    }
}

@Composable
private fun Ranking(chart: ChartData) {
    val d = AnkioTheme.design
    val total = chart.values.sum()
    val peak = chart.values.max()
    chart.labels.indices.sortedByDescending { chart.values[it] }.forEachIndexed { rank, index ->
        val value = chart.values[index]
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(26.dp).background(if (rank == 0) d.colors.warmSoft else d.colors.accentSoft, CircleShape),
                contentAlignment = Alignment.Center) {
                ThemeText((rank + 1).toString(), d.type.caption.copy(fontWeight = FontWeight.Bold),
                    if (rank == 0) d.colors.warm else d.colors.accent)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    ThemeText(chart.labels[index], d.type.body, d.colors.text, Modifier.weight(1f))
                    ThemeText(chart.amount(value), d.type.amount.copy(textAlign = TextAlign.End),
                        d.colors.text, Modifier.weight(1f))
                }
                Canvas(Modifier.fillMaxWidth().height(5.dp)) {
                    val round = CornerRadius(size.height / 2)
                    drawRoundRect(d.colors.line, cornerRadius = round)
                    drawRoundRect(if (rank == 0) d.colors.highlight else d.colors.accent, size = size.copy(width = size.width * (value / peak).toFloat()), cornerRadius = round)
                }
                ThemeText(percentage(value, total), d.type.caption, d.colors.muted)
            }
        }
    }
}

/** 折线始终保留首尾日期。柱状图按日分组，列数多时数值与柱体一起横向滚动。 */
@Composable
private fun TrendChart(chart: ChartData, palette: List<Color>) {
    val d = AnkioTheme.design
    val line = chart.type == "line"
    val count = chart.labels.size
    val values = chart.series.flatMap { it.values }
    val peak = values.max()
    val upper = max(0.0, peak)
    val lower = min(0.0, values.min())
    val range = (upper - lower).takeIf { it > 0 } ?: 1.0
    val simpleBars = !line && chart.series.size == 1 && lower == 0.0
    chart.series.forEachIndexed { i, series ->
        val high = series.values.indexOf(series.values.max())
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Box(Modifier.size(9.dp).background(if (simpleBars) d.colors.highlight else palette[i], CircleShape))
            if (series.name.isNotBlank()) {
                ThemeText(series.name, d.type.sectionLabel, if (i == 1) d.colors.warm else d.colors.accent,
                    Modifier.weight(1f, fill = false))
            }
            ThemeText(stringResource(R.string.agent_chart_peak, chart.labels[high]), d.type.rowSub,
                if (simpleBars) d.colors.warm else d.colors.muted, Modifier.weight(1f))
            if (!simpleBars) ThemeText(chart.amount(series.values[high]), d.type.amount.copy(textAlign = TextAlign.End),
                d.colors.text, Modifier.weight(1f))
        }
    }
    val number = d.type.caption.copy(fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum")
    val measure = rememberTextMeasurer()
    val labelWidth = remember(chart, measure, number, line) {
        if (line) 0 else (chart.labels + values.map(chart::amount)).maxOf {
            measure.measure(it, number, softWrap = false).size.width
        }
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        // 宽度由实际数值、单位、日期和字号决定。上百列时仍限制每列的最大宽度。
        val minWidth = if (count <= 5) 44.dp else 76.dp
        val slotWidth = (with(LocalDensity.current) { labelWidth.toDp() } + 8.dp).coerceIn(minWidth, 160.dp)
        val wide = !line && slotWidth * count > maxWidth
        val plot = if (wide) Modifier.horizontalScroll(rememberScrollState()).width(slotWidth * count)
            else Modifier.fillMaxWidth()
        Column(Modifier.testTag("agent:chart:plot").then(plot)) {
            if (simpleBars) {
                val height = 76.dp
                Row(Modifier.fillMaxWidth().heightIn(min = height).drawBehind {
                    val gridHeight = minOf(height.toPx(), size.height)
                    for (i in 0..3) {
                        val y = size.height - gridHeight * (i / 3f)
                        drawLine(d.colors.line, Offset(0f, y), Offset(size.width, y), 1.dp.toPx())
                    }
                }, verticalAlignment = Alignment.Bottom) {
                    chart.values.forEachIndexed { index, value ->
                        val top = value == peak && peak > 0.0
                        Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                            ThemeText(chart.amount(value), number.copy(textAlign = TextAlign.Center),
                                if (top) d.colors.warm else d.colors.text, Modifier.fillMaxWidth().padding(bottom = 4.dp))
                            Box(Modifier.width(38.dp).height(height * (value / range).toFloat())
                                .testTag("agent:chart:bar:$index")
                                .background(if (top) d.colors.highlight else d.colors.accent.copy(alpha = .56f),
                                    RoundedCornerShape(topStart = 10.dp, topEnd = 10.dp)))
                        }
                    }
                }
            } else Canvas(Modifier.fillMaxWidth().height(116.dp).padding(vertical = 6.dp)) {
                val slot = size.width / count
                fun y(value: Double) = size.height * ((upper - value) / range).toFloat()
                val base = y(0.0)
                val step = if (line && count > 1) (size.width - 12.dp.toPx()) / (count - 1) else slot
                for (j in 0..4) {
                    val top = size.height * j / 4
                    drawLine(d.colors.line, Offset(0f, top), Offset(size.width, top), 1.dp.toPx())
                }
                drawLine(d.colors.muted.copy(alpha = .45f), Offset(0f, base), Offset(size.width, base), 1.dp.toPx())
                chart.series.forEachIndexed { i, series ->
                    val tint = palette[i]
                    if (line) {
                        val points = series.values.mapIndexed { index, value ->
                            Offset(if (count == 1) size.width / 2 else 6.dp.toPx() + index * step, y(value))
                        }
                        val path = Path().apply {
                            moveTo(points.first().x, points.first().y)
                            points.drop(1).forEach { lineTo(it.x, it.y) }
                        }
                        drawPath(path, tint, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round))
                        path.lineTo(points.last().x, base)
                        path.lineTo(points.first().x, base)
                        path.close()
                        drawPath(path, tint.copy(alpha = .09f))
                        val radius = min(3.dp.toPx(), step / 3)
                        points.forEach { point ->
                            drawCircle(tint, radius, point)
                            drawCircle(d.colors.card, radius / 2, point)
                        }
                    } else {
                        val pair = chart.series.size == 2
                        val barWidth = min(26.dp.toPx(), slot * if (pair) .28f else .46f)
                        series.values.forEachIndexed { index, value ->
                            val x = (index + .5f) * slot + (if (pair) (i - .5f) * (barWidth + 3.dp.toPx()) else 0f)
                            val bar = if (!pair && value == peak) d.colors.highlight else tint
                            drawLine(bar, Offset(x, base), Offset(x, y(value)), barWidth)
                        }
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                for (index in chart.labels.indices) {
                    if (line && index != 0 && index != count - 1) continue
                    val alignment = when {
                        !line || count == 1 -> TextAlign.Center
                        index == 0 -> TextAlign.Start
                        else -> TextAlign.End
                    }
                    Column(Modifier.weight(1f).padding(horizontal = 2.dp, vertical = 4.dp)) {
                        val top = simpleBars && chart.values[index] == peak && peak > 0.0
                        ThemeText(chart.labels[index], (if (top) number else d.type.caption).copy(textAlign = alignment),
                            if (top) d.colors.warm else d.colors.muted, Modifier.fillMaxWidth())
                        if (!simpleBars) chart.series.forEachIndexed { i, series ->
                            ThemeText(chart.amount(series.values[index]), d.type.rowSub.copy(textAlign = alignment),
                                if (i == 1) d.colors.warm else d.colors.accent, Modifier.fillMaxWidth())
                        }
                    }
                }
            }
        }
    }
}
