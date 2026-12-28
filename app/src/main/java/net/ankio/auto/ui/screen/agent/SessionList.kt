/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.agent

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import net.ankio.auto.R
import net.ankio.auto.ui.screen.common.ConfirmSheet
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeIcon
import net.ankio.theme.compat.ThemeIconButton
import net.ankio.theme.compat.ThemeLinearProgressIndicator
import net.ankio.theme.compat.ThemePrimaryButton
import net.ankio.theme.compat.ThemeSecondaryButton
import net.ankio.theme.compat.ThemeText
import net.ankio.theme.compat.ThemeTextField
import org.ezbook.server.tools.runCatchingExceptCancel

@Composable
internal fun AgentDrawer(vm: AgentChatViewModel, visible: Boolean, settings: () -> Unit, skills: () -> Unit, close: () -> Unit) {
    BackHandler(enabled = visible, onBack = close)
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val width = minOf(304.dp, maxWidth * .82f)
        AnimatedVisibility(visible, enter = fadeIn(tween(180)), exit = fadeOut(tween(200))) {
            val label = stringResource(R.string.agent_drawer_close)
            // 动画过程中也拦截整层触摸，关闭按钮的无障碍区域只占面板外可见部分。
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = .42f))
                .pointerInput(Unit) { detectTapGestures {} }.padding(start = width)
                .testTag("agent:scrim").semantics { contentDescription = label }
                .clickable(remember { MutableInteractionSource() }, indication = null, role = Role.Button, onClick = close))
        }
        AnimatedVisibility(visible, enter = slideInHorizontally(tween(230)) { -it },
            exit = slideOutHorizontally(tween(200)) { -it }) {
            val title = stringResource(R.string.agent_sessions)
            Column(Modifier.width(width).fillMaxHeight().testTag("agent:drawer-panel")
                .semantics { paneTitle = title }
                .clip(RoundedCornerShape(topEnd = 26.dp, bottomEnd = 26.dp))
                .background(AnkioTheme.design.colors.bg)
                // 拦下面板空白处的点击。系统栏只补齐宿主尚未消费的部分。
                .pointerInput(Unit) { detectTapGestures {} }
                .statusBarsPadding().navigationBarsPadding().imePadding()
                .padding(horizontal = 12.dp, vertical = 10.dp)) {
                SessionList(vm, visible, settings, skills, close)
            }
        }
    }
}

