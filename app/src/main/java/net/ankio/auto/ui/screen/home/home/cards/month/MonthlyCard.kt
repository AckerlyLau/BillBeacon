/*
 * Copyright (C) 2026 ankio(ankio@ankio.net)
 * Licensed under the Apache License, Version 3.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *         http://www.apache.org/licenses/LICENSE-3.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *   limitations under the License.
 */

package net.ankio.auto.ui.screen.home.home.cards.month

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Sync
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.tooling.preview.PreviewParameter
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import java.text.NumberFormat
import java.time.YearMonth
import java.time.format.TextStyle
import kotlin.math.min
import net.ankio.auto.R
import net.ankio.auto.ui.screen.agent.AnalyzeWithAgent
import net.ankio.auto.ui.screen.common.ledgerAmount
import net.ankio.auto.ui.screen.home.home.HomeTags
import net.ankio.auto.utils.BillTool
import net.ankio.auto.utils.PrefManager
import net.ankio.theme.AnkioTheme
import net.ankio.theme.PreviewAll
import net.ankio.theme.PreviewAllThemes
import net.ankio.theme.ThemePreviewConfig
import net.ankio.theme.ThemePreviewParameterProvider
import net.ankio.theme.compat.ThemeIcon
import net.ankio.theme.compat.ThemeIconButton
import net.ankio.theme.compat.ThemeText
import org.ezbook.server.constant.BillType

object MonthlyCardTags {
    const val CARD = "month:card"
    const val SHARE = "month:share"
    const val AI = "month:ai"
    const val ANALYZE = "month:analyze"
    const val STATS = "month:stats"
    const val SYNC = "month:sync"
}

@Composable
fun MonthlyCardContent(
    vm: MonthlyCardViewModel = viewModel(),
    refreshTick: Int = 1,
    onNavigateToAiSummary: () -> Unit,
    onNavigateToStatistics: () -> Unit,
    onSyncBills: () -> Unit = { BillTool.syncBills { vm.refresh() } },
) {
    LaunchedEffect(refreshTick) {
        if (refreshTick > 0) vm.refresh()
    }

    MonthlyCardContent(
        incomeAmount = vm.incomeAmount,
        expenseAmount = vm.expenseAmount,
        balanceAmount = vm.balanceAmount,
        missingRates = vm.missingRates,
        month = vm.month,
        spendingShare = vm.spendingShare,
        isExpenseRed = vm.isExpenseRed,
        isIncomeUp = vm.isIncomeUp,
        showAiButton = vm.showAiButton,
        showSyncButton = vm.showSyncButton,
        onTogglePrivacy = { vm.togglePrivacy() },
        onNavigateToAiSummary = onNavigateToAiSummary,
        onNavigateToStatistics = onNavigateToStatistics,
        onSyncBills = onSyncBills,
        assistant = { AnalyzeWithAgent(MonthlyCardTags.ANALYZE) { vm.analysis } },
    )
}

