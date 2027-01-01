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

package net.ankio.auto.ui.screen.ruleedit

import android.app.Application
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import com.google.gson.JsonObject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import net.ankio.auto.R
import net.ankio.auto.testing.MainDispatcherRule
import net.ankio.auto.testing.TestTheme
import org.ezbook.server.constant.DataType
import org.ezbook.server.db.model.AppDataModel
import org.ezbook.server.db.model.RuleModel
import org.ezbook.server.rule.LocalRuleCompiler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private const val FORM = """{"name":"N","systemRuleName":"rule_1","regex":"(\\d+)","type":"Expend","money":"$1","shopName":"","shopItem":"","accountNameFrom":"","accountNameTo":"","fee":"","currency":"CNY","time":"","testData":"pay 12"}"""

private class FakeRepo : RuleEditRepository {
    val saved = mutableListOf<RuleModel>()
    var runResult = "{\"money\":\"12\"}"
    var ai: JsonObject? = JsonObject().apply { addProperty("regex", "x") }
    var lastJs = ""
    var failSave = false
    var blocked: CompletableDeferred<Unit>? = null
    var requests = 0
    override suspend fun save(rule: RuleModel) { check(!failSave); saved += rule }
    override suspend fun run(js: String): String {
        requests++
        lastJs = js
        blocked?.await()
        return runResult
    }
    override suspend fun aiRegex(testData: String, existingRegex: String): JsonObject? {
        requests++
        blocked?.await()
        return ai
    }
}

class RuleEditV3ViewModelTest {
    @get:Rule val main = MainDispatcherRule()

    @Test fun chosenActionSurvivesAiRefillPreviewAndReopeningWithoutAutoRecording() {
        val repo = FakeRepo().apply {
            ai = RuleJsBuilder.parseForm("""{"action":"ignore","autoRecord":"true","regex":"(\\d+)"}""")
        }
        val events = mutableListOf<RuleEditEvent>()
        val vm = RuleEditV3ViewModel(RuleModel().apply { creator = "user"; autoRecord = true; struct = FORM },
            repo) { events += it }
        val scripts = mutableListOf<String>()
        vm.onWebReady { scripts += it }
        vm.selectAction("uncertain")
        assertEquals("webviewCallback.setAction('uncertain')", scripts.last())
        vm.ai(FORM)
        val fields = RuleJsBuilder.parseForm(scripts.last().removePrefix("webviewCallback.setData(").removeSuffix(")"))!!
        assertEquals("uncertain", fields["action"].asString)
        assertTrue(!fields.has("autoRecord"))
        vm.test(FORM)
        assertTrue("uncertain: true" in repo.lastJs)
        assertTrue((events.last() as RuleEditEvent.Result).uncertain)
        val form = RuleJsBuilder.parseForm(FORM)!!.apply { addProperty("autoRecord", "true") }
        vm.save(form.toString())
        val row = repo.saved.single()
        assertTrue(LocalRuleCompiler.isUncertain(row))
        assertTrue(!row.autoRecord && !RuleJsBuilder.parseForm(row.struct)!!["autoRecord"].asBoolean)
        val reopened = RuleEditV3ViewModel(row, repo)
        assertEquals("uncertain", reopened.action)
        reopened.selectAction("record")
        reopened.save(form.toString())
        assertTrue(repo.saved.last().autoRecord)
        assertTrue("uncertain: true" !in repo.saved.last().js)
    }

    @Test fun aiFinishingDuringWebRecreationRefillsTheNewFormOnce() {
        val gate = CompletableDeferred<Unit>()
        val repo = FakeRepo().apply { blocked = gate }
        val vm = RuleEditV3ViewModel(RuleModel().apply { struct = FORM }, repo)
        val old = mutableListOf<String>()
        vm.onWebReady { old += it }
        val draft = RuleJsBuilder.parseForm(FORM)!!.apply { addProperty("name", "早餐规则") }
        vm.ai(draft.toString())
        vm.onWebReleased()
        vm.ai(FORM)
        vm.test(FORM)
        assertEquals(1, repo.requests)
        gate.complete(Unit)
        assertEquals(null, vm.busy)
        assertEquals(1, old.size)
        val restored = mutableListOf<String>()
        vm.onWebReady { restored += it }
        val fields = RuleJsBuilder.parseForm(restored.single().removePrefix("webviewCallback.setData(").removeSuffix(")"))!!
        assertEquals("x", fields["regex"].asString)
        assertEquals("pay 12", fields["testData"].asString)
        assertEquals("早餐规则", fields["name"].asString)
        assertEquals("rule_1", fields["systemRuleName"].asString)
        assertEquals("record", fields["action"].asString)
        vm.onWebReleased()
        vm.onWebReady { restored += it }
        assertEquals(old.single(), restored.last())
        assertTrue(repo.saved.isEmpty())
    }

