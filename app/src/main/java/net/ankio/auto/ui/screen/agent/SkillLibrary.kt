/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */

package net.ankio.auto.ui.screen.agent

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.foundation.lazy.itemsIndexed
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
import androidx.compose.ui.platform.LocalDensity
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

private val skillShape = RoundedCornerShape(18.dp)

@Composable
internal fun SkillShortcuts(enabled: Boolean, choose: (AgentSkill) -> Unit, showAll: () -> Unit) {
    val d = AnkioTheme.design
    for (group in SkillGroup.entries) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            ThemeText(stringResource(group.title), d.type.sectionLabel, d.colors.text)
            val featured = AgentSkill.featured.filter { it.group == group }
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                if (maxWidth < 260.dp * LocalDensity.current.fontScale) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        for (skill in featured) Shortcut(skill, enabled, Modifier.fillMaxWidth(), choose)
                    }
                } else {
                    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (skill in featured) Shortcut(skill, enabled, Modifier.weight(1f).fillMaxHeight(), choose)
                    }
                }
            }
        }
    }
    ThemeSecondaryButton(showAll, stringResource(R.string.agent_all_skills),
        Modifier.fillMaxWidth().testTag("agent:all-skills"), enabled)
}

@Composable
private fun Shortcut(skill: AgentSkill, enabled: Boolean, modifier: Modifier, choose: (AgentSkill) -> Unit) {
    val d = AnkioTheme.design
    Row(modifier.testTag("agent:quick:${skill.id}").clip(skillShape).background(d.colors.card)
        .clickable(enabled = enabled, role = Role.Button) { choose(skill) }
        .heightIn(min = 52.dp).padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        SkillIcon(skill, enabled)
        ThemeText(stringResource(requireNotNull(skill.quickTitle)), d.type.body,
            if (enabled) d.colors.text else d.colors.muted)
    }
}

@Composable
private fun SkillIcon(skill: AgentSkill, enabled: Boolean) {
    val c = AnkioTheme.design.colors
    Box(Modifier.size(32.dp).background(c.tonal, RoundedCornerShape(11.dp)), contentAlignment = Alignment.Center) {
        ThemeIcon(skill.icon, null, Modifier.size(19.dp), if (enabled) c.accent else c.muted)
    }
}

@Composable
internal fun SkillLibrary(back: () -> Unit, choose: (AgentSkill) -> Unit) {
    BackHandler(onBack = back)
    val colors = AnkioTheme.design.colors
    val d = AnkioTheme.design
    var expanded by remember { mutableStateOf<AgentSkill?>(null) }
    Column(Modifier.fillMaxSize().background(colors.bg)) {
        BackTopBar(stringResource(R.string.agent_skills), back)
        LazyColumn(
            Modifier.fillMaxSize().testTag("agent:skill-list"),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            for (group in SkillGroup.entries) {
                item(key = group.name) {
                    ThemeText(stringResource(group.title), d.type.sectionLabel, colors.accent,
                        Modifier.padding(start = 10.dp, top = 12.dp, bottom = 5.dp))
                }
                val skills = AgentSkill.entries.filter { it.group == group }
                itemsIndexed(skills, key = { _, skill -> skill.id }) { index, skill ->
                    val top = if (index == 0) d.dimens.cardRadius else d.dimens.joinRadius
                    val bottom = if (index == skills.lastIndex) d.dimens.cardRadius else d.dimens.joinRadius
                    SkillCard(skill, expanded == skill, RoundedCornerShape(top, top, bottom, bottom),
                        toggle = { expanded = if (expanded == skill) null else skill },
                        use = { choose(skill) })
                }
            }
        }
    }
}

@Composable
private fun SkillCard(skill: AgentSkill, expanded: Boolean, shape: RoundedCornerShape, toggle: () -> Unit, use: () -> Unit) {
    val colors = AnkioTheme.design.colors
    val text = AnkioTheme.textStyles
    val state = stringResource(if (expanded) R.string.skill_expanded else R.string.skill_collapsed)
    Column(Modifier.fillMaxWidth().clip(shape).background(if (expanded) colors.tonalLow else colors.card)) {
        Row(Modifier.fillMaxWidth().testTag("agent:skill:${skill.id}").semantics { stateDescription = state }
            .clickable(role = Role.Button, onClick = toggle).padding(14.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            SkillIcon(skill, true)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                ThemeText(stringResource(skill.title), AnkioTheme.design.type.rowTitle, colors.text)
                ThemeText(stringResource(skill.summary), text.footnote1, colors.muted)
            }
            ThemeIcon(if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore, null,
                tint = colors.muted)
        }
        if (expanded) {
            Column(Modifier.padding(start = 14.dp, end = 14.dp, bottom = 14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                ThemeText(stringResource(skill.promptTemplate), text.body2, colors.text)
                ThemeText(stringResource(R.string.skill_tools), text.footnote1, colors.muted)
                FlowRow(Modifier.testTag("agent:skill-tools:${skill.id}"),
                    horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (tool in skill.tools) {
                        ThemeText(tool, text.footnote1, colors.accent,
                            Modifier.background(colors.accentSoft, RoundedCornerShape(10.dp))
                                .padding(horizontal = 8.dp, vertical = 4.dp))
                    }
                }
                ThemePrimaryButton(use, stringResource(R.string.agent_use_skill),
                    Modifier.fillMaxWidth().testTag("agent:use:${skill.id}"))
            }
        }
    }
}