/** 月报标题保留统计与可选操作，金额区统一切换隐私，底栏进入当月 AI 分析。 */
@Composable
internal fun MonthlyCardContent(
    incomeAmount: String,
    expenseAmount: String,
    balanceAmount: String,
    showAiButton: Boolean,
    showSyncButton: Boolean,
    onTogglePrivacy: () -> Unit,
    onNavigateToAiSummary: () -> Unit,
    onNavigateToStatistics: () -> Unit,
    onSyncBills: () -> Unit,
    missingRates: Boolean = false,
    month: YearMonth = YearMonth.now(),
    spendingShare: Float? = null,
    isExpenseRed: Boolean = false,
    isIncomeUp: Boolean = false,
    assistant: @Composable () -> Unit = {},
) {
    val d = AnkioTheme.design
    val title = stringResource(R.string.home_section_month)
    val concealed = '*' in expenseAmount
    val base = PrefManager.baseCurrency
    val locale = LocalConfiguration.current.locales[0]
    val monthName = month.month.getDisplayName(TextStyle.SHORT, locale)
    val share = spendingShare?.takeUnless { concealed || missingRates }
    BoxWithConstraints(
        Modifier.fillMaxWidth().testTag(HomeTags.section(title))
            .clip(RoundedCornerShape(d.dimens.cardRadius + 2.dp)).background(d.colors.tonal),
    ) {
        val scale = LocalDensity.current.fontScale
        val compact = maxWidth < 320.dp || scale > 1.2f
        val stack = maxWidth < 258.dp * scale
        val inset = if (compact) 14.dp else 18.dp
        Column(Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 8.dp)) {
            Row(
                Modifier.fillMaxWidth().padding(start = inset, end = inset - 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ThemeText(title, d.type.cardTitle, d.colors.text, Modifier.weight(1f))
                if (showAiButton) {
                    ThemeIconButton(onNavigateToAiSummary, Modifier.testTag(MonthlyCardTags.AI)) {
                        ThemeIcon(Icons.Filled.AutoAwesome, stringResource(R.string.btn_ai_analysis), Modifier.size(19.dp), d.colors.accent)
                    }
                }
                if (showSyncButton) {
                    ThemeIconButton(onSyncBills, Modifier.testTag(MonthlyCardTags.SYNC)) {
                        ThemeIcon(Icons.Filled.Sync, stringResource(R.string.btn_bill_sync), Modifier.size(20.dp), d.colors.accent)
                    }
                }
                Box(
                    Modifier.testTag(MonthlyCardTags.STATS).clip(CircleShape)
                        .clickable(onClickLabel = stringResource(R.string.btn_bill_statistics),
                            role = Role.Button, onClick = onNavigateToStatistics)
                        .sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Row(
                        Modifier.background(d.colors.card, CircleShape).padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        ThemeIcon(R.drawable.ic_date_range, stringResource(R.string.btn_bill_statistics), Modifier.size(15.dp), d.colors.accent)
                        if (!compact || (!showAiButton && !showSyncButton)) {
                            ThemeText(monthName, d.type.rowSub, d.colors.accent)
                            ThemeIcon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, Modifier.size(14.dp), d.colors.accent)
                        }
                    }
                }
            }
            Column(
                Modifier.fillMaxWidth().testTag(MonthlyCardTags.CARD)
                    .clickable(
                        onClickLabel = stringResource(if (concealed) R.string.tonal_home_reveal else R.string.tonal_home_conceal),
                        role = Role.Button, onClick = onTogglePrivacy,
                    ).padding(horizontal = inset, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 96.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            ThemeText(stringResource(R.string.home_month_expense), d.type.pageSubtitle, d.colors.muted,
                                Modifier.weight(1f, fill = false))
                            Spacer(Modifier.width(7.dp))
                            ThemeIcon(if (concealed) R.drawable.ic_visibility_off else R.drawable.ic_visibility,
                                null, Modifier.size(16.dp), d.colors.muted)
                        }
                        Amount(
                            monthlyMoney(expenseAmount, base), large = true,
                            color = if (concealed || expenseAmount == "—") d.colors.text
                                else d.colors.ledgerAmount(BillType.Expend, isExpenseRed),
                        )
                        when {
                            concealed -> ThemeText(stringResource(R.string.tonal_home_hidden), d.type.rowSub, d.colors.muted)
                            missingRates -> ThemeText(stringResource(R.string.rates_missing), d.type.rowSub, d.colors.muted)
                            share != null -> Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(Modifier.size(7.dp).background(d.colors.accent, CircleShape))
                                Spacer(Modifier.width(6.dp))
                                ThemeText(stringResource(R.string.tonal_home_share), d.type.rowSub, d.colors.muted)
                            }
                        }
                    }
                    if (share != null) ExpenseRing(share, compact)
                }
                val incomeIcon = if (isIncomeUp) R.drawable.ic_trending_up else R.drawable.ic_trending_down
                val incomeColor = d.colors.ledgerAmount(BillType.Income, isExpenseRed)
                val incomeLabel = stringResource(R.string.home_month_income)
                val balanceLabel = stringResource(R.string.home_month_balance)
                val income = monthlyMoney(incomeAmount, base)
                val balance = monthlyMoney(balanceAmount, base)
                val outer = 17.dp
                val join = d.dimens.joinRadius
                if (stack) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        MiniStat(incomeLabel, income, incomeIcon, incomeColor,
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(outer, outer, join, join)))
                        MiniStat(balanceLabel, balance, R.drawable.ic_account_balance_wallet, d.colors.accent,
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(join, join, outer, outer)))
                    }
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        MiniStat(incomeLabel, income, incomeIcon, incomeColor,
                            Modifier.weight(1f).clip(RoundedCornerShape(outer, join, join, outer)))
                        MiniStat(balanceLabel, balance, R.drawable.ic_account_balance_wallet, d.colors.accent,
                            Modifier.weight(1f).clip(RoundedCornerShape(join, outer, outer, join)))
                    }
                }
            }
            assistant()
        }
    }
}

