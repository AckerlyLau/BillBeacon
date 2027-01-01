package net.ankio.auto.ui.screen.agent

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.ankio.auto.R
import net.ankio.auto.ui.screen.common.BackTopBarTags
import net.ankio.auto.ui.screen.common.ConfirmSheet
import net.ankio.auto.ui.screen.common.DesignTags
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeCircularProgressIndicator
import net.ankio.theme.compat.ThemeIcon
import net.ankio.theme.compat.ThemeIconButton
import net.ankio.theme.compat.ThemeText

internal val agentCorner = RoundedCornerShape(22.dp)
private val bubble = RoundedCornerShape(18.dp, 18.dp, 5.dp, 18.dp)

@Composable
internal fun AgentChatScreen(
    vm: AgentChatViewModel,
    back: (() -> Unit)?,
    editor: MutableState<String> = vm.draft,
    settings: () -> Unit,
) {
    if (vm.audits != null) {
        AgentHistory(vm)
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
            AgentContextBar(vm, vm.ready, settings, compact)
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
    LaunchedEffect(vm.active.id, last, last?.text, last?.ruleCard?.plan, last?.writeCard?.plan, vm.compactedCount) {
        when {
            enteringPeriod && !vm.running -> scroll.scrollToItem(if (vm.compactedCount > 0) 1 else 0)
            last != null && manualTurn == last.id -> scroll.scrollToItem(0)
            // 流式长答跟随末尾的状态行，生成确认卡时仍从卡片起始处开始阅读。
            last != null && vm.running && last.ruleCard == null && last.writeCard == null -> scroll.scrollToItem(lastIndex + 1)
            last != null -> scroll.scrollToItem(lastIndex)
        }
        enteringPeriod = false
        manualTurn = null
    }
    if (vm.running || vm.saving) {
        // 保存、手动压缩与原地重试不会新增一轮问答。
        LaunchedEffect(vm.compacting, vm.saving, last?.id) {
            if (!vm.running || vm.compacting || (last != null && last.ruleCard == null && last.writeCard == null)) {
                val welcome = if (last == null && openSkills != null) 1 else 0
                scroll.scrollToItem(lastIndex + 1 + welcome)
            }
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
                Column(Modifier.fillMaxWidth().background(color.tonal, agentCorner).padding(16.dp),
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
                            ThemeText(prompt, d.type.rowTitle, color.accent, Modifier.fillMaxWidth().clip(agentCorner)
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
                                .clip(agentCorner).clickable(role = Role.Button) { expanded = !expanded }
                                .heightIn(min = 48.dp).padding(horizontal = 8.dp, vertical = 14.dp))
                        if (expanded) ThemeText(turn.thinking, d.type.body, color.muted,
                            Modifier.fillMaxWidth().background(color.tonalLow, agentCorner).padding(14.dp))
                    }
                    if (turn.text.isNotEmpty()) AgentMarkdownText(turn.text, assistant = true)
                    turn.error?.let { issue -> ThemeText(issue.text(), text.body2, color.danger) }
                    if (vm.canRetry(turn)) {
                        Box(Modifier.testTag("agent:retry").clip(agentCorner)
                            .clickable(enabled = ready, role = Role.Button) { vm.retry(turn) }
                            .heightIn(min = 48.dp), contentAlignment = Alignment.CenterStart) {
                            Row(
                                Modifier.background(if (ready) color.accentSoft else color.tonalLow, agentCorner)
                                    .padding(horizontal = 12.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                val tint = if (ready) color.accent else color.muted.copy(alpha = .65f)
                                ThemeIcon(Icons.Filled.Refresh, null, Modifier.size(16.dp), tint)
                                ThemeText(stringResource(R.string.agent_retry), d.type.rowSub, tint)
                            }
                        }
                    }
                    turn.ruleCard?.let { RulePlanCard(vm, turn, it) }
                    turn.writeCard?.let { WritePlanCard(vm, turn, it) }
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
        AgentComposer(vm, editor, ready)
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
internal fun AgentProgress(message: Int, modifier: Modifier = Modifier) {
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
