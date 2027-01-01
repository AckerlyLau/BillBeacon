package org.ezbook.server.analysis

import org.ezbook.server.tools.*

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import com.google.gson.Gson
import net.ankio.auto.http.api.YiMuMcpAPI
import org.ezbook.server.ai.tools.AssetTool
import org.ezbook.server.ai.tools.CategoryTool
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.constant.DataType
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.model.AssetsModel
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.BookNameModel
import org.ezbook.server.db.model.CategoryMapModel
import org.ezbook.server.db.model.CategoryModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.db.model.RuleModel
import org.ezbook.server.db.model.SettingModel
import org.ezbook.server.engine.JsExecutor
import org.ezbook.server.rule.LocalRuleCompiler
import org.ezbook.server.rule.LocalRuleSpec
import org.ezbook.server.analysis.AnalysisParams
import org.ezbook.server.ledger.yimu.AutoMergeSummary
import org.ezbook.server.ledger.yimu.FakeYiMuMcpServer
import org.ezbook.server.ledger.yimu.YiMuMcpClient
import org.ezbook.server.ledger.yimu.YiMuReviewPipeline
import org.ezbook.server.ledger.yimu.queryResponse
import org.ezbook.server.testing.CoreTestBase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** 规则 -> AI 兜底 -> 分类 -> 入库 -> 去重 全流程（JS 引擎以假实现替代） */
class BillServicePipelineTest : CoreTestBase() {
    private val ai = MockWebServer()

    /** 含规则标记的代码返回该账单；分类等其他 JS 返回空对象 */
    private class FakeJs(var bill: String) : JsExecutor() {
        override suspend fun run(code: String, data: String): String =
            when {
                code.contains("/*RULE_MARK*/") && data.contains("已支付") -> bill
                data.contains("银行短信 微信") && data.contains("巷口豆浆") ->
                    """{"category":"早餐","remark":"两路已核对"}"""
                else -> "{}"
            }
    }

    private val js = FakeJs("")

    private fun set(key: String, v: String) = runBlocking {
        db.settingDao().insert(SettingModel().apply { this.key = key; value = v })
    }

    @Before fun aiOn() {
        // 队列为空时立即返回 404，避免被意外的 AI 请求阻塞
        (ai.dispatcher as okhttp3.mockwebserver.QueueDispatcher).setFailFast(true)
        ai.start()
        set(Setting.FEATURE_AI_AVAILABLE, "true")
        set(Setting.AI_BILL_RECOGNITION, "true")
        set(Setting.AI_CATEGORY_RECOGNITION, "false")
        set(Setting.API_PROVIDER, "ChatGPT")
        set(Setting.API_URI, ai.url("/v1").toString())
        org.ezbook.server.runtime.CoreRuntime.setApiKeyProvider { "" }
        set(Setting.API_MODEL, "m")
        runBlocking {
            db.ruleDao().insert(RuleModel().apply {
                app = "com.tencent.mm"; type = "NOTICE"; name = "微信支付"; systemRuleName = "rule_1"
                js = "/*RULE_MARK*/"; creator = "system"; enabled = true
            })
        }
    }

    @After fun stopAi() = ai.shutdown()

    private fun analyze(pkg: String, data: String) = runBlocking {
        BillService(db, jsExecutor = js).analyze(AnalysisParams(pkg, "NOTICE", false, data), app)
    }

    private val now get() = System.currentTimeMillis()

