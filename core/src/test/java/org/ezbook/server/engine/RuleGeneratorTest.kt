package org.ezbook.server.engine

import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.ezbook.server.agent.RuleChangeExecutor
import org.ezbook.server.agent.RuleChangeValidator
import org.ezbook.server.agent.createRule
import org.ezbook.server.agent.seedDirectory
import org.ezbook.server.constant.BillType
import org.ezbook.server.constant.DataType
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.RuleModel
import org.ezbook.server.rule.LocalRuleCompiler
import org.ezbook.server.rule.LocalRuleSpec
import org.ezbook.server.testing.CoreTestBase
import org.junit.Assert.*
import org.junit.Test

class RuleGeneratorTest : CoreTestBase() {
    @Test fun ignoreWinsThenLocalActionsBeforeNewerCloudRules() = runBlocking<Unit> {
        val pkg = "example.wallet"
        suspend fun add(action: String, regex: String) {
            val spec = LocalRuleSpec(action = action, regex = regex, money = "$1")
            db.ruleDao().insert(RuleModel().apply {
                app = pkg
                creator = "user"
                type = "NOTICE"
                name = action
                systemRuleName = "r_$action"
                struct = LocalRuleCompiler.toStruct(spec, systemRuleName)
                js = LocalRuleCompiler.compile(spec, systemRuleName)
            })
        }
        add("ignore", "广告")
        add("uncertain", """待核 (\d+)""")
        add("record", """实付 (\d+)""")
        db.ruleDao().insert(RuleModel().apply {
            app = pkg
            creator = "system"
            type = "NOTICE"
            name = "cloud"
            systemRuleName = "cloud"
            js = "var cloud = { get() { return { money: 9, uncertain: true }; } };"
        })
        val code = RuleGenerator.data(pkg, DataType.NOTICE)
        JsExecutor().use { js ->
            suspend fun hit(raw: String) = com.google.gson.JsonParser.parseString(js.run(code, raw)).asJsonObject
            assertTrue(hit("广告 待核 20")["ignore"].asBoolean)
            assertTrue(hit("待核 20")["uncertain"].asBoolean)
            assertEquals("record", hit("实付 8")["ruleName"].asString)
            val cloud = hit("其余付款")
            assertEquals("cloud", cloud["ruleName"].asString)
            assertFalse(cloud.has("uncertain"))
        }
    }

    @Test fun originalInputAndOutputContractForCloudRules() = runBlocking<Unit> {
        val common = "var common = {};"
        db.settingDao().set(Setting.JS_COMMON, common)
        val script = "var rule_123 = {get: function(raw){return JSON.parse(raw);}};"
        db.ruleDao().insert(RuleModel().apply {
            app = "com.tencent.mm"
            type = "NOTICE"
            name = "微信支付"
            systemRuleName = "rule_123"
            js = script
            enabled = true
            creator = "system"
        })
        val code = RuleGenerator.data("com.tencent.mm", DataType.NOTICE, "system")
        assertTrue(code.startsWith(common + "\n" + script + "\n"))
        assertTrue(code.contains("""window.rules = [{"name":"微信支付","obj":rule_123}];"""))
        assertTrue(code.contains("window.data = data;"))
        assertTrue(code.contains("result = rule.obj.get(data);"))
        assertTrue(code.contains("result.ruleName = rule.name;"))
        assertTrue(code.contains("print(JSON.stringify(result));"))
        val raw = """{"money":18.5,"remark":"商户's 🥣"}"""
        val parsed = com.google.gson.JsonParser.parseString(JsExecutor().run(code, raw)).asJsonObject
        assertEquals("微信支付", parsed["ruleName"].asString)
        assertEquals("商户's 🥣", parsed["remark"].asString)
        assertEquals(18.5, parsed["money"].asDouble, 0.0)
        assertEquals("", RuleGenerator.data("com.tencent.mm", DataType.NOTICE, "user"))
        assertEquals("", RuleGenerator.data("com.tencent.mm", DataType.DATA, "system"))
    }

    @Test fun categoryReceivesOriginalCloudParametersAfterCustomRules() = runBlocking<Unit> {
        val cloud = "var category = {};"
        db.settingDao().set(Setting.JS_CATEGORY, cloud)
        val js = RuleGenerator.category()
        assertTrue(js.contains("var window = JSON.parse(data);"))
        assertTrue(js.indexOf("getCategory(") in 0 until js.indexOf(cloud))
        assertTrue(js.replace(" ", "").contains(
            "category.get(window.money,window.type,window.shopName,window.shopItem,window.time,window.ruleName)"
        ))
    }

    @Test fun cloudDataSurvivesTrailingCommentsAndCustomCategoryExceptions() = runBlocking<Unit> {
        db.settingDao().set(Setting.JS_COMMON, "var common = {}; // trailing")
        for (id in 1..2) db.ruleDao().insert(RuleModel().apply {
            app = "com.example"
            type = "NOTICE"
            name = "test"
            systemRuleName = "rule_$id"
            js = "var rule_$id = { get:function(){return {money:$id};} }; // comment"
            enabled = true
        })
        suspend fun execute(script: String): String {
            val actual = JsExecutor().run(script, "{}")
            val reference = org.ezbook.server.agent.hostJs.evaluate(
                "var output=''; function print(s){output+=String(s)}\n" + script + "\noutput", "{}")
            assertEquals(reference, actual)
            return actual
        }
        assertTrue(execute(RuleGenerator.data("com.example", DataType.NOTICE)).contains("money"))
        db.settingDao().set(Setting.JS_CATEGORY, "var category={get:function(){return {category:'cloud'}}};")
        suspend fun addRule(priority: Int, body: String) {
            db.categoryRuleDao().insert(org.ezbook.server.db.model.CategoryRuleModel().apply {
                js = body
                sort = priority
                enabled = true
            })
        }
        addRule(0, "throw new Error(); // comment")
        assertTrue(execute(RuleGenerator.category()).contains("cloud"))
        db.settingDao().set(Setting.JS_CATEGORY, "var category={get:function(){}};")
        assertEquals("", execute(RuleGenerator.category()))
        addRule(1, "return {category:'local'}; // comment")
        assertTrue(execute(RuleGenerator.category()).contains("local"))
    }

