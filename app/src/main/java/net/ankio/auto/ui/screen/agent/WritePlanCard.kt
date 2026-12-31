/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.agent

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalDensity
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
    val selected = pending.filter { it.id in turn.writeSelected }
    val deletions = selected.count { it.action == "delete_bill" }
    val destructive = pending.any { it.action == "delete_bill" }
    val surface = if (destructive) lerp(d.colors.card, d.colors.danger, .045f) else d.colors.card
    Column(Modifier.fillMaxWidth().testTag("agent:write")
        .background(surface, RoundedCornerShape(d.dimens.cardRadius)).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (destructive) ThemeIcon(Icons.Outlined.Warning, null, Modifier.size(18.dp), d.colors.danger)
            ThemeText(stringResource(R.string.agent_write_target, plan.ledgerName), d.type.sectionLabel,
                if (destructive) d.colors.danger else d.colors.accent, Modifier.weight(1f))
            if (pending.isNotEmpty()) ThemeText(
                stringResource(R.string.tonal_agent_pending, pending.size), d.type.rowSub, d.colors.muted)
        }
        if (plan.summary.isNotBlank()) ThemeText(plan.summary, d.type.cardTitle, d.colors.text)
        for (item in plan.items) {
            val id = item.id
            val state = turn.writeStates[id]
            val deleting = item.action == "delete_bill"
            val checked = id in turn.writeSelected
            val (label, color) = when (item.action) {
                "add_bill" -> R.string.agent_write_add to d.colors.success
                "add_bills" -> R.string.agent_write_batch to d.colors.success
                "add_transfer" -> R.string.agent_write_transfer to d.colors.success
                "update_bill" -> R.string.agent_write_update to d.colors.accent
                "set_bill_tags" -> R.string.agent_write_tags to d.colors.accent
                "delete_bill" -> R.string.agent_write_delete to d.colors.danger
                "undo_write" -> R.string.agent_write_undo to d.colors.warning
                else -> null to d.colors.text
            }
            val title = if (label != null) stringResource(label) else item.action
            val group = if (plan.items.size == 1) Modifier else Modifier
                .background(if (deleting) d.colors.card else d.colors.tonalLow, RoundedCornerShape(14.dp))
                .padding(horizontal = 10.dp, vertical = 6.dp)
            Column(Modifier.fillMaxWidth().then(group), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                if (state.selectable()) {
                    // 由整行提供唯一的勾选语义和点击目标，图标只展示状态。
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).testTag("agent:write:select:$id")
                            .toggleable(checked, enabled = ready, role = Role.Checkbox) { on ->
                                vm.selectWrites(turn, if (on) turn.writeSelected + id else turn.writeSelected - id)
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
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            ThemeText(title, d.type.sectionLabel, color)
                            ThemeText(item.detail, d.type.body.copy(fontFeatureSettings = "tnum"), d.colors.text)
                        }
                    }
                } else {
                    ThemeText(title, d.type.sectionLabel, color)
                    ThemeText(item.detail, d.type.body, d.colors.text)
                }
                if (deleting && state.selectable()) {
                    ThemeText(stringResource(R.string.agent_write_delete_warning), d.type.rowSub, d.colors.danger,
                        Modifier.fillMaxWidth().testTag("agent:write:danger:$id")
                            .background(d.colors.dangerSoft, RoundedCornerShape(10.dp))
                            .padding(horizontal = 10.dp, vertical = 6.dp))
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
            val button = Modifier.testTag("agent:write:execute")
            val count = selected.size
            if (deletions > 0) {
                val colors = AnkioTheme.colorScheme
                val cancel: @Composable (Modifier) -> Unit = { modifier ->
                    ThemeSecondaryButton({ vm.selectWrites(turn, emptySet()) }, stringResource(R.string.tonal_agent_deselect),
                        modifier.testTag("agent:write:cancel"), enabled = ready)
                }
                val confirm: @Composable (Modifier) -> Unit = { modifier ->
                    ThemeCustomButton({ vm.executeWrites(turn) },
                        stringResource(R.string.agent_write_deletes, count, deletions),
                        colors.error, colors.onError, modifier.then(button), enabled = ready)
                }
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    if (maxWidth < 310.dp * LocalDensity.current.fontScale) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            cancel(Modifier.fillMaxWidth())
                            confirm(Modifier.fillMaxWidth())
                        }
                    } else {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            cancel(Modifier.weight(1f))
                            confirm(Modifier.weight(2.15f))
                        }
                    }
                }
            } else {
                val label = when {
                    count == 0 -> stringResource(R.string.agent_write_none)
                    selected.all { it.action.startsWith("add_") } -> stringResource(R.string.agent_write_adds, count)
                    selected.all { it.action == "update_bill" || it.action == "set_bill_tags" } ->
                        stringResource(R.string.agent_write_updates, count)
                    selected.all { it.action == "undo_write" } -> stringResource(R.string.agent_write_undos, count)
                    else -> stringResource(R.string.agent_write_changes, count)
                }
                ThemePrimaryButton({ vm.executeWrites(turn) }, label, button.fillMaxWidth(), enabled = ready && count > 0)
            }
        }
    }
}
