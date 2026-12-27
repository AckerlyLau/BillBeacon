/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.agent

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckBox
import androidx.compose.material.icons.outlined.CheckBoxOutlineBlank
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import net.ankio.auto.R
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeCustomButton
import net.ankio.theme.compat.ThemeIcon
import net.ankio.theme.compat.ThemePrimaryButton
import net.ankio.theme.compat.ThemeSecondaryButton
import net.ankio.theme.compat.ThemeText

private fun WriteItemState?.selectable() = this == null || (!done && retryable)

/** 明细和执行回执均为纯文本。只有明确勾选并点击确认，才会执行尚未完成的项。 */
@Composable
internal fun WritePlanCard(vm: AgentChatViewModel, turn: ChatTurn) {
    val plan = turn.writePlan ?: return
    val d = AnkioTheme.design
    val ready = !vm.running && !vm.saving && !vm.loadingSession
    val pending = plan.items.filter { turn.writeStates[it.id].selectable() }
    val selected = pending.filter { it.id in turn.selected }
    val deletions = selected.count { it.action == "delete_bill" }
    Column(Modifier.fillMaxWidth().testTag("agent:write")
        .background(d.colors.bg, RoundedCornerShape(d.dimens.cardRadius)).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        ThemeText(stringResource(R.string.agent_write_target, plan.ledgerName), d.type.sectionLabel, d.colors.accent)
        ThemeText(plan.summary, d.type.cardTitle, d.colors.text)
        for (item in plan.items) {
            val id = item.id
            val state = turn.writeStates[id]
            val deleting = item.action == "delete_bill"
            val checked = id in turn.selected
            val (label, color) = when (item.action) {
                "add_bill" -> R.string.agent_write_add to d.colors.success
                "add_bills" -> R.string.agent_write_batch to d.colors.success
                "add_transfer" -> R.string.agent_write_transfer to d.colors.success
                "update_bill" -> R.string.agent_write_update to d.colors.accent
                "set_bill_tags" -> R.string.agent_write_tags to d.colors.accent
                "delete_bill" -> R.string.agent_write_delete to (if (checked) d.colors.danger else d.colors.muted)
                "undo_write" -> R.string.agent_write_undo to d.colors.warning
                else -> null to d.colors.text
            }
            val title = if (label != null) stringResource(label) else item.action
            Column(Modifier.fillMaxWidth().background(d.colors.card, RoundedCornerShape(12.dp)).padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (state.selectable()) {
                    // 由整行提供唯一的勾选语义和点击目标，图标只展示状态。
                    Row(
                        Modifier.fillMaxWidth().testTag("agent:write:select:$id")
                            .toggleable(checked, enabled = ready, role = Role.Checkbox) { on ->
                                turn.selected = if (on) turn.selected + id else turn.selected - id
                            }.heightIn(min = 48.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        ThemeIcon(
                            if (checked) Icons.Filled.CheckBox else Icons.Outlined.CheckBoxOutlineBlank,
                            null, Modifier.size(26.dp),
                            tint = when {
                                !ready || !checked -> d.colors.muted
                                deleting -> d.colors.danger
                                else -> d.colors.accent
                            },
                        )
                        ThemeText(title, d.type.cardTitle, color)
                    }
                } else ThemeText(title, d.type.cardTitle, color)
                ThemeText(item.detail, d.type.body, d.colors.text)
                if (deleting && state.selectable()) {
                    ThemeText(stringResource(R.string.agent_write_delete_warning), d.type.sectionLabel,
                        if (checked) d.colors.danger else d.colors.muted,
                        Modifier.fillMaxWidth().testTag("agent:write:danger:$id")
                            .background(if (checked) d.colors.dangerSoft else d.colors.bg, RoundedCornerShape(8.dp))
                            .padding(8.dp))
                }
                if (state != null) {
                    val status = when {
                        state.undone -> d.colors.muted
                        !state.done -> d.colors.danger
                        // 撤销失败时原写入依然 done，不能把这类回执当成成功。
                        else -> d.colors.text
                    }
                    ThemeText(state.message, d.type.body, status, Modifier.testTag("agent:write:status:$id"))
                    if (state.done && state.canUndo && !state.undone) {
                        ThemeSecondaryButton({ vm.undoWrite(turn, id) }, stringResource(R.string.agent_write_undo),
                            Modifier.fillMaxWidth().testTag("agent:write:undo:$id"), enabled = ready)
                    }
                }
            }
        }
        if (pending.isNotEmpty()) {
            val button = Modifier.fillMaxWidth().testTag("agent:write:execute")
            val count = selected.size
            if (deletions > 0) {
                val colors = AnkioTheme.colorScheme
                ThemeCustomButton({ vm.executeWrites(turn) },
                    stringResource(R.string.agent_write_deletes, count, deletions),
                    colors.error, colors.onError, button, enabled = ready)
            } else {
                val label = when {
                    count == 0 -> stringResource(R.string.agent_write_none)
                    selected.all { it.action.startsWith("add_") } -> stringResource(R.string.agent_write_adds, count)
                    selected.all { it.action == "update_bill" || it.action == "set_bill_tags" } ->
                        stringResource(R.string.agent_write_updates, count)
                    selected.all { it.action == "undo_write" } -> stringResource(R.string.agent_write_undos, count)
                    else -> stringResource(R.string.agent_write_changes, count)
                }
                ThemePrimaryButton({ vm.executeWrites(turn) }, label, button, enabled = ready && count > 0)
            }
        }
    }
}
