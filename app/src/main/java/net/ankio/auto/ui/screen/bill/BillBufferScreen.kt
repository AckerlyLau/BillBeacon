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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.Merge
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import net.ankio.auto.R
import net.ankio.auto.ui.screen.common.ActionRow
import net.ankio.auto.ui.screen.common.ActionTone
import net.ankio.auto.ui.screen.common.BillRow
import net.ankio.auto.ui.screen.common.BillRowPrefs
import net.ankio.auto.ui.screen.common.BillRowTags
import net.ankio.auto.ui.screen.common.CompactActionButton
import net.ankio.auto.ui.screen.common.ConfirmSheet
import net.ankio.auto.ui.screen.common.DesignCard
import net.ankio.auto.ui.screen.common.EmptyHint
import net.ankio.auto.ui.screen.common.ListPage
import net.ankio.auto.ui.screen.common.RowDivider
import net.ankio.auto.ui.screen.common.Segmented
import net.ankio.auto.ui.screen.common.displayCurrencyCode
import net.ankio.auto.utils.DateUtils
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeCheckbox
import net.ankio.theme.compat.ThemeIcon
import net.ankio.theme.compat.ThemeIconButton
import net.ankio.theme.compat.ThemeText
import org.ezbook.server.constant.BillState
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.ledger.DuplicateResolution
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.abs

@Composable
private fun EntryStatus(entry: BufferEntry, duplicate: Boolean) {
    val colors = AnkioTheme.design.colors
    val merged = entry as? BufferEntry.Merged
    val failed = !duplicate && entry is BufferEntry.Local && entry.actionable && entry.bill.syncError.isNotBlank()
    val label = when {
        duplicate -> R.string.buffer_duplicate
        failed -> R.string.buffer_failed
        else -> entry.status.label
    }
    val color = when {
        failed -> colors.danger
        entry.filter == BufferFilter.PENDING_REVIEW || duplicate -> colors.warm
        entry.actionable -> colors.accent
        entry.status == BufferStatus.IGNORED -> colors.muted
        else -> colors.success
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp),
        itemVerticalAlignment = Alignment.CenterVertically) {
        if (merged != null) {
            val title = if (merged.audit.mergeMode == "auto") R.string.buffer_auto_merged else R.string.buffer_resolved
            StatusBadge(title, colors.success, "buffer:merge:${entry.key}", merge = true)
        }
        if (merged == null || merged.actionable) StatusBadge(label, color, "buffer:status:${entry.key}")
    }
}

