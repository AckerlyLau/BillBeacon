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

package net.ankio.auto.ui.screen.bill

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Description
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.withSaveLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import net.ankio.auto.R
import net.ankio.auto.ui.screen.common.ActionRow
import net.ankio.auto.ui.screen.common.ActionTone
import net.ankio.auto.ui.screen.common.BillRow
import net.ankio.auto.ui.screen.common.BillRowPrefs
import net.ankio.auto.ui.screen.common.BillRowTags
import net.ankio.auto.ui.screen.common.CompactActionButton
import net.ankio.auto.ui.screen.common.ConfirmSheet
import net.ankio.auto.ui.screen.common.DesignCard
import net.ankio.auto.ui.screen.common.DesignChip
import net.ankio.auto.ui.screen.common.EmptyHint
import net.ankio.auto.ui.screen.common.ListPage
import net.ankio.auto.ui.screen.common.RowDivider
import net.ankio.auto.ui.screen.common.StatusTag
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeCheckbox
import net.ankio.theme.compat.ThemeIcon
import net.ankio.theme.compat.ThemeIconButton
import net.ankio.theme.compat.ThemeText
import org.ezbook.server.constant.BillState
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.ledger.DuplicateResolution

@Composable
private fun EntryStatus(entry: BufferEntry, duplicate: Boolean = false) {
    val colors = AnkioTheme.design.colors
    val failed = entry is BufferEntry.Local && entry.actionable && entry.bill.syncError.isNotBlank()
    val label = when {
        duplicate -> R.string.buffer_duplicate
        failed -> R.string.buffer_failed
        else -> entry.status.label
    }
    val tint = when {
        failed && !duplicate -> colors.warning
        entry.actionable -> colors.accent
        else -> colors.muted
    }
    StatusTag(stringResource(label), tint, tint.copy(alpha = .12f), Modifier.testTag("buffer:status:${entry.key}"))
}

@Composable
private fun EntryBody(
    entry: BufferEntry,
    prefs: BillRowPrefs,
    duplicate: Boolean = false,
    rowTag: String = BillRowTags.row(entry.displayBill.id),
    onDetail: ((DecisionBill) -> Unit)? = null,
    selection: (@Composable () -> Unit)? = null,
) {
    val d = AnkioTheme.design
    Row(
        Modifier.padding(horizontal = d.dimens.cardPadding, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        selection?.invoke()
        if (entry is BufferEntry.Merged) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                val label = if (entry.audit.mergeMode == "auto") R.string.buffer_auto_merged else R.string.buffer_resolved
                StatusTag(stringResource(label), d.colors.accent, d.colors.accentSoft, Modifier.testTag("buffer:merge:${entry.key}"))
                if (entry.actionable) EntryStatus(entry)
            }
        } else {
            EntryStatus(entry, duplicate)
            if (onDetail != null) ActionRow(Modifier.weight(1f)) {
                val key = "buffer:detail:${entry.key}"
                val pair = entry as? BufferEntry.DuplicateReview
                CompactActionButton(if (pair == null) R.string.buffer_detail else R.string.buffer_detail_remote,
                    ActionTone.SECONDARY, key) { onDetail(entry.decisionBill()) }
                pair?.local?.let { local ->
                    CompactActionButton(R.string.buffer_detail_local, ActionTone.SECONDARY, "$key:local") {
                        onDetail(DecisionBill(local))
                    }
                }
            }
        }
    }
    RowDivider(0.dp)
    if (entry is BufferEntry.Merged) {
        MergedSide(entry, prefs, winner = true, onDetail = onDetail)
        RowDivider(0.dp)
        MergedSide(entry, prefs, winner = false, onDetail = onDetail)
    } else BillRow(entry.displayBill, prefs = prefs, container = false, detailed = true, rowTag = rowTag)
    if (!entry.actionable) return
    val error = entry is BufferEntry.Local && entry.bill.syncError.isNotBlank()
    val message = when {
        error -> entry.displayBill.syncError
        entry is BufferEntry.CategoryReview && entry.suggestedPatch.changes.isNotEmpty() ->
            stringResource(if (entry is BufferEntry.Merged) R.string.merged_suggestion else R.string.yimu_patch,
                entry.suggestedPatch.changes.joinToString(" · "))
        else -> return
    }
    RowDivider(0.dp)
    ThemeText(message, d.type.rowSub.copy(lineBreak = LineBreak.Heading), if (error) d.colors.warning else d.colors.accent,
        Modifier.fillMaxWidth().padding(horizontal = d.dimens.cardPadding, vertical = 8.dp)
            .background(if (error) d.colors.warningSoft else d.colors.accentSoft, RoundedCornerShape(10.dp))
            .testTag("buffer:notice:${entry.key}").padding(horizontal = 12.dp, vertical = 8.dp))
}

