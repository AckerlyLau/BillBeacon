package net.ankio.auto.ui.screen.agent

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Menu
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import net.ankio.auto.R
import net.ankio.auto.ui.screen.billeditor.billTypeLabel
import net.ankio.auto.ui.screen.common.ActionTone
import net.ankio.auto.ui.screen.common.BackTopBar
import net.ankio.auto.ui.screen.common.BackTopBarTags
import net.ankio.auto.ui.screen.common.Chevron
import net.ankio.auto.ui.screen.common.CompactActionButton
import net.ankio.auto.ui.screen.common.ConfirmSheet
import net.ankio.auto.ui.screen.common.DesignTags
import net.ankio.auto.adapter.AppAdapterManager
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeCheckbox
import net.ankio.theme.compat.ThemeIcon
import net.ankio.theme.compat.ThemeIconButton
import net.ankio.theme.compat.ThemeLinearProgressIndicator
import net.ankio.theme.compat.ThemePrimaryButton
import net.ankio.theme.compat.ThemeSecondaryButton
import net.ankio.theme.compat.ThemeText
import net.ankio.theme.compat.ThemeTextField
import org.ezbook.server.agent.ChangeType
import org.ezbook.server.agent.PlannedChange
import org.ezbook.server.agent.RecognitionPreview
import org.ezbook.server.constant.BillType
import java.text.DateFormat
import java.util.Date
import java.util.Locale

private val corner = RoundedCornerShape(18.dp)

@Composable
internal fun AgentChatScreen(
    vm: AgentChatViewModel,
    back: (() -> Unit)?,
    editor: MutableState<String> = vm.draft,
    settings: () -> Unit,
) {
    if (vm.audits != null) {
        History(vm)
        return
    }
    // Tab 和外部子页面共用聊天 VM，但抽屉只属于打开它的页面。
    var drawerOpen by remember(vm) { mutableStateOf(false) }
    var skillsOpen by remember(vm.active.id) { mutableStateOf(false) }
    val context = LocalContext.current
    val focus = LocalFocusManager.current
    fun openSkills() {
        focus.clearFocus()
        skillsOpen = true
    }
    if (skillsOpen) {
        SkillLibrary(back = { skillsOpen = false }) { skill ->
            editor.value = skill.prompt(context)
            skillsOpen = false
        }
        return
    }
    Box(Modifier.fillMaxSize()) {
        Conversation(vm, back, editor, settings, drawerOpen, ::openSkills) {
            focus.clearFocus()
            drawerOpen = true
        }
        AgentDrawer(vm, drawerOpen, settings, ::openSkills) {
            focus.clearFocus()
            drawerOpen = false
        }
    }
}

