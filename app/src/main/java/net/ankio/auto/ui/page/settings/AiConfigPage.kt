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

package net.ankio.auto.ui.page.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.HelpOutline
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.DocumentScanner
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.viewmodel.compose.viewModel
import net.ankio.auto.R
import net.ankio.auto.ai.AgentSettings
import net.ankio.auto.ui.api.ComposePage
import net.ankio.auto.ui.screen.common.ConfirmSheet
import net.ankio.auto.ui.screen.common.DesignCard
import net.ankio.auto.ui.screen.common.ListPage
import net.ankio.auto.ui.screen.common.RowDivider
import net.ankio.auto.ui.screen.common.SectionLabel
import net.ankio.auto.ui.screen.intro.ai.AgentParamsViewModel
import net.ankio.auto.ui.screen.intro.ai.AiProfilePicker
import net.ankio.auto.ui.screen.intro.ai.AiSettingsForm
import net.ankio.auto.ui.screen.intro.ai.AiSlot
import net.ankio.auto.ui.screen.intro.ai.AiUsageSection
import net.ankio.auto.ui.screen.intro.ai.AiViewModel
import net.ankio.auto.ui.screen.intro.ai.AssistantParameters
import net.ankio.auto.ui.screen.intro.ai.label
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeIcon
import net.ankio.theme.compat.ThemeIconButton
import net.ankio.theme.compat.ThemePrimaryButton
import net.ankio.theme.compat.ThemeSecondaryButton
import net.ankio.theme.compat.ThemeText
import net.ankio.theme.sheet.ThemeBottomSheet
import org.ezbook.server.ai.AiModelProfile

class AiConfigPage : ComposePage() {
    @Composable
    override fun Content() = AiProfilesScreen(viewModel(), ::navigateUp)
}

@Composable
internal fun AiProfilesScreen(vm: AiViewModel, back: () -> Unit) {
    val d = AnkioTheme.design
    val params = viewModel<AgentParamsViewModel>()
    val editing = vm.editing
    val assistant = vm.assistantProfile
    SideEffect { params.bind(assistant, editing) }
    val title = when {
        !editing -> R.string.setting_title_ai_config
        vm.draft.id.isBlank() -> R.string.ai_profile_new
        else -> R.string.ai_profile_edit
    }
    BackHandler(enabled = editing) { vm.cancelEdit() }
    DisposableEffect(vm) { onDispose { vm.cancelRequest() } }
    var help by remember { mutableStateOf(false) }
    if (help) ModelUsageHelp { help = false }
    ListPage(stringResource(title), if (editing) vm::cancelEdit else back, actions = {
        if (!editing) ThemeIconButton({ help = true }, Modifier.testTag("ai:usage-help")) {
            ThemeIcon(Icons.AutoMirrored.Outlined.HelpOutline, stringResource(R.string.ai_profile_usage), tint = d.colors.accent)
        }
    }) {
        val scroll = key(editing) { rememberScrollState() }
        Column(
            Modifier.fillMaxSize().imePadding().verticalScroll(scroll)
                .padding(horizontal = d.dimens.pageMargin, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (editing) {
                AiSettingsForm(vm, onTestTools = { vm.testTools { draft -> AgentSettings.client(draft).probe() } })
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    ThemeSecondaryButton(vm::cancelEdit, text = stringResource(R.string.btn_cancel),
                        modifier = Modifier.weight(1f).testTag("ai_profile_cancel"))
                    ThemePrimaryButton({ vm.save() }, text = stringResource(R.string.btn_save),
                        modifier = Modifier.weight(1f).testTag("ai_profile_save"),
                        enabled = !vm.isLoading && vm.draft.billing.valid)
                }
            } else {
                Profiles(vm)
                AssistantParameters(vm, params)
            }
        }
    }
}

