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

package net.ankio.auto.ui.screen.common

import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.withSaveLayer
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import net.ankio.auto.R
import net.ankio.auto.utils.BillTool
import net.ankio.auto.utils.DateUtils
import net.ankio.auto.utils.PrefManager
import net.ankio.theme.AnkioTheme
import net.ankio.theme.DesignColors
import net.ankio.theme.compat.ThemeIcon
import net.ankio.theme.compat.ThemeIconButton
import net.ankio.theme.compat.ThemeText
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.baseAmountOrNull

/** 账单行展示所需的偏好（便于测试） */
data class BillRowPrefs(
    val assetManage: Boolean = PrefManager.featureAssetManage,
    val baseCurrency: String = PrefManager.baseCurrency,
    val flagNotCount: Boolean = PrefManager.billFlagNotCount,
    val flagNotBudget: Boolean = PrefManager.billFlagNotBudget,
    val showMore: Boolean = PrefManager.autoGroup,
    val multiCurrency: Boolean = PrefManager.featureMultiCurrency,
    val expenseRed: Boolean = PrefManager.isExpenseRed,
    val defaultBook: String = PrefManager.defaultBook,
)

/** 账单行的纯展示数据，替代 BillItemAdapter.onBindViewHolder 中的分支 */
data class BillRowData(
    val category: String,
    /** 保留原分类名，未命名时由账单类型选择图标。 */
    val categoryIconName: String,
    val fromAccount: String?,
    val toAccount: String?,
    val sign: String,
    val amount: String,
    val currencySuffix: String,
    val colorType: BillType,
    val time: String,
    val book: String?,
    /** <0 手续费，>0 优惠 */
    val fee: Double,
    val flagNotCount: Boolean,
    val flagNotBudget: Boolean,
    val tags: List<String>,
    val conversion: String?,
)

// 旧币种字段可能是代码或序列化对象。格式损坏时也不能把原文当作代码显示。
internal fun BillInfoModel.displayCurrencyCode(): String =
    currencyCode().takeIf { code -> code.length in 2..8 && code.all(Char::isLetter) }.orEmpty()

fun billRowData(
    bill: BillInfoModel,
    prefs: BillRowPrefs,
    defaultBookName: String,
    time: String,
    str: (Int, Array<out Any>) -> String,
): BillRowData {
    fun s(id: Int, vararg a: Any) = str(id, a)
    val transfer = bill.type in setOf(BillType.ExpendLending, BillType.ExpendRepayment, BillType.IncomeLending, BillType.IncomeRepayment, BillType.Transfer)
    val name = bill.cateName.ifBlank { s(R.string.bill_uncategorized) }
    val category = when (bill.type) {
        BillType.Expend, BillType.Income -> name
        BillType.ExpendReimbursement, BillType.IncomeReimbursement -> s(R.string.income_reimbursement_info, name)
        BillType.IncomeRefund -> s(R.string.income_refund_info, name)
        BillType.ExpendLending -> s(R.string.expend_lending)
        BillType.ExpendRepayment -> s(R.string.expend_repayment_info)
        BillType.IncomeLending -> s(R.string.income_lending)
        BillType.IncomeRepayment -> s(R.string.income_repayment_info)
        BillType.Transfer -> s(R.string.bill_result_transfer)
    }
    val t = BillTool.getType(bill.type)
    val sign = when (t) { BillType.Expend -> "- "; BillType.Income -> "+ "; else -> "" }
    val cur = bill.displayCurrencyCode().takeIf { bill.currency.isNotBlank() && it != prefs.baseCurrency }
    return BillRowData(
        category = category,
        categoryIconName = bill.cateName,
        fromAccount = bill.accountNameFrom.takeIf { prefs.assetManage },
        toAccount = bill.accountNameTo.takeIf { prefs.assetManage && transfer },
        sign = sign,
        amount = BillTool.formatAmount(bill.money),
        currencySuffix = if (cur.isNullOrEmpty()) "" else " $cur",
        colorType = t,
        time = time,
        book = bill.bookName.takeIf { it.isNotEmpty() && it != defaultBookName },
        fee = bill.fee,
        // 显示偏好只影响徽章，原始标记仍用于统计和同步。
        flagNotCount = prefs.flagNotCount && bill.hasFlag(BillInfoModel.FLAG_NOT_COUNT),
        flagNotBudget = prefs.flagNotBudget && bill.hasFlag(BillInfoModel.FLAG_NOT_BUDGET),
        tags = bill.getTagList(),
        // 一木可能只返回原币代码；没有汇率快照时不能按 1:1 折算。
        conversion = if (!prefs.multiCurrency || cur.isNullOrEmpty()) null else bill.baseAmountOrNull(prefs.baseCurrency)?.let {
            "≈ ${BillTool.formatAmount(it)} ${prefs.baseCurrency}"
        },
    )
}