@Composable
private fun MergedSide(
    entry: BufferEntry.Merged, prefs: BillRowPrefs, winner: Boolean, onDetail: ((DecisionBill) -> Unit)?,
) {
    val d = AnkioTheme.design
    val audit = entry.audit
    val keptBoth = audit.kind == "kept_both"
    val muted = !winner && !keptBoth
    val badge = when {
        keptBoth -> R.string.buffer_kept_both
        winner -> R.string.buffer_winner
        audit.winnerSide == "remote" -> R.string.buffer_absorbed
        else -> R.string.buffer_replaced
    }
    val side = entry.mergedSide(winner)
    val key = entry.key + if (winner) ":winner" else ":loser"
    Row(Modifier.fillMaxWidth().padding(horizontal = d.dimens.cardPadding, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            StatusTag(stringResource(badge), if (muted) d.colors.muted else d.colors.accent,
                if (muted) d.colors.bg else d.colors.accentSoft, Modifier.testTag("buffer:badge:$key"))
            ThemeText(stringResource(if (side.remote != null) R.string.buffer_yimu else R.string.buffer_recognition),
                d.type.caption, d.colors.muted, Modifier.align(Alignment.CenterVertically))
        }
        if (onDetail != null) CompactActionButton(R.string.buffer_detail, ActionTone.SECONDARY, "buffer:detail:$key") {
            onDetail(side)
        }
    }
    // 仅灰显被吸收的账单内容（包括彩绘图标），保留详情入口的可读性与触控反馈。
    val tone = if (!muted) Modifier else Modifier.testTag("buffer:muted:$key").drawWithCache {
        val paint = Paint().apply {
            colorFilter = ColorFilter.colorMatrix(ColorMatrix().apply { setToSaturation(0f) })
            alpha = .92f
        }
        onDrawWithContent {
            drawContext.canvas.withSaveLayer(Rect(Offset.Zero, size), paint) { this@onDrawWithContent.drawContent() }
        }
    }
    Box(tone) {
        BillRow(side.bill, prefs = prefs, container = false, detailed = true, rowTag = "buffer:$key")
    }
}

@Composable
private fun CardActions(content: @Composable () -> Unit) {
    RowDivider(0.dp)
    ActionRow(Modifier.padding(horizontal = 12.dp, vertical = 6.dp), content)
}

@Composable
internal fun PendingBillRow(
    row: PendingBill, enabled: Boolean, edit: (BillInfoModel) -> Unit, submit: (BillInfoModel) -> Unit,
    review: () -> Unit, prefs: BillRowPrefs,
) {
    val bill = row.bill
    EntryBody(BufferEntry.Local(bill), prefs, row.duplicate, BillRowTags.pending(bill.id))
    CardActions {
        CompactActionButton(R.string.edit, ActionTone.SECONDARY, "bill.edit:${bill.id}", enabled) { edit(bill) }
        if (row.duplicate) CompactActionButton(R.string.buffer_review, ActionTone.PRIMARY, "bill.review:${bill.id}", onClick = review)
        else CompactActionButton(submitLabel(bill), ActionTone.PRIMARY, "bill.submit:${bill.id}", enabled) { submit(bill) }
    }
}

private fun submitLabel(bill: BillInfoModel) =
    if (bill.state == BillState.Wait2Edit) R.string.buffer_submit else R.string.yimu_ledger_retry

interface BufferActions {
    fun data()
    fun edit(bill: BillInfoModel)
    fun source(entry: BufferEntry)
    fun test(entry: BufferEntry)
    fun create(entry: BufferEntry)
    fun mapping()
    fun assistant()
}

