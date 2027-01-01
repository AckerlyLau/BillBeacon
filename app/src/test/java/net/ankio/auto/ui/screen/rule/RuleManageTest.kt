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

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.graphics.drawable.ColorDrawable
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import net.ankio.auto.R
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.MainDispatcherRule
import net.ankio.auto.testing.TestApp
import net.ankio.auto.testing.TestTheme
import net.ankio.auto.testing.field
import net.ankio.auto.ui.page.RuleManagePage
import net.ankio.auto.ui.screen.common.ConfirmTags
import net.ankio.auto.ui.screen.common.ListTags
import net.ankio.auto.ui.screen.mapping.MappingScreen
import net.ankio.auto.ui.screen.mapping.MappingTab
import net.ankio.auto.ui.screen.mapping.MappingTags
import org.ezbook.server.db.model.CategoryRuleModel
import org.ezbook.server.db.model.RuleModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

internal fun rule(id: Int, app: String = "a", creator: String = "user") = RuleModel().apply { this.id = id; this.app = app; this.creator = creator; name = "r$id"; type = "NOTICE" }
internal fun catRule(id: Long, el: String = "") = CategoryRuleModel().apply { this.id = id; element = el; sort = id.toInt() }

internal class FakeRuleRepo : RuleRepository {
    val rules = mutableListOf(rule(1), rule(2, "b"), rule(3, creator = "system"))
    val cats = mutableListOf(catRule(10), catRule(11), catRule(12))
    val updated = mutableListOf<RuleModel>(); val put = mutableListOf<Long>(); val removed = mutableListOf<Long>()
    val missing = mutableSetOf<String>()
    override suspend fun rules(app: String, type: String, creator: String, page: Int, limit: Int, search: String) =
        rules.filter {
            (app.isEmpty() || it.app == app) && it.creator == creator &&
                (type.isEmpty() || it.type == type) && it.name.contains(search)
        }.drop((page - 1) * limit).take(limit)

    override suspend fun apps(creator: String) = rules.filter { it.creator == creator }
        .groupingBy { it.app }.eachCount().map { (pkg, count) ->
            RuleApp(pkg, if (pkg.length == 1) pkg.uppercase() else pkg, count, pkg !in missing)
        }

