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

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import net.ankio.auto.R
import net.ankio.auto.ui.screen.common.PagedList
import org.ezbook.server.db.model.CategoryRuleModel
import org.ezbook.server.db.model.RuleModel
import org.ezbook.server.rule.LocalRuleCompiler
import org.ezbook.server.tools.runCatchingExceptCancel

data class RuleApp(val pkg: String, val name: String, val count: Int, val installed: Boolean)

internal const val CLOUD_RULES = "system"
internal const val LOCAL_RULES = "user"

interface RuleRepository {
    suspend fun rules(app: String, type: String, creator: String, page: Int, limit: Int, search: String): List<RuleModel>
    suspend fun apps(creator: String): List<RuleApp>
    suspend fun update(rule: RuleModel)
    suspend fun delete(id: Int)
    suspend fun categoryRules(page: Int, limit: Int): List<CategoryRuleModel>
    suspend fun putCategoryRule(rule: CategoryRuleModel)
    suspend fun updateCategoryOrder(rows: List<CategoryRuleModel>) { rows.forEach { putCategoryRule(it) } }
    suspend fun removeCategoryRule(id: Long)
}

/** 系统规则描述（仅针对几个常见来源给出提示） */
fun ruleDescriptionRes(rule: RuleModel): Int? = when {
    rule.app.contains("com.tencent.mm") -> R.string.rule_desc_wechat_notice
    rule.app.contains("com.eg.android.AlipayGphone") -> R.string.rule_desc_alipay_app
    rule.app.contains("com.android.phone") -> R.string.rule_desc_sms_hint
    rule.type.lowercase() == "notice" -> R.string.rule_desc_other_notice
    else -> null
}

class DataRulesViewModel(
    private val repo: RuleRepository,
    private val toast: (Int) -> Unit = {},
    private val debounceMs: Long = 300,
) : ViewModel() {
    private data class Filters(val app: String = "", val type: String = "", val search: String = "")

    /** 分段各自持有分页和搜索任务，旧请求即使晚到也不会改变另一段的列表或选择。 */
    private inner class Source(val creator: String) {
        var apps by mutableStateOf<List<RuleApp>>(emptyList())
        var filters by mutableStateOf(Filters())
        var searching by mutableStateOf(false)
        private var directory: Job? = null
        private var debounce: Job? = null
        private var applied = filters
        val list = PagedList(viewModelScope) { page, limit ->
            repo.rules(applied.app, applied.type, creator, page, limit, applied.search)
        }

        fun refresh() {
            directory?.cancel()
            directory = viewModelScope.launch {
                val entries = runCatchingExceptCancel { repo.apps(creator) }.getOrNull()
                ensureActive()
                if (entries != null) {
                    apps = entries.sortedWith(compareByDescending<RuleApp> { it.installed }
                        .thenByDescending { it.count }.thenBy { it.name }.thenBy { it.pkg })
                    // 仅剩一个本地应用时隐藏应用胶囊，不能留下不可见的筛选条件。
                    val hideApps = creator == LOCAL_RULES && apps.size < 2
                    if (filters.app.isNotEmpty() && (hideApps || apps.none { it.pkg == filters.app })) {
                        filters = filters.copy(app = "")
                    }
                }
                if (current === this@Source || list.loaded || list.loading) reload()
            }
        }

        fun show() {
            if (!list.loaded && !list.loading && directory?.isActive != true) reload()
        }

        fun reload() {
            debounce?.cancel()
            if (applied != filters) list.removeWhere { true }
            applied = filters
            list.reload()
        }

        fun search(text: String) {
            // 从应用内开始搜索时先跨应用检索，之后仍可点选应用收窄结果。
            val app = if (filters.search.isEmpty() && text.isNotEmpty()) "" else filters.app
            filters = filters.copy(app = app, search = text)
            debounce?.cancel()
            debounce = viewModelScope.launch {
                delay(debounceMs)
                debounce = null
                reload()
            }
        }
    }

    private val cloud = Source(CLOUD_RULES)
    private val local = Source(LOCAL_RULES)
    private var current by mutableStateOf(cloud)

    val cloudApps get() = cloud.apps
    val localApps get() = local.apps
    val cloudTotal get() = cloudApps.sumOf { it.count }
    val localTotal get() = localApps.sumOf { it.count }
    val creator get() = current.creator
    val app get() = current.filters.app
    val selectedAppName get() = current.apps.firstOrNull { it.pkg == app }?.name ?: app
    val type get() = current.filters.type
    val search get() = current.filters.search
    val searching get() = current.searching
    val list get() = current.list
    var pendingDelete by mutableStateOf<RuleModel?>(null); private set
    /** RuleModel 的开关就地修改，用于触发行重组。 */
    var version by mutableStateOf(0); private set

    fun refresh() {
        cloud.refresh()
        local.refresh()
    }

    fun filterCreator(value: String) {
        current = if (value == LOCAL_RULES) local else cloud
        current.show()
    }

    fun selectApp(pkg: String) {
        if (pkg == app) return
        current.filters = current.filters.copy(app = pkg)
        current.reload()
    }

    fun filterType(value: String) {
        if (value == type) return
        current.filters = current.filters.copy(type = value)
        current.reload()
    }

    val hasFilters get() = app.isNotEmpty() || type.isNotEmpty() || search.isNotEmpty()

    fun clearFilters() {
        current.filters = Filters()
        current.searching = false
        current.reload()
    }

    fun openSearch() { current.searching = true }
    fun closeSearch() {
        current.searching = false
        if (search.isNotEmpty()) {
            current.filters = current.filters.copy(search = "")
            current.reload()
        }
    }
    fun onSearch(text: String) = current.search(text)

    fun setEnabled(rule: RuleModel, on: Boolean) {
        rule.enabled = on
        saveToggle(rule, if (on) R.string.rule_enabled_successfully else R.string.rule_disabled_successfully,
            changesOrder = true)
    }

    fun setAutoRecord(rule: RuleModel, on: Boolean) {
        if (on && LocalRuleCompiler.actionOf(rule) != "record") return
        rule.autoRecord = on
        saveToggle(rule, if (on) R.string.auto_record_enabled_successfully else R.string.auto_record_disabled_successfully)
    }

    private fun saveToggle(rule: RuleModel, success: Int, changesOrder: Boolean = false) {
        version++
        val source = current
        viewModelScope.launch {
            runCatchingExceptCancel { repo.update(rule) }
                .onSuccess {
                    toast(success)
                    // 按 enabled 排序。翻页前重新对齐偏移，避免同一行在下一页再次出现。
                    if (changesOrder && !source.list.endReached) source.reload()
                }
                .onFailure {
                    toast(R.string.rule_update_not_saved)
                    source.reload()
                }
        }
    }

    fun requestDelete(rule: RuleModel) { if (rule.creator == LOCAL_RULES) pendingDelete = rule }
    fun cancelDelete() { pendingDelete = null }
    fun confirmDelete() {
        val rule = pendingDelete ?: return
        pendingDelete = null
        viewModelScope.launch {
            runCatchingExceptCancel { repo.delete(rule.id) }
                .onSuccess {
                    local.refresh()
                    toast(R.string.rule_deleted_successfully)
                }
                .onFailure { toast(R.string.delete_failed) }
        }
    }
}