    @Test fun printAcceptsQuickJsValuesWithoutCastingUndefinedOrObjectsToStrings() = runBlocking {
        val js = JsExecutor()
        assertEquals("undefined null 18 ok [object Object]", js.run(
            "print(undefined, null, 18, 'ok', {}); ({money: 123})"
        ))
        assertEquals("firstsecond", js.run("print('first'); print('second'); 'ignored'"))
        assertEquals("returned", js.run("'returned'"))
        assertEquals("", js.run("123"))
    }

    @Test fun onlyIdentifiersAreInterpolatedAndRuleLookingNamesStayQuoted() = runBlocking<Unit> {
        for (identifier in listOf("R_custom", "wrong();", "let", "bad-name", "1rule", "ok_2")) {
            db.ruleDao().insert(RuleModel().apply {
                app = "example"
                type = "NOTICE"
                creator = "user"
                systemRuleName = identifier
                name = "rule_531"
                js = "/* $identifier */"
            })
        }
        val script = RuleGenerator.data("example", DataType.NOTICE)
        assertTrue(script.contains("""{"name":"rule_531","obj":R_custom}"""))
        assertTrue(script.indexOf("/* ok_2 */") < script.indexOf("/* R_custom */"))
        for (invalid in listOf("wrong();", "let", "bad-name", "1rule")) assertFalse(script.contains("/* $invalid */"))
    }

    @Test fun assistantPreviewAndInstalledCategoryUseTheSameNativeEngine() = runBlocking<Unit> {
        db.seedDirectory()
        db.billInfoDao().insert(BillInfoModel(
            type = BillType.Expend, time = System.currentTimeMillis() - 1_000,
            money = 16.0, bookName = "日常", shopName = "咖啡店", cateName = "原分类",
        ))
        val validator = RuleChangeValidator(db)
        val plan = validator.propose("按商户分类", listOf(createRule()))
        val impact = plan.changes.single().impact
        assertEquals(1, impact.hits)
        assertEquals(1, impact.categoryChanges)
        assertTrue(db.categoryRuleDao().loadEnabled().isEmpty())
        RuleChangeExecutor(db, validator).apply(plan, setOf(1))
        val data = """{"money":16,"type":"Expend","shopName":"咖啡店"}"""
        val result = JsExecutor().run(RuleGenerator.category(), data)
        assertEquals("餐饮 - 饮品", com.google.gson.JsonParser.parseString(result).asJsonObject["category"].asString)
    }

    @Test fun jsBudgetUsesElapsedTimeAndTheParentJob() = runBlocking {
        val js = JsExecutor()
        val started = System.nanoTime()
        val error = js.debug("while(true){}")
        val elapsed = (System.nanoTime() - started) / 1_000_000
        assertTrue(error, "3 秒" in error)
        assertTrue("timeout took $elapsed ms", elapsed in 2_800..8_000)
        val job = launch { js.run("for(;;){}") }
        delay(150)
        assertTrue(job.isActive)
        withTimeout(2_000) { job.cancelAndJoin() }
        assertTrue(job.isCancelled)
        assertEquals("next", js.run("'next'"))
    }

    @Test fun isolateAndPreflightNeverInstallPrintOrShareUserGlobals() = runBlocking {
        val js = JsExecutor()
        js.compileOnly("throw Error('never executed'); while(true){}")
        assertTrue(runCatching { js.compileOnly("const invalid = ;") }.isFailure)
        val data = "a'\\\n\"; throw Error('not code'); //"
        assertEquals(data, js.run("globalThis.userValue = 1; data", data))
        assertEquals("undefined:undefined:$data",
            js.evaluateIsolated("typeof print + ':' + typeof userValue + ':' + data", data))
    }

    @Test fun realSyntaxLocationsAndErrorsDoNotRevealSourceOrBillText() = runBlocking {
        val js = JsExecutor()
        val error = js.debug("const secret = 'synthetic-marker';\nconst bad = ;")
        assertTrue(error, "SyntaxError" in error && "bill.js:2" in error)
        assertFalse("synthetic-marker" in error)
        val runtime = js.debug("const s = 'merchant';\nthrow new TypeError(s)")
        assertTrue(runtime, "TypeError" in runtime && "bill.js:2" in runtime)
        assertFalse("merchant" in runtime)
    }

    @Test fun nativeMemoryStackAndPrintLimitsKeepTheNextRuntimeUsable() = runBlocking {
        val js = JsExecutor()
        val oom = js.debug("new ArrayBuffer(48*1024*1024); 'out of budget'")
        assertTrue(oom, "内存不足" in oom)
        val overflow = js.debug("print('a'.repeat(1048576)); print('b')")
        assertTrue(overflow, "1 MiB" in overflow)
        assertTrue("1 MiB" in js.debug("print('收'.repeat(350000))"))
        assertEquals(1048576, js.run("print('a'.repeat(1048576))").length)
        assertTrue(js.debug("function recur(){return 1+recur()}; recur()").startsWith("JS 执行失败"))
        assertEquals("ok", js.run("'ok'"))
    }
}
