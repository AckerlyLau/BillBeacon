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

package net.ankio.auto.ui.screen.intro.ai

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import net.ankio.auto.R
import net.ankio.auto.ui.screen.common.DesignCard
import net.ankio.auto.ui.screen.common.RowDivider
import net.ankio.auto.ui.screen.common.SectionLabel
import net.ankio.auto.ui.screen.prefs.PrefsTags
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeIcon
import net.ankio.theme.compat.ThemeIconButton
import net.ankio.theme.compat.ThemePrimaryButton
import net.ankio.theme.compat.ThemeSwitch
import net.ankio.theme.compat.ThemeText

@Composable
private fun SwitchRow(tag: String, label: Int, note: Int, checked: Boolean, onChange: (Boolean) -> Unit) {
    val d = AnkioTheme.design
    Row(
        Modifier.fillMaxWidth().testTag(PrefsTags.item(tag))
            .toggleable(checked, role = Role.Switch, onValueChange = onChange)
            .padding(horizontal = d.dimens.cardPadding, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            ThemeText(stringResource(label), d.type.body, d.colors.text)
            ThemeText(stringResource(note), d.type.caption, d.colors.muted)
        }
        ThemeSwitch(checked, onChange, Modifier.clearAndSetSemantics {})
    }
}

@Composable
internal fun AssistantParameters(active: AiViewModel, params: AgentParamsViewModel) {
    val d = AnkioTheme.design
    val modes = mapOf(
        "auto" to stringResource(R.string.agent_auto),
        "native" to stringResource(R.string.agent_native),
        "react" to "JSON ReAct",
    )
    val target = active.assistantProfile
    val valid = target != null && AiSavedConfig(target, "").valid
    SectionLabel(stringResource(R.string.agent_options))
    ThemeText(
        stringResource(R.string.ai_probe_target, target?.name ?: stringResource(R.string.ai_profile_unassigned)),
        d.type.rowSub, d.colors.muted, Modifier.testTag("ai:probe-target"),
    )
    DesignCard {
        Column(Modifier.padding(horizontal = d.dimens.cardPadding)) {
            FormRow(stringResource(R.string.agent_temperature), PrefsTags.item("agentTemp")) {
                InlineField(params.temperature, params::editTemperature, "0.0–1.5", label = R.string.agent_temperature, keyboard = KeyboardType.Decimal)
            }
            if (!params.validTemperature) ThemeText(stringResource(R.string.ai_temperature_invalid), d.type.caption,
                d.colors.danger, Modifier.padding(bottom = 8.dp))
            RowDivider(0.dp)
        }
        SwitchRow("agentThinking", R.string.agent_thinking, R.string.agent_thinking_note, params.thinking, params::toggleThinking)
        Column(Modifier.padding(horizontal = d.dimens.cardPadding)) {
            RowDivider(0.dp)
            PopupValue(
                stringResource(R.string.agent_mode), PrefsTags.item("agentMode"),
                modes.getValue(params.mode), modes.values.toList(),
                onValueChange = { selected ->
                    params.selectMode(modes.entries.first { it.value == selected }.key)
                },
            )
        }
    }

    AdvancedOptions(params, valid)
    CapabilityProbe(params, valid && params.validTemperature && params.budget.trigger != null, active::refreshUsage)
}

