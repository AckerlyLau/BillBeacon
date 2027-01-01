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

package net.ankio.auto.ui.screen.billeditor

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.ankio.auto.R
import net.ankio.auto.ui.screen.common.CategoryIconByName
import net.ankio.auto.ui.screen.common.Chevron
import net.ankio.auto.ui.screen.common.RowDivider
import net.ankio.auto.ui.screen.common.Segmented
import net.ankio.auto.ui.screen.common.TagChip
import net.ankio.auto.ui.screen.sheet.FormSheetLayout
import net.ankio.auto.utils.BillTool
import net.ankio.auto.utils.DateUtils
import net.ankio.auto.utils.PrefManager
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeIcon
import net.ankio.theme.compat.ThemeIconButton
import net.ankio.theme.compat.ThemePrimaryButton
import net.ankio.theme.compat.ThemeSecondaryButton
import net.ankio.theme.compat.ThemeSwitch
import net.ankio.theme.compat.ThemeText
import net.ankio.theme.compat.ThemeTextField
import net.ankio.theme.compat.rememberBoundTextFieldState
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.ledger.yimu.RemoteBillRef

object BillEditorTags {
    const val UNCERTAIN = "be:uncertain"
    const val BOOK = "be:book"; const val MAIN_TYPES = "be:mainTypes"; const val AMOUNT = "be:amount"; const val FEE = "be:fee"
    const val NOT_COUNT = "be:notCount"; const val NOT_BUDGET = "be:notBudget"
    const val REMOTE_INFO = "be:yimu"
    const val EXCLUDED = "be:yimu:excluded"
    const val OUTSIDE_BUDGET = "be:yimu:notBudget"
    const val REIMBURSE = "be:yimu:reimburse"
    const val REFUNDED = "be:yimu:refunded"
    const val LOCATION = "be:yimu:location"
    const val RULE_CLOSE = "be:ruleClose"; const val CATEGORY = "be:category"; const val TIME = "be:time"
    const val CURRENCY = "be:currency"; const val TAGS = "be:tags"; const val REMARK = "be:remark"
    const val ACCOUNT1 = "be:account1"; const val ACCOUNT2 = "be:account2"; const val SWAP = "be:swap"
    const val PERSON = "be:person"; const val BILLS = "be:bills"
    const val REMEMBER_CATEGORY = "be:rememberCategory"; const val REMEMBER_ASSET = "be:rememberAsset"
    const val REMEMBER_TIME = "be:rememberTime"
    const val CANCEL = "be:cancel"; const val SAVE = "be:save"
    fun main(t: BillType) = "be:main:${t.name}"
    fun sub(t: BillType) = "be:sub:${t.name}"
    fun suggestion(n: String) = "be:sug:$n"
}

/** 需要旧对话框或网络的操作，由宿主实现 */
interface BillEditorHost {
    fun pickBook()
    fun pickCategory()
    fun pickTime()
    fun pickTags()
    fun pickCurrency()
    fun pickAsset(first: Boolean)
    fun pickBills()
    fun disableRule()
    fun cancel()
    fun confirm()
}