    @Test fun uncertainRuleCapturesDraftWithoutGuessingAndChecksTheMirrorAfterCommit() = runBlocking<Unit> {
        set(Setting.AI_CATEGORY_RECOGNITION, "true")
        db.bookNameDao().insertOrReplace(BookNameModel().apply { remoteId = "d"; name = "常用账本" })
        val bank = "example.bank"
        val spec = LocalRuleSpec(name = "卡片动账", app = bank, action = "uncertain",
            regex = """尾号(\d{4})支出(\d+)""", money = "$2", accountNameFrom = "储蓄卡$1")
        db.ruleDao().insert(RuleModel().apply {
            app = bank; type = spec.type; name = spec.name; systemRuleName = "card_notice"
            creator = "user"; enabled = true; autoRecord = true // 模拟旧设置批量开启自动记录
            struct = LocalRuleCompiler.toStruct(spec, systemRuleName)
            js = LocalRuleCompiler.compile(spec, systemRuleName)
        })
        val checked = mutableListOf<Long>()
        val previous = BillService.reconcileUncertain
        try {
            BillService.reconcileUncertain = { id ->
                checked.add(id)
                org.ezbook.server.ledger.yimu.reconcileUncertainMirror(id, 0L)
            }
            BillService(db).use { service ->
                suspend fun capture(amount: Int) = service.analyze(AnalysisParams(bank, "NOTICE", false,
                    """{"text":"尾号4321支出$amount"}"""), app).data!!.billInfoModel
                val draft = capture(38)
                assertEquals(BillState.Wait2Edit, draft.state)
                assertTrue(draft.isUncertain())
                assertFalse(draft.auto)
                assertEquals("储蓄卡4321", draft.accountNameFrom)
                assertEquals("常用账本", draft.bookName)
                assertEquals("其他", draft.cateName)
                assertEquals("uncertain", draft.decisionTrace().method)
                assertEquals(draft, db.billInfoDao().queryId(draft.id))

                db.externalBillDao().insert(ExternalBillModel(source = "yimu_mcp", remoteId = "204",
                    type = "transfer", money = 51.0, time = now, bookName = draft.bookName, reviewState = "reviewed"))
                val resolved = capture(51)
                assertEquals(listOf(draft.id, resolved.id), checked)
                assertFalse(resolved.isUncertain())
                assertEquals(BillState.Synced, resolved.state)
                assertEquals(resolved, db.billInfoDao().queryId(resolved.id))
                assertEquals(0, ai.requestCount)
            }
        } finally {
            BillService.reconcileUncertain = previous
        }
    }

    @Test fun realQuickJsIgnorePrecedesBothRecordSourcesAndKeepsMatchedRawData() = runBlocking<Unit> {
        val pkg = "example.notifications"
        suspend fun add(key: String, spec: LocalRuleSpec, source: String) = RuleModel().apply {
            app = pkg
            type = spec.type
            name = spec.name
            creator = source
            systemRuleName = key
            struct = LocalRuleCompiler.toStruct(spec, key)
            js = LocalRuleCompiler.compile(spec, key)
            id = db.ruleDao().insert(this).toInt()
        }
        val ignore = add("skip_1", LocalRuleSpec(name = "消息过滤", action = "ignore", regex = "text:活动提醒"), "user")
        val broad = LocalRuleSpec(name = "普通识别", regex = """提醒 (\d+)""", money = "$1")
        add("pay_1", broad, "user")
        add("pay_2", broad, "system")

        BillService(db).use { service ->
            suspend fun analyzeRaw(text: String) =
                service.analyze(AnalysisParams(pkg, "NOTICE", false, """{"text":"$text"}"""), app)
            val blocked = analyzeRaw("活动提醒 15")
            assertEquals(BillService.CODE_RULE_IGNORED, blocked.code)
            assertEquals("通知·消息过滤", blocked.msg)
            assertNull(blocked.data)
            val source = db.dataDao().load(10, 0, "", null, null, null).single()
            assertTrue(source.match)
            assertEquals(blocked.msg, source.rule)
            assertTrue(db.billInfoDao().getBillsByTimeRange(0, Long.MAX_VALUE).isEmpty())

            ignore.enabled = false
            db.ruleDao().update(ignore)
            assertEquals(16.0, analyzeRaw("活动提醒 16").data!!.billInfoModel.money, 0.0)
            assertEquals(0, ai.requestCount)
        }
    }

    @Test fun disabledMatchReturnsItsNameWithoutCreatingABillOrCallingAi() = runBlocking<Unit> {
        set(Setting.RULE_MATCH_INCLUDE_DISABLED, "true")
        val spec = LocalRuleSpec(name = "停用的支付规则", regex = "示例付款", money = "8")
        db.ruleDao().insert(RuleModel().apply {
            app = "example.disabled"
            type = spec.type
            name = spec.name
            creator = "user"
            enabled = false
            systemRuleName = "disabled_1"
            js = LocalRuleCompiler.compile(spec, systemRuleName)
        })
        val result = BillService(db).use {
            it.analyze(AnalysisParams("example.disabled", "NOTICE", false, """{"text":"示例付款"}"""), app)
        }
        assertEquals(BillService.CODE_RULE_DISABLED, result.code)
        assertEquals("通知·停用的支付规则", result.msg)
        assertNull(result.data)
        val source = db.dataDao().load(10, 0, "", null, null, null).single()
        assertTrue(source.match)
        assertEquals(result.msg, source.rule)
        assertTrue(db.billInfoDao().getBillsByTimeRange(0, Long.MAX_VALUE).isEmpty())
        assertEquals(0, ai.requestCount)
    }

