/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.intro.ai

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import net.ankio.auto.R
import net.ankio.auto.ui.screen.common.ConfirmSheet
import net.ankio.auto.ui.screen.common.DesignCard
import net.ankio.auto.ui.screen.common.RowDivider
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeIcon
import net.ankio.theme.compat.ThemeLinearProgressIndicator
import net.ankio.theme.compat.ThemeSecondaryButton
import net.ankio.theme.compat.ThemeSwitch
import net.ankio.theme.compat.ThemeText
import org.ezbook.server.ai.AiBudgetConfig
import org.ezbook.server.ai.AiBudgetPeriod
import org.ezbook.server.ai.AiModelProfile
import org.ezbook.server.ai.AiUsageSnapshot

private fun Double?.displayAmount() =
    this?.takeIf { it.isFinite() }?.toBigDecimal()?.stripTrailingZeros()?.toPlainString().orEmpty()
private fun String.amount() = trim().toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0 }
private fun String.validAmount() = isBlank() || amount() != null

/** 留空表示未定价，尤其要区分缓存沿用输入价和明确填 0。 */
internal data class AiBillingDraft(
    val input: String = "",
    val output: String = "",
    val cached: String = "",
    val currency: String = "CNY",
    val period: AiBudgetPeriod = AiBudgetPeriod.NONE,
    val limit: String = "",
    val warning: Int = 80,
    val pause: Boolean = false,
) {
    constructor(budget: AiBudgetConfig?) : this(
        budget?.inputPricePerMillion.displayAmount(), budget?.outputPricePerMillion.displayAmount(),
        budget?.cachedInputPricePerMillion.displayAmount(), budget?.currency ?: "CNY",
        budget?.period ?: AiBudgetPeriod.NONE, budget?.limitAmount.displayAmount(),
        budget?.warningPercent ?: 80, budget?.pauseBackgroundOnLimit ?: false,
    )

    val valid get() = input.validAmount() && output.validAmount() && cached.validAmount() && limit.validAmount()

    fun toConfig(): AiBudgetConfig? = AiBudgetConfig(
        inputPricePerMillion = input.amount(), outputPricePerMillion = output.amount(),
        cachedInputPricePerMillion = cached.amount(), currency = currency, period = period,
        limitAmount = limit.amount(), warningPercent = warning, pauseBackgroundOnLimit = pause,
    ).takeUnless { it == AiBudgetConfig() }
}

private val AiBudgetPeriod.label: Int get() = when (this) {
    AiBudgetPeriod.NONE -> R.string.ai_billing_none
    AiBudgetPeriod.WEEKLY -> R.string.ai_billing_weekly
    AiBudgetPeriod.MONTHLY -> R.string.ai_billing_monthly
    AiBudgetPeriod.QUARTERLY -> R.string.ai_billing_quarterly
    AiBudgetPeriod.YEARLY -> R.string.ai_billing_yearly
}

private val AiBudgetPeriod.usageLabel: Int get() = when (this) {
    AiBudgetPeriod.NONE -> R.string.ai_usage_total
    AiBudgetPeriod.WEEKLY -> R.string.ai_usage_week
    AiBudgetPeriod.MONTHLY -> R.string.ai_usage_month
    AiBudgetPeriod.QUARTERLY -> R.string.ai_usage_quarter
    AiBudgetPeriod.YEARLY -> R.string.ai_usage_year
}

@Composable
private fun Disclosure(
    tag: String, expanded: Boolean, change: (Boolean) -> Unit, content: @Composable () -> Unit,
) {
    val d = AnkioTheme.design
    val action = stringResource(if (expanded) R.string.ai_billing_collapse else R.string.ai_billing_expand)
    Row(
        Modifier.fillMaxWidth().heightIn(min = 52.dp).testTag(tag)
            .clickable(role = Role.Button, onClickLabel = action) { change(!expanded) }
            .padding(horizontal = d.dimens.cardPadding, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) { content() }
        ThemeIcon(if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
            null, Modifier.size(20.dp), d.colors.muted)
    }
}

