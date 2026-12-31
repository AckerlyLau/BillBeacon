package net.ankio.auto.ui.screen.agent

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Link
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
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.ankio.auto.R
import net.ankio.auto.ui.screen.billeditor.billTypeLabel
import net.ankio.auto.ui.screen.common.BackTopBar
import net.ankio.auto.ui.screen.common.BackTopBarTags
import net.ankio.auto.ui.screen.intro.ai.AiProfilePicker
import net.ankio.auto.ui.screen.intro.ai.AiSlot
import net.ankio.auto.ui.screen.intro.ai.label
import net.ankio.auto.utils.PrefManager
import net.ankio.auto.ui.screen.common.ConfirmSheet
import net.ankio.auto.ui.screen.common.DesignTags
import net.ankio.auto.adapter.AppAdapterManager
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeCheckbox
import net.ankio.theme.compat.ThemeCircularProgressIndicator
import net.ankio.theme.compat.ThemeIcon
import net.ankio.theme.compat.ThemeIconButton
import net.ankio.theme.compat.ThemePrimaryButton
import net.ankio.theme.compat.ThemeSecondaryButton
import net.ankio.theme.compat.ThemeText
import net.ankio.theme.compat.rememberBoundTextFieldState
import org.ezbook.server.agent.ChangeType
import org.ezbook.server.agent.PlannedChange
import org.ezbook.server.agent.RecognitionPreview
import org.ezbook.server.constant.BillType
import java.text.DateFormat
import java.util.Date
import java.util.Locale

private val corner = RoundedCornerShape(22.dp)
private val bubble = RoundedCornerShape(18.dp, 18.dp, 5.dp, 18.dp)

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
        AgentConversation(vm, editor, drawerOpen, ::openSkills) { compact ->
            ChatHeader(vm, back, editor) {
                focus.clearFocus()
                drawerOpen = true
            }
            ContextBar(vm, vm.ready, settings, compact)
        }
        AgentDrawer(vm, drawerOpen, settings, ::openSkills) {
            focus.clearFocus()
            drawerOpen = false
        }
    }
}