@Composable
private fun StatusBadge(@StringRes label: Int, color: Color, tag: String, merge: Boolean = false) {
    val d = AnkioTheme.design
    val fill = when (color) {
        d.colors.warm -> d.colors.warmSoft
        d.colors.success -> d.colors.successSoft
        d.colors.danger -> d.colors.dangerSoft
        else -> d.colors.tonalLow
    }
    Row(Modifier.background(fill, RoundedCornerShape(10.dp)).padding(horizontal = 9.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
        if (merge || color == d.colors.warm) {
            ThemeIcon(if (merge) Icons.Outlined.Merge else Icons.Outlined.Schedule, null, Modifier.size(15.dp), color)
        }
        ThemeText(stringResource(label), d.type.rowSub.copy(fontWeight = FontWeight.SemiBold), color, Modifier.testTag(tag))
    }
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
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 5.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        selection?.invoke()
        FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.SpaceBetween,
            verticalArrangement = Arrangement.spacedBy(4.dp), itemVerticalAlignment = Alignment.CenterVertically) {
            EntryStatus(entry, duplicate)
            val day = Instant.ofEpochMilli(entry.time).atZone(ZoneId.systemDefault()).toLocalDate()
            val relative = when (day) {
                LocalDate.now() -> stringResource(R.string.bill_day_today)
                LocalDate.now().minusDays(1) -> stringResource(R.string.bill_day_yesterday)
                else -> DateUtils.stampToDate(entry.time, "yyyy-MM-dd")
            }
            ThemeText(relative + " " + DateUtils.stampToDate(entry.time, "HH:mm"),
                d.type.rowSub.copy(fontFeatureSettings = "tnum"), d.colors.muted, Modifier.padding(start = 4.dp))
        }
    }
    when (entry) {
        is BufferEntry.Merged -> MergedPair(entry, prefs, onDetail)
        is BufferEntry.DuplicateReview -> {
            BillRow(entry.displayBill, prefs = prefs, container = false, detailed = true, rowTag = rowTag)
            if (onDetail != null) ActionRow(Modifier.padding(horizontal = 12.dp)) {
                val key = "buffer:detail:${entry.key}"
                CompactActionButton(R.string.buffer_detail_remote, ActionTone.SECONDARY, key) {
                    onDetail(entry.decisionBill())
                }
                entry.local?.let { local ->
                    CompactActionButton(R.string.buffer_detail_local, ActionTone.SECONDARY, "$key:local") {
                        onDetail(DecisionBill(local))
                    }
                }
            }
        }
        else -> BillRow(entry.displayBill, prefs = prefs, container = false, detailed = true, rowTag = rowTag,
            detail = if (onDetail == null) null else {
                { DetailButton("buffer:detail:${entry.key}") { onDetail(entry.decisionBill()) } }
            })
    }
    if (!entry.actionable) return
    if (entry is BufferEntry.Local && entry.bill.syncError.isNotBlank()) {
        ThemeText(entry.bill.syncError, d.type.rowSub.copy(lineBreak = LineBreak.Heading), d.colors.danger,
            Modifier.fillMaxWidth().padding(horizontal = d.dimens.cardPadding, vertical = 5.dp)
                .background(d.colors.dangerSoft, RoundedCornerShape(12.dp))
                .testTag("buffer:notice:${entry.key}").padding(horizontal = 12.dp, vertical = 8.dp))
    } else if (entry is BufferEntry.CategoryReview && entry.suggestedPatch.changes.isNotEmpty()) {
        Suggestion(entry)
    }
}

@Composable
private fun DetailButton(tag: String, click: () -> Unit) {
    val d = AnkioTheme.design
    Row(Modifier.clip(RoundedCornerShape(10.dp)).testTag(tag).clickable(role = Role.Button, onClick = click)
        .widthIn(min = 48.dp).heightIn(min = 48.dp),
        horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
        ThemeText(stringResource(R.string.buffer_detail), d.type.rowSub.copy(fontWeight = FontWeight.SemiBold), d.colors.accent)
        ThemeIcon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, Modifier.size(16.dp), d.colors.accent)
    }
}

@Composable
private fun Suggestion(entry: BufferEntry.CategoryReview) {
    val d = AnkioTheme.design
    val patch = entry.suggestedPatch
    val ai = patch.categoryTrace?.method == "ai"
    FlowRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 5.dp)
        .background(d.colors.warmSoft, RoundedCornerShape(14.dp)).padding(horizontal = 12.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.SpaceBetween, verticalArrangement = Arrangement.spacedBy(5.dp),
        itemVerticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.padding(end = 8.dp), horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically) {
            if (ai) ThemeIcon(Icons.Outlined.AutoAwesome, null, Modifier.size(17.dp), d.colors.warm)
            ThemeText(stringResource(if (ai) R.string.tonal_bill_ai else R.string.tonal_bill_suggestion),
                d.type.sectionLabel, d.colors.warm)
        }
        val diff = buildAnnotatedString {
            patch.changes.forEachIndexed { index, change ->
                if (index != 0) append(" · ")
                if (" → " in change) append(change.substringBefore(" → ") + " → ")
                withStyle(SpanStyle(color = d.colors.warm, fontWeight = FontWeight.SemiBold)) {
                    append(change.substringAfter(" → "))
                }
            }
        }
        ThemeText(diff, d.type.pageSubtitle.copy(lineBreak = LineBreak.Heading), d.colors.text,
            Modifier.testTag("buffer:notice:${entry.key}"))
    }
}