class CategoryRulesViewModel(private val repo: RuleRepository) : ViewModel() {
    private val writes = Mutex()
    val list = PagedList(viewModelScope) { p, s -> writes.withLock { repo.categoryRules(p, s) } }
    var selecting by mutableStateOf(false); private set
    var selected by mutableStateOf<Set<Long>>(emptySet()); private set
    var pendingDelete by mutableStateOf<CategoryRuleModel?>(null); private set
    var confirmBatch by mutableStateOf(false); private set

    fun reload() = list.reload()

    /** 上下移动并持久化所有排序（替代拖拽） */
    private fun CategoryRuleModel.snapshot(order: Int = sort, on: Boolean = enabled) = CategoryRuleModel().also {
        it.id = id
        it.creator = creator
        it.js = js
        it.element = element
        it.sort = order
        it.enabled = on
    }

    private fun persist(write: suspend () -> Unit) {
        viewModelScope.launch {
            runCatchingExceptCancel { writes.withLock { write() } }.onFailure { reload() }
        }
    }

    fun setEnabled(r: CategoryRuleModel, on: Boolean) {
        val current = list.items.firstOrNull { it.id == r.id } ?: return
        if (current.enabled == on) return
        val updated = current.snapshot(on = on)
        list.replace({ it.id == current.id }, updated)
        persist { repo.putCategoryRule(updated) }
    }

    fun move(from: Int, to: Int) {
        val left = minOf(from, to)
        val right = maxOf(from, to)
        if (left !in list.items.indices || right !in list.items.indices || right != left + 1) return
        val a = list.items[left]
        val b = list.items[right]
        val changed = listOf(b.snapshot(a.sort), a.snapshot(b.sort))
        list.replace({ it.id == a.id }, changed[1])
        list.replace({ it.id == b.id }, changed[0])
        list.move(from, to)
        persist {
            repo.updateCategoryOrder(changed)
            if (a.sort == b.sort) reload()
        }
    }

    fun enterSelection() { selecting = true; selected = emptySet() }
    fun exitSelection() { selecting = false; selected = emptySet(); confirmBatch = false }
    fun toggle(id: Long) { selected = if (id in selected) selected - id else selected + id }
    val allSelected get() = list.items.isNotEmpty() && selected.size == list.items.size
    fun toggleAll() { selected = if (allSelected) emptySet() else list.items.map { it.id }.toSet() }

    fun requestBatchDelete() { if (selected.isNotEmpty()) confirmBatch = true }
    fun cancelBatchDelete() { confirmBatch = false }
    fun batchDelete() {
        val ids = selected
        list.removeWhere { it.id in ids }
        exitSelection()
        persist { ids.forEach { repo.removeCategoryRule(it) } }
    }

    fun requestDelete(r: CategoryRuleModel) { pendingDelete = r }
    fun cancelDelete() { pendingDelete = null }
    fun confirmDelete() {
        val r = pendingDelete ?: return
        pendingDelete = null
        list.removeWhere { it.id == r.id }
        persist { repo.removeCategoryRule(r.id) }
    }
}
