/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.agent

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import net.ankio.auto.R
import net.ankio.auto.ui.screen.common.BackTopBar
import net.ankio.auto.ui.screen.common.ConfirmSheet
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeIcon
import net.ankio.theme.compat.ThemeIconButton
import net.ankio.theme.compat.ThemePrimaryButton
import net.ankio.theme.compat.ThemeText
import net.ankio.theme.compat.ThemeTextField

@Composable
internal fun SessionList(vm: AgentChatViewModel) {
    val colors = AnkioTheme.colorScheme
    val text = AnkioTheme.textStyles
    val untitled = stringResource(R.string.agent_session_untitled)
    val ready = !vm.loadingSession
    var rename by remember { mutableStateOf<SessionInfo?>(null) }
    var name by remember { mutableStateOf("") }
    var delete by remember { mutableStateOf<SessionInfo?>(null) }
    val back = { if (rename != null) rename = null else vm.closeSessions() }
    BackHandler(onBack = back)
    Column(Modifier.fillMaxSize().background(colors.surface).imePadding()) {
        BackTopBar(stringResource(if (rename == null) R.string.agent_sessions else R.string.agent_session_rename), back)
        if (vm.sessionError) ThemeText(stringResource(R.string.agent_session_error), text.body2,
            colors.error, Modifier.padding(horizontal = 16.dp))
        val target = rename
        if (target != null) {
            ThemeTextField(name, { name = it }, Modifier.fillMaxWidth().padding(16.dp).testTag("agent:session-name"),
                placeholder = untitled, singleLine = true)
            ThemePrimaryButton({ vm.renameSession(target, name); rename = null }, stringResource(R.string.ok),
                Modifier.fillMaxWidth().padding(horizontal = 16.dp).testTag("agent:session-save"), name.isNotBlank() && ready)
            return@Column
        }
        ThemePrimaryButton(vm::newSession, stringResource(R.string.agent_session_new),
            Modifier.fillMaxWidth().padding(horizontal = 16.dp).testTag("agent:new"), ready)
        LazyColumn(Modifier.fillMaxWidth().testTag("agent:session-list"),
            contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item { ThemeText(stringResource(R.string.agent_session_note), text.footnote1, colors.onSurfaceVariant) }
            items(vm.sessions.orEmpty(), key = { it.id }) { row ->
                val current = vm.active.id == row.id
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
                        .background(if (current) colors.primaryContainer else colors.surfaceContainer)
                        .testTag("agent:session:${row.id}")
                        .clickable(enabled = ready, role = Role.Button) { vm.selectSession(row) }
                        .heightIn(min = 64.dp).padding(start = 14.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        ThemeText(row.title.ifBlank { untitled }, text.body1,
                            if (current) colors.onPrimaryContainer else colors.onSurface,
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                        if (current) ThemeText(stringResource(R.string.agent_session_current), text.footnote1, colors.primary)
                    }
                    ThemeIconButton({ name = row.title; rename = row }, Modifier.testTag("agent:rename:${row.id}"), ready) {
                        ThemeIcon(R.drawable.icon_edit, stringResource(R.string.agent_session_rename), tint = colors.onSurfaceVariant)
                    }
                    ThemeIconButton({ delete = row }, Modifier.testTag("agent:delete:${row.id}"), ready) {
                        ThemeIcon(R.drawable.icon_delete, stringResource(R.string.delete), tint = colors.error)
                    }
                }
            }
        }
    }
    delete?.let { row ->
        ConfirmSheet(stringResource(R.string.agent_session_delete),
            stringResource(R.string.agent_session_confirm, row.title.ifBlank { untitled }),
            { vm.deleteSession(row); delete = null }, { delete = null },
            confirmText = stringResource(R.string.delete), cancelText = stringResource(R.string.cancel))
    }
}
