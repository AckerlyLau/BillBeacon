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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.outlined.CalendarMonth
import androidx.compose.material.icons.outlined.Inbox
import androidx.compose.material.icons.automirrored.outlined.ReceiptLong
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.unit.dp
import net.ankio.auto.R
import net.ankio.auto.ui.screen.common.ActionTone
import net.ankio.auto.ui.screen.common.BillRow
import net.ankio.auto.ui.screen.common.BillRowPrefs
import net.ankio.auto.ui.screen.common.CompactActionButton
import net.ankio.auto.ui.screen.common.ConfirmSheet
import net.ankio.auto.ui.screen.common.DesignCard
import net.ankio.auto.ui.screen.common.EmptyHint
import net.ankio.auto.ui.screen.common.ListPage
import net.ankio.auto.ui.screen.common.SearchField
import net.ankio.auto.ui.screen.common.StatusTag
import net.ankio.auto.ui.utils.ToastUtils
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeIcon
import net.ankio.theme.compat.ThemeIconButton
import net.ankio.theme.compat.ThemeText
import org.ezbook.server.constant.BillState
import org.ezbook.server.db.model.BillInfoModel

object BillTags {
    const val SEARCH = "bill:search"
    const val SYNC = "bill:sync"
    const val BUFFER = "bill:buffer"
    const val OPEN_LEDGER = "bill:open_ledger"
    const val CLEAR = "bill:clear"
    fun chip(key: String) = "bill:chip:$key"
}

/** 月份筛选的两种动作 */
enum class TimeFilter { MONTH, ALL }

