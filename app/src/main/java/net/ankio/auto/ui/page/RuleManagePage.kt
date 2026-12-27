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

package net.ankio.auto.ui.page

import android.os.Bundle
import androidx.compose.runtime.Composable
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.google.gson.Gson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.ankio.auto.R
import net.ankio.auto.autoApp
import net.ankio.auto.http.api.CategoryRuleAPI
import net.ankio.auto.http.api.RuleManageAPI
import net.ankio.auto.ui.api.ComposePage
import net.ankio.auto.ui.screen.mapping.MappingTab
import net.ankio.auto.ui.screen.rule.CategoryRulesViewModel
import net.ankio.auto.ui.screen.rule.DataRulesViewModel
import net.ankio.auto.ui.screen.rule.RuleApp
import net.ankio.auto.ui.screen.rule.RuleManageScreen
import net.ankio.auto.ui.screen.rule.RuleRepository
import net.ankio.auto.ui.utils.ToastUtils
import net.ankio.auto.utils.PackageManagerCompat
import org.ezbook.server.db.model.CategoryRuleModel
import org.ezbook.server.db.model.RuleModel

/** 识别规则页；映射页也可固定展示分类规则。 */
class RuleManagePage : ComposePage() {
    internal object Repo : RuleRepository {
        override suspend fun rules(app: String, type: String, creator: String, page: Int, limit: Int, search: String) =
            RuleManageAPI.list(app, type, creator, page, limit, search)

        // 查不到包信息也保留规则入口。这里只读名称，图标在侧栏按需加载。
        override suspend fun apps(creator: String) = withContext(Dispatchers.IO) {
            val pm = autoApp.packageManager
            RuleManageAPI.apps(creator).entrySet().map { (pkg, count) ->
                val info = PackageManagerCompat.getApplicationInfo(pm, pkg)
                val label = info?.let { runCatching { pm.getApplicationLabel(it).toString().trim() }.getOrNull() }
                val name = label?.takeUnless { it.isBlank() || it == pkg } ?: when (pkg) {
                    "com.android.phone", "com.android.mms", "com.android.messaging",
                    "com.google.android.apps.messaging", "com.samsung.android.messaging" ->
                        autoApp.getString(R.string.rule_app_sms)
                    "com.tencent.mm" -> autoApp.getString(R.string.rule_app_wechat)
                    "com.eg.android.AlipayGphone" -> autoApp.getString(R.string.rule_app_alipay)
                    else -> pkg
                }
                RuleApp(pkg, name, count.asInt, info != null)
            }
        }

        override suspend fun update(rule: RuleModel) { check(RuleManageAPI.update(rule) == 1) }
        override suspend fun delete(id: Int) { RuleManageAPI.delete(id) }
        override suspend fun categoryRules(page: Int, limit: Int) = CategoryRuleAPI.list(page, limit)
        override suspend fun putCategoryRule(rule: CategoryRuleModel) { check(CategoryRuleAPI.put(rule, keepOrder = true) > 0) }
        override suspend fun updateCategoryOrder(rows: List<CategoryRuleModel>) { check(CategoryRuleAPI.swapOrder(rows.first().id, rows.last().id)) }
        override suspend fun removeCategoryRule(id: Long) { CategoryRuleAPI.remove(id) }
    }

    companion object {
        /** 0=识别规则 1=分类规则（分类规则在 映射 页中展示） */
        const val ARG_TAB = "tab"
    }

    private var data: DataRulesViewModel? = null
    private var category: CategoryRulesViewModel? = null

    override fun onResume() {
        super.onResume()
        data?.refresh(); category?.reload()
    }

    @Composable
    override fun Content() {
        val d = viewModel<DataRulesViewModel>(factory = viewModelFactory { initializer { DataRulesViewModel(Repo, { ToastUtils.info(it) }) } })
        val cvm = viewModel<CategoryRulesViewModel>(factory = viewModelFactory { initializer { CategoryRulesViewModel(Repo) } })
        val tab = arguments?.getInt(ARG_TAB) ?: 0
        // ComposePage 进入 RESUMED 时只刷新当前路由，编辑返回也走同一入口。
        if (tab == 1) category = cvm else data = d
        RuleManageScreen(d, cvm, onBack = ::navigateUp, fixedTab = tab,
            onEditRule = { appNav().navigate(R.id.RuleEditV3Page, Bundle().apply { putString("rule", Gson().toJson(it)) }) },
            onEditCategoryRule = { r ->
                appNav().navigate(R.id.categoryRuleEditPage, r?.let { Bundle().apply { putString("data", Gson().toJson(it)); putLong("ruleId", it.id) } })
            },
            onAgent = { section ->
                val args = if (section == 1) {
                    AiAssistantChatPage.args(MappingTab.CategoryRule)
                } else {
                    AiAssistantChatPage.ruleArgs(d.creator, d.selectedAppName)
                }
                appNav().navigate(R.id.aiAssistantChatPage, args)
            },
        )
    }
}