    @Test fun noMatchingRuleStillReturnsNotFound() {
        set(Setting.FEATURE_AI_AVAILABLE, "false")
        val result = analyze("example.unmatched", """{"text":"ordinary notice"}""")
        assertEquals(404, result.code)
        assertNull(result.data)
        assertFalse(runBlocking { db.dataDao().load(10, 0, "", null, null, null).single().match })
    }

    @Test fun ruleMatchSavesBillWithoutCallingAi() {
        set(Setting.RULE_VERSION, "demo-rule-v2")
        js.bill = """{"type":"Expend","money":23.4,"shopName":"星巴克","channel":"微信","time":$now}"""
        val r = analyze("com.tencent.mm", """{"title":"微信支付","text":"已支付¥23.40","t":$now}""")
        assertEquals(200, r.code)
        val bill = r.data!!.billInfoModel
        assertEquals(23.4, bill.money, 0.0)
        assertEquals("星巴克", bill.shopName)
        assertEquals(0, ai.requestCount)
        assertEquals(1, runBlocking { db.billInfoDao().getBillsByTimeRange(0, Long.MAX_VALUE) }.size)
        // 原始数据被记录且标记命中
        val data = runBlocking { db.dataDao().load(10, 0, "", null, null, null) }.single()
        assertEquals(true, data.match)
        assertEquals("demo-rule-v2", data.version)
        assertEquals(data.id, bill.appDataId)
        assertEquals(data.id, runBlocking { db.billInfoDao().queryId(bill.id) }!!.appDataId)
        assertEquals("", bill.syncError)
    }

    @Test fun mergedNotificationsKeepIndependentSourcesAndTheFirstParentLink() = runBlocking<Unit> {
        set(Setting.AUTO_GROUP, "true")
        val at = now
        suspend fun record(channel: String): BillInfoModel {
            js.bill = """{"type":"Expend","money":8,"channel":"$channel","time":$at}"""
            val raw = """{"text":"已支付","title":"$channel","t":$at}"""
            val result = BillService(db, jsExecutor = js).analyze(AnalysisParams("com.tencent.mm", "NOTICE", false, raw), app)
            val bill = result.data!!.billInfoModel
            assertEquals(raw, db.dataDao().byId(bill.appDataId)?.data)
            return bill
        }
        val first = record("银行")
        val second = record("支付")
        assertEquals(first.id, second.groupId)
        assertEquals(false, first.appDataId == second.appDataId)
        assertEquals(first.appDataId, db.billInfoDao().queryId(first.id)!!.appDataId)
        assertEquals(second.appDataId, db.billInfoDao().queryGroup(first.id).single().appDataId)
        assertEquals(0, ai.requestCount)
    }

    @Test fun lateSmsCannotReplaceMerchantAndItemWithThePaymentChannel() = runBlocking<Unit> {
        set(Setting.AUTO_GROUP, "true")
        set(Setting.NOTE_FORMAT, "【商户名称】 - 【商品名称】")
        db.ruleDao().insert(RuleModel().apply {
            app = "com.android.phone"; type = "NOTICE"; name = "短信"; systemRuleName = "sms"
            js = "/*RULE_MARK*/"; creator = "system"; enabled = true
        })
        val parent = BillInfoModel(app = "com.tencent.mm", channel = "微信", auto = true, time = now,
            state = BillState.Edited, type = BillType.Expend, money = 17.0,
            shopName = "示例咖啡", shopItem = "拿铁", remark = "示例咖啡 - 拿铁")
        val id = db.billInfoDao().insert(parent)
        js.bill = """{"type":"Expend","money":17,"shopName":"微信支付","channel":"银行短信","time":${parent.time + 500}}"""
        val child = analyze("com.android.phone", """{"text":"已支付17元"}""").data!!.billInfoModel
        assertEquals(id, child.groupId)
        assertEquals(parent.remark, db.billInfoDao().queryId(id)!!.remark)
        assertEquals(0, ai.requestCount)
    }