    @Test fun runningTestAlsoBlocksAnotherTestOrGeneration() {
        val gate = CompletableDeferred<Unit>()
        val repo = FakeRepo().apply { blocked = gate }
        val vm = RuleEditV3ViewModel(RuleModel(), repo)
        vm.test(FORM)
        vm.test(FORM)
        vm.ai(FORM)
        assertEquals(1, repo.requests)
        assertEquals(R.string.js_executing, vm.busy)
        gate.complete(Unit)
        vm.ai(FORM)
        assertEquals(2, repo.requests)
    }

    @Test fun builder() {
        val r = RuleJsBuilder.newRule(AppDataModel().apply { app = "com.a"; type = DataType.NOTICE }, "T", 5)
        assertEquals("rule_5", r.systemRuleName)
        assertTrue(r.struct.contains("\"testData\":\"T\""))
        val f = RuleJsBuilder.parseForm(FORM)!!
        val js = RuleJsBuilder.ruleJs(f)
        assertTrue(js.contains("let rule_1 = {") && js.contains("new RegExp(\"(\\\\d+)\")"))
        assertTrue(RuleJsBuilder.executableJs("rule_1", "a\"b", js).contains("window.data = \"a\\\"b\";"))
        assertEquals("{\n  \"a\": 1\n}", RuleJsBuilder.pretty("{\"a\":1}"))
        assertEquals("{bad", RuleJsBuilder.pretty("{bad"))
    }

