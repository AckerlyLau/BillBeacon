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
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.DocumentScanner
import androidx.compose.material.icons.automirrored.outlined.HelpOutline
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import net.ankio.auto.R
import net.ankio.auto.ui.api.ComposePage
import net.ankio.auto.ui.screen.common.ConfirmSheet
import net.ankio.auto.ui.screen.common.DesignCard
import net.ankio.auto.ui.screen.common.ListPage
import net.ankio.auto.ui.screen.common.RowDivider
import net.ankio.auto.ui.screen.common.SectionLabel
import net.ankio.auto.ui.screen.intro.ai.AiProfilePicker
import net.ankio.auto.ui.screen.intro.ai.AiResultCard
import net.ankio.auto.ui.screen.intro.ai.AiSlot
import net.ankio.auto.ui.screen.intro.ai.AiSavedConfig
import net.ankio.auto.ui.screen.intro.ai.AiSettingsForm
import net.ankio.auto.ui.screen.intro.ai.AiUsageSection
import net.ankio.auto.ui.screen.intro.ai.AiNotice
import net.ankio.auto.ui.screen.intro.ai.AiViewModel
import net.ankio.auto.ui.screen.intro.ai.label
import net.ankio.auto.ui.screen.intro.ai.FormRow
import net.ankio.auto.ui.screen.intro.ai.InlineField
import net.ankio.auto.ui.screen.intro.ai.PopupValue
import net.ankio.auto.ui.screen.prefs.PrefsTags
import net.ankio.auto.ui.utils.ToastUtils
import net.ankio.auto.utils.PrefManager
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeIcon
import net.ankio.theme.compat.ThemeIconButton
import net.ankio.theme.compat.ThemePrimaryButton
import net.ankio.theme.compat.ThemeSecondaryButton
import net.ankio.theme.compat.ThemeSwitch
import net.ankio.theme.compat.ThemeText
import net.ankio.theme.sheet.ThemeBottomSheet
import org.ezbook.server.ai.AiModelProfile
import org.ezbook.server.agent.AgentCapabilities
import org.ezbook.server.agent.AgentLlmClient
import org.ezbook.server.agent.AgentOptions
import org.ezbook.server.agent.AgentProfileResolver
import org.ezbook.server.agent.LimitsSource
import org.ezbook.server.agent.ModelLimitsResult
import org.ezbook.server.agent.compactTriggerTokens

internal object AgentSettings {
    private val cache = AgentCapabilities(
        { PrefManager.agentToolsCapabilityCache }, { PrefManager.agentToolsCapabilityCache = it },
    )

    // 聊天读已生效的配置。设置页探测使用当前表单快照，不保存通用模型草稿。
    suspend fun client(draft: AiSavedConfig? = null): AgentLlmClient = with(PrefManager) {
        val (options, selected) = synchronized(PrefManager) {
            val profile = if (draft == null) effectiveAgentAiProfile() else draft.savedProfile()?.let { it to draft.apiKey }
            AgentOptions(
                custom = draft != null || profile?.first?.id == agentAiProfileId,
                provider = draft?.provider.orEmpty(), uri = draft?.apiUri.orEmpty(),
                key = draft?.apiKey.orEmpty(), model = draft?.model.orEmpty(),
                temperature = agentTemperature, thinking = agentThinkingEnabled, mode = agentToolMode,
                contextLength = agentContextLength, maxOutputTokens = agentMaxOutputTokens,
                compactThreshold = agentCompactThreshold,
                extraInstructions = aiAgentExtraPrompt,
            ) to profile
        }
        // 草稿即使与已保存档案同名同址，也不能覆盖当前助手的工具能力缓存。
        AgentLlmClient(AgentProfileResolver.resolve(options, selected), if (draft == null) cache else AgentCapabilities())
    }
}

class AiConfigPage : ComposePage() {
    @Composable
    override fun Content() = AiProfilesScreen(viewModel(), ::navigateUp)
}