@Composable
fun BillBufferScreen(
    vm: BillBufferViewModel,
    actions: BufferActions,
    onBack: () -> Unit,
    onTriage: (() -> Unit)? = null,
) {
    var discard by remember { mutableStateOf(emptyList<BufferEntry>()) }
    var confirmRemote by remember { mutableStateOf(emptyList<BufferEntry>()) }
    fun approve(chosen: List<BufferEntry>) {
        if (chosen.any { it is BufferEntry.DuplicateReview && it.local?.state == BillState.Synced &&
                it.recommendation == DuplicateResolution.UPDATE_REMOTE_WITH_LOCAL }) {
            confirmRemote = chosen
        } else vm.process(chosen)
    }
    var category by remember { mutableStateOf<BufferEntry.CategoryReview?>(null) }
    var compare by remember { mutableStateOf<BufferEntry.DuplicateReview?>(null) }
    var details by remember { mutableStateOf<DecisionBill?>(null) }
    val d = AnkioTheme.design
    val prefs = BillRowPrefs()
    ListPage(stringResource(R.string.buffer_title), onBack, actions = {
        ThemeIconButton(onClick = actions::data, modifier = Modifier.testTag("buffer:data")) {
            ThemeIcon(Icons.Outlined.Description, stringResource(R.string.buffer_data), tint = AnkioTheme.colorScheme.onSurface)
        }
        Box(Modifier.padding(end = 8.dp)) {
            CompactActionButton(if (vm.multi) R.string.cancel else R.string.buffer_select,
                ActionTone.SECONDARY, "buffer:multi", !vm.busy, vm::toggleMulti)
        }
    }) {
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ThemeText(stringResource(R.string.buffer_retention), d.type.rowSub, d.colors.muted, Modifier.weight(1f))
                DesignChip(stringResource(R.string.yimu_days, vm.days), true, "buffer:days") {
                    vm.setRetention(if (vm.days == 7) 30 else 7)
                }
                if (!vm.multi && onTriage != null) {
                    CompactActionButton(R.string.skill_ai_triage, ActionTone.SECONDARY, "buffer:ai", !vm.busy, onTriage)
                }
            }
            Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (value in BufferFilter.entries) {
                    DesignChip(stringResource(value.label), vm.filter == value, "buffer:filter:$value") { vm.show(value) }
                }
            }
            val rows = vm.visible
            if (vm.failed) ActionRow(Modifier.padding(horizontal = 16.dp)) {
                CompactActionButton(R.string.yimu_ledger_retry, ActionTone.PRIMARY, "buffer:retry", onClick = vm::reload)
            }
            val duplicateCount = vm.duplicateCount
            if (vm.multi) Row(Modifier.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val count = vm.selectable.size
                CompactActionButton(if (vm.selected.size == count && count > 0) R.string.cancel_select_all else R.string.select_all,
                    ActionTone.SECONDARY, "buffer:all", count > 0 && !vm.busy, vm::toggleAll)
                ThemeText(stringResource(R.string.buffer_selected, vm.selected.size), d.type.rowSub, d.colors.muted)
            } else if (duplicateCount > 0) ActionRow(Modifier.padding(horizontal = 16.dp)) {
                CompactActionButton(stringResource(R.string.buffer_merge_candidates, duplicateCount),
                    ActionTone.PRIMARY, "buffer:auto_merge", !vm.busy, onClick = vm::autoMergeDuplicates)
            }
            if (rows.isEmpty() && !vm.failed) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    EmptyHint(title = stringResource(
                        if (vm.filter == BufferFilter.PENDING_REVIEW) R.string.buffer_empty_reviews else R.string.buffer_empty_records
                    ))
                }
            } else LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                items(rows, key = { it.key }) { row ->
                    val clickable = when {
                        vm.busy -> null
                        vm.multi && row.actionable -> ({ vm.toggle(row) })
                        !vm.multi && row is BufferEntry.DuplicateReview -> ({ compare = row })
                        else -> null
                    }
                    DesignCard(Modifier.testTag("buffer:${row.key}"), onClick = clickable) {
                        EntryBody(row, prefs, onDetail = if (vm.multi || vm.busy) null else { item -> details = item }) {
                            if (vm.multi && row.actionable) {
                                ThemeCheckbox(row.key in vm.selected, { vm.toggle(row) },
                                    Modifier.testTag("buffer:select:${row.key}"), enabled = !vm.busy)
                            }
                        }
                        if (!vm.multi && !vm.busy) EntryActions(row, actions, { vm.process(listOf(row)) },
                            { if (row is BufferEntry.Local) discard = listOf(row) else vm.process(listOf(row), reject = true) },
                            { if (row is BufferEntry.DuplicateReview) compare = row }, { category = it })
                    }
                }
            }
            if (vm.busy) ThemeText(stringResource(R.string.buffer_processing), d.type.rowSub, d.colors.muted, Modifier.padding(16.dp))
            else if (vm.multi) {
                val chosen = vm.chosen
                RowDivider(0.dp)
                ActionRow(Modifier.background(d.colors.card).padding(horizontal = 12.dp, vertical = 8.dp)) {
                    CompactActionButton(discardLabel(chosen), ActionTone.DANGER, "buffer:reject", chosen.isNotEmpty()) { discard = chosen }
                    CompactActionButton(stringResource(R.string.buffer_process_selected, chosen.size),
                        ActionTone.PRIMARY, "buffer:recommend", chosen.isNotEmpty()) { approve(chosen) }
                }
            }
        }
    }
    details?.let { BillDecisionDetailSheet(it) { details = null } }
    if (discard.isNotEmpty()) {
        val locals = discard.count { it is BufferEntry.Local }
        val reviews = discard.size - locals
        val message = listOfNotNull(
            if (locals > 0) stringResource(R.string.buffer_delete_count, locals) else null,
            if (reviews > 0) stringResource(R.string.buffer_ignore_count, reviews) else null,
        ).joinToString("\n")
        ConfirmSheet(
            stringResource(if (reviews == 0) R.string.buffer_delete_pending else discardLabel(discard)), message,
            onConfirm = { vm.process(discard, reject = true); discard = emptyList() }, onDismiss = { discard = emptyList() },
            confirmText = stringResource(when {
                locals == 0 -> R.string.yimu_ignore
                reviews == 0 -> R.string.delete
                else -> R.string.btn_confirm
            }),
            cancelText = stringResource(R.string.btn_cancel),
        )
    }
    if (confirmRemote.isNotEmpty()) ConfirmSheet(stringResource(R.string.buffer_duplicate), stringResource(R.string.buffer_duplicate_synced),
        onConfirm = { vm.process(confirmRemote); confirmRemote = emptyList() }, onDismiss = { confirmRemote = emptyList() },
        confirmText = stringResource(R.string.btn_confirm), cancelText = stringResource(R.string.btn_cancel))
    compare?.let { row ->
        CompareSheet(row, prefs, onDismiss = { compare = null }) { choice, edits ->
            compare = null
            vm.process(listOf(row), resolution = choice, edits = edits)
        }
    }
    category?.let { row ->
        CategoryReviewSheet(row, onDismiss = { category = null }) { edits ->
            category = null
            vm.process(listOf(row), edits = edits)
        }
    }
}

