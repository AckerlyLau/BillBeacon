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
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.SwapVert
import androidx.compose.runtime.Composable
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import net.ankio.auto.R
import net.ankio.auto.http.api.YiMuMcpAPI
import net.ankio.auto.ui.screen.common.AssetIconByName
import net.ankio.auto.ui.screen.common.Chevron
import net.ankio.auto.ui.screen.common.TagChip
import net.ankio.auto.utils.BillTool
import net.ankio.auto.utils.DateUtils
import net.ankio.auto.utils.PrefManager
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeCheckbox
import net.ankio.theme.compat.ThemeIcon
import net.ankio.theme.compat.ThemeIconButton
import net.ankio.theme.compat.ThemeSecondaryButton
import net.ankio.theme.compat.ThemeText
import net.ankio.theme.compat.ThemeTextField
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.yimu.RemoteBillRef
import org.ezbook.server.refund.RefundEligibility
import org.ezbook.server.refund.RefundTier
import org.ezbook.server.tools.runCatchingExceptCancel

@Composable
internal fun EditorCard(compact: Boolean = false, content: @Composable ColumnScope.() -> Unit) {
    val d = AnkioTheme.design
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(d.colors.tonalLow)
            .padding(horizontal = if (compact) 8.dp else 12.dp, vertical = 8.dp),
        content = content,
    )
}

@Composable
internal fun RemoteStatus(info: RemoteBillRef, currency: String) {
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
internal fun MemoryOptions(s: BillEditorState, b: BillInfoModel) {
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

@Composable
private fun AccountChip(name: String, tag: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Row(modifier.testTag(tag).clickable(onClick = onClick).heightIn(min = 40.dp).padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        AssetIconByName(name, Modifier.size(24.dp)); Spacer(Modifier.width(6.dp))
        ThemeText(name.ifEmpty { "-" }, AnkioTheme.textStyles.body1, AnkioTheme.colorScheme.onSurface)
    }
}

@Composable
internal fun Accounts(s: BillEditorState, host: BillEditorHost, suggestions: List<String>, stackTransfer: Boolean) {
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
            Chevron()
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
internal fun RefundLink(s: BillEditorState, host: BillEditorHost) {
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
