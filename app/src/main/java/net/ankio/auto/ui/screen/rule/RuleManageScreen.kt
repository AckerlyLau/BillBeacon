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

package net.ankio.auto.ui.screen.rule

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Rule
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import net.ankio.auto.R
import net.ankio.auto.ui.screen.common.ActionTone
import net.ankio.auto.ui.screen.common.CompactActionButton
import net.ankio.auto.ui.screen.common.ConfirmSheet
import net.ankio.auto.ui.screen.common.DesignCard
import net.ankio.auto.ui.screen.common.DesignChip
import net.ankio.auto.ui.screen.common.EmptyHint
import net.ankio.auto.ui.screen.common.EmptyState
import net.ankio.auto.ui.screen.common.ListPage
import net.ankio.auto.ui.screen.common.LocalEmbeddedList
import net.ankio.auto.ui.screen.common.PagedLazyColumn
import net.ankio.auto.ui.screen.common.RowDivider
import net.ankio.auto.ui.screen.common.SearchField
import net.ankio.auto.ui.screen.common.Segmented
import net.ankio.auto.ui.screen.common.StatusTag
import net.ankio.auto.ui.screen.common.TagChip
import net.ankio.theme.AnkioTheme
import net.ankio.theme.compat.ThemeCheckbox
import net.ankio.theme.compat.ThemeFloatingActionButton
import net.ankio.theme.compat.ThemeIcon
import net.ankio.theme.compat.ThemeIconButton
import net.ankio.theme.compat.ThemePrimaryButton
import net.ankio.theme.compat.ThemeSwitch
import net.ankio.theme.compat.ThemeText
import org.ezbook.server.db.model.CategoryRuleModel
import org.ezbook.server.db.model.RuleModel
import org.ezbook.server.rule.LocalRuleCompiler

object RuleTags {
    const val SIDEBAR = "rule:sidebar"
    const val APP_LIST = "rule:apps"
    const val UNINSTALLED = "rule:uninstalled"
    const val LOCAL_APPS = "rule:local:apps"
    const val RULES = "rule:rules"
    fun app(pkg: String) = "rule:app:$pkg"
    fun icon(pkg: String) = "rule:icon:$pkg"
    fun details(id: Int) = "rule:details:$id"
    fun count(pkg: String) = "rule:count:$pkg"
    const val SEARCH = "rule:search"
    const val ASSISTANT = "rule:assistant"
    const val WRITE = "rule:local:write"
    fun ignore(id: Int) = "rule:ignore:$id"
    fun uncertain(id: Int) = "rule:uncertain:$id"
    const val CONSOLIDATE = "rule:cat:consolidate"
    const val ADD = "rule:add"
    const val BATCH = "rule:batch"
    const val SELECT_ALL = "rule:selectAll"
    const val BATCH_DELETE = "rule:batchDelete"
    fun enable(id: Int) = "rule:enable:$id"
    fun auto(id: Int) = "rule:auto:$id"
    fun edit(id: Int) = "rule:edit:$id"
    fun delete(id: Int) = "rule:delete:$id"
    fun catRow(id: Long) = "rule:cat:$id"
    fun catEnable(id: Long) = "rule:cat:enable:$id"
    fun catEdit(id: Long) = "rule:cat:edit:$id"
    fun catDelete(id: Long) = "rule:cat:delete:$id"
    fun catUp(id: Long) = "rule:cat:up:$id"
    fun catDown(id: Long) = "rule:cat:down:$id"
    fun chip(key: String) = "rule:chip:$key"
}