    override suspend fun update(rule: RuleModel) { updated += rule }
    override suspend fun delete(id: Int) { rules.removeAll { it.id == id } }
    override suspend fun categoryRules(page: Int, limit: Int) = if (page > 1) emptyList() else cats.toList()
    override suspend fun putCategoryRule(rule: CategoryRuleModel) { put += rule.id }
    override suspend fun removeCategoryRule(id: Long) { removed += id; cats.removeAll { it.id == id } }
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class RuleManageViewModelTest {
    @get:Rule val main = MainDispatcherRule()

    @Test fun spec() {
        val fmt: (Int, List<String>) -> String = { r, a -> "$r:${a.joinToString(",")}" }
        var s = CategoryRuleSpec.parse(null)
        assertEquals(CategoryRuleSpec.DEFAULT_BOOK, s.book)
        assertEquals(R.string.useless_condition, s.validate())
        assertNull(RuleConditions.money(0f, 0f, fmt))
        s = s.upsert(null, RuleConditions.money(10f, 0f, fmt)!!)
            .upsert(null, RuleConditions.text("shopName", false, " KFC ", "商户", fmt)!!)
            .toggleConnector(1).copy(category = "餐饮", remark = "r")
        val (js, el) = s.build()
        assertEquals("if(money > 10.0 || shopName.indexOf(\"KFC\")!==-1){ return { book:'默认账本',category:'餐饮',remark:'r'} }", js)
        val back = CategoryRuleSpec.parse(el)
        assertEquals(2, back.conditions.size); assertFalse(back.isAnd(1)); assertEquals("餐饮", back.category)
        assertEquals(1, back.remove(0).conditions.size)
        assertEquals("common.isTimeInRange('1:0','2:30',time)", RuleConditions.time("1:0", "2:30", fmt)["js"])
        assertEquals("type === 'Income'", RuleConditions.billType(true, "收入", fmt)["js"])
        assertEquals("new RegExp(\"a.b\").test(shopItem)", RuleConditions.text("shopItem", true, "a.b", "x", fmt)!!["js"])
    }

    @Test fun description() {
        assertEquals(R.string.rule_desc_wechat_notice, ruleDescriptionRes(rule(1, "com.tencent.mm")))
        assertNull(ruleDescriptionRes(rule(1).apply { type = "DATA" }))
    }

    @Test fun dataRules() = runTest {
        val repo = FakeRuleRepo(); val toasts = mutableListOf<Int>()
        val vm = DataRulesViewModel(repo, { toasts += it }, 0)
        vm.refresh(); advanceUntilIdle()
        assertEquals("system", vm.creator)
        assertEquals("", vm.app)
        assertEquals(1, vm.cloudTotal)
        assertEquals(2, vm.localTotal)
        assertEquals(listOf(3), vm.list.items.map { it.id })
        vm.filterCreator("user"); advanceUntilIdle()
        assertEquals("", vm.app)
        assertEquals(listOf(1, 2), vm.list.items.map { it.id })
        vm.selectApp("a"); advanceUntilIdle()
        assertEquals(listOf(1), vm.list.items.map { it.id })
        vm.setEnabled(vm.list.items[0], false); advanceUntilIdle()
        assertEquals(R.string.rule_disabled_successfully, toasts.last())
        vm.requestDelete(vm.list.items[0]); vm.confirmDelete(); advanceUntilIdle()
        assertTrue(repo.rules.none { it.id == 1 })
        assertEquals(1, vm.localTotal)
        assertEquals(listOf("b"), vm.localApps.map { it.pkg })
        assertEquals("", vm.app)
        assertEquals(listOf(2), vm.list.items.map { it.id })
        assertEquals(1, vm.cloudTotal)
    }

    @Test fun cloudAllPaginatesAcrossAppsAndSortsUninstalledLast() = runTest {
        val repo = FakeRuleRepo()
        repo.rules.removeAll { it.creator == "system" }
        repo.missing += "missing"
        var id = 10
        for ((pkg, n) in listOf("a" to 12, "c" to 9, "b" to 9, "missing" to 22)) {
            repeat(n) { repo.rules += rule(id++, pkg, "system") }
        }
        val vm = DataRulesViewModel(repo)
        vm.refresh(); advanceUntilIdle()
        assertEquals(listOf("a", "b", "c", "missing"), vm.cloudApps.map { it.pkg })
        assertEquals(listOf(12, 9, 9, 22), vm.cloudApps.map { it.count })
        assertEquals(52, vm.cloudTotal)
        assertEquals(30, vm.list.items.size)
        assertFalse(vm.list.endReached)
        vm.list.loadMore(); advanceUntilIdle()
        assertEquals((10 until id).toList(), vm.list.items.map { it.id })
        assertTrue(vm.list.endReached)
        vm.filterCreator("user"); advanceUntilIdle()
        assertEquals(listOf(1, 2), vm.list.items.map { it.id })
        vm.filterCreator("system")
        assertEquals(52, vm.list.items.size)
        vm.selectApp("missing"); advanceUntilIdle()
        assertEquals(22, vm.list.items.size)
        assertTrue(vm.list.items.all { it.app == "missing" })
    }

    @Test fun lateCloudPageDoesNotReplaceLocalResults() = runTest {
        val repo = FakeRuleRepo()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val delayed = object : RuleRepository by repo {
            override suspend fun rules(
                app: String, type: String, creator: String, page: Int, limit: Int, search: String,
            ): List<RuleModel> {
                if (creator == "system") {
                    started.complete(Unit)
                    release.await()
                }
                return repo.rules(app, type, creator, page, limit, search)
            }
        }
        val vm = DataRulesViewModel(delayed)
        vm.refresh()
        started.await()
        vm.filterCreator("user"); advanceUntilIdle()
        vm.selectApp("b"); advanceUntilIdle()
        release.complete(Unit); advanceUntilIdle()
        assertEquals("user", vm.creator)
        assertEquals("b", vm.app)
        assertEquals(listOf(2), vm.list.items.map { it.id })
        vm.filterCreator("system")
        assertEquals(listOf(3), vm.list.items.map { it.id })
        assertEquals("", vm.app)
    }

    @Test fun categoryRules() = runTest {
        val repo = FakeRuleRepo()
        val vm = CategoryRulesViewModel(repo); vm.reload(); advanceUntilIdle()
        vm.move(0, 1); advanceUntilIdle()
        assertEquals(listOf(11L, 10L, 12L), vm.list.items.map { it.id })
        assertEquals(listOf(11L, 10L), repo.put)
        assertEquals(listOf(10, 11, 12), vm.list.items.map { it.sort })
        vm.enterSelection(); vm.toggleAll(); assertTrue(vm.allSelected)
        vm.toggle(12); vm.requestBatchDelete(); vm.batchDelete(); advanceUntilIdle()
        assertEquals(listOf(11L, 10L), repo.removed)
        assertFalse(vm.selecting)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class RuleManageScreenTest {
    @get:Rule val main = MainDispatcherRule()
    @get:Rule val compose = createComposeRule()

    @Test @Config(qualifiers = "zh-rCN-w320dp-h720dp")
    fun uncertainAndIgnoreHaveDistinctBadgesAndNoAutoToggle() {
        val repo = FakeRuleRepo()
        val pending = repo.rules.first().apply { struct = """{"action":"uncertain"}""" }
        repo.rules[1].struct = """{"action":"ignore"}"""
        val vm = DataRulesViewModel(repo).apply { refresh() }
        val category = CategoryRulesViewModel(repo)
        var edited: RuleModel? = null
        compose.setContent { TestTheme { RuleManageScreen(vm, category, {}, { edited = it }, {}) } }
        compose.onNodeWithTag(RuleTags.chip("creatoruser")).performClick()
        compose.onNodeWithTag(RuleTags.uncertain(1)).assertTextEquals("存疑").assertIsDisplayed()
        compose.onNodeWithTag(RuleTags.ignore(2)).assertTextEquals("忽略规则").assertIsDisplayed()
        for (id in 1..2) compose.onNodeWithTag(RuleTags.auto(id)).assertDoesNotExist()
        compose.onNodeWithTag(RuleTags.enable(1)).performClick().assertIsOff()
        compose.onNodeWithTag(RuleTags.edit(1)).performClick()
        compose.runOnIdle {
            assertEquals(pending, edited)
            vm.setAutoRecord(pending, true)
            assertFalse(pending.autoRecord)
            assertEquals(1, repo.updated.size)
        }
    }

    @Test
    @Config(qualifiers = "zh-rCN-w320dp-h640dp")
    fun cloudSwitchesShareOneLineAndAcceptLabelAndThumbTaps() {
        val repo = FakeRuleRepo()
        val data = DataRulesViewModel(repo).apply { refresh() }
        val category = CategoryRulesViewModel(repo)
        compose.setContent { TestTheme { RuleManageScreen(data, category, {}, {}, {}) } }
        val enable = compose.onNodeWithTag(RuleTags.enable(3))
        val auto = compose.onNodeWithTag(RuleTags.auto(3))
        val left = enable.getUnclippedBoundsInRoot()
        val right = auto.getUnclippedBoundsInRoot()
        assertEquals(left.top, right.top)
        assertTrue(left.right <= right.left && left.height >= 48.dp && right.height >= 48.dp)
        enable.assertIsOn().performTouchInput { click(Offset(9.dp.toPx(), center.y)) }
        auto.assertIsOff().performTouchInput { click(Offset(width - 24.dp.toPx(), center.y)) }
        enable.assertIsOff()
        auto.assertIsOn()
        assertEquals(2, repo.updated.size)
        val details = compose.onNodeWithTag(RuleTags.details(3))
        compose.onNodeWithText("需授权通知权限", substring = true).assertDoesNotExist()
        details.performClick()
        compose.onNodeWithText("需授权通知权限", substring = true).assertIsDisplayed()
        details.performClick()
        compose.onNodeWithText("需授权通知权限", substring = true).assertDoesNotExist()
        assertEquals(2, repo.updated.size)
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h680dp")
    fun localSwitchesMatchCloudControlsAndClearFiltersPreservesTheSegment() {
        val repo = FakeRuleRepo()
        val vm = DataRulesViewModel(repo, debounceMs = 0).apply { refresh() }
        val category = CategoryRulesViewModel(repo)
        compose.setContent { TestTheme { RuleManageScreen(vm, category, {}, {}, {}) } }
        val cloud = compose.onNodeWithTag(RuleTags.enable(3)).getUnclippedBoundsInRoot()
        compose.onNodeWithTag(RuleTags.chip("creatoruser")).performClick()
        val enable = compose.onNodeWithTag(RuleTags.enable(1)).assertTextEquals("启用")
        val auto = compose.onNodeWithTag(RuleTags.auto(1)).assertTextEquals("自动记账")
        val a = enable.getUnclippedBoundsInRoot()
        val b = auto.getUnclippedBoundsInRoot()
        assertEquals(cloud.height, a.height)
        assertEquals(a.top, b.top)
        assertTrue(a.right <= b.left && a.height >= 48.dp && b.height >= 48.dp)
        assertTrue(compose.onNodeWithTag(RuleTags.delete(1)).getUnclippedBoundsInRoot().bottom <= b.top)
        auto.performTouchInput { click() }
        auto.assertIsOn()
        compose.onNodeWithTag(RuleTags.app("a")).performClick()
        compose.onNodeWithTag(RuleTags.chip("typeOCR")).performClick()
        compose.onNodeWithText("当前条件下没有规则").assertIsDisplayed()
        compose.onNodeWithText("清除筛选").performClick()
        compose.onNodeWithTag(RuleTags.edit(2)).assertExists()
        assertFalse(vm.hasFilters)
        assertEquals("user", vm.creator)
    }

    @Test @Config(qualifiers = "w320dp-h680dp")
    fun lastCategoryRuleCanBeMovedAboveTheFloatingButton() {
        val repo = FakeRuleRepo().apply { cats.addAll((13L..24L).map { catRule(it) }) }
        val vm = CategoryRulesViewModel(repo).apply { reload() }
        val data = DataRulesViewModel(repo)
        var added = false
        compose.setContent { TestTheme { RuleManageScreen(data, vm, null, {}, { added = true }, 1) } }
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(repo.cats.lastIndex)
        val bottom = compose.onNodeWithTag(RuleTags.catDown(24), useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.bottom
        val add = compose.onNodeWithTag(RuleTags.ADD, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val up = compose.onNodeWithTag(RuleTags.catUp(24), useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        compose.onRoot().performTouchInput { click(up.center) }
        compose.waitForIdle()
        assertFalse(added)
        assertEquals(23L, vm.list.items.last().id)
        assertTrue(bottom <= add.top)
    }

    @Test fun compactRailRendersAnInstalledDrawableAndKeepsMissingAppSelectable() {
        val pm = ApplicationProvider.getApplicationContext<Application>().packageManager
        val pkg = "sample.reader"
        shadowOf(pm).setApplicationIcon(pkg, ColorDrawable(android.graphics.Color.BLUE))
        val apps = listOf(RuleApp(pkg, "Reader", 12, true), RuleApp("sample.wallet", "Wallet", 1, false))
        var picked = ""
        compose.setContent { TestTheme { RuleAppRail(apps, 13, "") { picked = it } } }
        compose.waitUntil(5000) {
            compose.onAllNodesWithTag(RuleTags.icon(pkg), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(68.dp, compose.onNodeWithTag(RuleTags.SIDEBAR).getUnclippedBoundsInRoot().width)
        compose.onNodeWithTag(RuleTags.icon(pkg), useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag(RuleTags.count(pkg), useUnmergedTree = true).assertTextEquals("12")
        compose.onNodeWithText("Wallet").performClick()
        assertEquals("sample.wallet", picked)
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h640dp")
    fun recognitionAssistantAndSearchAreSeparateTargetsOnBothSegments() {
        val repo = FakeRuleRepo()
        val data = DataRulesViewModel(repo).apply { refresh() }
        val category = CategoryRulesViewModel(repo)
        val calls = mutableListOf<Int>()
        compose.setContent {
            TestTheme { RuleManageScreen(data, category, {}, {}, {}, fixedTab = 0, onAgent = { calls += it }) }
        }
        val assistant = compose.onNodeWithTag(RuleTags.ASSISTANT)
        val search = compose.onNodeWithTag(RuleTags.SEARCH)
        assistant.assertIsDisplayed().assertTextEquals("Tune with AI")
        assertTrue(assistant.getUnclippedBoundsInRoot().right <= search.getUnclippedBoundsInRoot().left)
        assistant.performTouchInput { click() }
        search.assertIsDisplayed().performTouchInput { click() }
        compose.field(ListTags.SEARCH).assertIsDisplayed()
        assertEquals(listOf(0), calls)
        compose.onNodeWithTag(RuleTags.chip("creatoruser")).performClick().assertIsSelected()
        compose.onNodeWithTag(ListTags.SEARCH).assertDoesNotExist()
        assistant.assertIsDisplayed().performTouchInput { click() }
        compose.runOnIdle { assertEquals(listOf(0, 0), calls) }
    }

    @Test fun standaloneCategoryAssistantUsesCategoryContext() {
        val repo = FakeRuleRepo()
        val data = DataRulesViewModel(repo)
        val category = CategoryRulesViewModel(repo).apply { reload() }
        val calls = mutableListOf<Int>()
        compose.setContent {
            TestTheme { RuleManageScreen(data, category, {}, {}, {}, fixedTab = 1, onAgent = { calls += it }) }
        }
        compose.onNodeWithTag(RuleTags.SEARCH).assertDoesNotExist()
        compose.onNodeWithTag(RuleTags.BATCH).assertIsDisplayed()
        compose.onNodeWithTag(RuleTags.ASSISTANT).assertIsDisplayed().performClick()
        assertEquals(listOf(1), calls)
    }

    @Test fun embeddedCategoryRulesUseOnlyTheMappingAssistant() {
        val repo = FakeRuleRepo()
        val data = DataRulesViewModel(repo)
        val category = CategoryRulesViewModel(repo).apply { reload() }
        val calls = mutableListOf<MappingTab>()
        compose.setContent {
            TestTheme {
                MappingScreen(MappingTab.entries, MappingTab.Category, onBack = {}, onAgent = { calls += it }) { tab ->
                    if (tab == MappingTab.CategoryRule) {
                        RuleManageScreen(data, category, {}, {}, {}, fixedTab = 1, onAgent = { error("Nested action") },
                            onConsolidate = { calls += tab })
                    }
                }
            }
        }
        compose.onNodeWithTag(MappingTags.tab(MappingTab.CategoryRule)).performClick()
        compose.onNodeWithTag(RuleTags.BATCH).assertIsDisplayed()
        compose.onNodeWithTag(RuleTags.ASSISTANT).assertDoesNotExist()
        compose.onNodeWithTag(MappingTags.ASSISTANT).assertDoesNotExist()
        compose.onNodeWithTag(RuleTags.CONSOLIDATE).assertIsDisplayed().performClick()
        assertEquals(listOf(MappingTab.CategoryRule), calls)
    }

    @Test fun categorySwitchUsesRuleIdentity() {
        val repo = FakeRuleRepo()
        val vm = CategoryRulesViewModel(repo).apply { reload() }
        val data = DataRulesViewModel(repo)
        compose.setContent { TestTheme { RuleManageScreen(data, vm, null, {}, {}, fixedTab = 1) } }
        compose.onNodeWithTag(RuleTags.ASSISTANT).assertDoesNotExist()
        val toggle = compose.onNodeWithTag(RuleTags.catEnable(10))
        toggle.performClick()
        compose.waitForIdle()
        assertFalse(vm.list.items.first().enabled)
        toggle.performClick()
        compose.waitForIdle()
        assertTrue(vm.list.items.first().enabled)
        assertEquals(listOf(10L, 10L), repo.put)
    }

    @Test fun searchWithoutMatchesShowsNoMatchHint() {
        val repo = FakeRuleRepo()
        val d = DataRulesViewModel(repo, debounceMs = 0).apply { refresh() }
        val c = CategoryRulesViewModel(repo).apply { reload() }
        compose.setContent { TestTheme { RuleManageScreen(d, c, null, {}, {}) } }
        compose.onNodeWithTag(RuleTags.ASSISTANT).assertDoesNotExist()
        d.openSearch(); d.onSearch("98765")
        compose.waitForIdle()
        compose.onNodeWithText("No matching rules").assertExists()
        compose.onNodeWithText("Try another keyword, or create a rule from the Data page").assertExists()
    }

    @Test fun cloudRailPinsAllAndMissingAppsStillHaveWorkingSwitches() {
        val repo = FakeRuleRepo()
        repeat(16) { repo.rules += rule(10 + it, "sample.$it", "system") }
        repeat(15) { repo.rules += rule(40 + it, "a", "system") }
        val missing = rule(30, "missing.wallet", "system").apply { type = "DATA" }
        repo.rules += missing
        repo.missing += missing.app
        val d = DataRulesViewModel(repo).apply { refresh() }
        val c = CategoryRulesViewModel(repo)
        compose.setContent { TestTheme { RuleManageScreen(d, c, null, {}, {}, fixedTab = 0) } }
        val all = compose.onNodeWithTag(RuleTags.app(""))
        all.assertIsSelected()
        compose.onNodeWithTag(RuleTags.count(""), useUnmergedTree = true).assertTextEquals("33")
        compose.onNodeWithText("Notification · A", substring = true).assertIsDisplayed()
        compose.onNodeWithTag(RuleTags.RULES).performScrollToIndex(29)
        compose.waitForIdle()
        assertEquals(33, d.list.items.size)
        compose.onNodeWithTag(RuleTags.app("a")).assertIsDisplayed()
        compose.onNodeWithTag(RuleTags.APP_LIST).performScrollToNode(hasTestTag(RuleTags.app(missing.app)))
        compose.onNodeWithTag(RuleTags.UNINSTALLED).assertIsDisplayed()
        compose.onNodeWithTag(RuleTags.count(missing.app), useUnmergedTree = true).assertTextEquals("1")
        all.assertIsDisplayed()
        compose.onNodeWithTag(RuleTags.app(missing.app)).performClick().assertIsSelected()
        compose.waitForIdle()
        assertEquals(listOf(30), d.list.items.map { it.id })
        compose.onNodeWithTag(RuleTags.edit(30)).assertDoesNotExist()
        compose.onNodeWithTag(RuleTags.delete(30)).assertDoesNotExist()
        compose.onNodeWithTag(RuleTags.enable(30)).performClick()
        compose.onNodeWithTag(RuleTags.auto(30)).performClick()
        compose.waitForIdle()
        assertFalse(missing.enabled)
        assertTrue(missing.autoRecord)
        assertEquals(listOf(30, 30), repo.updated.map { it.id })
        all.performClick().assertIsSelected()
        compose.waitForIdle()
        assertEquals(3, d.list.items.first().id)
        assertEquals(33, d.cloudTotal)
    }

    @Test fun searchAcrossAppsAndSwitchSourcesWithoutLosingFilters() {
        val repo = FakeRuleRepo()
        repo.rules += rule(4, "b", "system").apply { type = "DATA" }
        repo.rules[1].type = "OCR"
        val d = DataRulesViewModel(repo, debounceMs = 0).apply { refresh() }
        val c = CategoryRulesViewModel(repo)
        compose.setContent { TestTheme { RuleManageScreen(d, c, null, {}, {}) } }
        compose.onNodeWithTag(RuleTags.app("a")).performClick()
        compose.onNodeWithTag(RuleTags.SEARCH).performClick()
        compose.field(ListTags.SEARCH).performTextInput("r4")
        compose.onNodeWithTag(RuleTags.app("")).assertIsSelected()
        compose.onNodeWithTag(RuleTags.chip("typeDATA")).performClick()
        compose.onNodeWithText("App · B").assertIsDisplayed()
        compose.onNodeWithTag(RuleTags.chip("creatoruser")).performClick()
        compose.onNodeWithTag(ListTags.SEARCH).assertDoesNotExist()
        compose.onNodeWithTag(RuleTags.chip("type")).assertIsSelected()
        compose.onNodeWithTag(RuleTags.chip("typeOCR")).performClick()
        compose.onNodeWithTag(RuleTags.SEARCH).performClick()
        compose.field(ListTags.SEARCH).performTextInput("r2")
        compose.onNodeWithText("OCR · B").assertIsDisplayed()
        compose.onNodeWithTag(RuleTags.chip("creatorsystem")).performClick()
        compose.onNodeWithTag(RuleTags.chip("typeDATA")).assertIsSelected()
        assertEquals("r4", d.search)
        assertEquals(listOf(4), d.list.items.map { it.id })
        compose.onNodeWithTag(RuleTags.SEARCH).performClick()
        compose.onNodeWithTag(RuleTags.chip("creatoruser")).performClick()
        compose.onNodeWithTag(RuleTags.chip("typeOCR")).assertIsSelected()
        assertEquals("r2", d.search)
        assertEquals(listOf(2), d.list.items.map { it.id })
    }

    @Test fun localAppChipsDisappearAfterConfirmedDeleteAndLastRuleShowsGuide() {
        val repo = FakeRuleRepo()
        val d = DataRulesViewModel(repo).apply { refresh() }
        val c = CategoryRulesViewModel(repo)
        compose.setContent { TestTheme { RuleManageScreen(d, c, null, {}, {}) } }
        compose.onNodeWithTag(RuleTags.chip("creatoruser")).performClick()
        compose.onNodeWithTag(RuleTags.SIDEBAR).assertDoesNotExist()
        compose.onNodeWithTag(RuleTags.LOCAL_APPS).assertIsDisplayed()
        compose.onNodeWithTag(RuleTags.app("b")).performClick()
        compose.onNodeWithText("Notification · B", substring = true).assertIsDisplayed()
        compose.onNodeWithTag(RuleTags.auto(2)).performClick()
        compose.onNodeWithTag(RuleTags.delete(2)).performClick()
        assertTrue(repo.rules.single { it.id == 2 }.autoRecord)
        assertEquals(2, d.localTotal)
        compose.onNodeWithTag(ConfirmTags.OK).performClick()
        compose.onNodeWithTag(RuleTags.LOCAL_APPS).assertDoesNotExist()
        assertEquals("", d.app)
        assertEquals(1, d.localTotal)
        compose.onNodeWithTag(RuleTags.delete(1)).performClick()
        compose.onNodeWithTag(ConfirmTags.OK).performClick()
        compose.onNodeWithText("Create rule", substring = true).assertIsDisplayed()
        assertEquals(0, d.localTotal)
        assertEquals(listOf(3), repo.rules.map { it.id })
    }

    @Test fun tabs() {
        val repo = FakeRuleRepo()
        val d = DataRulesViewModel(repo, debounceMs = 0).apply { refresh() }
        val c = CategoryRulesViewModel(repo).apply { reload() }
        val edits = mutableListOf<String>()
        val route = mutableIntStateOf(0)
        compose.setContent {
            TestTheme {
                RuleManageScreen(d, c, null, { edits += "r${it.id}" }, { edits += "c${it?.id}" }, route.intValue)
            }
        }
        compose.onNodeWithTag(RuleTags.chip("creatorsystem")).assertIsSelected()
        compose.onNodeWithTag(RuleTags.chip("creatoruser")).performClick()
        compose.onNodeWithTag(RuleTags.edit(1)).performClick()
        compose.onNodeWithTag(RuleTags.enable(1)).performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
        assertFalse(repo.rules[0].enabled)
        compose.onNodeWithTag(RuleTags.delete(1)).performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(1, d.pendingDelete?.id)
        compose.onNodeWithTag(ConfirmTags.CANCEL).performClick()
        compose.waitForIdle()
        assertNull(d.pendingDelete)
        assertTrue(repo.rules.any { it.id == 1 })
        // 分段始终有且仅有一个选择，重复点击不再混合两个来源。
        compose.onNodeWithTag(RuleTags.chip("creatoruser")).performClick()
        assertEquals("user", d.creator)
        compose.onNodeWithTag(RuleTags.chip("creatorsystem")).performClick()
        assertEquals("system", d.creator)
        compose.runOnIdle { route.intValue = 1 }
        compose.onNodeWithTag(RuleTags.SEARCH).assertDoesNotExist()
        compose.onNodeWithTag(RuleTags.chip("creatorsystem")).assertDoesNotExist()
        compose.onNodeWithTag(RuleTags.catEdit(11)).performSemanticsAction(SemanticsActions.OnClick)
        compose.onNodeWithTag(RuleTags.ADD).performSemanticsAction(SemanticsActions.OnClick)
        compose.onNodeWithTag(RuleTags.catDown(10)).performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
        assertEquals(listOf(11L, 10L, 12L), c.list.items.map { it.id })
        compose.onNodeWithTag(RuleTags.BATCH).performSemanticsAction(SemanticsActions.OnClick)
        compose.onNodeWithTag(RuleTags.SELECT_ALL).performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(3, c.selected.size)
        assertEquals(listOf("r1", "c11", "cnull"), edits)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class RuleManageDirectoryTest : AppServerTestBase() {
    @Test fun launcherNameAndShortFallbackKeepTheOriginalFilterKeys() = drive {
        val pm = shadowOf(app.packageManager)
        val launcher = ComponentName("demo.installed", "demo.installed.LauncherAlias")
        val info = pm.addActivityIfNotPresent(launcher)
        info.nonLocalizedLabel = "示例出行"
        pm.addOrUpdateActivity(info)
        pm.addIntentFilterForActivity(launcher, IntentFilter(Intent.ACTION_MAIN).apply { addCategory(Intent.CATEGORY_LAUNCHER) })
        // 真机上 com.android.phone 已安装且系统标签常为“电话服务”，目录仍应归名为“短信”。
        val phone = android.content.pm.PackageInfo().apply {
            packageName = "com.android.phone"
            applicationInfo = android.content.pm.ApplicationInfo().apply {
                packageName = "com.android.phone"
                nonLocalizedLabel = "Phone Services"
            }
        }
        pm.installPackage(phone)
        val packages = listOf(launcher.packageName, "com.android.phone", "com.unionpay", "com.example.travel.metro", "sample.wallet.android")
        packages.forEachIndexed { index, pkg -> db.ruleDao().insert(rule(index + 1, pkg, "system")) }
        val apps = RuleManagePage.Repo.apps("system").associateBy { it.pkg }
        assertTrue(apps.getValue(launcher.packageName).installed)
        assertEquals("示例出行", apps.getValue(launcher.packageName).name)
        assertTrue(apps.getValue("com.android.phone").installed)
        assertEquals(app.getString(R.string.rule_app_sms), apps.getValue("com.android.phone").name)
        assertEquals(app.getString(R.string.rule_app_unionpay), apps.getValue("com.unionpay").name)
        assertEquals("Metro", apps.getValue("com.example.travel.metro").name)
        assertEquals("Wallet", apps.getValue("sample.wallet.android").name)
        assertEquals(packages.toSet(), apps.keys)
    }

    @Test fun roomCountsAndPackageLookupRetainUnknownApps() = drive {
        val dao = db.ruleDao()
        val packages = listOf(app.packageName, "com.android.phone", "com.tencent.mm",
            "com.eg.android.AlipayGphone", "sample.unknown", "sample.unknown")
        packages.forEachIndexed { index, pkg -> dao.insert(rule(index + 1, pkg, "system")) }
        dao.insert(rule(7, "sample.unknown", "user"))
        val repo = RuleManagePage.Repo
        val cloud = repo.apps("system").associateBy { it.pkg }
        assertEquals(packages.toSet(), cloud.keys)
        assertTrue(cloud.getValue(app.packageName).installed)
        assertEquals(app.getString(R.string.rule_app_sms), cloud.getValue("com.android.phone").name)
        assertEquals(app.getString(R.string.rule_app_wechat), cloud.getValue("com.tencent.mm").name)
        assertEquals(app.getString(R.string.rule_app_alipay), cloud.getValue("com.eg.android.AlipayGphone").name)
        assertEquals(RuleApp("sample.unknown", "Unknown", 2, false), cloud["sample.unknown"])
        assertEquals(listOf(RuleApp("sample.unknown", "Unknown", 1, false)), repo.apps("user"))
        assertEquals(6, repo.rules("", "", "system", 1, 30, "").size)
        val row = repo.rules("sample.unknown", "", "system", 1, 30, "r5").single()
        row.enabled = false
        row.autoRecord = true
        repo.update(row)
        val stored = repo.rules("sample.unknown", "", "system", 1, 30, "").single { it.id == 5 }
        assertFalse(stored.enabled)
        assertTrue(stored.autoRecord)
    }
}