    @Test fun wechatAfterBlockedSmsRerunsRulesOnlyForAnAutomaticParent() = runBlocking<Unit> {
        db.seedExpenseBook("日常", "早餐", "其他")
        set(Setting.AUTO_GROUP, "true")
        val dao = db.billInfoDao()
        for (auto in listOf(true, false)) {
            val amount = if (auto) 13 else 14
            val parent = BillInfoModel(app = "com.android.phone", auto = auto, channel = "银行短信", time = now,
                state = BillState.Edited, type = BillType.Expend, money = amount.toDouble(),
                shopName = "财付通", cateName = if (auto) "其他" else "出行", remark = "已有备注",
                accountNameFrom = "招商银行(1234)", syncError = "待重试")
            val id = dao.insert(parent)
            js.bill = """{"type":"Expend","money":$amount,"channel":"微信","time":${parent.time+1000},"shopName":"巷口豆浆","shopItem":"豆浆"}"""
            val data = """{"text":"已支付","title":"微信支付","amount":$amount}"""
            val child = BillService(db, jsExecutor = js).analyze(
                AnalysisParams("com.tencent.mm", "NOTICE", false, data), app).data!!.billInfoModel
            assertEquals(id, child.groupId)
            val saved = dao.queryId(id)!!
            assertEquals(if (auto) "早餐" else "出行", saved.cateName)
            assertEquals(if (auto) "两路已核对" else "已有备注", saved.remark)
            assertEquals(if (auto) "巷口豆浆" else "财付通", saved.shopName)
            assertEquals(parent.accountNameFrom, saved.accountNameFrom)
            assertEquals(parent.syncError, saved.syncError)
        }
        assertEquals(0, ai.requestCount)
    }

    private suspend fun prepareGroupedPayment(): ExternalBillModel {
        set(Setting.AUTO_GROUP, "true")
        set(Setting.AI_ASSET_MAPPING, "false")
        set(Setting.DEFAULT_BOOK_NAME, "日常")
        db.bookNameDao().insertOrReplace(BookNameModel().apply { remoteId = "10"; name = "日常" })
        for ((index, label) in listOf("其他", "餐饮").withIndex()) {
            db.categoryDao().insert(CategoryModel().apply {
                remoteId = (index + 1).toString()
                remoteBookId = "10"
                name = label
                type = BillType.Expend
            })
        }
        return ExternalBillModel(source = "yimu_mcp", remoteId = "1001", type = "expense", time = now,
            money = 15.0, account = "储蓄卡1234", category = "其他", bookName = "日常", remark = "示例小店")
    }

    @Test fun originalAiCategoryStillNeedsReviewAfterAnUnclassifiedNotificationJoins() = runBlocking<Unit> {
        val row = prepareGroupedPayment()
        set(Setting.AI_CATEGORY_RECOGNITION, "true")
        enqueueAi("""{"type":"Expend","money":15,"shopName":"示例小店","cateName":"餐饮","channel":"银行短信"}""")
        enqueueAi("餐饮")
        val first = analyze("com.android.phone", """{"text":"示例小店消费15元"}""").data!!.billInfoModel
        assertTrue(first.generateByAi())
        assertEquals("ai", first.decisionTrace().method)
        // 通知本身没有有效分类，合并后的父单重新按完整信息分类。
        enqueueAi("其他")
        enqueueAi("餐饮")
        js.bill = """{"type":"Expend","money":15,"channel":"微信","time":${first.time},"cateName":"其他"}"""
        val next = analyze("com.tencent.mm", """{"text":"已支付15元"}""").data!!.billInfoModel
        assertEquals(first.id, next.groupId)
        assertEquals("其他", next.cateName)
        val parent = db.billInfoDao().queryId(first.id)!!
        assertEquals("餐饮", parent.cateName)
        assertFalse(parent.generateByAi())
        assertEquals(4, ai.requestCount)
        set(Setting.AI_CATEGORY_RECOGNITION, "false")
        FakeYiMuMcpServer().use { mcp ->
            val review = YiMuReviewPipeline(YiMuMcpClient(mcp.config())).process(row)
            assertEquals("pending", review?.reviewState)
            assertTrue(review!!.suggestedPatchJson.contains("mergeAudit"))
            assertEquals(BillState.Synced, db.billInfoDao().queryId(parent.id)?.state)
            assertTrue(mcp.calls.isEmpty())
        }
    }

