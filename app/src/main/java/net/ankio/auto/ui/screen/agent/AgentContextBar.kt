/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.agent

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Link
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.util.Locale
import net.ankio.auto.R
import net.ankio.auto.ui.screen.intro.ai.AiProfilePicker
import net.ankio.auto.ui.screen.intro.ai.AiSlot
import net.ankio.auto.ui.screen.intro.ai.label
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeIcon
import net.ankio.theme.compat.ThemeText

@Composable
internal fun AgentContextBar(vm: AgentChatViewModel, ready: Boolean, settings: () -> Unit, compact: () -> Unit) {
    val d = AnkioTheme.design
    val c = d.colors
    val percent = vm.usedTokens.toLong() * 100 / vm.contextLength.coerceAtLeast(1)
    val capacity = String.format(Locale.ROOT, "%.1f", vm.contextLength / 1000.0).removeSuffix(".0")
    val value = "$percent% · ${capacity}K"
    val description = stringResource(if (vm.usageMeasured) R.string.agent_context_usage_measured
        else R.string.agent_context_usage_estimated, value)
    val profile = stringResource(if (vm.custom) R.string.agent_custom else R.string.agent_shared)
    val model = vm.model.ifBlank { stringResource(R.string.agent_config) }
    val full = vm.modelProtocol?.let { "${it.label} · $model" } ?: model
    val focus = LocalFocusManager.current
    var choices by remember(vm, ready) { mutableStateOf<ChatModelChoices?>(null) }
    choices?.let { models ->
        AiProfilePicker(
            AiSlot.Assistant, models.profiles, models.recognitionId, models.assistantId,
            onSelect = { vm.selectModel(it); choices = null },
            onDismiss = { choices = null },
            onManage = { choices = null; settings() },
        )
    }
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = d.dimens.pageMargin)) {
        val scaled = maxWidth / LocalDensity.current.fontScale
        val stack = scaled < 260.dp
        val chip: @Composable (Modifier) -> Unit = { modifier ->
            Box(modifier.testTag("agent:model").clip(agentCorner)
                .semantics { contentDescription = "$profile · $full" }
                .clickable(enabled = ready, role = Role.Button) {
                    focus.clearFocus()
                    val models = vm.modelChoices()
                    if (models.profiles.isEmpty()) settings() else choices = models
                }
                .heightIn(min = 48.dp), contentAlignment = Alignment.CenterStart) {
                Row(Modifier.background(c.tonal, agentCorner).padding(horizontal = 11.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    ThemeIcon(if (vm.custom) Icons.Outlined.AutoAwesome else Icons.Outlined.Link,
                        null, Modifier.size(15.dp), c.accent)
                    ThemeText(if (stack || scaled >= 352.dp) full else model, d.type.rowSub, c.accent,
                        Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    ThemeIcon(Icons.Filled.ExpandMore, null, Modifier.size(15.dp), c.accent)
                }
            }
        }
        Column {
            if (stack) chip(Modifier.fillMaxWidth())
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End)) {
                if (!stack) chip(Modifier.weight(1f))
                Canvas(Modifier.size(14.dp)) {
                    val ring = Stroke(2.dp.toPx(), cap = StrokeCap.Round)
                    drawCircle(c.line, style = ring)
                    drawArc(if (percent >= 90) c.warm else c.accent, -90f,
                        3.6f * percent.coerceIn(0L, 100L), false, style = ring)
                }
                ThemeText(if (vm.usageMeasured) value else "≈$value", d.type.caption.copy(fontFeatureSettings = "tnum"),
                    c.muted, Modifier.testTag("agent:usage").semantics { contentDescription = description })
                Box(Modifier.testTag("agent:compact").clip(agentCorner)
                    .clickable(enabled = vm.canCompact, role = Role.Button, onClick = compact)
                    .heightIn(min = 48.dp).widthIn(min = 48.dp), contentAlignment = Alignment.Center) {
                    ThemeText(stringResource(R.string.agent_compact_now), d.type.rowSub,
                        if (vm.canCompact) c.accent else c.muted.copy(alpha = .65f),
                        Modifier.background(if (vm.canCompact) c.accentSoft else c.tonalLow, agentCorner)
                            .padding(horizontal = 8.dp, vertical = 6.dp))
                }
            }
        }
    }
}

@Composable
internal fun SummaryCard(count: Int, summary: String) {
    val color = AnkioTheme.design.colors
    val text = AnkioTheme.textStyles
    var expanded by rememberSaveable(count) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().clip(agentCorner).background(color.tonal)) {
        Row(Modifier.fillMaxWidth().testTag("agent:summary")
            .clickable(role = Role.Button) { expanded = !expanded }.heightIn(min = 48.dp).padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically) {
            ThemeText(stringResource(R.string.agent_compacted_turns, count), text.footnote1, color.accent, Modifier.weight(1f))
            ThemeIcon(if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore, null, tint = color.accent)
        }
        if (expanded) AgentMarkdownText(summary, text.body2, color.muted,
            Modifier.padding(start = 14.dp, end = 14.dp, bottom = 14.dp))
    }
}