object BillRowTags {
    fun row(id: Long) = "bill_row_$id"
    fun more(id: Long) = "bill_more_$id"
    fun icon(id: Long) = "bill_icon_$id"
    fun pending(id: Long) = "bill.pending.row:$id"
}

/** 月报与账单共用收支色。红色偏好只影响支出，收入始终使用正向色。 */
internal fun DesignColors.ledgerAmount(type: BillType, expenseRed: Boolean): Color = when (type) {
    BillType.Income -> success
    BillType.Transfer -> accent
    else -> if (expenseRed) danger else text
}

/** 与 BillTool.getColor 一致，但不直接读偏好 */
fun billColorRes(t: BillType, expenseRed: Boolean): Int = when (t) {
    BillType.Expend -> if (expenseRed) R.color.danger else R.color.success
    BillType.Income -> if (expenseRed) R.color.success else R.color.danger
    BillType.Transfer -> R.color.info
    else -> R.color.danger
}

@Composable
private fun Label(text: String, bg: Color, fg: Color) {
    ThemeText(text, AnkioTheme.design.type.caption, fg,
        Modifier.background(bg, RoundedCornerShape(8.dp)).padding(horizontal = 6.dp, vertical = 2.dp))
}

/** 自动生成的备注经常已含商户和商品。按原顺序只补未出现的内容。 */
private fun BillInfoModel.caption(category: String): String = buildList<String> {
    for (part in listOf(remark, shopName, shopItem)) {
        val value = part.trim()
        if (value.isNotEmpty() && value != category && none { it.contains(value) }) add(value)
    }
}.joinToString(" · ")

/** 只给图标去色，避免一并弱化详情操作或误伤选中态。 */
private fun Modifier.monochrome() = drawWithCache {
    val paint = Paint().apply { colorFilter = ColorFilter.colorMatrix(ColorMatrix().apply { setToSaturation(0f) }) }
    onDrawWithContent {
        drawContext.canvas.withSaveLayer(Rect(Offset.Zero, size), paint) { this@onDrawWithContent.drawContent() }
    }
}

/**
 * 无独立操作的账单行不注册手势，整卡点选和多选由外层处理。
 * [detailed] 保留完整识别信息。合并卡可附加来源、保留标记以及各自独立的详情入口。
 */
