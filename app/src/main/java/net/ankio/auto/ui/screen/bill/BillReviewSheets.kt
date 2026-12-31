/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.bill

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import net.ankio.auto.R
import net.ankio.auto.ui.api.BaseSheetDialog
import net.ankio.auto.ui.dialog.AssetsSelectorDialog
import net.ankio.auto.ui.dialog.BookSelectorDialog
import net.ankio.auto.ui.dialog.CategorySelectorDialog
import net.ankio.auto.ui.screen.billeditor.BillSources
import net.ankio.auto.ui.screen.billeditor.linkedParents
import net.ankio.auto.ui.screen.billeditor.withRecognition
import net.ankio.auto.ui.screen.common.ActionTone
import net.ankio.auto.ui.screen.common.BillRow
import net.ankio.auto.ui.screen.common.BillRowPrefs
import net.ankio.auto.ui.screen.common.CompactActionButton
import net.ankio.auto.ui.screen.common.DesignCard
import net.ankio.auto.ui.screen.common.RowDivider
import net.ankio.auto.ui.screen.common.SheetTitle
import net.ankio.auto.ui.screen.common.StatusTag
import net.ankio.auto.ui.screen.common.displayCurrencyCode
import net.ankio.auto.ui.screen.sheet.FormSheetLayout
import net.ankio.auto.utils.BillTool
import net.ankio.auto.utils.DateUtils
import net.ankio.auto.utils.PrefManager
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeCheckbox
import net.ankio.theme.compat.ThemeCustomButton
import net.ankio.theme.compat.ThemeIcon
import net.ankio.theme.compat.ThemeIconButton
import net.ankio.theme.compat.ThemePrimaryButton
import net.ankio.theme.compat.ThemeSecondaryButton
import net.ankio.theme.compat.ThemeText
import net.ankio.theme.compat.ThemeTextField
import net.ankio.theme.sheet.ThemeBottomSheet
import org.ezbook.server.constant.AssetsType
import org.ezbook.server.constant.BillState
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.DuplicateResolution

private class ReviewDraft(val original: BillInfoModel) {
    var bill by mutableStateOf(original)
    var categoryRule by mutableStateOf(false)
    var assetMap by mutableStateOf(false)
    val fieldsChanged get() = bill != original

    // 补充记忆规则的识别来源不属于用户修改的一木字段。
    fun edits(parents: List<BillInfoModel>) = ReviewEdits(
        bill.withRecognition(original, parents), categoryRule, assetMap && PrefManager.featureAssetManage, fieldsChanged,
    )
}

/** 摘要和确认键共用固定操作栏，选择项滚出屏幕后仍能核对写入结果。 */
@Composable
private fun ReviewActions(
    @StringRes effect: Int, @StringRes submit: Int, tag: String, onDismiss: () -> Unit,
    enabled: Boolean = true, destructive: Boolean = false, onConfirm: () -> Unit,
) {
    val d = AnkioTheme.design
    val tint = when {
        destructive -> d.colors.danger
        effect == R.string.buffer_effect_linked -> d.colors.warning
        else -> d.colors.text
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        ThemeText(stringResource(effect), d.type.rowSub, tint,
            Modifier.testTag("buffer:effect").semantics { liveRegion = LiveRegionMode.Polite })
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically) {
            ThemeSecondaryButton(onDismiss, stringResource(R.string.btn_cancel), Modifier.weight(.4f).testTag("buffer:cancel"))
            val confirm = Modifier.weight(.6f).testTag(tag)
            if (destructive) {
                ThemeCustomButton(onConfirm, stringResource(submit), d.colors.danger, AnkioTheme.colorScheme.onError,
                    confirm, enabled)
            } else ThemePrimaryButton(onConfirm, stringResource(submit), confirm, enabled)
        }
    }
}

