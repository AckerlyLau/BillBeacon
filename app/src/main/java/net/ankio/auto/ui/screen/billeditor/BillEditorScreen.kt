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
import androidx.compose.foundation.layout.ColumnScope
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.SwapVert
import androidx.compose.runtime.Composable
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.ankio.auto.R
import net.ankio.auto.ui.screen.common.AssetIconByName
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
import net.ankio.theme.compat.ThemeCheckbox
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
import net.ankio.auto.http.api.YiMuMcpAPI
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.refund.RefundEligibility
import org.ezbook.server.refund.RefundTier
import org.ezbook.server.tools.runCatchingExceptCancel

object BillEditorTags {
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
    // 草稿原地更新。为各卡片提供当前版本的只读快照，避免切换标记或分类后仍显示旧值。
    val b = remember(s, s.version) { s.bill.copy() }
    val f = s.features
    val main = s.mainType
    val d = AnkioTheme.design
    FormSheetLayout(spacing = 10.dp, actions = {
        ThemeSecondaryButton(host::cancel, stringResource(R.string.btn_cancel), Modifier.weight(1f).testTag(BillEditorTags.CANCEL))
        ThemePrimaryButton(host::confirm, stringResource(R.string.btn_save), Modifier.weight(1f).testTag(BillEditorTags.SAVE))
    }) {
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
private fun EditorCard(compact: Boolean = false, content: @Composable ColumnScope.() -> Unit) {
    val d = AnkioTheme.design
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(d.colors.tonalLow)
            .padding(horizontal = if (compact) 8.dp else 12.dp, vertical = 8.dp),
        content = content,
    )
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

@Composable
private fun RemoteStatus(info: RemoteBillRef, currency: String) {
    val d = AnkioTheme.design
    @Composable fun detail(label: Int, value: String, tag: String, active: Boolean? = null) {
        Row(Modifier.fillMaxWidth().testTag(tag).semantics(mergeDescendants = true) {}.padding(vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            ThemeText(stringResource(label), d.type.rowSub, d.colors.muted, Modifier.widthIn(max = 110.dp))
            if (active == null) {
                ThemeText(value, d.type.body.copy(textAlign = TextAlign.End), d.colors.text, Modifier.weight(1f))
            } else {
                Spacer(Modifier.weight(1f))
                ThemeText(value, d.type.caption, if (active) d.colors.accent else d.colors.muted,
                    Modifier.background(if (active) d.colors.accentSoft else d.colors.muted.copy(alpha = .1f),
                        RoundedCornerShape(8.dp)).padding(horizontal = 10.dp, vertical = 4.dp))
            }
        }
    }
    val yes = stringResource(R.string.review_yes)
    val no = stringResource(R.string.review_no)
    EditorCard {
        ThemeText(stringResource(R.string.editor_yimu_info), d.type.rowTitle, d.colors.accent, Modifier.testTag(BillEditorTags.REMOTE_INFO))
        ThemeText(stringResource(R.string.editor_yimu_hint), d.type.caption, d.colors.muted, Modifier.padding(vertical = 4.dp))
        detail(R.string.bill_flag_not_count, if (info.isExcluded) yes else no, BillEditorTags.EXCLUDED, info.isExcluded)
        detail(R.string.bill_flag_not_budget, if (info.isNotBudget) yes else no, BillEditorTags.OUTSIDE_BUDGET, info.isNotBudget)
        detail(R.string.editor_reimburse, if (info.isReimburse) yes else no, BillEditorTags.REIMBURSE, info.isReimburse)
        detail(R.string.editor_refunded, "${BillTool.formatAmount(info.refundedAmount)} $currency", BillEditorTags.REFUNDED)
        detail(R.string.editor_location, info.location.ifBlank { stringResource(R.string.editor_no_location) }, BillEditorTags.LOCATION)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MemoryOptions(s: BillEditorState, b: BillInfoModel) {
    val d = AnkioTheme.design
    @Composable fun option(tag: String, checked: Boolean, change: (Boolean) -> Unit, label: @Composable () -> Unit) {
        Row(
            Modifier.heightIn(min = 48.dp).testTag(tag)
                .toggleable(checked, role = Role.Checkbox, onValueChange = change),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ThemeCheckbox(checked, change, Modifier.clearAndSetSemantics {})
            label()
        }
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        option(BillEditorTags.REMEMBER_CATEGORY, s.rememberCategory, {
            s.rememberCategory = it
            if (!it) s.rememberTime = false
        }) { ThemeText(stringResource(R.string.setting_auto_create_category), d.type.body, d.colors.text) }
        if (s.features.assetManage) {
            option(BillEditorTags.REMEMBER_ASSET, s.rememberAsset, { s.rememberAsset = it }) {
                ThemeText(stringResource(R.string.setting_auto_asset_mapping), d.type.body, d.colors.text)
            }
        }
    }
    if (s.rememberCategory) {
        val (start, end) = BillEditorLogic.timeSlot(b.time)
        option(BillEditorTags.REMEMBER_TIME, s.rememberTime, { s.rememberTime = it }) {
            Column {
                ThemeText(stringResource(R.string.remember_time), d.type.rowSub, d.colors.text)
                ThemeText(stringResource(R.string.remember_time_window, start, end), d.type.caption, d.colors.muted)
            }
        }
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


@Composable
private fun AccountChip(name: String, tag: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Row(modifier.testTag(tag).clickable(onClick = onClick).heightIn(min = 40.dp).padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        AssetIconByName(name, Modifier.size(24.dp)); Spacer(Modifier.width(6.dp))
        ThemeText(name.ifEmpty { "-" }, AnkioTheme.textStyles.body1, AnkioTheme.colorScheme.onSurface)
    }
}

@Composable
private fun Accounts(s: BillEditorState, host: BillEditorHost, suggestions: List<String>, stackTransfer: Boolean) {
    // 强跳过模式下 s 实例不变会跳过重组，这里显式读取版本号订阅账单变化
    @Suppress("UNUSED_VARIABLE") val v = s.version
    val b = s.bill
    val c = AnkioTheme.colorScheme
    if (stackTransfer) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                TransferAccount(stringResource(R.string.bill_transfer_from), b.accountNameFrom, BillEditorTags.ACCOUNT1) {
                    host.pickAsset(true)
                }
                TransferAccount(stringResource(R.string.bill_transfer_to), b.accountNameTo, BillEditorTags.ACCOUNT2) {
                    host.pickAsset(false)
                }
            }
            ThemeIconButton(onClick = s::swap, modifier = Modifier.testTag(BillEditorTags.SWAP)) {
                ThemeIcon(Icons.Filled.SwapVert, stringResource(R.string.bill_swap_accounts), tint = c.primary)
            }
        }
        return
    }
    val swap: @Composable () -> Unit = {
        ThemeIconButton(onClick = s::swap, modifier = Modifier.testTag(BillEditorTags.SWAP)) {
            ThemeText(stringResource(R.string.transfer_direction_arrow), AnkioTheme.textStyles.body1, c.primary)
        }
    }
    @Composable fun person(value: String, set: (String) -> Unit, hint: Int, modifier: Modifier) = Column(modifier) {
        ThemeTextField(value, set, Modifier.fillMaxWidth().testTag(BillEditorTags.PERSON), label = stringResource(hint))
        val matches = suggestions.filter { it != value && (value.isEmpty() || it.contains(value)) }.take(6)
        if (matches.isNotEmpty()) Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            matches.forEach { m -> TagChip(m, Modifier.testTag(BillEditorTags.suggestion(m)), onClick = { set(m) }) }
        }
    }
    when (BillEditorLogic.accountLayout(b.type)) {
        // 设计稿：单账户时整行可点，右对齐取值 + 箭头
        AccountLayout.SINGLE -> Row(
            Modifier.fillMaxWidth().testTag(BillEditorTags.ACCOUNT1).clickable { host.pickAsset(true) }.padding(vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End), verticalAlignment = Alignment.CenterVertically,
        ) {
            AssetIconByName(b.accountNameFrom, Modifier.size(22.dp))
            ThemeText(b.accountNameFrom.ifEmpty { "-" }, AnkioTheme.design.type.body, AnkioTheme.design.colors.text)
            net.ankio.auto.ui.screen.common.Chevron()
        }
        AccountLayout.SINGLE_WITH_BILLS -> Row(verticalAlignment = Alignment.CenterVertically) {
            AccountChip(b.accountNameFrom, BillEditorTags.ACCOUNT1, { host.pickAsset(true) }, Modifier.weight(1f))
            val n = BillEditorLogic.chosenBills(b).size
            if (!s.canMatch) TagChip(if (n == 0) stringResource(R.string.float_choose_bill) else pluralStringResource(R.plurals.float_choose_bills, n, n),
                Modifier.testTag(BillEditorTags.BILLS), onClick = host::pickBills)
        }
        AccountLayout.TRANSFER -> Row(verticalAlignment = Alignment.CenterVertically) {
            AccountChip(b.accountNameFrom, BillEditorTags.ACCOUNT1, { host.pickAsset(true) }, Modifier.weight(1f)); swap()
            AccountChip(b.accountNameTo, BillEditorTags.ACCOUNT2, { host.pickAsset(false) }, Modifier.weight(1f))
        }
        AccountLayout.ACCOUNT_TO_PERSON -> Row(verticalAlignment = Alignment.CenterVertically) {
            AccountChip(b.accountNameFrom, BillEditorTags.ACCOUNT1, { host.pickAsset(true) }, Modifier.weight(1f)); swap()
            person(b.accountNameTo, { v -> s.edit { accountNameTo = v } },
                if (b.type == BillType.ExpendLending) R.string.float_expend_debt else R.string.float_income_debt, Modifier.weight(1f))
        }
        AccountLayout.PERSON_TO_ACCOUNT -> Row(verticalAlignment = Alignment.CenterVertically) {
            person(b.accountNameFrom, { v -> s.edit { accountNameFrom = v } },
                if (b.type == BillType.IncomeLending) R.string.float_income_debt else R.string.float_expend_debt, Modifier.weight(1f)); swap()
            AccountChip(b.accountNameTo, BillEditorTags.ACCOUNT2, { host.pickAsset(false) }, Modifier.weight(1f))
        }
    }
}

@Composable
private fun TransferAccount(label: String, name: String, tag: String, onClick: () -> Unit) {
    val d = AnkioTheme.design
    Row(Modifier.fillMaxWidth().testTag(tag).clickable(onClick = onClick).heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        ThemeText(label, d.type.rowSub, d.colors.muted)
        AssetIconByName(name, Modifier.size(20.dp))
        // 让长卡名均衡换行，银行名和尾号都可见。
        ThemeText(name.ifEmpty { "-" }, d.type.body.copy(lineBreak = LineBreak.Heading),
            d.colors.text, Modifier.weight(1f))
    }
}

@Composable
private fun RefundLink(s: BillEditorState, host: BillEditorHost) {
    // 空关联时尚未读取手选摘要。和 Accounts 一样，订阅账单版本以观察就地变化的 extendData。
    @Suppress("UNUSED_VARIABLE") val v = s.version
    val c = AnkioTheme.colorScheme
    val t = AnkioTheme.textStyles
    val decision = s.refund
    val id = s.bill.extendData
    val target = s.manualOrigin ?: decision?.candidates?.find { it.remoteId == id }
    val matched = decision?.matchedCandidate
    val recommended = !s.chosenByUser && matched != null && decision.tier != RefundTier.LOW &&
        (matched.remoteId == id || id.isBlank() && decision.tier == RefundTier.MEDIUM)
    Column(Modifier.fillMaxWidth().testTag("refund:card"), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (s.matching) ThemeText(stringResource(R.string.yimu_matching_now), t.footnote1, c.onSurfaceVariant)
        if (recommended || id.isNotBlank()) {
            val label = when {
                !recommended -> R.string.yimu_selected_expense
                id.isNotBlank() -> R.string.yimu_recommended
                else -> R.string.yimu_possible
            }
            ThemeText(stringResource(label), t.body1, c.primary, Modifier.clickable { host.pickBills() })
            val base = PrefManager.baseCurrency
            val selected = target ?: matched?.takeIf { recommended }
            val cached = produceState<ExternalBillModel?>(null, id, selected) {
                value = if (id.isNotBlank() && selected == null) runCatchingExceptCancel {
                    YiMuMcpAPI.refundOrigin(id, PrefManager.yimuEndpointChangedAt)
                }.getOrNull() else null
            }
            val row = selected ?: cached.value?.takeIf { it.remoteId == id }
            val manual = s.manualExpense?.takeIf { it.remoteId == id }
            if (row != null) {
                val code = RefundEligibility.currency(row, base)
                ThemeText(listOf(DateUtils.stampToDate(row.time), "$code ${BillTool.formatAmount(row.money)}",
                    row.category, row.remark).filter(String::isNotBlank).joinToString(" · "), t.body2, c.onSurface)
                val allowed = RefundEligibility.acceptsCurrency(s.bill, row, base)
                ThemeText(if (allowed) stringResource(R.string.refund_available_balance, code,
                    BillTool.formatAmount(RefundEligibility.remaining(row))) else stringResource(R.string.refund_same_currency, base),
                    t.footnote1, if (allowed) c.primary else AnkioTheme.design.colors.danger,
                    Modifier.testTag("refund:balance"))
            } else if (manual != null) {
                ThemeText(listOf(DateUtils.stampToDate(manual.time), "$base ${BillTool.formatAmount(manual.money)}",
                    manual.category, manual.remark).filter(String::isNotBlank).joinToString(" · "), t.body2, c.onSurface)
            }
            if (recommended) ThemeText(decision.reason, t.footnote1, c.onSurfaceVariant)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ThemeSecondaryButton(host::pickBills, stringResource(if (id.isBlank()) R.string.yimu_select_expense
                else R.string.yimu_change), Modifier.weight(1f).testTag(BillEditorTags.BILLS))
            if (id.isNotBlank()) ThemeSecondaryButton({ s.chooseRefund("") }, stringResource(R.string.yimu_unlink),
                Modifier.weight(1f).testTag("refund:unlink"))
        }
    }
}