    @Test fun lateAiChildNeedsReviewEvenAfterBeingCopiedToASyncedSmsParent() = runBlocking<Unit> {
        val row = prepareGroupedPayment()
        val dao = db.billInfoDao()
        val parentId = dao.insert(BillInfoModel(app = "com.android.phone", type = BillType.Expend, auto = true,
            channel = "银行短信", time = row.time, money = row.money, state = BillState.Edited,
            bookName = row.bookName, accountNameFrom = row.account, cateName = row.category))
        FakeYiMuMcpServer().use { mcp ->
            mcp.respond = { tool, _ -> if (tool == "query_bills") row.queryResponse() else null }
            val config = mcp.config()
            YiMuReviewPipeline(YiMuMcpClient(config)).process(row)
            assertEquals(BillState.Synced, dao.queryId(parentId)?.state)
            set(Setting.AI_CATEGORY_RECOGNITION, "true")
            enqueueAi("""{"type":"Expend","money":15,"shopName":"示例小店","cateName":"餐饮","channel":"微信"}""")
            enqueueAi("餐饮")
            val notification = AnalysisParams("com.tencent.mm", "NOTICE", false,
                """{"title":"微信支付","text":"示例小店消费15元"}""")
            val child = BillService(db).use { it.analyze(notification, app) }.data!!.billInfoModel
            assertEquals(parentId, child.groupId)
            assertTrue(dao.queryGroup(parentId).single().generateByAi())
            assertEquals("餐饮", dao.queryId(parentId)?.cateName)
            assertEquals("ai", child.decisionTrace().method)
            set(Setting.AI_CATEGORY_RECOGNITION, "false")

            // 父单现在展示合并名称，不能据此把同一份 AI 结果当成独立的分类依据。
            YiMuMcpAPI.reviewMerged(config, parentId)
            assertEquals(listOf("query_bills"), mcp.calls.map { it.first })
            val pending = YiMuMcpAPI.pendingReviews().single()
            assertEquals("pending", pending.reviewState)
            assertEquals("其他", pending.category)
            // 迟到的分类建议不再要求重新处理重复单，也不能通过提高合并强度绕过确认。
            assertEquals(AutoMergeSummary(0, 0), YiMuMcpAPI.autoMergeDuplicates(config.copy(mergeLevel = "aggressive")))
            assertEquals(listOf("query_bills"), mcp.calls.map { it.first })
            YiMuMcpAPI.applyReview(config, pending.id)
            val update = mcp.calls.single { it.first == "update_bill" }.second
            assertEquals(setOf("id", "category"), update.keySet())
            assertEquals("餐饮", update["category"].asString)
            assertEquals(1, db.mcpWriteAuditDao().activeForBill(parentId).size)
            assertEquals(2, ai.requestCount)
            assertTrue(ai.takeRequest().body.readUtf8().contains("示例小店消费15元"))
            assertTrue(ai.takeRequest().body.readUtf8().contains("Current Order Details"))
        }
    }

    @Test fun repeatedRawDataIsSkipped() {
        js.bill = """{"type":"Expend","money":5,"channel":"微信","time":$now}"""
        val raw = """{"title":"微信支付","text":"已支付¥5.00","t":1}"""
        assertEquals(200, analyze("com.tencent.mm", raw).code)
        assertEquals(400, analyze("com.tencent.mm", raw).code)
    }

    @Test fun noRuleFallsBackToAiOnce() {
        ai.enqueue(MockResponse().setBody(
            """{"choices":[{"message":{"role":"assistant","content":"{\"type\":\"Expend\",\"money\":12.8,\"shopName\":\"便利店\",\"time\":\"\"}"}}]}"""
        ).setHeader("Content-Type", "application/json"))
        val r = analyze("com.unknown.app", """{"text":"消费12.80元","t":$now}""")
        assertEquals(1, ai.requestCount)
        assertNotNull(r)
    }

