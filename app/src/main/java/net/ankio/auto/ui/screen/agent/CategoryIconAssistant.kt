/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.agent

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.CheckBox
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.CheckBoxOutlineBlank
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.OpenInFull
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import net.ankio.auto.R
import net.ankio.auto.ui.screen.common.AssetIconResolver
import net.ankio.auto.ui.screen.common.BookIconResolver
import net.ankio.auto.ui.screen.common.CategoryIconResolver
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeIcon
import net.ankio.theme.compat.ThemeIconButton
import net.ankio.theme.compat.ThemeText
import net.ankio.theme.sheet.ThemeBottomSheet
import org.ezbook.server.agent.ChangeType
import org.ezbook.server.agent.PlannedChange

@Composable
internal fun CategoryIconAssistant(vm: AgentChatViewModel, close: () -> Unit, expand: () -> Unit) =
    IconAssistant(vm, AgentSkill.ASSIGN_CATEGORY_ICONS, close, expand)

@Composable
internal fun BookIconAssistant(vm: AgentChatViewModel, close: () -> Unit, expand: () -> Unit) =
    IconAssistant(vm, AgentSkill.ASSIGN_BOOK_ICONS, close, expand)

@Composable
internal fun AssetIconAssistant(vm: AgentChatViewModel, close: () -> Unit, expand: () -> Unit) =
    IconAssistant(vm, AgentSkill.ASSIGN_ASSET_ICONS, close, expand)

/** 浮层只负责展示。切换为全屏或关闭时，生成、确认和撤销仍由活动级 VM 持有。 */
@Composable
private fun IconAssistant(vm: AgentChatViewModel, skill: AgentSkill, close: () -> Unit, expand: () -> Unit) {
    val d = AnkioTheme.design
    ThemeBottomSheet(onDismissRequest = close) { dismiss ->
        Box(Modifier.fillMaxWidth().fillMaxHeight(.82f).testTag("agent:icons:sheet")
            .clip(RoundedCornerShape(d.dimens.cardRadius))) {
            AgentConversation(vm, vm.iconDraft, quickSkill = skill) {
                Row(
                    Modifier.fillMaxWidth().background(d.colors.tonal).padding(start = 14.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        ThemeText(stringResource(skill.title), d.type.cardTitle, d.colors.text)
                        if (vm.model.isNotBlank()) {
                            ThemeText(vm.model, d.type.caption, d.colors.accent, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    ThemeIconButton(expand, Modifier.size(48.dp).testTag("agent:icons:expand")) {
                        ThemeIcon(Icons.Outlined.OpenInFull, stringResource(R.string.category_ai_icons_expand),
                            Modifier.size(21.dp), d.colors.accent)
                    }
                    ThemeIconButton(dismiss, Modifier.size(48.dp).testTag("agent:icons:close")) {
                        ThemeIcon(Icons.Filled.Close, stringResource(R.string.close), Modifier.size(22.dp), d.colors.text)
                    }
                }
            }
        }
    }
}

/** 只解析内置资源，不拉取远端图片，也不把旧 URL、内联图片或原始字段显示为文字。 */
@Composable
internal fun IconChange(change: PlannedChange, chosen: Boolean, enabled: Boolean, select: (Boolean) -> Unit) {
    val d = AnkioTheme.design
    val category = change.categoryIcon
    val book = change.bookIcon
    val asset = change.assetIcon
    val before = asset?.before ?: book?.before ?: category?.before.orEmpty()
    val after = asset?.after ?: book?.after ?: category?.after.orEmpty()
    val id = change.id
    Box(Modifier.fillMaxWidth().testTag("agent:change:$id").clip(RoundedCornerShape(14.dp))
        .background(d.colors.tonalLow)) {
        Column(
            Modifier.fillMaxWidth().testTag("agent:select:$id")
                .toggleable(chosen, enabled, Role.Checkbox, onValueChange = select).padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                ThemeIcon(if (chosen) Icons.Filled.CheckBox else Icons.Outlined.CheckBoxOutlineBlank,
                    null, Modifier.size(24.dp), if (chosen && enabled) d.colors.accent else d.colors.muted)
                Column(Modifier.weight(1f)) {
                    if (category != null) ThemeText(category.book, d.type.caption, d.colors.muted)
                    ThemeText(asset?.asset ?: book?.book ?: category?.path.orEmpty(), d.type.rowTitle, d.colors.text)
                }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                IconSample(before, change.type, false, Modifier.weight(1f).testTag("agent:icon:before:$id"))
                ThemeIcon(Icons.AutoMirrored.Filled.ArrowForward, stringResource(R.string.agent_icon_replace),
                    Modifier.size(20.dp), d.colors.accent)
                IconSample(after, change.type, true, Modifier.weight(1f).testTag("agent:icon:after:$id"))
            }
        }
    }
}

@Composable
private fun IconSample(value: String, type: ChangeType, proposed: Boolean, modifier: Modifier) {
    val d = AnkioTheme.design
    val icon = when (type) {
        ChangeType.UPDATE_ASSET_ICON -> AssetIconResolver.builtin(value)?.let { it.drawable to it.label }
        ChangeType.UPDATE_BOOK_ICON -> BookIconResolver.builtin(value)?.let { it.drawable to it.label }
        ChangeType.UPDATE_CATEGORY_ICON -> CategoryIconResolver.builtin(value)?.let { it.drawable to it.label }
        else -> null
    }
    val label = icon?.second ?: if (value.isBlank()) R.string.agent_icon_unset else R.string.agent_icon_existing
    Column(
        modifier.background(if (proposed) d.colors.accentSoft else d.colors.card, RoundedCornerShape(12.dp))
            .padding(vertical = 5.dp, horizontal = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        if (icon == null) {
            ThemeIcon(Icons.Outlined.Image, null, Modifier.size(36.dp).padding(5.dp), d.colors.muted)
        } else {
            ThemeIcon(icon.first, null, Modifier.size(36.dp), Color.Unspecified)
        }
        ThemeText(stringResource(label), d.type.rowSub.copy(textAlign = TextAlign.Center),
            if (proposed) d.colors.accent else d.colors.muted)
    }
}
