/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.intro.ai

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.outlined.Link
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import net.ankio.auto.R
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeIcon
import net.ankio.theme.compat.ThemeSecondaryButton
import net.ankio.theme.compat.ThemeText
import net.ankio.theme.sheet.ThemeBottomSheet
import org.ezbook.server.ai.AiModelProfile

internal enum class AiSlot(val title: Int, val tag: String) {
    Recognition(R.string.ai_recognition_model, "ai:slot:recognition"),
    Assistant(R.string.ai_assistant_model, "ai:slot:assistant"),
}

/** 两个入口共用档案选择器，只传递公开元数据，空 ID 专指跟随。 */
@Composable
internal fun AiProfilePicker(
    slot: AiSlot,
    profiles: List<AiModelProfile>,
    recognitionId: String,
    assistantId: String,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
    onManage: (() -> Unit)? = null,
) {
    val d = AnkioTheme.design
    val assistant = slot == AiSlot.Assistant
    val selected = if (assistant) assistantId else recognitionId
    val recognition = profiles.find { it.id == recognitionId }
    ThemeBottomSheet(onDismissRequest = onDismiss) {
        ThemeText(stringResource(slot.title), d.type.subPageTitle, d.colors.text,
            Modifier.padding(start = 4.dp, bottom = 12.dp))
        LazyColumn(
            Modifier.weight(1f, fill = false).selectableGroup().testTag("ai:choices"),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (assistant) item {
                ProfileOption(
                    "ai:follow", stringResource(R.string.agent_shared),
                    recognition?.name ?: stringResource(R.string.ai_profile_unassigned),
                    selected.isEmpty(), linked = true,
                ) { onSelect("") }
            }
            items(profiles, key = { it.id }) { profile ->
                ProfileOption(
                    "ai:choice:${profile.id}", profile.name, "${profile.protocol.label} · ${profile.model}",
                    selected == profile.id,
                ) { onSelect(profile.id) }
            }
        }
        if (onManage != null) {
            ThemeSecondaryButton(onManage, stringResource(R.string.ai_profile_manage),
                Modifier.fillMaxWidth().padding(top = 12.dp).testTag("agent:manage-models"))
        }
    }
}

@Composable
private fun ProfileOption(
    tag: String, title: String, subtitle: String, selected: Boolean,
    linked: Boolean = false, choose: () -> Unit,
) {
    val d = AnkioTheme.design
    val c = d.colors
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(d.dimens.fieldRadius))
            .background(if (selected) c.accentSoft else c.tonalLow)
            .testTag(tag).selectable(selected, role = Role.RadioButton, onClick = choose)
            .heightIn(min = 60.dp).padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (linked) ThemeIcon(Icons.Outlined.Link, null, Modifier.size(20.dp), c.accent)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            ThemeText(title, d.type.rowTitle, if (selected) c.accent else c.text,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            ThemeText(subtitle, d.type.rowSub, c.muted, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        if (selected) ThemeIcon(Icons.Filled.CheckCircle, null, Modifier.size(21.dp), c.accent)
    }
}
