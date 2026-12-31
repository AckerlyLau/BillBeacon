/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.agent

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import java.text.DateFormat
import java.util.Date
import net.ankio.auto.R
import net.ankio.auto.ui.screen.common.BackTopBar
import net.ankio.auto.ui.screen.common.ConfirmSheet
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeSecondaryButton
import net.ankio.theme.compat.ThemeText

@Composable
internal fun AgentHistory(vm: AgentChatViewModel) {
    BackHandler { vm.closeHistory() }
    val colors = AnkioTheme.design.colors
    val text = AnkioTheme.textStyles
    val rows = vm.audits.orEmpty()
    var confirm by remember { mutableStateOf<Long?>(null) }
    Column(Modifier.fillMaxSize().background(colors.bg)) {
        BackTopBar(stringResource(R.string.agent_history), vm::closeHistory)
        if (vm.saving) AgentProgress(R.string.loading, Modifier.padding(horizontal = 16.dp))
        LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            if (rows.isEmpty()) item { ThemeText(stringResource(R.string.agent_no_history), text.body1, colors.muted) }
            items(rows, key = { it.id }) { row ->
                Column(Modifier.fillMaxWidth().background(colors.card, agentCorner).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    var expanded by remember(row.id) { mutableStateOf(false) }
                    ThemeText(row.summary + if (expanded) "  ▴" else "  ▾", text.title4, colors.text,
                        Modifier.fillMaxWidth().clickable { expanded = !expanded }.padding(vertical = 4.dp))
                    if (expanded) remember(row) { vm.details(row) }.forEach {
                        ThemeText(it, text.body2, colors.muted)
                    }
                    ThemeText(DateFormat.getDateTimeInstance().format(Date(row.appliedAt)), text.body2, colors.muted)
                    if (row.undone) ThemeText(stringResource(R.string.agent_undone), text.body2, colors.muted)
                    else ThemeSecondaryButton({ confirm = row.id }, stringResource(R.string.agent_rollback),
                        Modifier.testTag("agent:rollback:${row.id}"), enabled = !vm.saving)
                }
            }
            if (vm.hasMore) item {
                ThemeSecondaryButton({ vm.history(true) }, stringResource(R.string.agent_more), enabled = !vm.saving)
            }
        }
    }
    confirm?.let { id ->
        ConfirmSheet(stringResource(R.string.agent_rollback), stringResource(R.string.agent_undo_note),
            { confirm = null; vm.rollback(id) }, { confirm = null })
    }
}