@Composable
internal fun AiProfilesScreen(vm: AiViewModel, back: () -> Unit) {
    val d = AnkioTheme.design
    val editing = vm.editing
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
                AssistantParameters(vm)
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
private fun AssistantParameters(active: AiViewModel) {
    val d = AnkioTheme.design
    var temp by remember { mutableStateOf(PrefManager.agentTemperature) }
    var thinking by remember { mutableStateOf(PrefManager.agentThinkingEnabled) }
    var mode by remember { mutableStateOf(PrefManager.agentToolMode) }
    val modes = mapOf(
        "auto" to stringResource(R.string.agent_auto),
        "native" to stringResource(R.string.agent_native),
        "react" to "JSON ReAct",
    )
    fun validTemperature() = temp.toDoubleOrNull()?.let { it in 0.0..1.5 } == true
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
                InlineField(temp, {
                    temp = it.trim().replace(',', '.')
                    if (validTemperature()) PrefManager.agentTemperature = temp
                }, "0.0–1.5", label = R.string.agent_temperature, keyboard = KeyboardType.Decimal)
            }
            if (!validTemperature()) ThemeText(stringResource(R.string.ai_temperature_invalid), d.type.caption,
                d.colors.danger, Modifier.padding(bottom = 8.dp))
            RowDivider(0.dp)
        }
        SwitchRow("agentThinking", R.string.agent_thinking, R.string.agent_thinking_note, thinking) {
            PrefManager.agentThinkingEnabled = it
            thinking = it
        }
        Column(Modifier.padding(horizontal = d.dimens.cardPadding)) {
            RowDivider(0.dp)
            PopupValue(
                stringResource(R.string.agent_mode), PrefsTags.item("agentMode"),
                modes.getValue(mode), modes.values.toList(),
                onValueChange = { selected ->
                    mode = modes.entries.first { it.value == selected }.key
                    PrefManager.agentToolMode = mode
                },
            )
        }
    }

    var budget by remember { mutableStateOf(BudgetDraft()) }
    AdvancedOptions(active, budget, valid) {
        budget = it
        it.saveIfValid()
    }

    // 切换档案或修改参数时取消在途探测。
    key(active, target, temp, thinking, mode, budget) {
        CapabilityProbe(valid && validTemperature() && budget.trigger != null, active::refreshUsage)
    }
}

/** 编辑期间允许暂时留空或超出范围，只有整组合法时才替换已生效的值。 */
private data class BudgetDraft(
    val context: String = PrefManager.agentContextLength.toString(),
    val output: String = PrefManager.agentMaxOutputTokens.toString(),
    val threshold: String = PrefManager.agentCompactThreshold.toString(),
) {
    val length = context.toIntOrNull()?.takeIf { it in PrefManager.agentContextRange }
    private val outputValue = output.ifBlank { "0" }.toIntOrNull()
    val limit = outputValue?.takeIf { it >= 0 && (length == null || it < length) }
    val percent = threshold.toIntOrNull()?.takeIf { it in PrefManager.agentThresholdRange }
    val trigger = if (length != null && limit != null && percent != null)
        compactTriggerTokens(length, limit, percent) else null

    fun withLimits(length: Int, suggested: Int?): BudgetDraft {
        val current = output.takeIf { outputValue != null && outputValue in 0 until length }
        return copy(context = length.toString(), output = suggested?.toString() ?: current ?: "0")
    }

    fun saveIfValid() {
        if (length != null && limit != null && percent != null) PrefManager.saveAgentBudget(length, limit, percent)
    }
}