/** 两种本地决议共用本地草稿，切换为一木原单时不会把本地字段一并带过去。 */
@Composable
fun CompareSheet(
    row: BufferEntry.DuplicateReview, prefs: BillRowPrefs, onDismiss: () -> Unit,
    onResolve: (DuplicateResolution, ReviewEdits?) -> Unit,
) {
    val d = AnkioTheme.design
    val local = row.local
    var selection by remember(row) { mutableStateOf(row.recommendation) }
    val choice = selection
    var adjusting by remember(row) { mutableStateOf(false) }
    val captured = remember(row) { local?.let(::ReviewDraft) }
    val remote = remember(row) { ReviewDraft(row.displayBill) }
    var details by remember(row) { mutableStateOf<DecisionBill?>(null) }
    details?.let {
        BillDecisionDetailSheet(it) { details = null }
        return
    }
    val discard = choice == DuplicateResolution.DISCARD_BOTH
    val draft = when (choice) {
        DuplicateResolution.KEEP_REMOTE -> remote
        DuplicateResolution.UPDATE_REMOTE_WITH_LOCAL, DuplicateResolution.KEEP_BOTH -> captured
        DuplicateResolution.DISCARD_BOTH -> null
    }
    val edited = adjusting && draft?.fieldsChanged == true
    val (submit, effect) = when (choice) {
        DuplicateResolution.KEEP_REMOTE -> if (edited) {
            R.string.buffer_decide_apply to R.string.buffer_effect_correct
        } else R.string.buffer_decide_keep to
            if (local == null) R.string.buffer_effect_check_remote else R.string.buffer_effect_keep
        DuplicateResolution.UPDATE_REMOTE_WITH_LOCAL -> R.string.buffer_decide_update to
            if (local?.state == BillState.Synced) R.string.buffer_effect_linked else R.string.buffer_effect_update
        DuplicateResolution.KEEP_BOTH -> R.string.buffer_decide_both to when {
            local?.state != BillState.Synced -> R.string.buffer_effect_both
            edited -> R.string.buffer_effect_existing_edit
            else -> R.string.buffer_effect_existing
        }
        DuplicateResolution.DISCARD_BOTH -> when {
            local == null -> R.string.buffer_delete_remote to R.string.buffer_effect_delete_remote
            row.snapshot.hasOtherRemote || local.state == BillState.Synced ->
                R.string.buffer_delete_both to R.string.buffer_effect_delete_linked
            else -> R.string.buffer_delete_both to R.string.buffer_effect_delete_both
        }
    }
    ThemeBottomSheet(onDismissRequest = onDismiss) {
        FormSheetLayout(actions = {
            ReviewActions(effect, submit, "buffer:confirm", onDismiss, destructive = discard) {
                // 切换选项后必须等确认按钮与影响提示同步更新，不能沿用上一项的确认。
                if (selection == choice) onResolve(choice, if (adjusting) draft?.edits(listOfNotNull(local)) else null)
            }
        }) {
            SheetTitle(stringResource(R.string.buffer_compare))
            val localBest = row.recommendation == DuplicateResolution.UPDATE_REMOTE_WITH_LOCAL
            ReviewSide(row.displayBill, prefs, !localBest, row.external) { details = row.decisionBill() }
            if (local != null) {
                ReviewSide(local, prefs, localBest) { details = DecisionBill(local) }
                if (local.state == BillState.Synced) {
                    ThemeText(stringResource(R.string.buffer_duplicate_synced), d.type.rowSub, d.colors.warning)
                }
            }
            RowDivider(0.dp)
            // 删除提示在窄屏上会多占一行，操作栏增高后仍需完整展示选中的决议。
            val deleteOption = remember { BringIntoViewRequester() }
            if (discard) LaunchedEffect(deleteOption) { deleteOption.bringIntoView() }
            Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                for (option in DuplicateResolution.entries) {
                    val title = when (option) {
                        DuplicateResolution.KEEP_REMOTE -> R.string.buffer_keep_remote
                        DuplicateResolution.UPDATE_REMOTE_WITH_LOCAL -> R.string.buffer_keep_local
                        DuplicateResolution.KEEP_BOTH -> R.string.buffer_keep_both
                        DuplicateResolution.DISCARD_BOTH -> R.string.buffer_discard_both
                    }
                    val selected = choice == option
                    val delete = option == DuplicateResolution.DISCARD_BOTH
                    val enabled = local != null || option == DuplicateResolution.KEEP_REMOTE || delete
                    val foreground = if (delete) d.colors.danger else d.colors.accent
                    val background = if (delete) d.colors.dangerSoft else d.colors.accentSoft
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                        .then(if (selected) Modifier.background(background) else Modifier)
                        .then(if (delete) Modifier.bringIntoViewRequester(deleteOption) else Modifier)
                        .testTag("buffer:resolve:$option")
                        .selectable(selected, enabled = enabled, role = Role.RadioButton) { selection = option }
                        .heightIn(min = 48.dp).padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        ThemeText(stringResource(title), d.type.body,
                            if (selected || delete) foreground else if (enabled) d.colors.text else d.colors.muted,
                            Modifier.weight(1f))
                        if (selected) ThemeIcon(Icons.Filled.CheckCircle, null, tint = foreground)
                    }
                }
            }
            if (draft == null) return@FormSheetLayout
            if (!adjusting) {
                ThemeSecondaryButton({ adjusting = true }, stringResource(R.string.review_adjust),
                    Modifier.fillMaxWidth().testTag("buffer:adjust"))
            } else {
                ThemeText(stringResource(if (draft === remote) R.string.review_remote_fields else R.string.review_local_fields),
                    d.type.rowTitle, d.colors.text)
                ReviewFields(draft, listOfNotNull(local), categoryOnly = false)
            }
        }
    }
}