@Composable
private fun ColumnScope.SessionList(
    vm: AgentChatViewModel,
    visible: Boolean,
    settings: () -> Unit,
    skills: () -> Unit,
    close: () -> Unit,
) {
    val colors = AnkioTheme.design.colors
    val text = AnkioTheme.textStyles
    val untitled = stringResource(R.string.agent_session_untitled)
    val ready = visible && vm.canManageSessions
    val scroll = rememberLazyListState()
    val rows by produceState<Result<List<SessionInfo>>?>(null, visible, vm.loadingSession, vm.active.id) {
        if (visible && !vm.loadingSession) value = runCatchingExceptCancel { vm.sessionList() }
    }
    fun perform(action: () -> Unit) {
        if (!visible || !vm.canManageSessions) return
        close()
        action()
    }
    var rename by remember(visible) { mutableStateOf<SessionInfo?>(null) }
    var delete by remember(visible) { mutableStateOf<SessionInfo?>(null) }
    val target = rename
    if (target != null) {
        val focus = LocalFocusManager.current
        val cancel = { focus.clearFocus(); rename = null }
        BackHandler(onBack = cancel)
        var name by remember(target.id) { mutableStateOf(target.title) }
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            ThemeText(stringResource(R.string.agent_session_rename), text.title4, colors.text)
            ThemeTextField(name, { name = it }, Modifier.fillMaxWidth().testTag("agent:session-name"),
                placeholder = untitled, enabled = ready, singleLine = true)
            ThemePrimaryButton({ perform { vm.renameSession(target, name) } }, stringResource(R.string.ok),
                Modifier.fillMaxWidth().testTag("agent:session-save"), name.isNotBlank() && ready)
            ThemeSecondaryButton(cancel, stringResource(R.string.cancel),
                Modifier.fillMaxWidth().testTag("agent:session-cancel"))
        }
        return
    }
    ThemePrimaryButton({ perform(vm::newSession) }, stringResource(R.string.agent_session_new),
        Modifier.fillMaxWidth().testTag("agent:new"), ready)
    LazyColumn(Modifier.fillMaxWidth().weight(1f).testTag("agent:session-list"), state = scroll,
        contentPadding = PaddingValues(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (rows == null) item { ThemeLinearProgressIndicator(Modifier.fillMaxWidth()) }
        if (rows?.isFailure == true) item {
            ThemeText(stringResource(R.string.agent_session_error), text.body2, colors.danger)
        }
        items(rows?.getOrNull().orEmpty(), key = { it.id }) { row ->
            val current = vm.active.id == row.id
            Row(
                Modifier.fillMaxWidth().alpha(if (ready) 1f else .6f).clip(RoundedCornerShape(18.dp))
                    .background(if (current) colors.accentSoft else colors.card)
                    .testTag("agent:session:${row.id}").semantics { selected = current }
                    .clickable(enabled = ready, role = Role.Button) { perform { vm.selectSession(row) } }
                    .heightIn(min = 64.dp).padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    ThemeText(row.title.ifBlank { untitled }, AnkioTheme.design.type.rowTitle,
                        if (current) colors.accent else colors.text,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (current) Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(6.dp).background(colors.accent, CircleShape))
                        ThemeText(stringResource(R.string.agent_session_current), text.footnote1, colors.accent)
                    }
                }
                ThemeIconButton({ rename = row }, Modifier.testTag("agent:rename:${row.id}"), ready) {
                    ThemeIcon(R.drawable.icon_edit, stringResource(R.string.agent_session_rename), tint = colors.muted)
                }
                ThemeIconButton({ delete = row }, Modifier.testTag("agent:delete:${row.id}"), ready) {
                    ThemeIcon(R.drawable.icon_delete, stringResource(R.string.delete), tint = colors.danger)
                }
            }
        }
        item { ThemeText(stringResource(R.string.agent_session_note), text.footnote1, colors.muted,
            Modifier.padding(horizontal = 8.dp, vertical = 6.dp)) }
    }
    Column(Modifier.fillMaxWidth().background(colors.card, RoundedCornerShape(22.dp)).padding(4.dp)) {
        // 技能只填草稿，不切换会话，回复期间也可以准备下一条提问。
        DrawerAction("agent:skills", Icons.Outlined.AutoAwesome, stringResource(R.string.agent_skills),
            visible && !vm.loadingSession) {
            close()
            skills()
        }
        DrawerAction("agent:history", Icons.Outlined.History, stringResource(R.string.agent_drawer_history), ready) {
            perform { vm.history() }
        }
        DrawerAction("agent:settings", Icons.Outlined.Settings, stringResource(R.string.agent_drawer_settings), ready) {
            perform(settings)
        }
    }
    delete?.let { row ->
        ConfirmSheet(stringResource(R.string.agent_session_delete),
            stringResource(R.string.agent_session_confirm, row.title.ifBlank { untitled }),
            { perform { vm.deleteSession(row) } }, { delete = null },
            confirmText = stringResource(R.string.delete), cancelText = stringResource(R.string.cancel))
    }
}

@Composable
private fun DrawerAction(tag: String, icon: ImageVector, label: String, enabled: Boolean, action: () -> Unit) {
    val colors = AnkioTheme.design.colors
    Row(Modifier.fillMaxWidth().testTag(tag).clip(RoundedCornerShape(12.dp))
        .clickable(enabled = enabled, role = Role.Button, onClick = action)
        .heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        val skills = icon == Icons.Outlined.AutoAwesome
        Box(Modifier.size(30.dp).background(if (skills) colors.warmSoft else colors.tonal, CircleShape),
            contentAlignment = Alignment.Center) {
            ThemeIcon(icon, null, Modifier.size(18.dp), tint = when {
                !enabled -> colors.muted
                skills -> colors.warm
                else -> colors.accent
            })
        }
        ThemeText(label, AnkioTheme.design.type.rowTitle, if (enabled) colors.text else colors.muted)
    }
}