@Composable
internal fun AgentConversation(
    vm: AgentChatViewModel,
    editor: MutableState<String>,
    drawerOpen: Boolean = false,
    openSkills: (() -> Unit)? = null,
    quickSkill: AgentSkill? = null,
    header: @Composable (compact: () -> Unit) -> Unit,
) {
    val d = AnkioTheme.design
    val color = d.colors
    val text = AnkioTheme.textStyles
    val ready = vm.ready
    val scroll = rememberLazyListState()
    val last = vm.turns.lastOrNull()
    // 手动压缩后展示摘要。自动压缩即便与回答在同一帧完成，也继续跟随最新回复。
    var manualTurn by remember { mutableStateOf<Long?>(null) }
    val lastIndex = vm.turns.lastIndex + (if (vm.compactedCount > 0) 1 else 0) + (if (vm.analysis.isNotEmpty()) 1 else 0)
    var enteringPeriod by remember(vm.active.id) { mutableStateOf(vm.analysis.isNotEmpty()) }
    LaunchedEffect(vm.active.id, last, last?.text, last?.plan, last?.writePlan, vm.compactedCount) {
        when {
            enteringPeriod && !vm.running -> scroll.scrollToItem(if (vm.compactedCount > 0) 1 else 0)
            last != null && manualTurn == last.id -> scroll.scrollToItem(0)
            // 流式长答跟随末尾的状态行，生成确认卡时仍从卡片起始处开始阅读。
            last != null && vm.running && last.plan == null && last.writePlan == null -> scroll.scrollToItem(lastIndex + 1)
            last != null -> scroll.scrollToItem(lastIndex)
        }
        enteringPeriod = false
        manualTurn = null
    }
    if (vm.compacting || vm.saving) {
        // 保存和手动压缩不会新增一轮问答。
        LaunchedEffect(Unit) {
            val welcome = if (last == null && openSkills != null) 1 else 0
            scroll.scrollToItem(lastIndex + 1 + welcome)
        }
    }
    Column(Modifier.fillMaxSize().background(color.bg).imePadding()
        .semantics { if (drawerOpen) hideFromAccessibility() }) {
        header {
            manualTurn = last?.id
            vm.compactNow()
        }
        if (vm.loadingSession) {
            AgentProgress(R.string.loading, Modifier.padding(horizontal = d.dimens.pageMargin))
            return@Column
        }
        if (vm.sessionError) ThemeText(stringResource(R.string.agent_session_error), text.footnote1,
            color.danger, Modifier.padding(horizontal = 16.dp))
        vm.compactError?.let { issue ->
            ThemeText(issue.text(), text.footnote1, color.danger, Modifier.padding(horizontal = 16.dp))
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth().testTag("agent:list"), state = scroll,
            contentPadding = PaddingValues(horizontal = d.dimens.pageMargin, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp)) {
            if (vm.compactedCount > 0) item(key = "context-summary") {
                SummaryCard(vm.compactedCount, vm.conversationSummary)
            }
            if (vm.analysis.isNotEmpty()) item(key = "period") {
                Column(Modifier.fillMaxWidth().background(color.tonal, corner).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    AssistantHeading(vm.active.title)
                    AgentMarkdownText(vm.analysis, d.type.body, color.text, Modifier.testTag("agent:period"))
                }
            }
            if (vm.turns.isEmpty() && openSkills != null) item {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (vm.analysis.isEmpty()) AssistantHeading(stringResource(R.string.agent_welcome))
                    ThemeText(stringResource(R.string.agent_privacy), d.type.rowSub, color.muted)
                    if (vm.analysis.isEmpty()) {
                        val context = LocalContext.current
                        SkillShortcuts(ready, { editor.value = it.prompt(context) }, openSkills)
                    } else {
                        for (example in listOf(R.string.agent_period_details, R.string.agent_period_suggestions)) {
                            val prompt = stringResource(example)
                            ThemeText(prompt, d.type.rowTitle, color.accent, Modifier.fillMaxWidth().clip(corner)
                                .background(color.card).clickable(role = Role.Button) { editor.value = prompt }
                                .heightIn(min = 48.dp).padding(14.dp))
                        }
                    }
                }
            }
            items(vm.turns, key = { it.id }) { turn ->
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    // 分类页在模板前附带账本限制。展示时保留这一行，收起原样的工具指令。
                    val categoryPrompt = stringResource(R.string.skill_assign_category_icons_prompt)
                    val question = when {
                        turn.question.endsWith("\n$categoryPrompt") ->
                            turn.question.removeSuffix(categoryPrompt) + stringResource(R.string.skill_assign_category_icons_note)
                        quickSkill != null && turn.question == stringResource(quickSkill.promptTemplate) ->
                            stringResource(quickSkill.summary)
                        else -> turn.question
                    }
                    ThemeText(question, d.type.body, color.text, Modifier.align(Alignment.End)
                        .padding(start = 24.dp).background(color.accentSoft, bubble)
                        .padding(horizontal = 15.dp, vertical = 11.dp))
                    if (turn.thinking.isNotBlank()) {
                        var expanded by remember(turn) { mutableStateOf(false) }
                        ThemeText(stringResource(R.string.agent_reasoning) + if (expanded) "  ▴" else "  ▾",
                            d.type.sectionLabel, color.accent, Modifier.testTag("agent:thinking")
                                .clip(corner).clickable(role = Role.Button) { expanded = !expanded }
                                .heightIn(min = 48.dp).padding(horizontal = 8.dp, vertical = 14.dp))
                        if (expanded) ThemeText(turn.thinking, d.type.body, color.muted,
                            Modifier.fillMaxWidth().background(color.tonalLow, corner).padding(14.dp))
                    }
                    if (turn.text.isNotEmpty()) AgentMarkdownText(turn.text, assistant = true)
                    turn.error?.let { issue -> ThemeText(issue.text(), text.body2, color.danger) }
                    if (turn.plan != null) PlanCard(vm, turn)
                    if (turn.writePlan != null) WritePlanCard(vm, turn)
                }
            }
            if (vm.running || vm.saving) item(key = "progress") {
                val message = when {
                    vm.compacting -> R.string.agent_compacting
                    vm.saving -> R.string.agent_progress_saving
                    else -> replyStage(last)
                }
                AgentProgress(message)
            }
        }
        Composer(vm, editor, ready)
    }
}

private fun replyStage(turn: ChatTurn?): Int = when (turn?.tool) {
    "list_catalog" -> R.string.agent_catalog
    "list_builtin_icons" -> R.string.agent_builtin_icons
    "list_category_icons" -> R.string.agent_category_icons
    "list_builtin_book_icons" -> R.string.agent_builtin_book_icons
    "list_book_icons" -> R.string.agent_book_icons
    "list_builtin_asset_icons" -> R.string.agent_builtin_asset_icons
    "list_asset_icons" -> R.string.agent_asset_icons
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
    else -> if (turn?.text.isNullOrEmpty()) R.string.agent_progress_thinking else R.string.agent_progress_replying
}