@Composable
private fun MiniStat(
    label: String,
    value: String,
    icon: Int,
    tint: Color,
    modifier: Modifier,
) {
    val d = AnkioTheme.design
    Column(
        modifier.background(d.colors.card).padding(horizontal = 12.dp, vertical = 11.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            ThemeIcon(icon, null, Modifier.size(15.dp), tint)
            ThemeText(label, d.type.rowSub, d.colors.muted)
        }
        Amount(value)
    }
}

/** 货币与小数位随主数字等比缩放，保持金额为一个可读文本。 */
@Composable
private fun Amount(value: String, large: Boolean = false, color: Color = AnkioTheme.design.colors.text) {
    val d = AnkioTheme.design
    val style = if (large) d.type.bigNumber else d.type.amount
    val amount = buildAnnotatedString {
        val first = value.indexOfFirst(Char::isDigit)
        if (!large || first < 0) {
            append(value)
        } else {
            val small = SpanStyle(fontSize = 0.71.em)
            // formatAmount 固定保留两位小数，货币符号和小数部分使用较小字号。
            val decimal = (value.length - 3).coerceAtLeast(first)
            withStyle(small) { append(value.take(first)) }
            append(value.substring(first, decimal))
            withStyle(small) { append(value.drop(decimal)) }
        }
    }
    BasicText(
        amount, style = style.copy(color = color), maxLines = 1,
        autoSize = TextAutoSize.StepBased(minFontSize = 10.sp, maxFontSize = style.fontSize, stepSize = 1.sp),
    )
}

/** 环图只表示两项实测合计中的支出份额。极小扇区不画圆角，避免夸大占比。 */
@Composable
private fun ExpenseRing(share: Float, compact: Boolean) {
    val d = AnkioTheme.design
    val formatter = NumberFormat.getPercentInstance(LocalConfiguration.current.locales[0])
    val percent = when {
        share > 0f && share < 0.01f -> "<" + formatter.format(0.01)
        share > 0.99f && share < 1f -> ">" + formatter.format(0.99)
        else -> formatter.format(share.toDouble())
    }
    Box(
        Modifier.size(if (compact) 84.dp else 96.dp).testTag(MonthlyCardTags.SHARE),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.matchParentSize().padding(6.dp)) {
            val stroke = 10.dp.toPx()
            val angle = 360f * share
            val smaller = min(angle, 360f - angle)
            val rounded = smaller > 21f
            val spacing = if (rounded) 20f else min(3f, smaller / 3f)
            val style = Stroke(stroke, cap = if (rounded) StrokeCap.Round else StrokeCap.Butt)
            drawArc(d.colors.accent, -90f + spacing / 2, angle - spacing, false, style = style)
            drawArc(d.colors.highlight, -90f + angle + spacing / 2, 360f - angle - spacing, false, style = style)
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(horizontal = 13.dp)) {
            if (LocalDensity.current.fontScale <= 1.2f) {
                ThemeText(stringResource(R.string.tonal_home_spending), d.type.caption, d.colors.muted)
            }
            BasicText(
                percent, style = d.type.subPageTitle.copy(color = d.colors.text), maxLines = 1,
                autoSize = TextAutoSize.StepBased(minFontSize = 10.sp, maxFontSize = 20.sp, stepSize = 1.sp),
            )
        }
    }
}

@PreviewAll
@Composable
private fun MonthlyCardPreview(
    @PreviewParameter(ThemePreviewParameterProvider::class) config: ThemePreviewConfig
) {
    PreviewAllThemes(config) {
        MonthlyCardContent(
            incomeAmount = "8,338.00",
            expenseAmount = "3,421.60",
            balanceAmount = "4,916.40",
            showAiButton = true,
            showSyncButton = true,
            onTogglePrivacy = {},
            onNavigateToAiSummary = {},
            onNavigateToStatistics = {},
            onSyncBills = {},
        )
    }
}

internal fun monthlyMoney(value: String, base: String = "CNY"): String {
    if ('*' in value || value == "—") return value
    val symbol = BillTool.currencySymbol(base)
    return if (value.startsWith('-')) "-$symbol" + value.drop(1) else symbol + value
}
