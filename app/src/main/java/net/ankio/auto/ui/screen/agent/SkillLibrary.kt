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
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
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
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import net.ankio.auto.R
import net.ankio.auto.ui.screen.common.BackTopBar
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeIcon
import net.ankio.theme.compat.ThemePrimaryButton
import net.ankio.theme.compat.ThemeSecondaryButton
import net.ankio.theme.compat.ThemeText

private val skillShape = RoundedCornerShape(16.dp)

@Composable
internal fun SkillShortcuts(enabled: Boolean, choose: (AgentSkill) -> Unit, showAll: () -> Unit) {
    val colors = AnkioTheme.colorScheme
    val text = AnkioTheme.textStyles
    for (group in SkillGroup.entries) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            ThemeText(stringResource(group.title), text.subtitle, colors.onSurface)
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (skill in AgentSkill.featured.filter { it.group == group }) {
                    Row(
                        Modifier.weight(1f).fillMaxHeight().testTag("agent:quick:${skill.id}")
                            .clip(skillShape).background(colors.primaryContainer)
                            .clickable(enabled = enabled, role = Role.Button) { choose(skill) }
                            .heightIn(min = 48.dp).padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        ThemeIcon(skill.icon, null, Modifier.size(20.dp), tint = colors.primary)
                        ThemeText(stringResource(requireNotNull(skill.quickTitle)), text.body2, colors.onPrimaryContainer)
                    }
                }
            }
        }
    }
    ThemeSecondaryButton(showAll, stringResource(R.string.agent_all_skills),
        Modifier.fillMaxWidth().testTag("agent:all-skills"), enabled)
}

@Composable
internal fun SkillLibrary(back: () -> Unit, choose: (AgentSkill) -> Unit) {
    BackHandler(onBack = back)
    val colors = AnkioTheme.colorScheme
    val text = AnkioTheme.textStyles
    var expanded by remember { mutableStateOf<AgentSkill?>(null) }
    Column(Modifier.fillMaxSize().background(colors.surface)) {
        BackTopBar(stringResource(R.string.agent_skills), back)
        LazyColumn(
            Modifier.fillMaxSize().testTag("agent:skill-list"),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            for (group in SkillGroup.entries) {
                item(key = group.name) {
                    ThemeText(stringResource(group.title), text.title4, colors.onSurface, Modifier.padding(top = 8.dp))
                }
                items(AgentSkill.entries.filter { it.group == group }, key = { it.id }) { skill ->
                    SkillCard(skill, expanded == skill,
                        toggle = { expanded = if (expanded == skill) null else skill },
                        use = { choose(skill) })
                }
            }
        }
    }
}

@Composable
private fun SkillCard(skill: AgentSkill, expanded: Boolean, toggle: () -> Unit, use: () -> Unit) {
    val colors = AnkioTheme.colorScheme
    val text = AnkioTheme.textStyles
    val state = stringResource(if (expanded) R.string.skill_expanded else R.string.skill_collapsed)
    Column(Modifier.fillMaxWidth().clip(skillShape).background(colors.surfaceContainer)) {
        Row(Modifier.fillMaxWidth().testTag("agent:skill:${skill.id}").semantics { stateDescription = state }
            .clickable(role = Role.Button, onClick = toggle).padding(14.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            ThemeIcon(skill.icon, null, Modifier.size(24.dp), tint = colors.primary)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                ThemeText(stringResource(skill.title), text.subtitle, colors.onSurface)
                ThemeText(stringResource(skill.summary), text.footnote1, colors.onSurfaceVariant)
            }
            ThemeIcon(if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore, null,
                tint = colors.onSurfaceVariant)
        }
        if (expanded) {
            Column(Modifier.padding(start = 14.dp, end = 14.dp, bottom = 14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                ThemeText(stringResource(skill.promptTemplate), text.body2, colors.onSurface)
                ThemeText(stringResource(R.string.skill_tools), text.footnote1, colors.onSurfaceVariant)
                FlowRow(Modifier.testTag("agent:skill-tools:${skill.id}"),
                    horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (tool in skill.tools) {
                        ThemeText(tool, text.footnote1, colors.onPrimaryContainer,
                            Modifier.background(colors.primaryContainer, RoundedCornerShape(8.dp))
                                .padding(horizontal = 8.dp, vertical = 4.dp))
                    }
                }
                ThemePrimaryButton(use, stringResource(R.string.agent_use_skill),
                    Modifier.fillMaxWidth().testTag("agent:use:${skill.id}"))
            }
        }
    }
}
