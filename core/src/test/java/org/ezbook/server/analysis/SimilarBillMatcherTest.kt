package org.ezbook.server.analysis

import kotlinx.coroutines.runBlocking
import net.ankio.auto.http.api.CategoryRuleAPI
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.ezbook.server.agent.seedDirectory
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.dao.CategorySample
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.CategoryRuleModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.db.model.McpWriteAuditModel
import org.ezbook.server.engine.JsExecutor
import org.ezbook.server.ledger.yimu.reviewRules
import org.ezbook.server.rule.CategoryRuleCompiler
import org.ezbook.server.rule.CategoryRuleSpec
import org.ezbook.server.runtime.CoreRuntime
import org.ezbook.server.testing.CoreTestBase
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

class SimilarBillMatcherTest : CoreTestBase() {
    @org.junit.Before fun enableCurrentMirror() {
        org.ezbook.server.analysis.SimilarBillMatcher.historyEndpoint = { 0L }
    }

    @org.junit.After fun detachMirror() {
        org.ezbook.server.analysis.SimilarBillMatcher.historyEndpoint = { null }
    }

    private val noon = LocalDateTime.of(2026, 5, 15, 12, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    private val day = 86_400_000L

    @Test fun channelNoiseAndThresholdAndLunchVersusDinner() {
        val matcher = SimilarBillMatcher
        assertEquals("北京邮电大学", matcher.merchant("支付宝-北京邮电大学快捷支付"))
        assertEquals(1.0, matcher.similarity("微信支付-北京邮电大学快捷", "北京邮电大学"), 0.0)
        // 共同二元组为 2/3，超过 65%，但不需要完全相同。
        assertEquals(2.0 / 3, matcher.similarity("北岸咖啡", "北岸咖店"), 0.001)
        val current = CategorySample(noon, 12.0, "日常", "其他", "北岸咖啡", "", "", "", "微信")
        val rows = (1..13).map { current.copy(time = noon - it * day, merchant = "支付宝-北岸咖店", category = "午餐") }
        val evening = rows.first().copy(time = noon - 18 * 3_600_000L, category = "晚餐")
        val top = matcher.top(current, rows + rows.first() + evening + current.copy(merchant = "北岸书店", category = "图书") + current) { it }
        assertEquals(10, top.size)
        assertEquals(10, top.distinct().size)
        assertTrue(top.all { it.category == "午餐" })
        assertEquals("2026-05-14 12:00", top.first().dateTime)
    }

    @Test fun sameStreetDoesNotMatchUnrelatedShopsButLocationsStillDistinguishHistory() {
        val current = CategorySample(noon, 18.0, "日常", "其他", "海淀区南院小厨", "", "", "学院南路", "MCP")
        val sameShop = current.copy(time = noon - day, category = "餐饮")
        val neighbors = listOf("便民菜站", "老刘精品水果", "小兰智慧").map { sameShop.copy(merchant = it) }
        val elsewhere = sameShop.copy(location = "西直门北大街")
        val top = SimilarBillMatcher.top(current, neighbors + sameShop + elsewhere + sameShop) { it }

        assertEquals(2, top.size)
        assertEquals(setOf("海淀区南院小厨 · 学院南路", "海淀区南院小厨 · 西直门北大街"), top.map { it.detail }.toSet())
        assertTrue(top.all { it.similarity == 1.0 })
    }

    @Test fun streetInShopNameCannotMatchLocationButMergedMerchantCanMatchRemark() {
        val locationOnly = CategorySample(noon, 18.0, "日常", "餐饮", "", "", "", "学院南路", "MCP")
        val shop = locationOnly.copy(remark = "学院南路便民菜站", location = "")
        assertTrue(SimilarBillMatcher.top(locationOnly, listOf(shop)) { it }.isEmpty())
        assertTrue(SimilarBillMatcher.top(shop, listOf(locationOnly)) { it }.isEmpty())
        val merged = SimilarBillMatcher.top(locationOnly, listOf(shop), extra = listOf("微信支付-便民菜站")) { it }
        assertEquals(shop.remark, merged.single().detail)
    }

    @Test fun sameDirectionHistoryExcludesCurrentAndUsesConfirmedMirrorOnce() = runBlocking {
        val local = BillInfoModel(type = BillType.Expend, money = 26.0, time = noon, cateName = "零食",
            state = BillState.Edited, shopName = "示例餐厅")
        val current = db.billInfoDao().insert(local)
        val linked = db.billInfoDao().insert(local.copy(time = noon - day, state = BillState.Synced))
        db.billInfoDao().insert(local.copy(type = BillType.Income))
        db.billInfoDao().insert(local.copy(state = BillState.Wait2Edit))
        db.billInfoDao().insert(local.copy(time = noon - 2 * day, cateName = "历史午餐"))
        val remote = ExternalBillModel(source = "yimu_mcp", remoteId = "R", time = noon - day,
            money = 26.0, category = "餐饮", subCategory = "午餐", type = "expense", location = "示例街")
        db.externalBillDao().insert(remote)
        db.externalBillDao().insert(remote.copy(remoteId = "now"))
        db.mcpWriteAuditDao().insert(McpWriteAuditModel(localBillId = linked, remoteBillId = "R", action = "link"))
        val rows = db.categoryDao().samples("expense", "Expend", noon, "now", current, true, 0L)
        assertEquals(2, rows.size)
        assertEquals(setOf("历史午餐", "餐饮 - 午餐"), rows.map { it.category }.toSet())
        assertEquals("示例餐厅", rows.single { it.location == "示例街" }.merchant)
    }

    @Test fun samplesRespectTheActiveEndpointAndCollapseAllLinksToOneRemote() = runBlocking {
        val remote = ExternalBillModel(source = "yimu_mcp", remoteId = "live", type = "expense",
            money = 26.0, category = "早餐", remark = "当前镜像", syncedAt = 21)
        db.externalBillDao().insert(remote)
        db.externalBillDao().insert(remote.copy(remoteId = "old", remark = "旧镜像", syncedAt = 20))
        val ids = listOf("第一来源", "第二来源").map { name ->
            val id = db.billInfoDao().insert(BillInfoModel(type = BillType.Expend, money = 26.0, time = noon,
                state = BillState.Synced, shopName = name))
            db.mcpWriteAuditDao().insert(McpWriteAuditModel(localBillId = id, remoteBillId = "live",
                action = "link", createdAt = 21))
            id
        }
        suspend fun rows(enabled: Boolean, localId: Long = 0) =
            db.categoryDao().samples("expense", "Expend", noon, "", localId, enabled, 20)
        assertEquals("第二来源", rows(true).single().merchant)
        assertTrue(rows(true, ids.first()).isEmpty())
        assertEquals(setOf("第一来源", "第二来源"), rows(false).map { it.merchant }.toSet())
    }

    @Test fun actualPromptIncludesSanitizedHistoryAboveCurrentOrderAndOriginalEvenIfExplicit() = runBlocking<Unit> {
        db.seedDirectory()
        MockWebServer().use { server ->
            server.start()
            CoreRuntime.setApiKeyProvider { "SampleKey-Redact" }
            val settings = db.settingDao()
            settings.set(Setting.FEATURE_AI_AVAILABLE, "true")
            settings.set(Setting.AI_CATEGORY_RECOGNITION, "true")
            settings.set(Setting.API_PROVIDER, "ChatGPT")
            settings.set(Setting.API_URI, server.url("/v1").toString())
            settings.set(Setting.API_MODEL, "demo")
            server.enqueue(MockResponse().setHeader("Content-Type", "application/json")
                .setBody("""{"choices":[{"message":{"role":"assistant","content":"餐饮 - 饮品"}}]}"""))
            val row = ExternalBillModel(source = "yimu_mcp", remoteId = "101", bookName = "日常",
                category = "交通", type = "expense", money = 13.5, time = noon, remark = "支付宝-示例咖啡快捷",
                location = "学院南路")
            db.externalBillDao().insert(row.copy(remoteId = "102", time = noon - day, category = "餐饮",
                subCategory = "饮品", remark = "示例咖啡", location = "教学楼 0000111122223333 SampleKey-Redact Bearer FakeAuth"))
            db.externalBillDao().insert(row.copy(remoteId = "103", time = noon - day, remark = "便民菜站"))
            val suggestion = reviewRules(row)
            assertTrue(suggestion.fromAi)
            assertEquals("饮品", suggestion.subCategory)
            val trace = requireNotNull(suggestion.trace)
            assertEquals("demo", trace.aiModel)
            assertEquals("交通", trace.originalCategory)
            assertEquals("餐饮 - 饮品", trace.similar.single().category)
            assertTrue("教学楼" in trace.similar.single().detail)
            val prompt = server.takeRequest().body.readUtf8()
            val sample = prompt.indexOf("Similar Historical Orders (Top 1")
            val current = prompt.indexOf("Current Order Details")
            assertTrue(sample >= 0 && current > sample && prompt.indexOf("External Ledger Original Category") > current)
            assertTrue("教学楼" in prompt && "交通" in prompt)
            assertTrue("学院南路" in prompt)
            assertFalse("便民菜站" in prompt)
            for (secret in listOf("0000111122223333", "FakeAuth", "SampleKey-Redact")) {
                assertFalse(secret in prompt || secret in trace.similar.single().detail)
            }
        }
    }

    @Test fun rememberedTimeWindowsStayDistinctAndReportActualWinningConditions() = runBlocking<Unit> {
        suspend fun put(category: String, slot: Pair<String, String>? = null): Long {
            val conditions = listOfNotNull(
                CategoryRuleCompiler.text("shopName", false, "示例食堂", "商户包含示例食堂"),
                slot?.let { (a,b) -> CategoryRuleCompiler.time(a,b,"$a–$b") },
            )
            val (script, json) = CategoryRuleSpec(conditions, "日常", category).build()
            return CategoryRuleAPI.put(CategoryRuleModel().apply {
                creator = "system"; element = json; js = script
            }, prepend = true)
        }
        val lunch = "10:30" to "13:30"
        val snack = "22:30" to "01:30"
        val general = put("餐饮")
        val dayId = put("午饭", lunch)
        val nightId = put("夜宵", snack)
        assertEquals(dayId, put("午餐", lunch))
        val rules = db.categoryRuleDao().loadAll()
        assertEquals(listOf(dayId, nightId, general), rules.map { it.id })
        assertEquals(listOf(-4,-3,-1), rules.map { it.sort })
        val bill = BillInfoModel(time = noon, type = BillType.Expend, shopName = "微信支付-示例食堂")
        JsExecutor().use { js ->
            val evaluator = CategoryRuleEvaluator(db, js)
            assertEquals("午餐", evaluator.evaluate(bill)?.get("category")?.asString)
            assertTrue("10:30–13:30" in bill.decisionTrace().rule)
            bill.time = noon + day / 2
            assertEquals("夜宵", evaluator.evaluate(bill)?.get("category")?.asString)
            assertTrue("22:30–01:30" in bill.decisionTrace().rule)
            bill.time = noon + 4 * 3_600_000L
            assertEquals("餐饮", evaluator.evaluate(bill)?.get("category")?.asString)
        }
    }
}