@Composable
private fun AdvancedOptions(active: AiViewModel, budget: BudgetDraft, valid: Boolean, edit: (BudgetDraft) -> Unit) {
    val d = AnkioTheme.design
    var expanded by remember { mutableStateOf(false) }
    val action = stringResource(if (expanded) R.string.agent_advanced_close else R.string.agent_advanced_open)
    DesignCard {
        Row(
            Modifier.fillMaxWidth().testTag(PrefsTags.item("agentAdvanced"))
                .clickable(role = Role.Button, onClickLabel = action) { expanded = !expanded }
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
                InlineField(budget.context, { edit(budget.copy(context = it.trim())) }, "128000",
                    R.string.agent_context_length, Modifier.weight(1f), KeyboardType.Number)
                // 切换模型、手动编辑预算或收起卡片时取消旧请求，输入框本身保留焦点。
                key(active, active.assistantProfile, budget) {
                    FetchLimits(active, valid) { length, suggested -> edit(budget.withLimits(length, suggested)) }
                }
            }
            if (budget.length == null) BudgetNote(R.string.agent_context_invalid, error = true)
            RowDivider(0.dp)
            FormRow(stringResource(R.string.agent_max_output), PrefsTags.item("agentMaxOutputTokens")) {
                InlineField(budget.output, { edit(budget.copy(output = it.trim())) }, "0",
                    R.string.agent_max_output, keyboard = KeyboardType.Number)
            }
            if (budget.limit == null) BudgetNote(R.string.agent_output_invalid, error = true)
            else BudgetNote(R.string.agent_output_note)
            RowDivider(0.dp)
            FormRow(stringResource(R.string.agent_compact_threshold), PrefsTags.item("agentCompactThreshold")) {
                InlineField(budget.threshold, { edit(budget.copy(threshold = it.trim())) }, "50–95",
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
private fun FetchLimits(active: AiViewModel, valid: Boolean, apply: (Int, Int?) -> Unit) {
    val target = active.assistantProfile
    val d = AnkioTheme.design
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var loading by remember { mutableStateOf(false) }
    ThemeIconButton(
        onClick = {
            if (!loading) scope.launch {
                loading = true
                val limits = try {
                    AgentSettings.client().fetchModelLimits()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    ModelLimitsResult(null, null, LimitsSource.NONE)
                } finally {
                    loading = false
                }
                ensureActive()
                // 切换档案或进入编辑时，取消旧作用域的下一次重组可能还未执行。
                if (active.editing || active.assistantProfile != target) return@launch
                val length = limits.contextLength
                if (limits.source == LimitsSource.NONE || length == null || length !in PrefManager.agentContextRange) {
                    ToastUtils.warn(R.string.agent_limits_none)
                    return@launch
                }
                apply(length, limits.maxOutputTokens)
                val source = if (limits.source == LimitsSource.API) R.string.agent_limits_api else R.string.agent_limits_spec
                ToastUtils.info(context.getString(source, length))
            }
        },
        enabled = valid && !loading,
        modifier = Modifier.size(44.dp).testTag(PrefsTags.item("agentFetchLimits"))
            .semantics(mergeDescendants = true) { if (loading) disabled() },
    ) {
        ThemeIcon(Icons.Filled.Refresh, stringResource(if (loading) R.string.loading else R.string.agent_limits_fetch),
            Modifier.size(20.dp), tint = if (loading) d.colors.muted else d.colors.accent)
    }
}

@Composable
private fun CapabilityProbe(enabled: Boolean, onComplete: () -> Unit) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var issue by remember { mutableStateOf<AiNotice?>(null) }
    var status by remember { mutableIntStateOf(R.string.agent_probe_note) }
    val busy = status == R.string.loading
    ThemePrimaryButton(
        onClick = {
            issue = null
            status = R.string.loading
            scope.launch {
                try {
                    val native = AgentSettings.client().probe()
                    ensureActive()
                    status = if (native) R.string.agent_native_ok else R.string.agent_react_ok
                    ToastUtils.info(status)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    status = R.string.agent_connection_error
                    val failure = AiNotice.from(e)
                    issue = failure
                    ToastUtils.warn(failure.text(context))
                } finally {
                    onComplete()
                }
            }
        },
        text = stringResource(R.string.agent_probe),
        enabled = enabled && !busy,
        modifier = Modifier.fillMaxWidth().testTag(PrefsTags.item("agentProbe")),
    )
    AiResultCard(
        title = stringResource(R.string.ai_test_result), message = issue?.text() ?: stringResource(status),
        success = when (status) {
            R.string.agent_native_ok -> true
            R.string.agent_connection_error -> false
            else -> null
        },
        modifier = Modifier.testTag(PrefsTags.item("agentResult")),
    )
}