@Composable
private fun ModelUsageHelp(close: () -> Unit) {
    val d = AnkioTheme.design
    ThemeBottomSheet(onDismissRequest = close) { dismiss ->
        ThemeText(stringResource(R.string.ai_profile_usage), d.type.subPageTitle, d.colors.text)
        Column(
            Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState())
                .padding(vertical = 16.dp).testTag("ai:usage-sheet"),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            for (assistant in listOf(false, true)) {
                val c = d.colors
                Column(
                    Modifier.fillMaxWidth().background(if (assistant) c.warmSoft else c.accentSoft,
                        RoundedCornerShape(d.dimens.fieldRadius)).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    val tint = if (assistant) c.warm else c.accent
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ThemeIcon(if (assistant) Icons.Outlined.AutoAwesome else Icons.Outlined.DocumentScanner,
                            null, Modifier.size(20.dp), tint)
                        ThemeText(stringResource(if (assistant) R.string.ai_assistant_model else R.string.ai_recognition_model),
                            d.type.cardTitle, tint)
                    }
                    ThemeText(stringResource(if (assistant) R.string.ai_profile_manual else R.string.ai_profile_automatic),
                        d.type.rowSub, c.text)
                }
            }
        }
        ThemePrimaryButton(dismiss, stringResource(R.string.cancel_msg), Modifier.fillMaxWidth().testTag("ai:usage-close"))
    }
}

@Composable
private fun Profiles(vm: AiViewModel) {
    val d = AnkioTheme.design
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { vm.refreshUsage() }
    var deleting by remember { mutableStateOf<AiModelProfile?>(null) }
    var choosing by remember { mutableStateOf<AiSlot?>(null) }
    if (vm.profiles.isNotEmpty()) {
        SectionLabel(stringResource(R.string.ai_profile_assignment))
        val recognition = vm.profiles.find { it.id == vm.activeId }
        DesignCard {
            SlotRow(AiSlot.Recognition, recognition?.name ?: stringResource(R.string.ai_profile_unassigned)) {
                choosing = AiSlot.Recognition
            }
            RowDivider(d.dimens.cardPadding)
            SlotRow(AiSlot.Assistant, vm.assistantProfile?.name.takeIf { vm.agentId.isNotEmpty() }
                ?: stringResource(R.string.agent_shared)) {
                choosing = AiSlot.Assistant
            }
        }
        choosing?.let { slot ->
            AiProfilePicker(slot, vm.profiles, vm.activeId, vm.agentId, onSelect = { id ->
                if (slot == AiSlot.Recognition) vm.activate(id) else vm.selectAssistant(id)
                choosing = null
            }, onDismiss = { choosing = null })
        }
    }
    SectionLabel(stringResource(R.string.ai_config_base))
    ThemeText(stringResource(if (vm.profiles.isEmpty()) R.string.ai_profile_empty else R.string.ai_config_shared_note),
        d.type.rowSub, d.colors.muted)
    val assistantId = vm.assistantProfile?.id
    vm.profiles.forEach { profile ->
        key(profile.id) {
            ProfileCard(profile, recognition = profile.id == vm.activeId, assistant = profile.id == assistantId,
                edit = { vm.edit(profile.id) }, delete = { deleting = profile }) {
                vm.usage[profile]?.let { AiUsageSection(profile, it) { vm.resetUsage(profile) } }
            }
        }
    }
    ThemePrimaryButton(vm::beginNew, modifier = Modifier.fillMaxWidth().testTag("ai_profile_new")) {
        val foreground = AnkioTheme.colorScheme.onPrimary
        ThemeIcon(Icons.Filled.Add, null, Modifier.size(18.dp), tint = foreground)
        ThemeText(stringResource(R.string.ai_profile_new), AnkioTheme.textStyles.button, foreground,
            Modifier.padding(start = 6.dp))
    }
    deleting?.let { profile ->
        ConfirmSheet(
            stringResource(R.string.ai_profile_delete),
            stringResource(R.string.ai_profile_delete_message, profile.name),
            { vm.delete(profile.id); deleting = null }, { deleting = null },
            confirmText = stringResource(R.string.delete), cancelText = stringResource(R.string.btn_cancel),
        )
    }
}