@Composable
fun BillRow(
    bill: BillInfoModel,
    onClick: (() -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
    onMore: (() -> Unit)? = null,
    prefs: BillRowPrefs = BillRowPrefs(),
    container: Boolean = true,
    detailed: Boolean = false,
    rowTag: String = BillRowTags.row(bill.id),
    muted: Boolean = false,
    source: (@Composable () -> Unit)? = null,
    detail: (@Composable () -> Unit)? = null,
) {
    @Composable fun Content() = BillRowContent(bill, onClick, onLongClick, onMore, prefs, detailed,
        rowTag, muted, source, detail)
    if (container) DesignCard { Content() } else Content()
}

@Composable
private fun BillRowContent(
    bill: BillInfoModel,
    onClick: (() -> Unit)?,
    onLongClick: (() -> Unit)?,
    onMore: (() -> Unit)?,
    prefs: BillRowPrefs,
    detailed: Boolean,
    rowTag: String,
    muted: Boolean,
    source: (@Composable () -> Unit)?,
    detail: (@Composable () -> Unit)?,
) {
    val ctx = LocalContext.current
    val ds = AnkioTheme.design
    val colors = ds.colors
    val d = billRowData(
        bill,
        if (detailed) prefs.copy(assetManage = true) else prefs,
        if (detailed) "" else prefs.defaultBook,
        DateUtils.stampToDate(bill.time, if (detailed) "yyyy-MM-dd HH:mm:ss" else "HH:mm"),
    ) { id, args -> ctx.getString(id, *args) }
    val gestures = if (onClick == null) Modifier else Modifier.combinedClickable(onClick = onClick, onLongClick = onLongClick)
    val amount = stringResource(R.string.bill_amount_format, d.sign.trim() +
        if (d.currencySuffix.isEmpty()) BillTool.currencySymbol(prefs.baseCurrency) else "", d.amount, d.currencySuffix)
    val amountColor = if (muted) colors.muted else colors.ledgerAmount(d.colorType, prefs.expenseRed)
    val amountStyle = ds.type.amount.copy(textAlign = TextAlign.End, fontWeight = FontWeight.Bold,
        textDecoration = if (muted) TextDecoration.LineThrough else null)
    val more = onMore?.takeIf { prefs.showMore }
    val avatar = 44.dp
    val gap = 10.dp
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val amountWidth = with(density) { measurer.measure(amount, amountStyle, softWrap = false).size.width.toDp() + 2.dp }
    BoxWithConstraints(
        Modifier.fillMaxWidth().testTag(rowTag).then(gestures)
            .padding(start = if (source == null) 14.dp else 10.dp, end = if (more != null) 4.dp else 14.dp,
                top = if (detailed) 9.dp else 12.dp, bottom = if (detailed) 9.dp else 12.dp),
    ) {
        // 长金额先让到独立整行，不能挤没分类或把小数位省略掉。
        val free = maxWidth - avatar - gap - 6.dp - (if (more != null) 48.dp else 0.dp)
        val trailing = maxOf(amountWidth, if (detail == null) 0.dp else 56.dp)
        val stacked = free < trailing + 76.dp * density.fontScale
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Row(Modifier.fillMaxWidth().heightIn(min = if (detailed) 44.dp else 49.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(avatar).background(if (source == null) colors.tonalLow else colors.card, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    CategoryIconByName(
                        name = d.categoryIconName, modifier = Modifier.size(26.dp).testTag(BillRowTags.icon(bill.id))
                            .then(if (muted) Modifier.monochrome() else Modifier),
                        type = BillTool.getType(bill.type).name, billType = bill.type, bookName = bill.bookName,
                    )
                }
                Column(Modifier.weight(1f).padding(start = gap, end = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    ThemeText(d.category, ds.type.rowTitle.copy(fontWeight = FontWeight.Bold, lineBreak = LineBreak.Heading),
                        if (muted) colors.muted else colors.text, Modifier.testTag("title:$rowTag"),
                        maxLines = if (detailed) Int.MAX_VALUE else 1,
                        overflow = TextOverflow.Ellipsis)
                    source?.invoke()
                    BillMetadata(bill, d, rowTag, detailed, if (stacked) free else free - trailing, measurer)
                }
                if (!stacked) {
                    Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        ThemeText(amount, amountStyle, amountColor, Modifier.width(amountWidth).testTag("amount:$rowTag"))
                        if (!detailed) ThemeText(d.time, ds.type.rowSub, colors.muted)
                        detail?.invoke()
                    }
                }
                if (more != null) {
                    ThemeIconButton(onClick = more, modifier = Modifier.size(48.dp).testTag(BillRowTags.more(bill.id))) {
                        ThemeIcon(Icons.Filled.MoreHoriz, stringResource(R.string.a11y_more), tint = colors.muted)
                    }
                }
            }
            if (stacked) {
                ThemeText(amount, amountStyle, amountColor,
                    Modifier.fillMaxWidth().testTag("amount:$rowTag"))
            }
            val info = if (detailed) listOf(bill.channel, bill.ruleName).filter(String::isNotBlank).distinct() else emptyList()
            if (detailed || stacked || d.book != null || d.fee != 0.0 || d.flagNotCount || d.flagNotBudget ||
                d.tags.isNotEmpty() || d.conversion != null) {
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                    val neutral = if (source == null) colors.tonalLow else colors.card
                    d.book?.let { Label(it, neutral, if (muted) colors.muted else colors.accent) }
                    if (detailed || stacked) ThemeText(d.time, ds.type.rowSub.copy(fontFeatureSettings = "tnum"), colors.muted)
                    if (stacked) detail?.invoke()
                    d.conversion?.let { Label(it, neutral, colors.muted) }
                    if (d.fee != 0.0) {
                        val fee = d.fee < 0
                        Label(stringResource(if (fee) R.string.bill_fee_label else R.string.bill_discount_label,
                            BillTool.formatAmount(kotlin.math.abs(d.fee))),
                            if (muted) neutral else if (fee) colors.dangerSoft else colors.successSoft,
                            if (muted) colors.muted else if (fee) colors.danger else colors.success)
                    }
                    if (d.flagNotCount) Label(stringResource(R.string.bill_flag_not_count), neutral, colors.muted)
                    if (d.flagNotBudget) Label(stringResource(R.string.bill_flag_not_budget), neutral, colors.muted)
                    d.tags.forEach { Label(it, neutral, if (muted) colors.muted else colors.accent) }
                    info.forEach { Label(it, neutral, colors.muted) }
                }
            }
        }
    }
}