@Composable
private fun AgentProgress(message: Int, modifier: Modifier = Modifier) {
    val d = AnkioTheme.design
    Row(
        modifier.testTag("agent:progress").semantics { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        ThemeCircularProgressIndicator(
            Modifier.size(16.dp).testTag("agent:progress:spinner"),
            color = d.colors.accent, strokeWidth = 2.dp,
        )
        ThemeText(stringResource(message), d.type.pageSubtitle, d.colors.muted)
    }
}

@Composable
private fun Composer(vm: AgentChatViewModel, editor: MutableState<String>, ready: Boolean) {
    val d = AnkioTheme.design
    val c = d.colors
    val state = key(vm.active.id, editor) {
        rememberBoundTextFieldState(editor.value) { editor.value = it.take(8000) }
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = d.dimens.pageMargin, vertical = 10.dp)
        .background(c.tonalLow, RoundedCornerShape(26.dp)).heightIn(min = 52.dp),
        verticalAlignment = Alignment.CenterVertically) {
        key(vm.active.id) { VoiceInput(ready) { editor.value = (editor.value + it).take(8000) } }
        BasicTextField(
            state = state,
            modifier = Modifier.weight(1f).testTag("agent:input").heightIn(min = 48.dp),
            textStyle = d.type.body.copy(color = c.text),
            cursorBrush = SolidColor(c.accent),
            lineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines = 4),
            decorator = { inner ->
                Box(Modifier.padding(vertical = 10.dp), contentAlignment = Alignment.CenterStart) {
                    if (state.text.isEmpty()) {
                        val hint = if (vm.turns.isEmpty()) R.string.agent_placeholder else R.string.tonal_agent_followup
                        ThemeText(stringResource(hint), d.type.body, c.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    inner()
                }
            },
        )
        val running = vm.running
        val enabled = running || (ready && editor.value.isNotBlank())
        ThemeIconButton({ if (running) vm.stop() else vm.send(editor) },
            Modifier.size(48.dp).testTag(if (running) "agent:stop" else "agent:send"), enabled) {
            Box(Modifier.size(34.dp).background(when {
                running -> c.dangerSoft
                enabled -> c.accent
                else -> c.accentSoft
            }, CircleShape), contentAlignment = Alignment.Center) {
                ThemeIcon(if (running) Icons.Filled.Stop else Icons.Filled.ArrowUpward,
                    stringResource(if (running) R.string.agent_stop else R.string.agent_send),
                    Modifier.size(21.dp), tint = when {
                        running -> c.danger
                        enabled -> c.onAccent
                        else -> c.muted
                    })
            }
        }
    }
}

@Composable
private fun AssistantHeading(title: String) {
    val d = AnkioTheme.design
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        AssistantMark()
        ThemeText(title, d.type.cardTitle, d.colors.text, Modifier.weight(1f))
    }
}

@Composable
internal fun AssistantMark() {
    val c = AnkioTheme.design.colors
    Box(Modifier.size(30.dp).background(c.warmSoft, CircleShape), contentAlignment = Alignment.Center) {
        ThemeIcon(Icons.Outlined.AutoAwesome, null, Modifier.size(18.dp), c.warm)
    }
}

@Composable
private fun ChatHeader(
    vm: AgentChatViewModel,
    back: (() -> Unit)?,
    editor: MutableState<String>,
    openDrawer: () -> Unit,
) {
    val sessionId = vm.active.id
    var confirmClear by remember(sessionId, editor) { mutableStateOf(false) }
    val hasContent = vm.turns.isNotEmpty() || editor.value.isNotEmpty() ||
        vm.analysis.isNotEmpty() || vm.conversationSummary.isNotEmpty()
    val canClear = vm.canClear && hasContent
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
    val d = AnkioTheme.design
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        if (back != null) ThemeIconButton(back, Modifier.testTag(BackTopBarTags.BACK)) {
            ThemeIcon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, stringResource(R.string.a11y_back),
                Modifier.size(30.dp), tint = d.colors.accent)
        }
        ThemeIconButton(openDrawer, Modifier.size(48.dp).testTag("agent:drawer")) {
            ThemeIcon(Icons.Filled.Menu, stringResource(R.string.agent_sessions), tint = d.colors.text)
        }
        BasicText(
            stringResource(R.string.agent_title),
            Modifier.weight(1f).testTag(if (back == null) DesignTags.PAGE_TITLE else BackTopBarTags.TITLE),
            style = d.type.subPageTitle.copy(color = d.colors.text),
            autoSize = TextAutoSize.StepBased(minFontSize = 15.sp, maxFontSize = d.type.subPageTitle.fontSize, stepSize = 1.sp),
            maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        ThemeIconButton(vm::newSession, Modifier.size(48.dp).testTag("agent:top-new"), enabled = vm.canManageSessions) {
            ThemeIcon(Icons.Filled.Add, stringResource(R.string.agent_session_new),
                tint = if (vm.canManageSessions) d.colors.text else d.colors.muted)
        }
        Spacer(Modifier.width(4.dp))
        ThemeIconButton({ confirmClear = true }, Modifier.size(48.dp).testTag("agent:clear")
            .semantics { if (!canClear) disabled() }, enabled = canClear) {
            ThemeIcon(R.drawable.menu_icon_clear, stringResource(R.string.agent_clear),
                tint = if (canClear) d.colors.text else d.colors.muted)
        }
    }
}