@Composable
fun BillScreen(
    vm: BillViewModel,
    onBack: (() -> Unit)?,
    onEdit: (BillInfoModel) -> Unit,
    onMore: (BillInfoModel) -> Unit,
    onPickMonth: () -> Unit,
    onSync: () -> Unit,
    prefs: BillRowPrefs = BillRowPrefs(),
    onBuffer: () -> Unit = {},
    onReview: () -> Unit = onBuffer,
    onEditPending: (BillInfoModel) -> Unit = onEdit,
    onOpenLedger: (() -> Unit)? = null,
) {
    val d = AnkioTheme.design
    val colors = AnkioTheme.colorScheme
    ListPage(stringResource(R.string.title_order), onBack, actions = {
        ThemeIconButton(onClick = { if (vm.searching) vm.closeSearch() else vm.openSearch() }, modifier = Modifier.testTag(BillTags.SEARCH)) {
            if (vm.searching) ThemeIcon(Icons.Filled.Close, stringResource(R.string.close), tint = colors.onSurface)
            else ThemeIcon(R.drawable.menu_icon_search, stringResource(R.string.item_search), tint = colors.onSurface)
        }
        ThemeIconButton(onClick = onSync, modifier = Modifier.testTag(BillTags.SYNC)) {
            ThemeIcon(R.drawable.ic_sync2, stringResource(R.string.item_sync), tint = colors.onSurface)
        }
        ThemeIconButton(onClick = onBuffer, modifier = Modifier.testTag(BillTags.BUFFER)) {
            ThemeIcon(Icons.Outlined.Inbox, stringResource(R.string.buffer_title), tint = colors.onSurface)
        }
        if (!vm.bidirectional) ThemeIconButton(onClick = vm::requestClear, modifier = Modifier.testTag(BillTags.CLEAR)) {
            ThemeIcon(R.drawable.menu_icon_clear, stringResource(R.string.item_clear), tint = colors.onSurface)
        }
    }) {
        if (vm.searching) SearchField(vm.keyword, vm::search)
        // 独立的打开入口固定在筛选行尾，窄屏下只滚动筛选项。
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Row(
                Modifier.weight(1f).horizontalScroll(rememberScrollState()).padding(horizontal = d.dimens.pageMargin),
                horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
            ) {
                val m = vm.month
                BillFilter(m?.let { monthLabel(it.first, it.second) } ?: stringResource(R.string.filter_time_month), m != null, BillTags.chip("month"), calendar = true) { onPickMonth() }
                BillFilter(stringResource(R.string.filter_time_all), m == null, BillTags.chip("allTime")) { vm.selectAllTime() }
                val states = listOf(
                    stringResource(R.string.item_synced) to BillState.Synced,
                    stringResource(R.string.item_wait_sync) to BillState.Edited,
                    stringResource(R.string.item_wait_edit) to BillState.Wait2Edit,
                )
                if (!vm.bidirectional) states.forEach { (label, st) ->
                    BillFilter(label, vm.state == st, BillTags.chip(st.name)) { vm.selectState(if (vm.state == st) null else st) }
                }
            }
            if (onOpenLedger != null) {
                Box(
                    Modifier.padding(end = 8.dp).size(48.dp).clip(RoundedCornerShape(16.dp))
                        .testTag(BillTags.OPEN_LEDGER).clickable(role = Role.Button, onClick = onOpenLedger),
                    contentAlignment = Alignment.Center,
                ) {
                    ThemeIcon(R.drawable.ic_open_in_new, stringResource(R.string.bill_open_app),
                        Modifier.background(d.colors.accentSoft, RoundedCornerShape(12.dp)).padding(8.dp).size(20.dp),
                        d.colors.accent)
                }
            }
        }
        if (vm.degraded || vm.boundedWindow) {
            val warning = d.colors.warm
            Row(Modifier.fillMaxWidth().then(if (vm.degraded) Modifier.background(d.colors.warmSoft)
                else Modifier).padding(horizontal = 16.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (vm.degraded) ThemeIcon(Icons.Filled.Warning, null, tint = warning)
                ThemeText(stringResource(if (vm.degraded) R.string.yimu_ledger_offline else R.string.yimu_ledger_window),
                    AnkioTheme.textStyles.body2, colors.onSurface, modifier = Modifier.weight(1f))
                if (vm.degraded) CompactActionButton(R.string.yimu_ledger_retry, ActionTone.PRIMARY, "bill.retry") { vm.reload() }
            }
        }
        val groups = vm.groups
        // 本地模式的分组还含待提交单。只让真正的历史记录改变默认值，刷新不覆盖手动选择。
        var expansion by rememberSaveable(vm) { mutableStateOf<Boolean?>(null) }
        val hasHistory = remember(groups) { groups.any { group -> group.bills.any { it.state == BillState.Synced } } }
        val expanded = expansion ?: (vm.loaded && !hasHistory)
        if (vm.loaded && groups.isEmpty() && vm.pending.isEmpty()) EmptyHint(
            title = stringResource(R.string.empty_bill_title), hint = stringResource(R.string.empty_bill_hint),
            icon = Icons.AutoMirrored.Outlined.ReceiptLong,
        )
        else LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = d.dimens.pageMargin, end = d.dimens.pageMargin, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            // 两个查询独立返回。固定首项的 key，避免历史先到时列表锚定日期，把随后加载的摘要推到屏外。
            item("pending") {
                if (vm.pending.isNotEmpty()) {
                    PendingSummary(vm.pending, expanded, onBuffer) { expansion = !expanded }
                }
            }
            if (expanded) items(vm.pending, key = { "pending_${it.bill.id}" }) { row ->
                DesignCard { PendingBillRow(row, vm.submitting == null, onEditPending, vm::submit, onReview, prefs) }
            }
            groups.forEach { group ->
                item(key = "h_" + group.date) { BillDayHeaderRow(group.date, group.bills) }
                item(key = "g_" + group.date) {
                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        group.bills.forEachIndexed { index, bill ->
                            val top = if (index == 0) d.dimens.cardRadius else d.dimens.joinRadius
                            val bottom = if (index == group.bills.lastIndex) d.dimens.cardRadius else d.dimens.joinRadius
                            Box(Modifier.clip(RoundedCornerShape(top, top, bottom, bottom)).background(d.colors.card)) {
                                BillRow(bill, onClick = {
                                    if (vm.canEdit(bill)) onEdit(bill) else ToastUtils.warn(R.string.buffer_read_only)
                                }, onLongClick = { vm.requestDelete(bill) },
                                    onMore = if (!vm.bidirectional && bill.id > 0) ({ onMore(bill) }) else null,
                                    prefs = prefs, container = false)
                            }
                        }
                    }
                }
            }
        }
    }
    vm.pendingDelete?.let {
        ConfirmSheet(stringResource(R.string.delete_title),
            stringResource(if (vm.deletingRemote) R.string.yimu_remote_only_delete else R.string.delete_bill_message),
            vm::confirmDeletePending, vm::cancelDelete)
    }
    if (vm.confirmClear) {
        val count = vm.pending.size
        val scope = stringResource(R.string.bill_clear_local_scope)
        ConfirmSheet(
            stringResource(R.string.bill_clear_local_title),
            if (count == 0) scope else scope + "\n" + stringResource(R.string.bill_clear_local_pending, count),
            vm::clearAll, vm::cancelClear,
            confirmText = stringResource(R.string.bill_clear_all), cancelText = stringResource(R.string.btn_cancel),
        )
    }
}

