package net.ankio.auto.ui.screen.analysis

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Lightbulb
import androidx.compose.material.icons.filled.Summarize
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.ankio.auto.R
import net.ankio.auto.utils.BillTool
import net.ankio.auto.ui.screen.common.DesignCard
import net.ankio.auto.ui.screen.common.IconTile
import net.ankio.auto.ui.screen.common.SectionLabel
import net.ankio.auto.ui.screen.common.StatusTag
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeText
import java.util.Locale
import kotlin.math.roundToInt

object ReportTags {
    const val HERO = "report:hero"
    const val EXPENSE = "report:expense"
    const val INCOME = "report:income"
    const val BALANCE = "report:balance"
    const val IDENTITY = "report:identity"
    const val DONUT_AMOUNT = "report:donut:amount"
    const val DONUT = "report:donut"
    const val TREND = "report:trend"
    const val MERCHANTS = "report:merchants"
    const val INSIGHT = "report:insight"
}

fun money(v: Double, privacy: Boolean, currency: String = "CNY"): String {
    val symbol = BillTool.currencySymbol(currency)
    if (privacy) return "$symbol****"
    return (if (v < 0) "-" else "") + symbol + String.format(Locale.US, "%,.2f", kotlin.math.abs(v))
}

/** 原生报告主体（放在可滚动容器内） */
@Composable
fun AnalysisReportContent(r: AnalysisReport, range: String, privacy: Boolean, footer: String, modifier: Modifier = Modifier) {
    val d = AnkioTheme.design
    Column(modifier.padding(horizontal = d.dimens.pageMargin), verticalArrangement = Arrangement.spacedBy(d.dimens.itemGap)) {
        Hero(r, range, privacy)
        if (r.categories.isNotEmpty()) {
            SectionLabel("支出构成")
            DesignCard(Modifier.testTag(ReportTags.DONUT)) { Donut(r.categories, r.expense, privacy, r.baseCurrency) }
        }
        if (r.daily.count { it.amount > 0 } > 0) {
            SectionLabel("每日支出")
            DesignCard(Modifier.testTag(ReportTags.TREND)) { Trend(r.daily, privacy, r.baseCurrency) }
        }
        if (r.merchants.isNotEmpty()) {
            SectionLabel("商户排行")
            DesignCard(Modifier.testTag(ReportTags.MERCHANTS)) { Merchants(r.merchants, privacy, r.baseCurrency) }
        }
        if (!privacy && r.insights.isNotEmpty()) {
            SectionLabel("AI 洞察")
            r.insights.forEach { InsightCard(it) }
        }
        ThemeText(footer, d.type.caption, d.colors.muted, Modifier.fillMaxWidth().padding(vertical = 12.dp))
        Spacer(Modifier.height(72.dp))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Hero(r: AnalysisReport, range: String, privacy: Boolean) {
    val d = AnkioTheme.design
    val on = d.colors.text
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(d.dimens.cardRadius))
            .background(d.colors.tonal)
            .padding(d.dimens.cardPadding + 4.dp).testTag(ReportTags.HERO),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                if (!privacy) ThemeText(r.period, d.type.cardTitle, on)
                ThemeText(range, d.type.rowSub, on.copy(alpha = 0.8f))
            }
            r.healthScore?.let { ScoreRing(it, d.colors.accent) }
        }
        Spacer(Modifier.height(16.dp))
        val expense = money(r.expense, privacy, r.baseCurrency)
        val income = money(r.income, privacy, r.baseCurrency)
        val balance = money(r.balance, privacy, r.baseCurrency)
        val identity = if (privacy) "****" else r.identity.ifBlank { "—" }
        val measurer = rememberTextMeasurer()
        ThemeText(stringResource(R.string.report_total_expense), d.type.rowSub, on.copy(alpha = 0.8f))
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val width = constraints.maxWidth
            val gap = 10.dp
            val density = LocalDensity.current
            val gapPx = with(density) { gap.roundToPx() }
            val big = d.type.bigNumber.copy(fontSize = 36.sp)
            val expenseWidth = measurer.measure(expense, big, softWrap = false).size.width
            val size = if (expenseWidth <= width) big.fontSize else with(density) {
                (big.fontSize.toPx() * (width - 2.dp.toPx()) / expenseWidth).toSp().value.coerceAtLeast(20f).sp
            }

            // 先给收入和结余腾出身份列，再按实测字宽决定两笔金额是否需要分行。
            fun statWidth(value: String) = measurer.measure(value, d.type.amount, softWrap = false).size.width
            val amountWidth = maxOf(statWidth(income), statWidth(balance))
            val columns = when {
                maxOf(amountWidth, statWidth(identity)) * 3 + gapPx * 2 <= width -> 3
                amountWidth * 2 + gapPx <= width -> 2
                else -> 1
            }
            Column {
                ThemeText(expense, big.copy(fontSize = size), on, Modifier.testTag(ReportTags.EXPENSE))
                Spacer(Modifier.height(12.dp))
                FlowRow(
                    Modifier.fillMaxWidth(), maxItemsInEachRow = columns,
                    horizontalArrangement = Arrangement.spacedBy(gap),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    HeroStat(stringResource(R.string.report_income), income, on, ReportTags.INCOME, Modifier.weight(1f))
                    HeroStat(stringResource(R.string.report_balance), balance, on, ReportTags.BALANCE, Modifier.weight(1f))
                    HeroStat(stringResource(R.string.report_identity), identity, on, ReportTags.IDENTITY, Modifier.weight(1f))
                }
            }
        }
        if (!privacy && r.headline.isNotBlank()) {
            Spacer(Modifier.height(12.dp))
            ThemeText(r.headline, d.type.body, on.copy(alpha = 0.92f))
        }
        if (!privacy && r.tags.isNotEmpty()) {
            Spacer(Modifier.height(10.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                r.tags.forEach { StatusTag(it.text, d.colors.accent, d.colors.accentSoft) }
            }
        }
    }
}