@Composable
private fun BillMetadata(
    bill: BillInfoModel,
    data: BillRowData,
    rowTag: String,
    detailed: Boolean,
    available: Dp,
    measurer: TextMeasurer,
) {
    val ds = AnkioTheme.design
    val style = ds.type.rowSub
    val color = ds.colors.muted
    val lines = if (detailed) Int.MAX_VALUE else 1
    val caption = bill.caption(data.category)
    val accounts = listOfNotNull(data.fromAccount, data.toAccount).filter(String::isNotBlank).joinToString(" → ")
    val pending = bill.state != BillState.Synced

    // 优先为账户和状态留宽。明细仅在备注也能完整放下时同行，普通列表允许略去长备注的末尾。
    val inlineNote = caption.isNotEmpty() && (accounts.isEmpty() || with(LocalDensity.current) {
        val markers = (if (bill.auto) 17.dp else 0.dp) + (if (pending) 18.dp else 0.dp)
        val accountWidth = measurer.measure(accounts, style, softWrap = false).size.width.toDp()
        val noteWidth = if (detailed) {
            measurer.measure(caption, style, softWrap = false).size.width.toDp()
        } else 36.dp * fontScale
        val separator = 8.dp + measurer.measure("·", style).size.width.toDp()
        available >= markers + accountWidth + noteWidth + separator
    })
    @Composable fun Caption(modifier: Modifier) {
        ThemeText(caption, style, color, modifier.testTag("caption:$rowTag"),
            maxLines = lines, overflow = TextOverflow.Ellipsis)
    }
    if (!inlineNote && caption.isNotEmpty()) Caption(Modifier)
    if (!inlineNote && accounts.isEmpty() && !bill.auto && !pending) return
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
        if (bill.auto) ThemeIcon(Icons.Filled.Bolt, stringResource(R.string.auto_record), Modifier.size(13.dp), color)
        if (inlineNote) Caption(Modifier.weight(1f, fill = false))
        if (accounts.isNotEmpty()) {
            if (inlineNote) ThemeText("·", style, color)
            val account = if (inlineNote) Modifier else Modifier.weight(1f, fill = false)
            ThemeText(accounts, style, color, account.testTag("account:$rowTag"),
                maxLines = lines, overflow = TextOverflow.Ellipsis)
        }
        if (pending) {
            val edit = bill.state == BillState.Wait2Edit
            ThemeIcon(if (edit) R.drawable.icon_edit else R.drawable.ic_no_sync,
                stringResource(if (edit) R.string.item_wait_edit else R.string.item_wait_sync), Modifier.size(14.dp), color)
        }
    }
}