@Composable
internal fun AiBillingForm(draft: AiBillingDraft, edit: (AiBillingDraft) -> Unit) {
    val d = AnkioTheme.design
    var expanded by rememberSaveable { mutableStateOf(false) }
    DesignCard {
        Disclosure("ai_billing", expanded, { expanded = it }) {
            ThemeText(stringResource(R.string.ai_billing_title), d.type.rowTitle, d.colors.text)
            if (!expanded && !draft.valid) {
                ThemeText(stringResource(R.string.ai_billing_invalid), d.type.caption, d.colors.danger)
            } else if (!expanded && draft.toConfig() != null) {
                ThemeText("${draft.currency} · ${stringResource(draft.period.label)}", d.type.caption, d.colors.muted)
            }
        }
        if (!expanded) return@DesignCard
        Column(Modifier.padding(horizontal = d.dimens.cardPadding)) {
            ThemeText(stringResource(R.string.ai_billing_prices), d.type.caption, d.colors.muted)
            PopupValue(stringResource(R.string.ai_billing_currency), "ai_billing_currency", draft.currency,
                listOf("CNY", "USD"), { edit(draft.copy(currency = it)) })
            PriceField(R.string.ai_billing_input, "ai_billing_input", draft.input) { edit(draft.copy(input = it)) }
            PriceField(R.string.ai_billing_output, "ai_billing_output", draft.output) { edit(draft.copy(output = it)) }
            PriceField(R.string.ai_billing_cached, "ai_billing_cached", draft.cached,
                stringResource(R.string.ai_billing_as_input)) { edit(draft.copy(cached = it)) }

            RowDivider(0.dp)
            val periods = AiBudgetPeriod.entries.associateWith { stringResource(it.label) }
            PopupValue(stringResource(R.string.ai_billing_period), "ai_billing_period", periods.getValue(draft.period),
                periods.values.toList(), { value -> edit(draft.copy(period = periods.entries.first { it.value == value }.key)) })
            PriceField(R.string.ai_billing_limit, "ai_billing_limit", draft.limit,
                stringResource(R.string.ai_billing_unlimited)) { edit(draft.copy(limit = it)) }
            RowDivider(0.dp)
            val off = stringResource(R.string.ai_billing_warning_off)
            val levels = AiBudgetConfig.warningLevels.associateWith { if (it == 0) off else "$it%" }
            PopupValue(stringResource(R.string.ai_billing_warning), "ai_billing_warning", levels.getValue(draft.warning),
                levels.values.toList(), { value -> edit(draft.copy(warning = levels.entries.first { it.value == value }.key)) })
            RowDivider(0.dp)
            val setPause = { checked: Boolean -> edit(draft.copy(pause = checked)) }
            Row(
                Modifier.fillMaxWidth().testTag("ai_billing_pause")
                    .toggleable(draft.pause, role = Role.Switch, onValueChange = setPause)
                    .padding(vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                ThemeText(stringResource(R.string.ai_billing_pause), d.type.body, d.colors.text, Modifier.weight(1f))
                ThemeSwitch(draft.pause, setPause, Modifier.clearAndSetSemantics {})
            }
            ThemeText(stringResource(R.string.ai_billing_policy), d.type.caption, d.colors.muted,
                Modifier.padding(bottom = 14.dp))
        }
    }
}

@Composable
private fun PriceField(label: Int, tag: String, value: String, hint: String = "0", change: (String) -> Unit) {
    val d = AnkioTheme.design
    RowDivider(0.dp)
    FormRow(stringResource(label), tag, longValue = true) {
        InlineField(value, change, hint, label, keyboard = KeyboardType.Decimal)
    }
    if (!value.validAmount()) {
        ThemeText(stringResource(R.string.ai_billing_invalid), d.type.caption, d.colors.danger,
            Modifier.testTag("$tag:error").padding(bottom = 8.dp))
    }
}

@Composable
internal fun AiUsageSection(profile: AiModelProfile, usage: AiUsageSnapshot, reset: () -> Unit) {
    if (profile.budget == null && usage.requests == 0L) return
    val d = AnkioTheme.design
    val budget = profile.budget ?: AiBudgetConfig()
    val priced = budget.inputPricePerMillion != null || budget.outputPricePerMillion != null ||
        budget.cachedInputPricePerMillion != null
    val limit = budget.activeLimit
    var expanded by rememberSaveable(profile.id) { mutableStateOf(false) }
    var confirming by remember(profile) { mutableStateOf(false) }
    RowDivider(d.dimens.cardPadding)
    Disclosure("ai_usage:${profile.id}", expanded, { expanded = it }) {
        val period = stringResource(budget.period.usageLabel)
        ThemeText(stringResource(R.string.ai_usage_requests, period, usage.requests), d.type.rowSub, d.colors.muted)
        if (priced || usage.cost > 0 || limit != null) {
            val cost = usage.cost.displayAmount()
            val amount = if (limit == null) cost else "$cost / ${limit.displayAmount()}"
            ThemeText(stringResource(R.string.ai_usage_cost, budget.currency, amount), d.type.rowTitle,
                if (limit != null && usage.cost >= limit) d.colors.danger else d.colors.accent)
        }
    }
    if (limit != null) {
        ThemeLinearProgressIndicator(
            Modifier.fillMaxWidth().padding(horizontal = d.dimens.cardPadding).padding(bottom = 12.dp)
                .testTag("ai_usage_progress:${profile.id}"),
            progress = (usage.cost / limit).coerceIn(0.0, 1.0).toFloat(),
        )
    }
    if (expanded) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = d.dimens.cardPadding).padding(bottom = 12.dp)
                .testTag("ai_usage_tokens:${profile.id}"),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            ThemeText(stringResource(R.string.ai_usage_input, usage.tokens.uncachedInput), d.type.rowSub, d.colors.text)
            ThemeText(stringResource(R.string.ai_usage_cached, usage.tokens.cachedInput), d.type.rowSub, d.colors.text)
            ThemeText(stringResource(R.string.ai_usage_output, usage.tokens.output), d.type.rowSub, d.colors.text)
            ThemeSecondaryButton(
                { confirming = true }, text = stringResource(R.string.ai_usage_reset),
                modifier = Modifier.fillMaxWidth().testTag("ai_usage_reset:${profile.id}"),
                enabled = usage.requests > 0,
            )
        }
    }
    if (confirming) {
        ConfirmSheet(
            stringResource(R.string.ai_usage_reset), stringResource(R.string.ai_usage_reset_detail, profile.name),
            { confirming = false; reset() }, { confirming = false },
            confirmText = stringResource(R.string.ai_usage_confirm), cancelText = stringResource(R.string.btn_cancel),
        )
    }
}