@Composable
private fun Conversation(
    vm: AgentChatViewModel,
    back: (() -> Unit)?,
    editor: MutableState<String>,
    settings: () -> Unit,
    drawerOpen: Boolean,
    openSkills: () -> Unit,
    openDrawer: () -> Unit,
) {
    val color = AnkioTheme.colorScheme
    val text = AnkioTheme.textStyles
    val ready = !vm.running && !vm.saving && !vm.loadingSession
    val scroll = rememberLazyListState()
    val last = vm.turns.lastOrNull()
    // 手动压缩后展示摘要。自动压缩即便与回答在同一帧完成，也继续跟随最新回复。
    var manualTurn by remember { mutableStateOf<Long?>(null) }
    val lastIndex = vm.turns.lastIndex + (if (vm.compactedCount > 0) 1 else 0) + (if (vm.analysis.isNotEmpty()) 1 else 0)
    var enteringPeriod by remember(vm.active.id) { mutableStateOf(vm.analysis.isNotEmpty()) }
    LaunchedEffect(vm.active.id, last, last?.text, last?.plan, last?.writePlan, vm.compactedCount) {
        when {
            enteringPeriod -> scroll.scrollToItem(if (vm.compactedCount > 0) 1 else 0)
            last != null -> scroll.scrollToItem(if (manualTurn == last.id) 0 else lastIndex)
        }
        enteringPeriod = false
        manualTurn = null
    }
    val sessionId = vm.active.id
    var confirmClear by remember(sessionId, editor) { mutableStateOf(false) }
    val hasContent = vm.turns.isNotEmpty() || editor.value.isNotEmpty() ||
        vm.analysis.isNotEmpty() || vm.conversationSummary.isNotEmpty()
    if (confirmClear) {
        ConfirmSheet(
            title = stringResource(R.string.agent_clear_title),
            message = stringResource(R.string.agent_clear_body),
            onConfirm = {
                confirmClear = false
                if (vm.active.id == sessionId && hasContent) vm.clear(editor)
            },
            onDismiss = { confirmClear = false },
            confirmText = stringResource(R.string.agent_clear_confirm),
            cancelText = stringResource(R.string.btn_cancel),
        )
    }
    Column(Modifier.fillMaxSize().imePadding().background(color.surface)
        .semantics { if (drawerOpen) hideFromAccessibility() }) {
        ChatHeader(vm, back, openDrawer, vm.canClear && hasContent) { confirmClear = true }
        ContextBar(vm, ready, settings) {
            manualTurn = last?.id
            vm.compactNow()
        }
        if (vm.loadingSession) {
            ThemeLinearProgressIndicator(Modifier.fillMaxWidth())
            return@Column
        }
        if (vm.sessionError) ThemeText(stringResource(R.string.agent_session_error), text.footnote1,
            color.error, Modifier.padding(horizontal = 16.dp))
        vm.compactError?.let { issue ->
            ThemeText(issue.text(), text.footnote1, color.error, Modifier.padding(horizontal = 16.dp))
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth().testTag("agent:list"), state = scroll,
            contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
            if (vm.compactedCount > 0) item(key = "context-summary") {
                SummaryCard(vm.compactedCount, vm.conversationSummary)
            }
            if (vm.analysis.isNotEmpty()) item(key = "period") {
                Column(Modifier.fillMaxWidth().background(color.primaryContainer, corner).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    ThemeText(vm.active.title, text.title4, color.onPrimaryContainer)
                    AgentMarkdownText(vm.analysis, text.body2, color.onPrimaryContainer, Modifier.testTag("agent:period"))
                }
            }
            if (vm.turns.isEmpty()) item {
                Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                    if (vm.analysis.isEmpty()) ThemeText(stringResource(R.string.agent_welcome), text.title3, color.onSurface)
                    ThemeText(stringResource(R.string.agent_privacy), text.footnote1, color.onSurfaceVariant)
                    if (vm.analysis.isEmpty()) {
                        val context = LocalContext.current
                        SkillShortcuts(ready, { editor.value = it.prompt(context) }, openSkills)
                    } else {
                        for (example in listOf(R.string.agent_period_details, R.string.agent_period_suggestions)) {
                            val prompt = stringResource(example)
                            ThemeText(prompt, text.body1, color.primary, Modifier.clip(corner).background(color.surfaceContainer)
                                .clickable { editor.value = prompt }.padding(14.dp))
                        }
                    }
                }
            }
            items(vm.turns, key = { it.id }) { turn ->
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    ThemeText(turn.question, text.body1, color.onPrimaryContainer, Modifier.align(Alignment.End)
                        .padding(start = 24.dp).background(color.primaryContainer, corner).padding(14.dp))
                    if (turn.thinking.isNotBlank()) {
                        var expanded by remember(turn) { mutableStateOf(false) }
                        ThemeText(stringResource(R.string.agent_reasoning) + if (expanded) "  ▴" else "  ▾",
                            text.footnote1, color.primary, Modifier.testTag("agent:thinking")
                                .clickable { expanded = !expanded }.padding(vertical = 6.dp))
                        if (expanded) ThemeText(turn.thinking, text.body2, color.onSurfaceVariant)
                    }
                    if (turn.text.isNotEmpty()) AgentMarkdownText(turn.text, text.body1, color.onSurface)
                    turn.error?.let { issue -> ThemeText(issue.text(), text.body2, color.error) }
                    if (turn.plan != null) PlanCard(vm, turn)
                    if (turn.writePlan != null) WritePlanCard(vm, turn)
                }
            }
        }
        if (vm.running || vm.saving) {
            val progress = if (vm.compacting) R.string.agent_compacting else when (last?.tool) {
                "list_catalog" -> R.string.agent_catalog
                "search_category_rules" -> R.string.agent_rules
                "search_asset_maps", "search_category_maps" -> R.string.agent_maps
                "search_recent_bills" -> R.string.agent_samples
                "search_raw_data" -> R.string.agent_search_raw
                "search_recognition_rules" -> R.string.agent_search_recognition
                "get_capture_config" -> R.string.agent_capture_config
                "search_buffer_pending" -> R.string.agent_search_buffer
                "query_yimu_stats" -> R.string.agent_stats
                "query_yimu_bills" -> R.string.agent_bills
                "reconcile_ledger" -> R.string.agent_reconcile
                "propose_rule_changes" -> R.string.agent_dry_run
                "propose_ledger_writes" -> R.string.agent_write_preview
                else -> R.string.loading
            }
            ThemeText(stringResource(progress), text.footnote1, color.primary, Modifier.padding(horizontal = 16.dp))
            ThemeLinearProgressIndicator(Modifier.fillMaxWidth())
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            key(vm.active.id) { VoiceInput(ready) { editor.value = (editor.value + it).take(8000) } }
            ThemeTextField(editor.value, { editor.value = it.take(8000) }, Modifier.weight(1f).testTag("agent:input"),
                placeholder = stringResource(R.string.agent_placeholder), singleLine = false, maxLines = 4)
            if (vm.running) ThemeSecondaryButton(vm::stop, stringResource(R.string.agent_stop), Modifier.testTag("agent:stop"))
            else ThemePrimaryButton({ vm.send(editor) }, stringResource(R.string.agent_send), Modifier.testTag("agent:send"),
                enabled = ready && editor.value.isNotBlank())
        }
    }
}