@Composable
private fun AdvancedOptions(params: AgentParamsViewModel, valid: Boolean) {
    val d = AnkioTheme.design
    val expanded = params.expanded
    val budget = params.budget
    val action = stringResource(if (expanded) R.string.agent_advanced_close else R.string.agent_advanced_open)
    DesignCard {
        Row(
            Modifier.fillMaxWidth().testTag(PrefsTags.item("agentAdvanced"))
                .clickable(role = Role.Button, onClickLabel = action) { params.toggleAdvanced() }
                .padding(horizontal = d.dimens.cardPadding, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                ThemeText(stringResource(R.string.agent_advanced), d.type.body, d.colors.text)
                val length = budget.length
                val summary = if (length != null && budget.limit != null && budget.percent != null) {
                    val size = if (length % 1000 == 0) "${length / 1000}K" else length.toString()
                    stringResource(R.string.agent_advanced_summary, size, budget.limit, budget.percent)
                } else stringResource(R.string.agent_advanced_invalid)
                ThemeText(summary, d.type.caption, if (budget.trigger == null) d.colors.danger else d.colors.muted)
            }
            ThemeIcon(if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                null, Modifier.size(20.dp), tint = d.colors.muted)
        }
        if (expanded) Column(Modifier.padding(horizontal = d.dimens.cardPadding)) {
            RowDivider(0.dp)
            FormRow(stringResource(R.string.agent_context_length), PrefsTags.item("agentContextLength")) {
                InlineField(budget.context, { params.editBudget(budget.copy(context = it.trim())) }, "128000",
                    R.string.agent_context_length, Modifier.weight(1f), KeyboardType.Number)
                FetchLimits(params, valid)
            }
            if (budget.length == null) BudgetNote(R.string.agent_context_invalid, error = true)
            RowDivider(0.dp)
            FormRow(stringResource(R.string.agent_max_output), PrefsTags.item("agentMaxOutputTokens")) {
                InlineField(budget.output, { params.editBudget(budget.copy(output = it.trim())) }, "0",
                    R.string.agent_max_output, keyboard = KeyboardType.Number)
            }
            if (budget.limit == null) BudgetNote(R.string.agent_output_invalid, error = true)
            else BudgetNote(R.string.agent_output_note)
            RowDivider(0.dp)
            FormRow(stringResource(R.string.agent_compact_threshold), PrefsTags.item("agentCompactThreshold")) {
                InlineField(budget.threshold, { params.editBudget(budget.copy(threshold = it.trim())) }, "50–95",
                    R.string.agent_compact_threshold, Modifier.weight(1f), KeyboardType.Number)
                ThemeText("%", d.type.body, d.colors.muted, Modifier.padding(start = 4.dp))
            }
            if (budget.percent == null) BudgetNote(R.string.agent_threshold_invalid, error = true)
            else if (budget.trigger != null) ThemeText(
                stringResource(R.string.agent_trigger_tokens, budget.trigger), d.type.caption, d.colors.muted,
                Modifier.testTag(PrefsTags.item("agentTrigger")).semantics(mergeDescendants = true) {}
                    .padding(bottom = 10.dp),
            )
        }
    }
}

@Composable
private fun BudgetNote(message: Int, error: Boolean = false) {
    val d = AnkioTheme.design
    ThemeText(stringResource(message), d.type.caption,
        if (error) d.colors.danger else d.colors.muted, Modifier.padding(bottom = 10.dp))
}

@Composable
private fun FetchLimits(params: AgentParamsViewModel, valid: Boolean) {
    val d = AnkioTheme.design
    val loading = params.loadingLimits
    ThemeIconButton(
        onClick = params::fetchLimits,
        enabled = valid && !loading,
        modifier = Modifier.size(44.dp).testTag(PrefsTags.item("agentFetchLimits"))
            .semantics(mergeDescendants = true) { if (loading) disabled() },
    ) {
        ThemeIcon(Icons.Filled.Refresh, stringResource(if (loading) R.string.loading else R.string.agent_limits_fetch),
            Modifier.size(20.dp), tint = if (loading) d.colors.muted else d.colors.accent)
    }
}

@Composable
private fun CapabilityProbe(params: AgentParamsViewModel, enabled: Boolean, onComplete: () -> Unit) {
    val status = params.status
    val busy = status == R.string.loading
    ThemePrimaryButton(
        onClick = { params.probe(onComplete) },
        text = stringResource(R.string.agent_probe),
        enabled = enabled && !busy,
        modifier = Modifier.fillMaxWidth().testTag(PrefsTags.item("agentProbe")),
    )
    AiResultCard(
        title = stringResource(R.string.ai_test_result), message = params.issue?.text() ?: stringResource(status),
        success = when (status) {
            R.string.agent_native_ok -> true
            R.string.agent_connection_error -> false
            else -> null
        },
        modifier = Modifier.testTag(PrefsTags.item("agentResult")),
    )
}