    private fun enqueueAi(content: String) {
        ai.enqueue(MockResponse().setHeader("Content-Type", "application/json")
            .setBody("""{"choices":[{"message":{"role":"assistant","content":${Gson().toJson(content)}}}]}"""))
    }

    @Test fun invalidRecognizedCategoryFallsThroughToMappedAiWithLocalHistory() = runBlocking {
        db.seedExpenseBook("日常", "餐饮 - 工作餐", "其他")
        db.categoryMapDao().insert(CategoryMapModel().apply { name = "午间简餐"; mapName = "餐饮 - 工作餐" })
        db.settingDao().set(Setting.AI_CATEGORY_RECOGNITION, "true")
        val at = now
        db.billInfoDao().insert(BillInfoModel(type = BillType.Expend, time = at - 86_400_000L, money = 16.0,
            state = BillState.Synced, bookName = "日常", shopName = "合成食堂", cateName = "餐饮 - 工作餐"))
        js.bill = """{"type":"Expend","money":16,"shopName":"合成食堂","cateName":"过期分类","time":$at}"""
        enqueueAi("午间简餐")
        val result = BillService(db, jsExecutor = js).use {
            it.analyze(AnalysisParams("com.tencent.mm", "NOTICE", true, """{"text":"已支付"}"""), app)
        }
        val trace = result.data!!.billInfoModel.decisionTrace()
        assertEquals("ai", trace.method)
        assertEquals("餐饮 - 工作餐", trace.result)
        assertEquals("午间简餐", trace.mappedFrom)
        assertEquals(trace.result, trace.mappedTo)
        assertEquals(trace.result, trace.similar.single().category)
        assertEquals(1, ai.requestCount)
    }

    @Test fun validRecognitionCategoryCannotShortCircuitOrReplaceTheClassificationStep() = runBlocking {
        db.seedExpenseBook("日常", "交通", "餐饮", "其他")
        js.bill = """{"type":"Expend","money":16,"shopName":"示例食堂","cateName":"交通"}"""
        suspend fun classify(): BillInfoModel = BillService(db, jsExecutor = js).use {
            it.analyze(AnalysisParams("com.tencent.mm", "NOTICE", true, """{"text":"已支付"}"""), app)
                .data!!.billInfoModel
        }
        assertEquals("其他", classify().cateName)
        assertEquals(0, ai.requestCount)
        db.settingDao().set(Setting.AI_CATEGORY_RECOGNITION, "true")
        enqueueAi("餐饮")
        val classified = classify()
        assertEquals("餐饮", classified.cateName)
        assertEquals("ai", classified.decisionTrace().method)
        enqueueAi("目录外")
        val fallback = classify()
        assertEquals("其他", fallback.cateName)
        assertEquals("invalid_category", fallback.decisionTrace().reason)
        assertEquals(2, ai.requestCount)
    }

    @Test fun cardMatchPrecedesAiAndUnmatchedAccountStillUsesAi() {
        set(Setting.SETTING_ASSET_MANAGER, "true")
        set(Setting.AI_ASSET_MAPPING, "true")
        runBlocking {
            db.assetsDao().insert(AssetsModel().apply { name = "招商银行(1234)" })
            db.assetsDao().insert(AssetsModel().apply { name = "现金" })
            enqueueAi("""{"asset1":"","asset2":"现金"}""")
            val bill = BillInfoModel(accountNameFrom = "招商银行储蓄卡*1234")
            AssetsMap().setAssetsMap(bill)
            assertEquals("招商银行(1234)", bill.accountNameFrom)
            assertEquals(0, ai.requestCount)
            val unknown = BillInfoModel(accountNameFrom = "未知账户")
            AssetsMap().setAssetsMap(unknown)
            assertEquals(1, ai.requestCount)
            assertEquals("现金", unknown.accountNameFrom)
        }
    }