@Composable
private fun ContextBar(vm: AgentChatViewModel, ready: Boolean, settings: () -> Unit, compact: () -> Unit) {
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
    var choosing by remember(vm, ready) { mutableStateOf(false) }
    if (choosing) {
        AiProfilePicker(
            AiSlot.Assistant, PrefManager.aiProfiles, PrefManager.activeAiProfileId, PrefManager.agentAiProfileId,
            onSelect = { vm.selectModel(it); choosing = false },
            onDismiss = { choosing = false },
            onManage = { choosing = false; settings() },
        )
    }
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = d.dimens.pageMargin)) {
        val scaled = maxWidth / LocalDensity.current.fontScale
        val stack = scaled < 260.dp
        val chip: @Composable (Modifier) -> Unit = { modifier ->
            Box(modifier.testTag("agent:model").clip(corner)
                .semantics { contentDescription = "$profile · $full" }
                .clickable(enabled = ready, role = Role.Button) {
                    focus.clearFocus()
                    if (PrefManager.aiProfiles.isEmpty()) settings() else choosing = true
                }
                .heightIn(min = 48.dp), contentAlignment = Alignment.CenterStart) {
                Row(Modifier.background(c.tonal, corner).padding(horizontal = 11.dp, vertical = 7.dp),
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
                Box(Modifier.testTag("agent:compact").clip(corner)
                    .clickable(enabled = vm.canCompact, role = Role.Button, onClick = compact)
                    .heightIn(min = 48.dp).widthIn(min = 48.dp), contentAlignment = Alignment.Center) {
                    ThemeText(stringResource(R.string.agent_compact_now), d.type.rowSub,
                        if (vm.canCompact) c.accent else c.muted.copy(alpha = .65f),
                        Modifier.background(if (vm.canCompact) c.accentSoft else c.tonalLow, corner)
                            .padding(horizontal = 8.dp, vertical = 6.dp))
                }
            }
        }
    }
}

