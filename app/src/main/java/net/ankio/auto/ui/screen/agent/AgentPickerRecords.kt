/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.agent

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckBox
import androidx.compose.material.icons.outlined.CheckBoxOutlineBlank
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import net.ankio.auto.R
import net.ankio.auto.ui.screen.common.DesignChip
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeIcon
import net.ankio.theme.compat.ThemePrimaryButton
import net.ankio.theme.compat.ThemeSecondaryButton
import net.ankio.theme.compat.ThemeText
import net.ankio.theme.compat.ThemeTextField
import org.ezbook.server.tools.runCatchingExceptCancel

@Composable
internal fun PickerRecords(kind: RefKind, slots: Int, onAdd: (List<ContextRef>) -> Unit) {
    fun endpointNow() = if (kind == RefKind.BILL) selectedMirrorEndpoint() else null
    var endpoint by remember { mutableStateOf(endpointNow()) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { endpoint = endpointNow() }

    val context = LocalContext.current
    val d = AnkioTheme.design
    var search by remember { mutableStateOf("") }
    var filter by remember(endpoint) { mutableStateOf(PickerFilter.ALL) }
    val query = search.trim()
    val filters = pickerFilters(kind).filter { endpoint != null || (it != PickerFilter.REVIEW && it != PickerFilter.YIMU) }
    var deviceRows by remember { mutableStateOf<List<PickerRow>?>(null) }
    var selected by remember(endpoint) { mutableStateOf<Map<String, ContextRef>>(emptyMap()) }
    var page by remember(query, filter, endpoint) { mutableIntStateOf(1) }
    var rows by remember(query, filter, endpoint) { mutableStateOf<List<PickerRow>>(emptyList()) }
    var loading by remember(query, filter, endpoint) { mutableStateOf(true) }
    var more by remember(query, filter, endpoint) { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    val listState = key(query, filter, endpoint) { rememberLazyListState() }

    LaunchedEffect(query, filter, endpoint, page, retry) {
        loading = true
        error = false
        if (query.isNotEmpty() && page == 1 && deviceRows == null) delay(200)
        runCatchingExceptCancel {
            when (kind) {
                RefKind.RAW -> withContext(Dispatchers.IO) { context.rawPage(filter, query, page) }
                RefKind.BILL -> withContext(Dispatchers.IO) { context.billPage(filter, query, page, endpoint) }
                else -> {
                    val records = deviceRows ?: withContext(Dispatchers.IO) {
                        if (kind == RefKind.SMS) context.inboxRows() else notificationRows()
                    }.also { deviceRows = it }
                    PickerPage(records.filter { it.matches(query) })
                }
            }
        }.onSuccess {
            rows = (rows + it.rows).distinctBy(PickerRow::key)
            more = it.more
        }.onFailure { error = true }
        loading = false
    }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        ThemeTextField(search, { search = it }, Modifier.fillMaxWidth().testTag("agent:picker:search"),
            placeholder = stringResource(if (kind == RefKind.SMS) R.string.picker_sms_search else R.string.picker_search))
        if (filters.isNotEmpty()) {
            FlowRow(Modifier.fillMaxWidth(), maxItemsInEachRow = if (filters.size > 6) 4 else 3,
                horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                filters.forEach {
                    DesignChip(stringResource(it.label), filter == it, "agent:picker:filter:${it.name.lowercase()}") {
                        filter = it
                    }
                }
            }
        }
        LazyColumn(Modifier.fillMaxWidth().weight(1f).testTag("agent:picker:list"), state = listState,
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(rows, key = PickerRow::key) { row ->
                val checked = row.key in selected
                PickerItem(row, checked, checked || selected.size < slots) {
                    selected = if (checked) selected - row.key else selected + (row.key to row.ref)
                }
            }
            item {
                when {
                    loading -> ThemeText(stringResource(R.string.loading), d.type.body, d.colors.muted)
                    error -> Column {
                        ThemeText(stringResource(R.string.picker_load_error), d.type.body, d.colors.danger)
                        ThemeSecondaryButton({ retry++ }, stringResource(R.string.yimu_ledger_retry))
                    }
                    more -> ThemeSecondaryButton({ loading = true; page++ }, stringResource(R.string.picker_more),
                        Modifier.fillMaxWidth().testTag("agent:picker:more"))
                    rows.isEmpty() -> ThemeText(stringResource(R.string.picker_empty), d.type.body, d.colors.muted,
                        Modifier.testTag("agent:picker:empty"))
                }
            }
        }
        ThemePrimaryButton({
            val now = endpointNow()
            if (now != endpoint) endpoint = now else onAdd(selected.values.toList())
        }, stringResource(R.string.picker_add, selected.size, slots),
            Modifier.fillMaxWidth().testTag("agent:picker:add"), enabled = selected.size in 1..slots)
    }
}

@Composable
private fun PickerItem(row: PickerRow, checked: Boolean, enabled: Boolean, toggle: () -> Unit) {
    val d = AnkioTheme.design
    val ref = row.ref
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(d.dimens.fieldRadius))
            .background(if (checked) d.colors.accentSoft else d.colors.tonalLow)
            .testTag("agent:picker:row:${row.key}")
            .toggleable(checked, enabled, Role.Checkbox) { toggle() }.padding(12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            ThemeText(ref.title, d.type.rowTitle, d.colors.text, maxLines = 2, overflow = TextOverflow.Ellipsis)
            ThemeText(ref.text, d.type.rowSub, d.colors.muted, maxLines = 2, overflow = TextOverflow.Ellipsis)
            val detail = if (ref.kind == RefKind.BILL) ref.source.substringBefore(" · ") else ref.displaySource()
            ThemeText(detail, d.type.caption, d.colors.muted, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        ThemeIcon(if (checked) Icons.Filled.CheckBox else Icons.Outlined.CheckBoxOutlineBlank, null,
            Modifier.size(22.dp), if (checked) d.colors.accent else d.colors.muted)
    }
}