@Composable
private fun SlotRow(slot: AiSlot, value: String, choose: () -> Unit) {
    val d = AnkioTheme.design
    val c = d.colors
    val assistant = slot == AiSlot.Assistant
    Row(
        Modifier.fillMaxWidth().testTag(slot.tag).clickable(role = Role.Button, onClick = choose)
            .padding(horizontal = d.dimens.cardPadding, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ThemeIcon(
            if (assistant) Icons.Outlined.AutoAwesome else Icons.Outlined.DocumentScanner, null,
            Modifier.size(d.dimens.rowAvatar).background(if (assistant) c.warmSoft else c.accentSoft,
                RoundedCornerShape(d.dimens.rowAvatarRadius)).padding(9.dp),
            if (assistant) c.warm else c.accent,
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            ThemeText(stringResource(slot.title), d.type.rowSub, c.muted)
            ThemeText(value, d.type.cardTitle, c.text, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        ThemeIcon(Icons.Filled.ExpandMore, null, Modifier.size(20.dp), c.muted)
    }
}

@Composable
private fun ProfileCard(
    profile: AiModelProfile, recognition: Boolean, assistant: Boolean,
    edit: () -> Unit, delete: () -> Unit, usage: @Composable () -> Unit,
) {
    val d = AnkioTheme.design
    DesignCard {
        Column(
            Modifier.fillMaxWidth().testTag("ai_profile:${profile.id}")
                .clickable(role = Role.Button, onClickLabel = stringResource(R.string.ai_profile_edit), onClick = edit)
                .padding(horizontal = d.dimens.cardPadding, vertical = 10.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                ThemeText(profile.name, d.type.rowTitle, d.colors.text, Modifier.weight(1f),
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                ThemeIconButton(edit, Modifier.testTag("ai_profile_edit:${profile.id}")) {
                    ThemeIcon(Icons.Filled.Edit, stringResource(R.string.edit), Modifier.size(20.dp), tint = d.colors.muted)
                }
                ThemeIconButton(delete, Modifier.testTag("ai_profile_delete:${profile.id}")) {
                    ThemeIcon(Icons.Filled.Delete, stringResource(R.string.delete), Modifier.size(20.dp), tint = d.colors.danger)
                }
            }
            if (recognition || assistant) {
                FlowRow(
                    Modifier.fillMaxWidth().padding(bottom = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (recognition) RoleBadge(AiSlot.Recognition, profile.id)
                    if (assistant) RoleBadge(AiSlot.Assistant, profile.id)
                }
            }
            ThemeText("${profile.protocol.label} · ${profile.model}", d.type.body, d.colors.text,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            ThemeText(profile.baseUrl.substringBefore('?'), d.type.rowSub, d.colors.muted, Modifier.padding(top = 2.dp),
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        usage()
    }
}

@Composable
private fun RoleBadge(slot: AiSlot, id: String) {
    val d = AnkioTheme.design
    val c = d.colors
    val assistant = slot == AiSlot.Assistant
    val foreground = if (assistant) c.warm else c.accent
    Row(
        Modifier.testTag(if (assistant) "ai:badge:assistant:$id" else "ai:badge:recognition:$id")
            .background(if (assistant) c.warmSoft else c.accentSoft, RoundedCornerShape(8.dp))
            .padding(horizontal = 8.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ThemeIcon(if (assistant) Icons.Outlined.AutoAwesome else Icons.Outlined.DocumentScanner,
            null, Modifier.size(14.dp), foreground)
        ThemeText(stringResource(if (assistant) R.string.ai_profile_assistant else R.string.ai_profile_active),
            d.type.caption, foreground)
    }
}