fun billTypeLabel(t: BillType) = when (t) {
    BillType.Expend -> R.string.float_expend
    BillType.Income -> R.string.float_income
    BillType.Transfer -> R.string.float_transfer
    BillType.ExpendReimbursement -> R.string.expend_reimbursement
    BillType.IncomeReimbursement -> R.string.income_reimbursement
    BillType.ExpendLending -> R.string.lend
    BillType.IncomeLending -> R.string.borrow
    BillType.ExpendRepayment -> R.string.expend_repayment
    BillType.IncomeRepayment -> R.string.income_repayment
    BillType.IncomeRefund -> R.string.refund
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun BillEditor(
    s: BillEditorState,
    host: BillEditorHost,
    /** 借贷对象候选（借出/还款给 borrowers，借入/收款 creditors，由宿主按类型给出） */
    personSuggestions: List<String> = emptyList(),
    currencyName: String = "",
    /** 外币换算提示（宿主用 BillTool.getConversionText 计算） */
    conversionText: String? = null,
    sources: List<BillInfoModel> = emptyList(),
    bookIcon: @Composable () -> Unit = {},
) {
    val b = s.bill
    val f = s.features
    val main = s.mainType
    val d = AnkioTheme.design
    FormSheetLayout(spacing = 10.dp, actions = {
        ThemeSecondaryButton(host::cancel, stringResource(R.string.btn_cancel), Modifier.weight(1f).testTag(BillEditorTags.CANCEL))
        ThemePrimaryButton(host::confirm, stringResource(R.string.btn_save), Modifier.weight(1f).testTag(BillEditorTags.SAVE))
    }) {
        if (b.isUncertain()) {
            Column(
                Modifier.fillMaxWidth().testTag(BillEditorTags.UNCERTAIN)
                    .background(d.colors.warmSoft, RoundedCornerShape(14.dp)).padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                ThemeText(stringResource(R.string.uncertain_bill), d.type.rowTitle, d.colors.warm)
                ThemeText(stringResource(R.string.uncertain_bill_hint), d.type.rowSub, d.colors.text)
            }
        }
        // 账本、金额和收支方向
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            Row(
                Modifier.heightIn(min = 44.dp).testTag(BillEditorTags.BOOK)
                    .clip(RoundedCornerShape(22.dp)).clickable(onClick = host::pickBook)
                    .padding(vertical = 4.dp).background(d.colors.tonal, RoundedCornerShape(22.dp))
                    .padding(horizontal = 10.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                bookIcon()
                Spacer(Modifier.width(6.dp))
                ThemeText(b.bookName, d.type.body.copy(fontWeight = FontWeight.Medium), d.colors.accent, Modifier.weight(1f, fill = false),
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                Chevron()
            }
            AmountInput(if (b.currency.isBlank()) PrefManager.baseCurrency else b.currencyCode(), s.amountText, s::onAmount, Modifier.testTag(BillEditorTags.AMOUNT))
            conversionText?.let { ThemeText(it, d.type.rowSub, d.colors.muted) }
        }
        Segmented(
            BillEditorLogic.mainTypes(f), main, { s.setMainType(it) },
            label = { stringResource(if (it == BillType.Transfer) R.string.editor_transfer_short else billTypeLabel(it)) },
            describe = { if (it == BillType.Transfer) stringResource(R.string.float_transfer) else null },
            tag = { BillEditorTags.main(it) },
            modifier = Modifier.testTag(BillEditorTags.MAIN_TYPES),
        )
        // 子类型
        val subs = BillEditorLogic.subTypes(main, f)
        if (subs.isNotEmpty()) Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            subs.forEach { st -> TagChip(stringResource(billTypeLabel(st)), Modifier.testTag(BillEditorTags.sub(st)), selected = b.type == st, onClick = { s.toggleSubType(st) }) }
        }
        EditorCard(compact = main == BillType.Transfer) {
            if (main != BillType.Transfer) {
                Field(stringResource(R.string.be_label_category), BillEditorTags.CATEGORY, b.cateName, host::pickCategory) {
                    CategoryIconByName(b.cateName, Modifier.size(24.dp), type = main.name,
                        billType = b.type, bookName = b.bookName)
                }
                RowDivider(0.dp)
            }
            if (f.assetManage) {
                val stackTransfer = b.type == BillType.Transfer && (LocalConfiguration.current.screenWidthDp < 360 ||
                    b.accountNameFrom.length > 6 || b.accountNameTo.length > 6)
                Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (!stackTransfer) ThemeText(stringResource(R.string.be_label_account), d.type.body, d.colors.muted, Modifier.width(62.dp))
                    Box(Modifier.weight(1f)) { Accounts(s, host, personSuggestions, stackTransfer) }
                }
                RowDivider(0.dp)
            }
            Field(stringResource(R.string.be_label_time), BillEditorTags.TIME, DateUtils.stampToDate(b.time), host::pickTime) {}
            if (f.multiCurrency) {
                RowDivider(0.dp)
                Field(stringResource(R.string.be_label_currency), BillEditorTags.CURRENCY, currencyName.ifEmpty { b.currencyCode() }, host::pickCurrency) {}
            }
            if (BillEditorLogic.showFee(main, f)) {
                ThemeTextField(s.feeText, s::onFee, Modifier.fillMaxWidth().testTag(BillEditorTags.FEE),
                    containerColor = d.colors.card,
                    label = stringResource(R.string.edit_fee), placeholder = stringResource(R.string.hint_fee),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text))
            }
            if (BillEditorLogic.showTags(b.type, f)) {
                RowDivider(0.dp)
                val tags = b.getTagList()
                Row(Modifier.fillMaxWidth().testTag(BillEditorTags.TAGS).clickable(onClick = host::pickTags).padding(vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    ThemeText(stringResource(R.string.be_label_tags), d.type.body, d.colors.muted, Modifier.width(62.dp))
                    FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End)) {
                        if (tags.isEmpty()) TagChip(stringResource(R.string.bill_tag_unselected), onClick = host::pickTags)
                        else tags.forEach { TagChip(it, selected = true, onClick = host::pickTags) }
                    }
                    Chevron()
                }
            }
            if (s.canMatch) RefundLink(s, host)
            ThemeTextField(b.remark, { r -> s.edit { remark = r } },
                Modifier.fillMaxWidth().heightIn(max = 220.dp).testTag(BillEditorTags.REMARK),
                label = stringResource(R.string.float_remark), singleLine = false, maxLines = 8, containerColor = d.colors.card)
        }
        if (f.remoteInfo != null) {
            RemoteStatus(f.remoteInfo, if (b.currency.isBlank()) PrefManager.baseCurrency else b.currencyCode())
        } else if (!f.remoteEdit && !f.yiMu && (f.flagNotCount || f.flagNotBudget)) {
            EditorCard {
                ThemeText(stringResource(R.string.editor_bill_flags), d.type.rowTitle, d.colors.accent)
                if (f.flagNotCount) FlagSwitch(R.string.bill_flag_not_count, BillEditorTags.NOT_COUNT,
                    b.hasFlag(BillInfoModel.FLAG_NOT_COUNT)) { s.setFlag(BillInfoModel.FLAG_NOT_COUNT, it) }
                if (f.flagNotBudget) FlagSwitch(R.string.bill_flag_not_budget, BillEditorTags.NOT_BUDGET,
                    b.hasFlag(BillInfoModel.FLAG_NOT_BUDGET)) { s.setFlag(BillInfoModel.FLAG_NOT_BUDGET, it) }
            }
        }
        val parents = if (f.remoteEdit) sources else listOfNotNull(s.bill.takeIf { it.appDataId > 0 || it.id > 0 })
        val offerMemory = !f.remoteEdit || canRememberRemote(b, sources)
        val showRule = f.showRuleName && b.ruleName.isNotBlank()
        if (showRule || parents.isNotEmpty() || offerMemory) EditorCard {
            if (showRule) Row(verticalAlignment = Alignment.CenterVertically) {
                ThemeIcon(R.drawable.home_rule, null, tint = d.colors.accent, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                ThemeText(b.ruleName, d.type.rowSub, d.colors.text, Modifier.weight(1f))
                if (!b.generateByAi() && !s.ruleDisabled) ThemeIconButton(
                    onClick = host::disableRule, modifier = Modifier.testTag(BillEditorTags.RULE_CLOSE),
                ) {
                    ThemeIcon(R.drawable.ic_cancel, stringResource(R.string.disable_rule_title), tint = d.colors.muted)
                }
            }
            BillSources(parents, "be:sources")
            if (offerMemory) MemoryOptions(s, b)
        }
    }
}

