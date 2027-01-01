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
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Merge
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import net.ankio.auto.R
import net.ankio.auto.ui.screen.common.ActionRow
import net.ankio.auto.ui.screen.common.ActionTone
import net.ankio.auto.ui.screen.common.BillRowPrefs
import net.ankio.auto.ui.screen.common.CompactActionButton
import net.ankio.auto.ui.screen.common.ConfirmSheet
import net.ankio.auto.ui.screen.common.EmptyHint
import net.ankio.auto.ui.screen.common.ListPage
import net.ankio.auto.ui.screen.common.RowDivider
import net.ankio.auto.ui.screen.common.Segmented
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeIcon
import net.ankio.theme.compat.ThemeIconButton
import net.ankio.theme.compat.ThemeText
import org.ezbook.server.constant.BillState
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.ledger.DuplicateResolution
import org.ezbook.server.refund.RefundDecision

interface BufferActions {
    fun data()
    fun edit(bill: BillInfoModel)
    fun source(entry: BufferEntry)
    fun test(entry: BufferEntry)
    fun create(entry: BufferEntry)
    fun mapping()
    fun assistant(entry: BufferEntry)
}

@Composable
private fun BufferFilters(vm: BillBufferViewModel, onTriage: (() -> Unit)?) {
    val d = AnkioTheme.design
    val context = stringResource(R.string.buffer_retention)
    val days = stringResource(R.string.yimu_days, vm.days)
    FlowRow(Modifier.fillMaxWidth().padding(horizontal = d.dimens.pageMargin, vertical = 3.dp),
        horizontalArrangement = Arrangement.SpaceBetween, itemVerticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.clip(CircleShape).testTag("buffer:days").semantics { contentDescription = "$context $days" }
            .clickable(enabled = !vm.busy, role = Role.Button) { vm.setRetention(if (vm.days == 7) 30 else 7) }
            .heightIn(min = 48.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            ThemeIcon(Icons.Outlined.Schedule, null, Modifier.size(15.dp), d.colors.muted)
            ThemeText(stringResource(R.string.tonal_bill_retention, vm.days), d.type.pageSubtitle, d.colors.muted)
            ThemeIcon(Icons.Filled.KeyboardArrowDown, null, Modifier.size(16.dp), d.colors.muted)
        }
        if (!vm.multi && onTriage != null) {
            Box(Modifier.heightIn(min = 48.dp).clip(CircleShape).testTag("buffer:ai")
                .clickable(enabled = !vm.busy, role = Role.Button, onClick = onTriage), contentAlignment = Alignment.Center) {
                Row(Modifier.background(d.colors.accentSoft, CircleShape).padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                    val tint = if (vm.busy) d.colors.muted else d.colors.accent
                    ThemeIcon(Icons.Outlined.AutoAwesome, null, Modifier.size(16.dp), tint)
                    ThemeText(stringResource(R.string.skill_ai_triage), d.type.sectionLabel, tint)
                }
            }
        }
    }
    // 普通宽度下等分铺满；窄屏或大字下保留每段可读宽度，并支持滚动到屏外选项。
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = d.dimens.pageMargin)) {
        val width = maxOf(maxWidth, 72.dp * BufferFilter.entries.size * LocalDensity.current.fontScale)
        Segmented(BufferFilter.entries, vm.filter, vm::show, { stringResource(it.label) },
            { "buffer:filter:$it" }, Modifier.horizontalScroll(rememberScrollState()).width(width))
    }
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
    var refund by remember { mutableStateOf<Pair<BufferEntry.Local, RefundDecision>?>(null) }
    var details by remember { mutableStateOf<DecisionBill?>(null) }
    val d = AnkioTheme.design
    val prefs = BillRowPrefs()
    ListPage(stringResource(R.string.buffer_title), onBack, actions = {
        CompactActionButton(if (vm.multi) R.string.cancel else R.string.buffer_select,
            ActionTone.SECONDARY, "buffer:multi", !vm.busy, vm::toggleMulti)
        ThemeIconButton(onClick = actions::data, modifier = Modifier.testTag("buffer:data")) {
            ThemeIcon(Icons.Outlined.Description, stringResource(R.string.buffer_data), tint = d.colors.text)
        }
    }) {
        Column(Modifier.fillMaxSize()) {
            BufferFilters(vm, onTriage)
            val rows = vm.visible
            if (vm.failed) ActionRow(Modifier.padding(horizontal = d.dimens.pageMargin).padding(top = 10.dp)) {
                ThemeText(stringResource(R.string.buffer_load_failed), d.type.rowSub, d.colors.danger)
                CompactActionButton(R.string.yimu_ledger_retry, ActionTone.PRIMARY, "buffer:retry", onClick = vm::reload)
            }
            val duplicateCount = vm.duplicateCount
            if (vm.multi) Row(Modifier.padding(horizontal = d.dimens.pageMargin).padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val count = vm.selectable.size
                CompactActionButton(if (vm.selected.size == count && count > 0) R.string.cancel_select_all else R.string.select_all,
                    ActionTone.SECONDARY, "buffer:all", count > 0 && !vm.busy, vm::toggleAll)
                ThemeText(stringResource(R.string.buffer_selected, vm.selected.size), d.type.rowSub, d.colors.muted)
            } else if (duplicateCount > 0) {
                val tint = if (vm.busy) d.colors.muted else d.colors.accent
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = d.dimens.pageMargin).padding(top = 12.dp)
                        .clip(RoundedCornerShape(16.dp)).background(d.colors.accentSoft)
                        .testTag("buffer:auto_merge")
                        .clickable(enabled = !vm.busy, role = Role.Button, onClick = vm::autoMergeDuplicates)
                        .heightIn(min = 48.dp).padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    ThemeIcon(Icons.Outlined.Merge, null, Modifier.size(20.dp), tint)
                    ThemeText(stringResource(R.string.buffer_merge_candidates, duplicateCount),
                        d.type.sectionLabel, tint, modifier = Modifier.weight(1f))
                    ThemeIcon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, Modifier.size(20.dp), tint)
                }
            }
            if (rows.isEmpty() && !vm.failed) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    EmptyHint(title = stringResource(
                        if (vm.filter == BufferFilter.PENDING_REVIEW) R.string.buffer_empty_reviews else R.string.buffer_empty_records
                    ))
                }
            } else LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(horizontal = d.dimens.pageMargin, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)) {
                items(rows, key = { it.key }) { row ->
                    BufferCard(
                        row, prefs, actions, vm.busy, vm.multi, row.key in vm.selected,
                        toggle = { vm.toggle(row) },
                        accept = { vm.process(listOf(row)) },
                        reject = {
                            if (row is BufferEntry.Local) discard = listOf(row)
                            else vm.process(listOf(row), reject = true)
                        },
                        compare = { compare = it }, correct = { category = it }, detail = { details = it },
                        verify = { entry, decision -> refund = entry to decision },
                    )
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
    refund?.let { (entry, decision) ->
        val posted = decision == RefundDecision.POSTED
        val orphan = entry.refund?.draft == null
        val adjustment = entry.refund?.adjustment == true
        ConfirmSheet(
            title = stringResource(when {
                adjustment && posted -> R.string.refund_verify_adjusted
                adjustment -> R.string.refund_verify_not_adjusted
                posted -> R.string.refund_verify_posted
                orphan -> R.string.refund_verify_release
                else -> R.string.refund_verify_retry
            }),
            message = stringResource(when {
                adjustment && posted -> R.string.refund_verify_adjusted_message
                adjustment -> R.string.refund_verify_not_adjusted_message
                posted -> R.string.refund_verify_posted_message
                orphan -> R.string.refund_verify_release_message
                else -> R.string.refund_verify_retry_message
            }),
            onConfirm = { refund = null; vm.verifyRefund(entry, decision) },
            onDismiss = { refund = null },
            confirmText = stringResource(R.string.btn_confirm), cancelText = stringResource(R.string.btn_cancel),
        )
    }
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