    @Test fun emptyDirectorySkipsAiAndUnknownModelAnswerRetainsTheRawAccount() = runBlocking<Unit> {
        set(Setting.SETTING_ASSET_MANAGER, "true")
        set(Setting.AI_ASSET_MAPPING, "true")
        assertEquals(null, AssetTool().execute("", "未知", "demo", BillType.Expend))
        assertEquals(0, ai.requestCount)
        db.assetsDao().insert(AssetsModel().apply { name = "零钱" })
        enqueueAi("""说明 {"asset1":"","asset2":"不存在的账户"}""")
        val row = BillInfoModel(accountNameFrom = "原始账户")
        AssetsMap().setAssetsMap(row)
        assertEquals("原始账户", row.accountNameFrom)
        enqueueAi("""匹配结果 {"asset1":"","asset2":"零钱"}""")
        AssetsMap().setAssetsMap(row)
        assertEquals("零钱", row.accountNameFrom)
        assertEquals(2, ai.requestCount)
    }

    @Test fun assetAndCategoryAcceptMarkdownFences() = runBlocking {
        db.assetsDao().insert(AssetsModel().apply { name = "零钱" })
        enqueueAi("```json\n{\"asset1\":\"现金\",\"asset2\":\"零钱\"}\n```")
        val result = AssetTool().execute("", "零钱", "demo", BillType.Expend)
        assertEquals("零钱", result?.get("asset2")?.asString)
        enqueueAi("```json\n餐饮\n```")
        val choices = listOf("餐饮", "其他").map { CategoryModel().apply { name = it } }
        assertEquals("餐饮", CategoryTool().execute("{}", "demo", DataType.NOTICE, choices))
        assertEquals(2, ai.requestCount)
    }

    @Test fun invalidTypeIsRejected() = runBlocking {
        val r = BillService(db, jsExecutor = js).analyze(AnalysisParams("a", "BAD", false, "x"), app)
        assertEquals(400, r.code)
    }

    @Test fun previewSkipsPersistenceAndTransfersSkipCategorization() = runBlocking<Unit> {
        set(Setting.SETTING_ASSET_MANAGER, "true")
        set(Setting.AUTO_ASSET_MAPPING, "true")
        set(Setting.AI_ASSET_MAPPING, "false")
        var categoryRuns = 0
        var exports = 0
        var result = """{"type":"Transfer","money":23.4,"remark":"原备注","accountNameFrom":"未分配账户"}"""
        val fake = object : JsExecutor() {
            override suspend fun run(code: String, data: String): String {
                if ("RULE_MARK" in code) return result
                categoryRuns++
                return """{"category":"交通"}"""
            }
        }
        val request = AnalysisParams("com.tencent.mm", "NOTICE", true, "已支付")
        BillExportSignal.register { exports++ }
        try {
            val service = BillService(db, jsExecutor = fake)
            val transfer = service.analyze(request, app).data!!.billInfoModel
            assertEquals(BillType.Transfer, transfer.type)
            assertEquals("原备注", transfer.remark)
            assertEquals(0L, transfer.appDataId)
            assertEquals("", transfer.cateName)
            assertEquals(0, categoryRuns)
            result = """{"type":"Expend","money":2,"remark":"保留","accountNameFrom":"未分配账户"}"""
            val expense = service.analyze(request, app).data!!.billInfoModel
            assertEquals(1, categoryRuns)
            assertEquals("保留", expense.remark)
            assertEquals(0, exports)
            assertEquals(0, db.billInfoDao().getBillsByTimeRange(0, Long.MAX_VALUE).size)
            assertEquals(0, db.assetsMapDao().list().size)
            assertEquals(0, db.dataDao().load(10, 0, "", null, null, null).size)
            assertEquals(0, ai.requestCount)
        } finally {
            BillExportSignal.register(null)
        }
    }

    @Test fun userAndSystemNamesDoNotShareAutoRecord() = runBlocking<Unit> {
        val system = db.ruleDao().loadAllSystem().single()
        db.ruleDao().insert(RuleModel().apply {
            app = system.app
            type = system.type
            name = system.name
            creator = "user"
            systemRuleName = "user_rule"
            js = "/*RULE_MARK*/"
            autoRecord = true
        })
        js.bill = """{"type":"Expend","money":10,"ruleName":"微信支付"}"""
        val request = AnalysisParams(system.app, system.type, true, "已支付")
        val result = BillService(db, jsExecutor = js).analyze(request, app)
        assertEquals(true, result.data!!.billInfoModel.auto)
    }
}