@Composable
private fun HeroStat(label: String, value: String, on: Color, tag: String, modifier: Modifier) {
    val d = AnkioTheme.design
    Column(modifier) {
        ThemeText(label, d.type.caption, on.copy(alpha = 0.75f))
        ThemeText(value, d.type.amount, on, Modifier.testTag(tag))
    }
}

@Composable
private fun ScoreRing(score: Int, on: Color) {
    val d = AnkioTheme.design
    Box(Modifier.size(58.dp), contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(58.dp)) {
            val w = 6.dp.toPx()
            drawArc(on.copy(alpha = 0.25f), -90f, 360f, false, style = Stroke(w))
            drawArc(on, -90f, 360f * score.coerceIn(0, 100) / 100f, false, style = Stroke(w, cap = StrokeCap.Round))
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            ThemeText("$score", d.type.cardTitle, on)
            ThemeText("健康分", d.type.caption.copy(fontSize = 9.sp), on.copy(alpha = 0.8f))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Donut(slices: List<ReportSlice>, total: Double, privacy: Boolean, currency: String) {
    val d = AnkioTheme.design
    val amount = money(total, privacy, currency)
    val amountStyle = d.type.amount.copy(fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
    val textSize = rememberTextMeasurer().measure(amount, amountStyle, softWrap = false).size
    // 内圈直径 88dp。放不下时移到环下，超过环宽时图例另起一行。
    val density = LocalDensity.current
    val inside = with(density) { textSize.width <= 72.dp.toPx() && textSize.height <= 26.dp.toPx() }
    val stacked = with(density) { textSize.width > 132.dp.toPx() }
    FlowRow(
        Modifier.fillMaxWidth().padding(d.dimens.cardPadding),
        maxItemsInEachRow = if (stacked) 1 else 2,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        val ring = if (stacked) Modifier.fillMaxWidth() else Modifier.width(132.dp)
        Column(ring.align(Alignment.CenterVertically), horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.size(132.dp), contentAlignment = Alignment.Center) {
                Canvas(Modifier.size(132.dp)) {
                    val w = 22.dp.toPx()
                    val sum = slices.sumOf { it.amount }.takeIf { it > 0 } ?: 1.0
                    var start = -90f
                    slices.forEachIndexed { i, s ->
                        if (s.amount <= 0) return@forEachIndexed
                        val sweep = (s.amount / sum * 360).toFloat()
                        drawArc(d.colors.chartColor(i), start, (sweep - 1.5f).coerceAtLeast(0.5f), false,
                            topLeft = Offset(w / 2, w / 2), size = Size(size.width - w, size.height - w), style = Stroke(w))
                        start += sweep
                    }
                }
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    ThemeText(stringResource(R.string.report_expense), d.type.caption, d.colors.muted)
                    if (inside) ThemeText(amount, amountStyle, d.colors.text, Modifier.testTag(ReportTags.DONUT_AMOUNT))
                }
            }
            if (!inside) ThemeText(amount, amountStyle, d.colors.text,
                Modifier.padding(top = 6.dp).testTag(ReportTags.DONUT_AMOUNT))
        }
        Column(Modifier.weight(1f).align(Alignment.CenterVertically), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            slices.take(6).forEachIndexed { i, s ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(10.dp).clip(CircleShape).background(d.colors.chartColor(i)))
                    Spacer(Modifier.width(8.dp))
                    ThemeText(s.name, d.type.body, d.colors.text, Modifier.weight(1f), maxLines = 1)
                    val percent = s.percent.roundToInt()
                    val share = when {
                        s.amount == 0.0 -> "0%"
                        percent == 0 -> stringResource(R.string.report_less_than_one_percent)
                        else -> "$percent%"
                    }
                    ThemeText(share, d.type.rowSub, d.colors.muted)
                }
            }
        }
    }
}