@Composable
private fun BillFilter(label: String, active: Boolean, tag: String, calendar: Boolean = false, click: () -> Unit) {
    val d = AnkioTheme.design
    val tint = if (active) d.colors.accent else d.colors.muted
    Box(Modifier.heightIn(min = 48.dp).testTag(tag).semantics { selected = active }
        .clip(RoundedCornerShape(14.dp)).clickable(role = Role.Button, onClick = click),
        contentAlignment = Alignment.Center) {
        Row(Modifier.background(if (active) d.colors.accentSoft else d.colors.tonalLow, RoundedCornerShape(12.dp))
            .heightIn(min = 34.dp).padding(horizontal = 10.dp, vertical = 5.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
            if (calendar || active) ThemeIcon(if (calendar) Icons.Outlined.CalendarMonth else Icons.Filled.Check,
                null, Modifier.size(15.dp), tint = tint)
            ThemeText(label, if (active) d.type.sectionLabel else d.type.pageSubtitle, tint)
            if (calendar) ThemeIcon(Icons.Filled.KeyboardArrowDown, null, Modifier.size(15.dp), tint = tint)
        }
    }
}

@Composable
private fun PendingSummary(rows: List<PendingBill>, expanded: Boolean, onBuffer: () -> Unit, onToggle: () -> Unit) {
    val d = AnkioTheme.design
    val colors = d.colors
    val toggle = stringResource(if (expanded) R.string.bill_pending_collapse else R.string.bill_pending_expand)
    val failed = rows.count { !it.duplicate && it.bill.syncError.isNotBlank() }
    val reviews = rows.count { it.duplicate }
    Row(Modifier.fillMaxWidth().padding(top = 6.dp).clip(RoundedCornerShape(17.dp)).background(colors.accentSoft),
        verticalAlignment = Alignment.CenterVertically) {
        // 图标直达全部记录，文字与箭头只折叠队列；两块点击区不嵌套。
        Box(Modifier.size(48.dp).testTag("bill.pending.all").clickable(role = Role.Button, onClick = onBuffer),
            contentAlignment = Alignment.Center) {
            ThemeIcon(Icons.Outlined.Inbox, stringResource(R.string.buffer_all), Modifier.size(21.dp), tint = colors.accent)
        }
        Row(Modifier.weight(1f).testTag("bill.pending.toggle")
            .clickable(onClickLabel = toggle, role = Role.Button, onClick = onToggle)
            .heightIn(min = 58.dp).padding(end = 12.dp, top = 9.dp, bottom = 9.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                ThemeText(stringResource(R.string.buffer_count, rows.size),
                    d.type.body.copy(fontWeight = FontWeight.SemiBold, lineBreak = LineBreak.Heading), colors.text)
                if (!expanded && (failed > 0 || reviews > 0)) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (failed > 0) StatusTag(stringResource(R.string.bill_pending_failed, failed),
                            colors.danger, colors.card)
                        if (reviews > 0) StatusTag(stringResource(R.string.bill_pending_review, reviews),
                            colors.warm, colors.warmSoft)
                    }
                }
            }
            ThemeIcon(if (expanded) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
                null, Modifier.size(18.dp), tint = colors.muted)
        }
    }
}