@StringRes
private fun discardLabel(rows: List<BufferEntry>) = when (rows.count { it is BufferEntry.Local }) {
    0 -> R.string.buffer_ignore_reviews
    rows.size -> R.string.delete
    else -> R.string.buffer_discard_mixed
}

@Composable
private fun EntryActions(
    row: BufferEntry, actions: BufferActions, accept: () -> Unit, reject: () -> Unit,
    compare: () -> Unit, correct: (BufferEntry.CategoryReview) -> Unit,
) {
    val key = row.key
    if (row is BufferEntry.CategoryReview && row.actionable) {
        CardActions {
            CompactActionButton(R.string.buffer_source, ActionTone.SECONDARY, "buffer:source:$key") { actions.source(row) }
            CompactActionButton(R.string.review_correct_category, ActionTone.SECONDARY, "buffer:correct:$key") { correct(row) }
        }
        ReviewDecisions(key, accept, reject)
        return
    }
    CardActions {
        if (!row.actionable) {
            // 360dp 下为英文 Category Mapping 留出空间。大字号仍按整颗按钮换行。
            @Composable
            fun shortcut(@StringRes label: Int, name: String, onClick: () -> Unit) {
                CompactActionButton(stringResource(label), ActionTone.SECONDARY, "buffer:$name:$key",
                    horizontalPadding = 8.dp, onClick = onClick)
            }
            shortcut(R.string.buffer_action_source, "source") { actions.source(row) }
            if (row.appDataId > 0) {
                shortcut(R.string.btn_test_rule, "test") { actions.test(row) }
                shortcut(R.string.btn_create_rule, "create") { actions.create(row) }
            }
            shortcut(R.string.title_mapping, "mapping", actions::mapping)
            shortcut(R.string.buffer_action_assistant, "agent", actions::assistant)
            return@CardActions
        }
        CompactActionButton(R.string.buffer_source, ActionTone.SECONDARY, "buffer:source:$key") { actions.source(row) }
        when {
            row is BufferEntry.Local -> {
                CompactActionButton(R.string.edit, ActionTone.SECONDARY, "buffer:edit:$key") { actions.edit(row.bill) }
                CompactActionButton(submitLabel(row.bill), ActionTone.PRIMARY, "buffer:submit:$key", onClick = accept)
                CompactActionButton(R.string.delete, ActionTone.DANGER, "buffer:delete:$key", onClick = reject)
            }
            else -> CompactActionButton(R.string.buffer_compare, ActionTone.PRIMARY, "buffer:compare:$key", onClick = compare)
        }
    }
}

/** 决策区不参与上方辅助按钮的换行。两侧的实际点击高度均不小于 48dp。 */
@Composable
private fun ReviewDecisions(key: String, accept: () -> Unit, reject: () -> Unit) {
    val d = AnkioTheme.design
    Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        @Composable fun decision(@StringRes label: Int, primary: Boolean, tag: String, action: () -> Unit) {
            Box(
                Modifier.weight(1f).clip(RoundedCornerShape(12.dp))
                    .background(if (primary) d.colors.accent else d.colors.dangerSoft)
                    .testTag("buffer:$tag:$key").clickable(role = Role.Button, onClick = action)
                    .heightIn(min = 48.dp).padding(horizontal = 6.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                ThemeText(stringResource(label), d.type.body.copy(textAlign = TextAlign.Center),
                    if (primary) d.colors.onAccent else d.colors.danger)
            }
        }
        decision(R.string.yimu_ignore, false, "ignore", reject)
        decision(R.string.buffer_decide_apply, true, "apply", accept)
    }
}