@Composable
private fun ChatHeader(
    vm: AgentChatViewModel,
    back: (() -> Unit)?,
    openDrawer: () -> Unit,
    canClear: Boolean,
    clear: () -> Unit,
) {
    val d = AnkioTheme.design
    Row(Modifier.fillMaxWidth().heightIn(min = if (back == null) 64.dp else 56.dp).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        if (back != null) ThemeIconButton(back, Modifier.testTag(BackTopBarTags.BACK)) {
            ThemeIcon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, stringResource(R.string.a11y_back),
                Modifier.size(30.dp), tint = d.colors.accent)
        }
        ThemeIconButton(openDrawer, Modifier.testTag("agent:drawer")) {
            ThemeIcon(Icons.Filled.Menu, stringResource(R.string.agent_sessions), tint = d.colors.accent)
        }
        ThemeText(stringResource(R.string.agent_title), if (back == null) d.type.pageTitle else d.type.subPageTitle,
            d.colors.text, Modifier.weight(1f).testTag(if (back == null) DesignTags.PAGE_TITLE else BackTopBarTags.TITLE),
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        ThemeIconButton(vm::newSession, Modifier.size(48.dp).testTag("agent:top-new"), enabled = vm.canManageSessions) {
            ThemeIcon(Icons.Filled.Add, stringResource(R.string.agent_session_new),
                tint = if (vm.canManageSessions) d.colors.accent else d.colors.muted)
        }
        Spacer(Modifier.width(4.dp))
        ThemeIconButton(clear, Modifier.size(48.dp).testTag("agent:clear")
            .semantics { if (!canClear) disabled() }, enabled = canClear) {
            ThemeIcon(R.drawable.menu_icon_clear, stringResource(R.string.agent_clear),
                tint = if (canClear) d.colors.text else d.colors.muted)
        }
    }
}

@Composable
private fun ContextBar(vm: AgentChatViewModel, ready: Boolean, settings: () -> Unit, compact: () -> Unit) {
    val color = AnkioTheme.colorScheme
    val text = AnkioTheme.textStyles
    val modelChip: @Composable (Modifier) -> Unit = { modifier ->
        Row(modifier.clip(RoundedCornerShape(14.dp)).background(color.primaryContainer)
            .clickable(enabled = ready, role = Role.Button, onClick = settings)
            .testTag("agent:model").padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                ThemeText(vm.model.ifBlank { stringResource(R.string.agent_config) },
                    text.footnote1, color.onPrimaryContainer, maxLines = 1, overflow = TextOverflow.Ellipsis)
                ThemeText(stringResource(if (vm.custom) R.string.agent_custom else R.string.agent_shared),
                    text.footnote2, color.onPrimaryContainer, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            Chevron()
        }
    }
    val usage: @Composable () -> Unit = {
        val percent = vm.usedTokens.toLong() * 100 / vm.contextLength.coerceAtLeast(1)
        val capacity = String.format(Locale.ROOT, "%.1f", vm.contextLength / 1000.0).removeSuffix(".0")
        val value = "$percent% · ${capacity}K"
        val description = stringResource(if (vm.usageMeasured) R.string.agent_context_usage_measured
            else R.string.agent_context_usage_estimated, value)
        ThemeText(if (vm.usageMeasured) value else "≈$value", text.footnote1, color.onSurfaceVariant,
            Modifier.testTag("agent:usage").semantics { contentDescription = description }
                .background(color.surfaceContainer, corner).padding(horizontal = 10.dp, vertical = 7.dp))
        CompactActionButton(R.string.agent_compact_now, ActionTone.SECONDARY, "agent:compact", vm.canCompact, compact)
    }
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        // 窄屏或大字体下把占用和压缩移到第二行，保留模型名与可点击区域。
        val stacked = maxWidth < 304.dp * LocalDensity.current.fontScale
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (stacked) modelChip(Modifier.fillMaxWidth())
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                if (!stacked) modelChip(Modifier.weight(1f))
                usage()
            }
        }
    }
}