    @Test fun generatedRuleRunsWithQuotedTextAndTwoDigitGroups() {
        val f = RuleJsBuilder.parseForm(FORM)!!
        val literal = "'; throw Error(1); //\\\"\n\u2028\u2029"
        f.addProperty("regex", "^'(1)(2)(3)(4)(5)(6)(7)(8)(9)(10)(x)?$")
        f.addProperty("money", "$10")
        f.addProperty("shopName", "$1/$10/$11")
        for (name in listOf("type", "shopItem", "accountNameFrom", "accountNameTo", "fee", "currency", "time")) {
            f.addProperty(name, literal)
        }
        val source = RuleJsBuilder.ruleJs(f) + "\nconsole.log(JSON.stringify(rule_1.get(\"'12345678910\")))"
        val node = ProcessBuilder("node", "-e", source).start()
        val result = node.inputStream.bufferedReader().use { it.readText() }
        assertEquals(0, node.waitFor())
        val bill = RuleJsBuilder.parseForm(result)!!
        assertEquals("1/10/", bill["shopName"].asString)
        assertEquals("10", bill["money"].asString)
        for (name in listOf("type", "shopItem", "accountNameFrom", "accountNameTo", "currency", "timeText"))
            assertEquals(literal, bill[name].asString)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun ignoreRemainsIgnoreWhenTheEditorReturnsLegacyFields() = runTest {
        val repo = FakeRepo()
        val draft = RuleModel().apply {
            creator = "user"
            struct = """{"action":"ignore","systemRuleName":"rule_1"}"""
        }
        val vm = RuleEditV3ViewModel(draft, repo) {}
        vm.save("""{"systemRuleName":"rule_1","name":"消息过滤","regex":"通知摘要"}""")
        advanceUntilIdle()
        val saved = repo.saved.single()
        assertTrue(org.ezbook.server.rule.LocalRuleCompiler.isIgnore(saved))
        assertTrue("ignore: true" in saved.js && !saved.autoRecord)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun failedEditKeepsDraftAndDoesNotNavigateUntilSaved() = runTest {
        val repo = FakeRepo().apply { failSave = true }
        val events = mutableListOf<RuleEditEvent>()
        val draft = RuleModel().apply { id = 42 }
        val vm = RuleEditV3ViewModel(draft, repo) { events += it }
        vm.save(FORM)
        advanceUntilIdle()
        assertEquals(RuleEditEvent.Toast(R.string.rule_update_not_saved), events.single())
        assertEquals("N", draft.name)
        repo.failSave = false
        vm.save(draft.struct)
        advanceUntilIdle()
        assertEquals(RuleEditEvent.Saved, events.last())
    }

    @Test fun identifierMatchesCoreAndRuntimeErrorCanReachDebugger() {
        for (key in listOf("规则_1", "rule_1", "class", "a-b", "x;")) {
            val form = RuleJsBuilder.parseForm(FORM)!!.apply { addProperty("systemRuleName", key) }
            val script = runCatching { RuleJsBuilder.ruleJs(form) }
            assertEquals(org.ezbook.server.engine.RuleGenerator.validIdentifier(key), script.isSuccess)
        }
        val executable = RuleJsBuilder.executableJs("r", "T", "const r = { get() { throw Error(); } }")
        assertTrue("catch" !in executable)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun repeatedSaveOnlyCommitsOnceAndReleasesScript() = runTest {
        val repo = FakeRepo()
        val events = mutableListOf<RuleEditEvent>()
        val vm = RuleEditV3ViewModel(RuleModel(), repo) { events += it }
        vm.onWebReady {}
        vm.onWebReleased()
        assertEquals(null, vm.runJs)
        repeat(2) { vm.save(FORM) }
        advanceUntilIdle()
        assertEquals(1, repo.saved.size)
        assertEquals(1, events.count { it == RuleEditEvent.Saved })
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun actions() = runTest {
        val repo = FakeRepo(); val events = mutableListOf<RuleEditEvent>(); val js = mutableListOf<String>()
        val vm = RuleEditV3ViewModel(RuleModel().apply { struct = "{}" }, repo) { events += it }
        vm.onWebReady { js += it }
        assertEquals("webviewCallback.setData({})", js[0])
        vm.save("null")
        assertEquals(RuleEditEvent.Toast(R.string.error_text), events.removeAt(0))
        vm.test(FORM); advanceUntilIdle()
        assertTrue(repo.lastJs.contains("rule_1"))
        assertTrue((events.removeAt(0) as RuleEditEvent.Result).text.contains("\"money\": \"12\""))
        vm.ai(FORM); advanceUntilIdle()
        assertTrue(js[1].contains("\"testData\":\"pay 12\""))
        events.clear()
        vm.save(FORM); advanceUntilIdle()
        assertEquals("N", repo.saved.single().name)
        assertEquals(RuleEditEvent.Saved, events.last())
        repo.ai = JsonObject().apply { addProperty("error", "bad") }
        vm.ai(FORM); advanceUntilIdle()
        assertEquals(RuleEditEvent.Toast(R.string.rule_ai_generate_failed_with_reason, "bad"), events.last())
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class RuleEditV3ScreenTest {
    @get:Rule val main = MainDispatcherRule()
    @get:Rule val compose = createComposeRule()

    @Test @Config(qualifiers = "zh-rCN-w320dp-h640dp")
    fun actionsSwitchInBothDirectionsAndIgnoreSavesWithoutMoney() {
        val repo = FakeRepo()
        val vm = RuleEditV3ViewModel(RuleModel().apply { creator = "user"; struct = FORM }, repo)
        compose.setContent { TestTheme {
            RuleEditV3Screen(vm, {}, {
                if (it == RuleEditAction.SAVE) vm.save("""{"systemRuleName":"rule_1","regex":"活动广告"}""")
            }, showWeb = false)
        } }
        fun tab(key: String) = compose.onNodeWithTag(RuleEditTags.action(key))
        tab("record").assertIsSelected()
        tab("uncertain").performClick().assertIsSelected()
        compose.onNodeWithTag(RuleEditTags.MANUAL).assertIsDisplayed()
        tab("ignore").performClick().assertIsSelected()
        compose.onNodeWithTag(RuleEditTags.MANUAL).assertDoesNotExist()
        tab("record").performClick().assertIsSelected()
        tab("ignore").performClick()
        compose.onNodeWithTag(RuleEditTags.SAVE).performClick()
        compose.runOnIdle { assertTrue(LocalRuleCompiler.isIgnore(repo.saved.single())) }
    }

    @Test fun toolbar() {
        val vm = RuleEditV3ViewModel(RuleModel(), FakeRepo()) {}
        val acts = mutableListOf<RuleEditAction>()
        compose.setContent { TestTheme { RuleEditV3Screen(vm, {}, { acts += it }, showWeb = false) } }
        listOf(RuleEditTags.RUN, RuleEditTags.SAVE, RuleEditTags.AI).forEach {
            compose.onNodeWithTag(it).performSemanticsAction(SemanticsActions.OnClick)
        }
        assertEquals(listOf(RuleEditAction.RUN, RuleEditAction.SAVE, RuleEditAction.AI), acts)
    }
}