@Composable
private fun ReviewSide(
    bill: BillInfoModel, prefs: BillRowPrefs, recommended: Boolean, remote: ExternalBillModel? = null,
    onDetail: () -> Unit,
) {
    val d = AnkioTheme.design
    val side = if (remote != null) "remote" else "local"
    val outline = if (recommended) Modifier.border(1.dp, d.colors.accent, RoundedCornerShape(d.dimens.cardRadius)) else Modifier
    DesignCard(Modifier.testTag("buffer:compare:$side").then(outline)) {
        FlowRow(Modifier.padding(horizontal = d.dimens.cardPadding, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            ThemeText(stringResource(if (remote != null) R.string.buffer_remote else R.string.buffer_local), d.type.rowTitle, d.colors.text)
            if (recommended) StatusTag(stringResource(R.string.buffer_best), d.colors.accent, d.colors.accentSoft)
            CompactActionButton(R.string.buffer_detail, ActionTone.SECONDARY, "buffer:compare:detail:$side", onClick = onDetail)
        }
        RowDivider(0.dp)
        BillRow(bill, prefs = prefs, container = false, detailed = true)
        Column(Modifier.fillMaxWidth().padding(horizontal = d.dimens.cardPadding, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (remote == null) BillSources(listOf(bill), "buffer:localSource")
            else {
                var open by remember(remote) { mutableStateOf(false) }
                CompactActionButton(if (open) R.string.review_hide_sources else R.string.review_remote_details,
                    ActionTone.SECONDARY, "buffer:remoteSource") { open = !open }
                if (open) RemoteDetails(remote, bill)
            }
        }
    }
}

@Composable
internal fun RemoteDetails(row: ExternalBillModel, bill: BillInfoModel) {
    val d = AnkioTheme.design
    @Composable fun line(label: Int, value: String) {
        ThemeText(stringResource(label) + "  " + value.ifBlank { "—" }, d.type.rowSub, d.colors.text)
    }
    RowDivider(0.dp)
    line(R.string.review_remote_id, row.remoteId)
    line(R.string.type_money, listOf(BillTool.formatAmount(bill.money), bill.displayCurrencyCode()).joinToString(" ").trim())
    line(R.string.book_info_label, bill.bookName)
    line(R.string.be_label_category, bill.cateName)
    line(R.string.be_label_account, listOf(bill.accountNameFrom, bill.accountNameTo).filter(String::isNotBlank).joinToString(" → "))
    line(R.string.be_label_tags, bill.getTagList().joinToString(" · "))
    line(R.string.float_remark, bill.remark)
    line(R.string.be_label_time, DateUtils.stampToDate(bill.time))
    if (row.location.isNotBlank()) line(R.string.buffer_location, row.location)
    line(R.string.bill_flag_not_count, stringResource(if (bill.hasFlag(BillInfoModel.FLAG_NOT_COUNT)) R.string.review_yes else R.string.review_no))
    line(R.string.bill_flag_not_budget, stringResource(if (bill.hasFlag(BillInfoModel.FLAG_NOT_BUDGET)) R.string.review_yes else R.string.review_no))
    if (row.refundedAmount > 0) line(R.string.refund, BillTool.formatAmount(row.refundedAmount))
    if (bill.fee != 0.0) line(R.string.review_fee, BillTool.formatAmount(kotlin.math.abs(bill.fee)))
}

@Composable
internal fun CategoryReviewSheet(row: BufferEntry.CategoryReview, onDismiss: () -> Unit, onApply: (ReviewEdits) -> Unit) {
    val draft = remember(row) { ReviewDraft(row.suggestedPatch.suggestedBill ?: row.displayBill) }
    val parents by produceState(emptyList<BillInfoModel>(), row) { value = linkedParents(row.external.remoteId) }
    ThemeBottomSheet(onDismissRequest = onDismiss) {
        FormSheetLayout(actions = {
            ReviewActions(R.string.buffer_effect_category, R.string.buffer_decide_apply,
                "buffer:category:apply", onDismiss, enabled = draft.bill.cateName.isNotBlank()) {
                onApply(draft.edits(parents))
            }
        }) {
            SheetTitle(stringResource(R.string.review_correct_category))
            BillRow(row.displayBill, prefs = BillRowPrefs(), container = false, detailed = true)
            BillSources(parents, "buffer:category:sources")
            ReviewFields(draft, parents, categoryOnly = true)
        }
    }
}

@Composable
private fun ReviewFields(draft: ReviewDraft, parents: List<BillInfoModel>, categoryOnly: Boolean) {
    val context = LocalContext.current
    val bill = draft.bill
    val d = AnkioTheme.design
    @Composable fun field(key: String, label: Int, value: String, change: (String) -> Unit, pick: () -> Unit) {
        ThemeTextField(value, change, Modifier.fillMaxWidth().testTag("buffer:edit:$key"),
            label = stringResource(label), trailingIcon = {
                ThemeIconButton(pick, modifier = Modifier.testTag("buffer:pick:$key")) {
                    ThemeIcon(Icons.Filled.ArrowDropDown, stringResource(label), tint = d.colors.accent)
                }
            })
    }
    if (!categoryOnly) {
        field("book", R.string.book_info_label, bill.bookName, { draft.bill = draft.bill.copy(bookName = it) }) {
            BaseSheetDialog.create<BookSelectorDialog>(context).setCurrent(bill.bookName)
                .setCallback { book, _ -> draft.bill = draft.bill.copy(bookName = book.name) }.show()
        }
    }
    field("category", R.string.be_label_category, bill.cateName, { draft.bill = draft.bill.copy(cateName = it) }) {
        BaseSheetDialog.create<CategorySelectorDialog>(context).setBookName(bill.bookName).setType(BillTool.getType(bill.type))
            .setCurrentCategory(bill.cateName)
            .setCallback { parent, child ->
                draft.bill = draft.bill.copy(cateName = BillTool.getCateName(parent?.name.orEmpty(), child?.name))
            }.show()
    }
    if (!categoryOnly && PrefManager.featureAssetManage) {
        field("account", R.string.be_label_account, bill.accountNameFrom, { draft.bill = draft.bill.copy(accountNameFrom = it) }) {
            BaseSheetDialog.create<AssetsSelectorDialog>(context).setFilter(listOf(AssetsType.NORMAL, AssetsType.CREDIT))
                .setCurrent(bill.accountNameFrom).setCallback { draft.bill = draft.bill.copy(accountNameFrom = it.name) }.show()
        }
    }
    if (!categoryOnly) {
        ThemeTextField(bill.remark, { draft.bill = draft.bill.copy(remark = it) },
            Modifier.fillMaxWidth().heightIn(max = 220.dp).testTag("buffer:edit:remark"), label = stringResource(R.string.float_remark),
            singleLine = false, maxLines = 5)
    }
    val source = bill.withRecognition(draft.original, parents)
    if (source.shopName.isNotBlank() || source.shopItem.isNotBlank()) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            ThemeCheckbox(draft.categoryRule, { draft.categoryRule = it }, Modifier.testTag("buffer:remember:category"))
            ThemeText(stringResource(R.string.setting_auto_create_category), d.type.body, d.colors.text)
        }
    }
    if (!categoryOnly && PrefManager.featureAssetManage && source.rawAccountNameFrom.isNotBlank()) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            ThemeCheckbox(draft.assetMap, { draft.assetMap = it }, Modifier.testTag("buffer:remember:asset"))
            ThemeText(stringResource(R.string.setting_auto_asset_mapping), d.type.body, d.colors.text)
        }
    }
}