@Composable
private fun SummaryCard(count: Int, summary: String) {
    val color = AnkioTheme.colorScheme
    val text = AnkioTheme.textStyles
    var expanded by rememberSaveable(count) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().clip(corner).background(color.surfaceContainer)) {
        Row(Modifier.fillMaxWidth().testTag("agent:summary")
            .clickable(role = Role.Button) { expanded = !expanded }.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically) {
            ThemeText(stringResource(R.string.agent_compacted_turns, count), text.footnote1, color.primary, Modifier.weight(1f))
            ThemeIcon(if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore, null, tint = color.primary)
        }
        if (expanded) AgentMarkdownText(summary, text.body2, color.onSurfaceVariant,
            Modifier.padding(start = 14.dp, end = 14.dp, bottom = 14.dp))
    }
}

@Composable
private fun PlanCard(vm: AgentChatViewModel, turn: ChatTurn) {
    val plan = turn.plan ?: return
    val applied = turn.applied
    val ready = !vm.running && !vm.saving && !vm.loadingSession
    val colors = AnkioTheme.colorScheme
    val text = AnkioTheme.textStyles
    var confirm by remember(turn.id) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().background(colors.surfaceContainer, corner).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        ThemeText(plan.summary, text.title4, colors.onSurface)
        for (change in plan.changes) {
            val selected = change.id in turn.selected
            if (applied == null || selected) ChangeRow(change, selected, applied == null && ready) {
                turn.selected = if (it) turn.selected + change.id else turn.selected - change.id
            }
        }
        when {
            applied == null -> ThemePrimaryButton({ vm.apply(turn) },
                stringResource(R.string.agent_apply, turn.selected.size),
                Modifier.fillMaxWidth().testTag("agent:apply"), enabled = ready && turn.selected.isNotEmpty())
            turn.undone -> ThemeText(stringResource(R.string.agent_undone), text.body1, colors.onSurfaceVariant,
                Modifier.testTag("agent:undone"))
            else -> {
                ThemeSecondaryButton({ vm.rollback(applied.auditId) }, stringResource(R.string.agent_applied),
                    Modifier.fillMaxWidth().testTag("agent:undo"), enabled = ready)
                if (AppAdapterManager.agentLedger().supportsHistoryCorrection && applied.corrections.isNotEmpty()) {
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
        turn.corrected?.let {
            val remaining = turn.applied?.corrections?.size ?: 0
            val status = stringResource(R.string.agent_history_counts, it, turn.skipped, turn.failed, remaining - turn.failed)
            ThemeText(status, text.footnote1, colors.onSurfaceVariant)
        }
    }
}

@Composable
internal fun ChangeRow(change: PlannedChange, chosen: Boolean, enabled: Boolean, select: (Boolean) -> Unit) {
    val colors = AnkioTheme.colorScheme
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
    }
    Column(Modifier.fillMaxWidth().testTag("agent:change:${change.id}")
        .background(colors.surface, RoundedCornerShape(12.dp)).padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ThemeCheckbox(chosen, select, Modifier.testTag("agent:select:${change.id}"), enabled = enabled)
            ThemeText(stringResource(title), text.subtitle, tint.text)
        }
        change.before?.let { ThemeText("−  $it", text.body2, colors.onSurfaceVariant) }
        change.after?.let { ThemeText("+  $it", text.body1, colors.onSurface) }
        val impact = change.impact
        impact.recognition?.let { RecognitionResult(change.id, it) }
        when (change.type) {
            ChangeType.CREATE_LOCAL_RULE, ChangeType.UPDATE_LOCAL_RULE, ChangeType.DELETE_LOCAL_RULE,
            ChangeType.TOGGLE_RECOGNITION_RULE, ChangeType.UPDATE_CAPTURE_CONFIG -> return@Column
            else -> Unit
        }
        ThemeText(stringResource(R.string.agent_impact, impact.hits, impact.changed, impact.categoryChanges),
            text.footnote1, colors.primary)
        impact.samples.forEach { sample ->
            val date = DateFormat.getDateInstance(DateFormat.SHORT).format(Date(sample.time))
            ThemeText("$date  ${sample.label}  ${sample.before} → ${sample.after}", text.footnote2, colors.onSurfaceVariant)
        }
    }
}