@Composable
fun RuleManageScreen(
    data: DataRulesViewModel,
    category: CategoryRulesViewModel,
    onBack: (() -> Unit)?,
    onEditRule: (RuleModel) -> Unit,
    onEditCategoryRule: (CategoryRuleModel?) -> Unit,
    /** 映射页固定传 1，单独展示原有分类规则。 */
    fixedTab: Int? = null,
    onAgent: ((Int) -> Unit)? = null,
    onConsolidate: (() -> Unit)? = null,
    onWriteRule: (() -> Unit)? = null,
) {
    val c = AnkioTheme.colorScheme
    val categoryOnly = fixedTab == 1
    val title = if (categoryOnly) R.string.tab_category_rules else R.string.title_rule
    ListPage(stringResource(title), onBack, actions = {
        if (!LocalEmbeddedList.current && onAgent != null) {
            CompactActionButton(R.string.agent_tune, ActionTone.SECONDARY, RuleTags.ASSISTANT) {
                onAgent(if (categoryOnly) 1 else 0)
            }
        }
        if (!categoryOnly) ThemeIconButton(
            onClick = { if (data.searching) data.closeSearch() else data.openSearch() },
            modifier = Modifier.testTag(RuleTags.SEARCH),
        ) {
            if (data.searching) ThemeIcon(Icons.Filled.Close, stringResource(R.string.close), tint = c.onSurface)
            else ThemeIcon(R.drawable.menu_icon_search, stringResource(R.string.search_rules), tint = c.onSurface)
        }
    }) {
        if (categoryOnly) CategoryRulesTab(category, onEditCategoryRule, onConsolidate)
        else DataRulesTab(data, onEditRule, onWriteRule)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DataRulesTab(vm: DataRulesViewModel, onEdit: (RuleModel) -> Unit, onWriteRule: (() -> Unit)?) {
    Segmented(
        listOf(CLOUD_RULES, LOCAL_RULES), vm.creator, vm::filterCreator,
        label = { stringResource(if (it == CLOUD_RULES) R.string.recognition_rules_cloud else R.string.recognition_rules_local) },
        tag = { RuleTags.chip("creator$it") },
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
    )
    key(vm.creator) {
        val cloud = vm.creator == CLOUD_RULES
        val apps = if (cloud) vm.cloudApps else vm.localApps
        val names = remember(apps) { apps.associate { it.pkg to it.name } }
        if (vm.searching) SearchField(vm.search, vm::onSearch)
        FlowRow(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            listOf("", "NOTICE", "DATA", "OCR").forEach { type ->
                DesignChip(sourceLabel(type), vm.type == type, RuleTags.chip("type$type")) { vm.filterType(type) }
            }
            if (!cloud && onWriteRule != null) {
                CompactActionButton(R.string.skill_ai_write, ActionTone.PRIMARY, RuleTags.WRITE, onClick = onWriteRule)
            }
        }
        if (!cloud && apps.size > 1) {
            LazyRow(
                Modifier.fillMaxWidth().testTag(RuleTags.LOCAL_APPS),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item {
                    val all = stringResource(R.string.filter_type_all)
                    DesignChip("$all · ${vm.localTotal}", vm.app.isEmpty(), RuleTags.app("")) { vm.selectApp("") }
                }
                items(apps, key = { it.pkg }) { app ->
                    DesignChip("${app.name} · ${app.count}", vm.app == app.pkg, RuleTags.app(app.pkg)) {
                        vm.selectApp(app.pkg)
                    }
                }
            }
        }
        Row(Modifier.fillMaxSize()) {
            if (cloud) RuleAppRail(apps, vm.cloudTotal, vm.app, vm::selectApp)
            Box(Modifier.weight(1f)) {
                val list = vm.list
                val showApp = !cloud || vm.app.isEmpty()
                PagedLazyColumn(list, Modifier.testTag(RuleTags.RULES), empty = {
                    if (!list.loading) {
                        val filtered = vm.hasFilters
                        val hint = when {
                            vm.search.isNotEmpty() -> R.string.empty_rule_search_hint
                            filtered -> null
                            cloud -> R.string.empty_rule_hint
                            else -> R.string.recognition_rules_local_hint
                        }
                        EmptyState(
                            title = stringResource(if (filtered) R.string.empty_rule_search_title else R.string.empty_rule_title),
                            modifier = Modifier.verticalScroll(rememberScrollState()),
                            hint = hint?.let { stringResource(it) },
                            actionLabel = when {
                                filtered -> stringResource(R.string.rule_clear_filters)
                                !cloud && onWriteRule != null -> stringResource(R.string.skill_ai_write)
                                else -> null
                            },
                            onAction = if (filtered) vm::clearFilters else onWriteRule,
                            icon = Icons.AutoMirrored.Outlined.Rule,
                            compact = cloud,
                        )
                    }
                }) { rows ->
                    items(rows, key = { it.id }) { rule ->
                        val app = if (showApp) names[rule.app] ?: rule.app else null
                        DataRuleCard(vm, rule, app, onEdit = if (cloud) null else onEdit)
                    }
                }
            }
        }
    }
    vm.pendingDelete?.let {
        ConfirmSheet(stringResource(R.string.delete_rule_title), stringResource(R.string.delete_rule_message, it.name), vm::confirmDelete, vm::cancelDelete,
            confirmText = stringResource(R.string.delete), cancelText = stringResource(R.string.cancel))
    }
}

@Composable
private fun sourceLabel(type: String) = stringResource(when (type.uppercase()) {
    "" -> R.string.filter_type_all
    "DATA" -> R.string.data_type_app
    "OCR" -> R.string.data_type_ocr
    else -> R.string.data_type_notice
})

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DataRuleCard(vm: DataRulesViewModel, rule: RuleModel, app: String?, onEdit: ((RuleModel) -> Unit)?) {
    val d = AnkioTheme.design
    val source = sourceLabel(rule.type)
    val subtitle = if (app.isNullOrEmpty()) source else "$source · $app"
    val action = remember(rule.creator, rule.struct) { LocalRuleCompiler.actionOf(rule) }
    val hint = if (action == "record") ruleDescriptionRes(rule) else null
    var expanded by remember(rule.id) { mutableStateOf(false) }
    DesignCard {
        @Suppress("UNUSED_VARIABLE") val version = vm.version
        val toggleHint = if (hint == null) Modifier else Modifier.clickable(
            onClickLabel = stringResource(if (expanded) R.string.rule_cloud_collapse else R.string.rule_cloud_expand),
        ) { expanded = !expanded }
        Row(
            Modifier.fillMaxWidth().padding(end = if (onEdit == null) 12.dp else 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                Modifier.weight(1f).testTag(RuleTags.details(rule.id)).then(toggleHint)
                    .padding(start = 12.dp, top = 9.dp, bottom = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        ThemeText(rule.name, d.type.rowTitle, d.colors.text)
                        when (action) {
                            "uncertain" -> StatusTag(stringResource(R.string.rule_action_uncertain), d.colors.warm,
                                d.colors.warmSoft, Modifier.testTag(RuleTags.uncertain(rule.id)))
                            "ignore" -> StatusTag(stringResource(R.string.skill_ignore_badge), d.colors.accent, d.colors.accentSoft,
                                Modifier.testTag(RuleTags.ignore(rule.id)))
                        }
                    }
                    ThemeText(if (hint != null && expanded) stringResource(hint, subtitle) else subtitle,
                        d.type.rowSub, d.colors.muted)
                }
                if (hint != null) ThemeIcon(if (expanded) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
                    null, Modifier.size(18.dp), d.colors.muted)
            }
            if (onEdit != null && rule.creator == LOCAL_RULES) {
                ThemeIconButton(onClick = { onEdit(rule) }, modifier = Modifier.testTag(RuleTags.edit(rule.id))) {
                    ThemeIcon(R.drawable.icon_edit, stringResource(R.string.edit), tint = d.colors.accent)
                }
                ThemeIconButton(onClick = { vm.requestDelete(rule) }, modifier = Modifier.testTag(RuleTags.delete(rule.id))) {
                    ThemeIcon(R.drawable.icon_delete, stringResource(R.string.delete_rule_title), tint = d.colors.danger)
                }
            }
        }
        Box(Modifier.padding(horizontal = 12.dp)) { RowDivider(0.dp) }
        FlowRow(
            Modifier.fillMaxWidth().padding(start = 12.dp, end = 5.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            RuleSwitch(R.string.rule_switch_enable, stringResource(R.string.recognition_rules_enable, rule.name),
                RuleTags.enable(rule.id), rule.enabled) { vm.setEnabled(rule, it) }
            if (action == "record") RuleSwitch(R.string.rule_switch_auto, stringResource(R.string.recognition_rules_auto, rule.name),
                RuleTags.auto(rule.id), rule.autoRecord) { vm.setAutoRecord(rule, it) }
        }
    }
}

/** 只收小开关的视觉尺寸。文字和开关合用一个至少 48dp 高的触控区。 */
@Composable
private fun RuleSwitch(label: Int, description: String, tag: String, checked: Boolean, change: (Boolean) -> Unit) {
    val d = AnkioTheme.design
    Row(
        Modifier.testTag(tag).semantics { contentDescription = description }
            .toggleable(checked, role = Role.Switch, onValueChange = change).heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ThemeText(stringResource(label), d.type.rowSub, d.colors.text)
        ThemeSwitch(checked, change, Modifier.scale(.72f).clearAndSetSemantics {})
    }
}

/** 分类规则的只读描述 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CategoryRuleSummary(spec: CategoryRuleSpec, modifier: Modifier = Modifier, onCondition: ((Int) -> Unit)? = null,
                        onConnector: ((Int) -> Unit)? = null, onBook: (() -> Unit)? = null, onCategory: (() -> Unit)? = null,
                        onRemark: (() -> Unit)? = null, trailing: @Composable () -> Unit = {}) {
    val c = AnkioTheme.colorScheme
    val t = AnkioTheme.textStyles
    FlowRow(modifier, horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        ThemeText(stringResource(R.string.if_condition_true), t.body1, c.onSurface, Modifier.align(Alignment.CenterVertically))
        spec.conditions.forEachIndexed { i, cond ->
            if (i > 0) TagChip(stringResource(if (spec.isAnd(i)) R.string.and else R.string.or), Modifier.testTag("cond:join:$i"), selected = onConnector != null,
                onClick = onConnector?.let { { it(i) } })
            TagChip(cond["text"]?.toString().orEmpty(), Modifier.testTag("cond:$i"), selected = onCondition != null, onClick = onCondition?.let { { it(i) } })
        }
        trailing()
        ThemeText(stringResource(R.string.condition_result_book), t.body1, c.onSurface, Modifier.align(Alignment.CenterVertically))
        TagChip(spec.book, Modifier.testTag("cond:book"), selected = onBook != null, onClick = onBook)
        ThemeText(stringResource(R.string.condition_result_category), t.body1, c.onSurface, Modifier.align(Alignment.CenterVertically))
        TagChip(spec.category, Modifier.testTag("cond:category"), selected = onCategory != null, onClick = onCategory)
        ThemeText(stringResource(R.string.condition_result_remark), t.body1, c.onSurface, Modifier.align(Alignment.CenterVertically))
        TagChip(spec.remark.ifEmpty { stringResource(R.string.remark_empty) }, Modifier.testTag("cond:remark"), selected = onRemark != null, onClick = onRemark)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CategoryRulesTab(
    vm: CategoryRulesViewModel,
    onEdit: (CategoryRuleModel?) -> Unit,
    onConsolidate: (() -> Unit)?,
) {
    val c = AnkioTheme.colorScheme
    val t = AnkioTheme.textStyles
    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            if (vm.selecting) Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ThemeIconButton(onClick = vm::exitSelection) { ThemeIcon(Icons.Filled.Close, stringResource(R.string.cancel_msg), tint = c.onSurface) }
                TagChip(stringResource(if (vm.allSelected) R.string.cancel_select_all else R.string.select_all), Modifier.testTag(RuleTags.SELECT_ALL), onClick = vm::toggleAll)
                Spacer(Modifier.weight(1f))
                ThemePrimaryButton(vm::requestBatchDelete, stringResource(R.string.delete_data_count, vm.selected.size),
                    Modifier.testTag(RuleTags.BATCH_DELETE), enabled = vm.selected.isNotEmpty())
            } else FlowRow(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (onConsolidate != null) {
                    CompactActionButton(R.string.cat_ai_consolidate, ActionTone.PRIMARY, RuleTags.CONSOLIDATE, onClick = onConsolidate)
                }
                TagChip(stringResource(R.string.batch_delete), Modifier.align(Alignment.CenterVertically).testTag(RuleTags.BATCH), onClick = vm::enterSelection)
            }
            PagedLazyColumn(vm.list, bottomPadding = 96.dp, empty = {
                EmptyHint(title = stringResource(R.string.empty_rule_title), hint = stringResource(R.string.empty_rule_hint),
                    icon = androidx.compose.material.icons.Icons.AutoMirrored.Outlined.Rule)
            }) { rows ->
                itemsIndexed(rows, key = { _, r -> r.id }) { i, r ->
                    val spec = CategoryRuleSpec.parse(r.element)
                    DesignCard(Modifier.testTag(RuleTags.catRow(r.id))) {
                        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.Top) {
                            if (vm.selecting) ThemeCheckbox(r.id in vm.selected, { vm.toggle(r.id) })
                            Column(Modifier.weight(1f)) {
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                    if (r.creator != "user") ThemeText(stringResource(R.string.auto_create), t.body2, c.primary)
                                    Spacer(Modifier.weight(1f))
                                    if (vm.selecting) {
                                        ThemeText(stringResource(if (r.enabled) R.string.rule_status_on else R.string.rule_status_off),
                                            t.body2, if (r.enabled) c.primary else c.onSurfaceVariant)
                                    } else {
                                        RuleSwitch(R.string.rule_switch_enable,
                                            stringResource(R.string.recognition_rules_enable, spec.category),
                                            RuleTags.catEnable(r.id), r.enabled) { vm.setEnabled(r, it) }
                                    }
                                }
                                CategoryRuleSummary(spec)
                            }
                            if (!vm.selecting) Column {
                                ThemeIconButton(onClick = { onEdit(r) }, modifier = Modifier.testTag(RuleTags.catEdit(r.id))) { ThemeIcon(R.drawable.icon_edit, stringResource(R.string.edit), tint = c.primary) }
                                ThemeIconButton(onClick = { vm.requestDelete(r) }, modifier = Modifier.testTag(RuleTags.catDelete(r.id))) { ThemeIcon(R.drawable.icon_delete, stringResource(R.string.delete), tint = c.error) }
                                ThemeIconButton(onClick = { vm.move(i, i - 1) }, modifier = Modifier.testTag(RuleTags.catUp(r.id)), enabled = i > 0) { ThemeIcon(Icons.Filled.KeyboardArrowUp, stringResource(R.string.a11y_move_up), tint = c.onSurface) }
                                ThemeIconButton(onClick = { vm.move(i, i + 1) }, modifier = Modifier.testTag(RuleTags.catDown(r.id)), enabled = i < rows.lastIndex) { ThemeIcon(Icons.Filled.KeyboardArrowDown, stringResource(R.string.a11y_move_down), tint = c.onSurface) }
                            }
                        }
                    }
                }
            }
        }
        if (!vm.selecting) ThemeFloatingActionButton(onClick = { onEdit(null) }, modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp).testTag(RuleTags.ADD)) {
            ThemeIcon(Icons.Filled.Add, stringResource(R.string.add), tint = c.onPrimaryContainer)
        }
    }
    vm.pendingDelete?.let { ConfirmSheet(stringResource(R.string.delete_data), stringResource(R.string.delete_msg), vm::confirmDelete, vm::cancelDelete) }
    if (vm.confirmBatch) ConfirmSheet(stringResource(R.string.batch_delete_title),
        pluralStringResource(R.plurals.batch_delete_confirm, vm.selected.size, vm.selected.size), vm::batchDelete, vm::cancelBatchDelete)
}