@Composable
private fun MergedPair(entry: BufferEntry.Merged, prefs: BillRowPrefs, onDetail: ((DecisionBill) -> Unit)?) {
    val d = AnkioTheme.design
    val audit = entry.audit
    val keptBoth = audit.kind == "kept_both"
    Column(Modifier.padding(horizontal = 8.dp, vertical = 7.dp)) {
        MergedSide(entry, prefs, winner = true, onDetail = onDetail)
        Box(Modifier.zIndex(1f).height(8.dp).padding(start = 18.dp), contentAlignment = Alignment.Center) {
            if (!keptBoth) Box(Modifier.requiredSize(28.dp).background(d.colors.card, CircleShape)
                .padding(3.dp).background(d.colors.accent, CircleShape), contentAlignment = Alignment.Center) {
                ThemeIcon(Icons.Filled.ArrowUpward, null, Modifier.size(16.dp), d.colors.onAccent)
            }
        }
        MergedSide(entry, prefs, winner = false, onDetail = onDetail)
        val retained = audit.winnerSnapshot
        val other = audit.loserSnapshot
        if (!keptBoth && retained.time > 0 && other.time > 0) {
            val same = retained.money == other.money && retained.displayCurrencyCode().isNotBlank() &&
                retained.displayCurrencyCode() == other.displayCurrencyCode()
            val seconds = abs(retained.time - other.time) / 1000
            Row(Modifier.padding(start = 10.dp, end = 10.dp, top = 11.dp, bottom = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(7.dp), verticalAlignment = Alignment.CenterVertically) {
                ThemeIcon(Icons.Outlined.Link, null, Modifier.size(16.dp), d.colors.success)
                ThemeText(stringResource(if (same) R.string.tonal_bill_match else R.string.tonal_bill_time_gap, seconds),
                    d.type.rowSub, d.colors.muted, Modifier.testTag("buffer:match:${entry.key}"))
            }
        }
    }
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
    val top = if (winner) 16.dp else d.dimens.joinRadius
    val bottom = if (winner) d.dimens.joinRadius else 16.dp
    Box(Modifier.fillMaxWidth().background(if (muted) d.colors.tonalLow else d.colors.tonal,
        RoundedCornerShape(top, top, bottom, bottom)).then(if (muted) Modifier.testTag("buffer:muted:$key") else Modifier)) {
        BillRow(side.bill, prefs = prefs, container = false, detailed = true, rowTag = "buffer:$key", muted = muted,
            source = {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    ThemeText(stringResource(if (side.remote != null) R.string.buffer_yimu else R.string.buffer_recognition),
                        d.type.rowSub, d.colors.muted)
                    ThemeText(stringResource(badge), d.type.rowSub, if (muted) d.colors.muted else d.colors.accent,
                        Modifier.testTag("buffer:badge:$key"))
                }
            },
            detail = if (onDetail == null) null else {
                { DetailButton("buffer:detail:$key") { onDetail(side) } }
            })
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
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        @Composable fun decision(@StringRes label: Int, primary: Boolean, tag: String, action: () -> Unit) {
            val tint = if (primary) d.colors.onAccent else d.colors.accent
            Row(
                Modifier.weight(1f).clip(CircleShape)
                    .background(if (primary) d.colors.accent else d.colors.tonalLow)
                    .testTag("buffer:$tag:$key").clickable(role = Role.Button, onClick = action)
                    .heightIn(min = 48.dp).padding(horizontal = 8.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (primary) ThemeIcon(Icons.Filled.Check, null, Modifier.size(18.dp), tint)
                ThemeText(stringResource(label), d.type.body.copy(textAlign = TextAlign.Center,
                    fontWeight = FontWeight.SemiBold), tint)
            }
        }
        decision(R.string.yimu_ignore, false, "ignore", reject)
        decision(R.string.buffer_decide_apply, true, "apply", accept)
    }
}