@Composable
private fun RecognitionResult(id: Int, result: RecognitionPreview) {
    val colors = AnkioTheme.colorScheme
    val text = AnkioTheme.textStyles
    val target = when (result.targetMatched) {
        null -> R.string.agent_preview_no_target
        false -> R.string.agent_preview_missed
        true -> if (result.ignored) R.string.agent_preview_blocked else R.string.agent_preview_matched
    }
    Column(Modifier.fillMaxWidth().testTag("agent:recognition:$id").background(colors.surfaceContainer, corner)
        .padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        ThemeText(stringResource(R.string.agent_preview_title), text.subtitle, colors.onSurface)
        ThemeText(stringResource(target), text.body2, if (result.targetMatched == false) colors.error else colors.primary,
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
            ThemeText("$label  $display", text.body2, colors.onSurface)
        }
        ThemeText(stringResource(R.string.agent_preview_counts, result.tested, result.hits, result.possibleFalsePositives),
            text.footnote1, if (result.possibleFalsePositives > 0) colors.error else colors.onSurfaceVariant,
            Modifier.testTag("agent:preview-counts:$id"))
        result.examples.forEach { ThemeText("• $it", text.footnote1, colors.onSurfaceVariant) }
    }
}

@Composable
private fun History(vm: AgentChatViewModel) {
    BackHandler { vm.closeHistory() }
    val colors = AnkioTheme.colorScheme
    val text = AnkioTheme.textStyles
    val rows = vm.audits.orEmpty()
    var confirm by remember { mutableStateOf<Long?>(null) }
    Column(Modifier.fillMaxSize().background(colors.surface)) {
        BackTopBar(stringResource(R.string.agent_history), vm::closeHistory)
        LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            if (rows.isEmpty()) item { ThemeText(stringResource(R.string.agent_no_history), text.body1, colors.onSurfaceVariant) }
            items(rows, key = { it.id }) { row ->
                Column(Modifier.fillMaxWidth().background(colors.surfaceContainer, corner).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    var expanded by remember(row.id) { mutableStateOf(false) }
                    ThemeText(row.summary + if (expanded) "  ▴" else "  ▾", text.title4, colors.onSurface,
                        Modifier.fillMaxWidth().clickable { expanded = !expanded }.padding(vertical = 4.dp))
                    if (expanded) remember(row) { vm.details(row) }.forEach {
                        ThemeText(it, text.body2, colors.onSurfaceVariant)
                    }
                    ThemeText(DateFormat.getDateTimeInstance().format(Date(row.appliedAt)), text.body2, colors.onSurfaceVariant)
                    if (row.undone) ThemeText(stringResource(R.string.agent_undone), text.body2, colors.onSurfaceVariant)
                    else ThemeSecondaryButton({ confirm = row.id }, stringResource(R.string.agent_rollback),
                        Modifier.testTag("agent:rollback:${row.id}"), enabled = !vm.saving)
                }
            }
            if (vm.hasMore) item {
                ThemeSecondaryButton({ vm.history(true) }, stringResource(R.string.agent_more), enabled = !vm.saving)
            }
        }
    }
    confirm?.let { id ->
        ConfirmSheet(stringResource(R.string.agent_rollback), stringResource(R.string.agent_undo_note),
            { confirm = null; vm.rollback(id) }, { confirm = null })
    }
}