@Composable
private fun Trend(days: List<ReportDay>, privacy: Boolean, currency: String) {
    val d = AnkioTheme.design
    val max = days.maxOf { it.amount }.takeIf { it > 0 } ?: 1.0
    val peak = days.maxBy { it.amount }
    val accent = d.colors.accent
    val track = d.colors.line
    Column(Modifier.padding(d.dimens.cardPadding)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            ThemeText("峰值 ${peak.label.takeLast(5)}", d.type.rowSub, d.colors.muted, Modifier.weight(1f))
            ThemeText(money(peak.amount, privacy, currency), d.type.rowTitle, d.colors.text)
        }
        Spacer(Modifier.height(10.dp))
        Canvas(Modifier.fillMaxWidth().height(96.dp)) {
            // 短周期也保持柱形，长周期压缩间距，所有柱子均落在画布内。
            val slot = size.width / days.size
            val bw = (slot - minOf(3.dp.toPx(), slot / 3)).coerceAtMost(26.dp.toPx())
            val radius = CornerRadius(minOf(bw / 2, 6.dp.toPx()))
            days.forEachIndexed { i, day ->
                val x = slot * i + (slot - bw) / 2
                drawRoundRect(track, Offset(x, 0f), Size(bw, size.height), radius)
                val h = (day.amount / max * size.height).toFloat()
                if (h > 0) drawRoundRect(if (day === peak) accent else accent.copy(alpha = 0.55f),
                    Offset(x, size.height - h), Size(bw, h), radius)
            }
        }
        Spacer(Modifier.height(6.dp))
        Row {
            ThemeText(days.first().label.takeLast(5), d.type.caption, d.colors.muted, Modifier.weight(1f))
            ThemeText(days.last().label.takeLast(5), d.type.caption, d.colors.muted)
        }
    }
}

@Composable
private fun Merchants(list: List<ReportMerchant>, privacy: Boolean, currency: String) {
    val d = AnkioTheme.design
    val max = list.maxOf { it.amount }.takeIf { it > 0 } ?: 1.0
    Column(Modifier.padding(d.dimens.cardPadding), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        list.forEachIndexed { i, m ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(26.dp).clip(CircleShape).background(if (i == 0) d.colors.accent else d.colors.accentSoft),
                    contentAlignment = Alignment.Center) {
                    ThemeText("${i + 1}", d.type.caption.copy(fontWeight = FontWeight.Bold), if (i == 0) d.colors.onAccent else d.colors.accent)
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        ThemeText(m.name, d.type.rowTitle, d.colors.text, Modifier.weight(1f), maxLines = 1)
                        ThemeText(money(m.amount, privacy, currency), d.type.rowTitle, d.colors.text)
                    }
                    Spacer(Modifier.height(5.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f).height(4.dp).clip(RoundedCornerShape(2.dp)).background(d.colors.line)) {
                            Box(Modifier.fillMaxWidth((m.amount / max).toFloat().coerceIn(0.02f, 1f)).height(4.dp)
                                .clip(RoundedCornerShape(2.dp)).background(d.colors.chartColor(i)))
                        }
                        Spacer(Modifier.width(8.dp))
                        ThemeText("${m.count} 笔", d.type.caption, d.colors.muted)
                    }
                }
            }
        }
    }
}

@Composable
private fun InsightCard(i: ReportInsight) {
    val d = AnkioTheme.design
    val (fg, bg, icon, label) = when (i.kind) {
        InsightKind.HIGHLIGHT -> Quad(d.colors.success, d.colors.successSoft, Icons.Filled.AutoAwesome, "亮点")
        InsightKind.RISK -> Quad(d.colors.danger, d.colors.dangerSoft, Icons.Filled.WarningAmber, "风险")
        InsightKind.ADVICE -> Quad(d.colors.warning, d.colors.warningSoft, Icons.Filled.Lightbulb, "建议")
        InsightKind.SUMMARY -> Quad(d.colors.accent, d.colors.accentSoft, Icons.Filled.Summarize, "结论")
    }
    DesignCard(Modifier.testTag(ReportTags.INSIGHT)) {
        Row(Modifier.padding(d.dimens.cardPadding)) {
            IconTile(icon, size = 36.dp, radius = 11.dp, tint = fg, background = bg)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    ThemeText(i.title, d.type.rowTitle.copy(fontWeight = FontWeight.SemiBold), d.colors.text, Modifier.weight(1f))
                    StatusTag(label, fg, bg)
                }
                Spacer(Modifier.height(4.dp))
                ThemeText(i.text, d.type.body, d.colors.text.copy(alpha = 0.82f))
            }
        }
    }
}

private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)
