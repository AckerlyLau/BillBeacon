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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import net.ankio.auto.R
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeCheckbox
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
    val count = pending.count { it.id in turn.selected }
    Column(Modifier.fillMaxWidth().testTag("agent:write")
        .background(d.colors.bg, RoundedCornerShape(d.dimens.cardRadius)).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        ThemeText(stringResource(R.string.agent_write_target, plan.ledgerName), d.type.sectionLabel, d.colors.accent)
        ThemeText(plan.summary, d.type.cardTitle, d.colors.text)
        for (item in plan.items) {
            val id = item.id
            val state = turn.writeStates[id]
            val deleting = item.action == "delete_bill"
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
            Column(Modifier.fillMaxWidth().background(d.colors.card, RoundedCornerShape(12.dp)).padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (state.selectable()) {
                        ThemeCheckbox(id in turn.selected, { checked ->
                            turn.selected = if (checked) turn.selected + id else turn.selected - id
                        }, Modifier.testTag("agent:write:select:$id").semantics { contentDescription = title },
                            enabled = ready)
                    }
                    ThemeText(title, d.type.cardTitle, color)
                }
                ThemeText(item.detail, d.type.body, d.colors.text)
                if (deleting && state.selectable()) {
                    ThemeText(stringResource(R.string.agent_write_delete_warning), d.type.sectionLabel, d.colors.danger,
                        Modifier.fillMaxWidth().testTag("agent:write:danger:$id")
                            .background(d.colors.dangerSoft, RoundedCornerShape(8.dp)).padding(8.dp))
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
            ThemePrimaryButton({ vm.executeWrites(turn) }, stringResource(R.string.agent_write_execute, count),
                Modifier.fillMaxWidth().testTag("agent:write:execute"), enabled = ready && count > 0)
        }
    }
}
