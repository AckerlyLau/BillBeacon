/*
 * Copyright (C) 2027 BillBeacon Contributors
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import java.text.DateFormat
import java.util.Date
import net.ankio.auto.R
import net.ankio.auto.ui.screen.billeditor.billTypeLabel
import net.ankio.auto.ui.screen.common.ConfirmSheet
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeCheckbox
import net.ankio.theme.compat.ThemePrimaryButton
import net.ankio.theme.compat.ThemeSecondaryButton
import net.ankio.theme.compat.ThemeText
import org.ezbook.server.agent.ChangeType
import org.ezbook.server.agent.PlannedChange
import org.ezbook.server.agent.RecognitionPreview
import org.ezbook.server.constant.BillType

@Composable
internal fun RulePlanCard(vm: AgentChatViewModel, turn: ChatTurn, card: RuleCardState) {
    val plan = card.plan
    val applied = card.applied
    val ready = vm.ready
    val colors = AnkioTheme.design.colors
    val text = AnkioTheme.textStyles
    var confirm by remember(turn.id) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().background(colors.card, agentCorner).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        val title = if (applied == null) plan.summary else card.appliedSummary.ifBlank {
            plan.appliedSummary(card.selected)
        }
        ThemeText(title, text.title4, colors.text)
        for (change in plan.changes) {
            val selected = change.id in card.selected
            if (applied == null || selected) ChangeRow(change, selected, ready && card.editable) {
                vm.selectRule(turn, change.id, it)
            }
        }
        when {
            card.expired -> ThemeText(stringResource(R.string.agent_plan_expired), text.body2, colors.warning,
                Modifier.testTag("agent:expired"))
            applied == null -> ThemePrimaryButton({ vm.apply(turn) },
                stringResource(R.string.agent_apply, card.selected.size),
                Modifier.fillMaxWidth().testTag("agent:apply"), enabled = ready && card.selected.isNotEmpty())
            card.undone -> ThemeText(stringResource(R.string.agent_undone), text.body1, colors.muted,
                Modifier.testTag("agent:undone"))
            else -> {
                ThemeSecondaryButton({ vm.rollback(applied.auditId) }, stringResource(R.string.agent_applied),
                    Modifier.fillMaxWidth().testTag("agent:undo"), enabled = ready)
                if (applied.corrections.isNotEmpty() && vm.supportsHistoryCorrection) {
                    ThemeSecondaryButton({ confirm = true }, stringResource(R.string.agent_correct, applied.corrections.size),
                        Modifier.fillMaxWidth().testTag("agent:correct"), enabled = ready)
                }
                if (confirm) {
                    val summary = applied.corrections.take(3).joinToString("\n") { "${it.previous} → ${it.category}" }
                    ConfirmSheet(stringResource(R.string.agent_correct, applied.corrections.size),
                        stringResource(R.string.agent_correct_note) + "\n" + summary,
                        { confirm = false; vm.correct(turn) }, { confirm = false })
                }
            }
        }
        card.corrected?.let {
            val remaining = applied?.corrections?.size ?: 0
            val status = stringResource(R.string.agent_history_counts, it, card.skipped, card.failed, remaining - card.failed)
            ThemeText(status, text.footnote1, colors.muted)
        }
    }
}

@Composable
internal fun ChangeRow(change: PlannedChange, chosen: Boolean, enabled: Boolean, select: (Boolean) -> Unit) {
    val colors = AnkioTheme.design.colors
    val text = AnkioTheme.textStyles
    val tint = when {
        change.destructive -> AnkioTheme.semantic.error
        change.before == null -> AnkioTheme.semantic.success
        else -> AnkioTheme.semantic.info
    }
    val title = when (change.type) {
        ChangeType.CREATE_CATEGORY_RULE -> R.string.agent_create_rule
        ChangeType.UPDATE_CATEGORY_RULE -> R.string.agent_edit_rule
        ChangeType.TOGGLE_CATEGORY_RULE -> if (change.destructive) R.string.agent_disable_rule else R.string.agent_enable_rule
        ChangeType.REORDER_CATEGORY_RULE -> R.string.agent_sort_rule
        ChangeType.DELETE_CATEGORY_RULE -> R.string.agent_remove_rule
        ChangeType.UPSERT_CATEGORY_MAP -> R.string.agent_category_map
        ChangeType.UPSERT_ASSET_MAP -> R.string.agent_asset_map
        ChangeType.DELETE_CATEGORY_MAP -> R.string.agent_remove_category
        ChangeType.DELETE_ASSET_MAP -> R.string.agent_remove_asset
        ChangeType.CREATE_LOCAL_RULE -> R.string.agent_local_create
        ChangeType.UPDATE_LOCAL_RULE -> R.string.agent_local_update
        ChangeType.DELETE_LOCAL_RULE -> R.string.agent_local_delete
        ChangeType.TOGGLE_RECOGNITION_RULE -> R.string.agent_recognition_toggle
        ChangeType.UPDATE_CAPTURE_CONFIG -> R.string.agent_config_update
        ChangeType.UPDATE_CATEGORY_ICON, ChangeType.UPDATE_BOOK_ICON, ChangeType.UPDATE_ASSET_ICON ->
            return IconChange(change, chosen, enabled, select)
    }
    Column(Modifier.fillMaxWidth().testTag("agent:change:${change.id}")
        .background(colors.tonalLow, RoundedCornerShape(14.dp)).padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ThemeCheckbox(chosen, select, Modifier.testTag("agent:select:${change.id}"), enabled = enabled)
            ThemeText(stringResource(title), text.subtitle, tint.text)
        }
        change.before?.let { ThemeText("−  $it", text.body2, colors.muted) }
        change.after?.let { ThemeText("+  $it", text.body1, colors.text) }
        val impact = change.impact
        impact.recognition?.let { RecognitionResult(change.id, it) }
        when (change.type) {
            ChangeType.CREATE_LOCAL_RULE, ChangeType.UPDATE_LOCAL_RULE, ChangeType.DELETE_LOCAL_RULE,
            ChangeType.TOGGLE_RECOGNITION_RULE, ChangeType.UPDATE_CAPTURE_CONFIG -> return@Column
            else -> Unit
        }
        ThemeText(stringResource(R.string.agent_impact, impact.hits, impact.changed, impact.categoryChanges),
            text.footnote1, colors.accent)
        impact.samples.forEach { sample ->
            val date = DateFormat.getDateInstance(DateFormat.SHORT).format(Date(sample.time))
            ThemeText("$date  ${sample.label}  ${sample.before} → ${sample.after}", text.footnote2, colors.muted)
        }
    }
}

@Composable
private fun RecognitionResult(id: Int, result: RecognitionPreview) {
    val colors = AnkioTheme.design.colors
    val text = AnkioTheme.textStyles
    val target = when (result.targetMatched) {
        null -> R.string.agent_preview_no_target
        false -> R.string.agent_preview_missed
        true -> if (result.ignored) R.string.agent_preview_blocked else R.string.agent_preview_matched
    }
    Column(Modifier.fillMaxWidth().testTag("agent:recognition:$id").background(colors.tonal, agentCorner)
        .padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        ThemeText(stringResource(R.string.agent_preview_title), text.subtitle, colors.text)
        if (result.uncertain) {
            ThemeText(stringResource(R.string.rule_preview_uncertain), text.body2, colors.warm,
                Modifier.testTag("agent:uncertain:$id").background(colors.warmSoft, RoundedCornerShape(10.dp))
                    .padding(horizontal = 10.dp, vertical = 6.dp))
        }
        ThemeText(stringResource(target), text.body2, if (result.targetMatched == false) colors.danger else colors.accent,
            Modifier.testTag("agent:target:$id"))
        for ((key, value) in result.extracted) {
            if (value.isBlank()) continue
            val label = when (key) {
                "money", "amount" -> stringResource(R.string.agent_field_amount)
                "billType", "type" -> stringResource(R.string.rule_type)
                "shopName" -> stringResource(R.string.shop_name)
                "shopItem" -> stringResource(R.string.agent_field_item)
                "accountNameFrom", "account" -> stringResource(R.string.agent_field_from)
                "accountNameTo" -> stringResource(R.string.agent_field_to)
                "fee" -> stringResource(R.string.agent_field_fee)
                "currency" -> stringResource(R.string.agent_field_currency)
                "time" -> stringResource(R.string.agent_field_time)
                else -> key
            }
            val type = if (key == "type" || key == "billType") BillType.entries.find { it.name == value } else null
            val display = if (type == null) value else stringResource(billTypeLabel(type))
            ThemeText("$label  $display", text.body2, colors.text)
        }
        ThemeText(stringResource(R.string.agent_preview_counts, result.tested, result.hits, result.possibleFalsePositives),
            text.footnote1, if (result.possibleFalsePositives > 0) colors.danger else colors.muted,
            Modifier.testTag("agent:preview-counts:$id"))
        result.examples.forEach { ThemeText("• $it", text.footnote1, colors.muted) }
    }
}