@Composable
private fun FlagSwitch(label: Int, tag: String, checked: Boolean, change: (Boolean) -> Unit) {
    val d = AnkioTheme.design
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(tag)
            .toggleable(checked, role = Role.Switch, onValueChange = change),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ThemeText(stringResource(label), d.type.body, d.colors.text, Modifier.weight(1f))
        ThemeSwitch(checked, change, Modifier.clearAndSetSemantics {})
    }
}

/** 键值行：左侧标签，右侧图标 + 取值 + 箭头 */
@Composable
private fun Field(label: String, tag: String, text: String, onClick: () -> Unit, icon: @Composable () -> Unit) {
    val d = AnkioTheme.design
    Row(Modifier.fillMaxWidth().testTag(tag).clickable(onClick = onClick).heightIn(min = 48.dp).padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        ThemeText(label, d.type.body, d.colors.muted, Modifier.padding(end = 8.dp))
        Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End), verticalAlignment = Alignment.CenterVertically) {
            icon()
            ThemeText(text.ifEmpty { "-" }, d.type.body.copy(fontWeight = FontWeight.Medium, textAlign = TextAlign.End), d.colors.text,
                Modifier.weight(1f, fill = false), maxLines = if (tag == BillEditorTags.CATEGORY) 3 else 2,
                overflow = TextOverflow.Ellipsis)
        }
        Chevron()
    }
}

/** 大号金额输入（居中，当前币种前缀） */
@Composable
private fun AmountInput(code: String, value: String, onChange: (String) -> Unit, modifier: Modifier = Modifier) {
    val d = AnkioTheme.design
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
        ThemeText(BillTool.currencySymbol(code), d.type.sheetAmount.copy(fontSize = 26.sp), d.colors.accent)
        Spacer(Modifier.width(4.dp))
        BasicTextField(
            state = rememberBoundTextFieldState(value, onChange),
            modifier = modifier.width(IntrinsicSize.Min).widthIn(min = 60.dp),
            textStyle = d.type.sheetAmount.copy(color = d.colors.text),
            lineLimits = TextFieldLineLimits.SingleLine,
            cursorBrush = SolidColor(d.colors.accent),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        )
    }
}