@Composable
private fun SummaryCard(count: Int, summary: String) {
    val color = AnkioTheme.design.colors
    val text = AnkioTheme.textStyles
    var expanded by rememberSaveable(count) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().clip(corner).background(color.tonal)) {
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

@Composable
private fun PlanCard(vm: AgentChatViewModel, turn: ChatTurn) {
    val plan = turn.plan ?: return
    val applied = turn.applied
    val ready = vm.ready
    val colors = AnkioTheme.design.colors
    val text = AnkioTheme.textStyles
    var confirm by remember(turn.id) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().background(colors.card, corner).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        val title = if (applied == null) plan.summary else turn.appliedSummary.ifBlank {
            plan.appliedSummary(turn.selected)
        }
        ThemeText(title, text.title4, colors.text)
        for (change in plan.changes) {
            val selected = change.id in turn.selected
            if (applied == null || selected) ChangeRow(change, selected, applied == null && ready && !turn.expired) {
                vm.selectRule(turn, change.id, it)
            }
        }
        when {
            turn.expired -> ThemeText(stringResource(R.string.agent_plan_expired), text.body2, colors.warning,
                Modifier.testTag("agent:expired"))
            applied == null -> ThemePrimaryButton({ vm.apply(turn) },
                stringResource(R.string.agent_apply, turn.selected.size),
                Modifier.fillMaxWidth().testTag("agent:apply"), enabled = ready && turn.selected.isNotEmpty())
            turn.undone -> ThemeText(stringResource(R.string.agent_undone), text.body1, colors.muted,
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
            ThemeText(status, text.footnote1, colors.muted)
        }
    }
}

@Composable
internal fun ChangeRow(change: PlannedChange, chosen: Boolean, enabled: Boolean, select: (Boolean) -> Unit) {
    val colors = AnkioTheme.design.colors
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
        ChangeType.UPDATE_CATEGORY_ICON, ChangeType.UPDATE_BOOK_ICON, ChangeType.UPDATE_ASSET_ICON ->
            return IconChange(change, chosen, enabled, select)
    }
    Column(Modifier.fillMaxWidth().testTag("agent:change:${change.id}")
        .background(colors.tonalLow, RoundedCornerShape(14.dp)).padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ThemeCheckbox(chosen, select, Modifier.testTag("agent:select:${change.id}"), enabled = enabled)
            ThemeText(stringResource(title), text.subtitle, tint.text)
        }
        change.before?.let { ThemeText("−  $it", text.body2, colors.muted) }
        change.after?.let { ThemeText("+  $it", text.body1, colors.text) }
        val impact = change.impact
        impact.recognition?.let { RecognitionResult(change.id, it) }
        when (change.type) {
            ChangeType.CREATE_LOCAL_RULE, ChangeType.UPDATE_LOCAL_RULE, ChangeType.DELETE_LOCAL_RULE,
            ChangeType.TOGGLE_RECOGNITION_RULE, ChangeType.UPDATE_CAPTURE_CONFIG -> return@Column
            else -> Unit
        }
        ThemeText(stringResource(R.string.agent_impact, impact.hits, impact.changed, impact.categoryChanges),
            text.footnote1, colors.accent)
        impact.samples.forEach { sample ->
            val date = DateFormat.getDateInstance(DateFormat.SHORT).format(Date(sample.time))
            ThemeText("$date  ${sample.label}  ${sample.before} → ${sample.after}", text.footnote2, colors.muted)
        }
    }
}

@Composable
private fun RecognitionResult(id: Int, result: RecognitionPreview) {
    val colors = AnkioTheme.design.colors
    val text = AnkioTheme.textStyles
    val target = when (result.targetMatched) {
        null -> R.string.agent_preview_no_target
        false -> R.string.agent_preview_missed
        true -> if (result.ignored) R.string.agent_preview_blocked else R.string.agent_preview_matched
    }
    Column(Modifier.fillMaxWidth().testTag("agent:recognition:$id").background(colors.tonal, corner)
        .padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        ThemeText(stringResource(R.string.agent_preview_title), text.subtitle, colors.text)
        ThemeText(stringResource(target), text.body2, if (result.targetMatched == false) colors.danger else colors.accent,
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
            ThemeText("$label  $display", text.body2, colors.text)
        }
        ThemeText(stringResource(R.string.agent_preview_counts, result.tested, result.hits, result.possibleFalsePositives),
            text.footnote1, if (result.possibleFalsePositives > 0) colors.danger else colors.muted,
            Modifier.testTag("agent:preview-counts:$id"))
        result.examples.forEach { ThemeText("• $it", text.footnote1, colors.muted) }
    }
}

@Composable
private fun History(vm: AgentChatViewModel) {
    BackHandler { vm.closeHistory() }
    val colors = AnkioTheme.design.colors
    val text = AnkioTheme.textStyles
    val rows = vm.audits.orEmpty()
    var confirm by remember { mutableStateOf<Long?>(null) }
    Column(Modifier.fillMaxSize().background(colors.bg)) {
        BackTopBar(stringResource(R.string.agent_history), vm::closeHistory)
        if (vm.saving) AgentProgress(R.string.loading, Modifier.padding(horizontal = 16.dp))
        LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            if (rows.isEmpty()) item { ThemeText(stringResource(R.string.agent_no_history), text.body1, colors.muted) }
            items(rows, key = { it.id }) { row ->
                Column(Modifier.fillMaxWidth().background(colors.card, corner).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    var expanded by remember(row.id) { mutableStateOf(false) }
                    ThemeText(row.summary + if (expanded) "  ▴" else "  ▾", text.title4, colors.text,
                        Modifier.fillMaxWidth().clickable { expanded = !expanded }.padding(vertical = 4.dp))
                    if (expanded) remember(row) { vm.details(row) }.forEach {
                        ThemeText(it, text.body2, colors.muted)
                    }
                    ThemeText(DateFormat.getDateTimeInstance().format(Date(row.appliedAt)), text.body2, colors.muted)
                    if (row.undone) ThemeText(stringResource(R.string.agent_undone), text.body2, colors.muted)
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
