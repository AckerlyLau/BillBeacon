package org.ezbook.server.analysis

import org.ezbook.server.ledger.yimu.analysisLedger
import com.google.gson.Gson
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import net.ankio.auto.http.api.AnalysisTaskAPI
import net.ankio.auto.http.api.SettingAPI
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.ezbook.server.ai.AiBudgetConfig
import org.ezbook.server.ai.AiBudgetPeriod
import org.ezbook.server.ai.AiModelProfile
import org.ezbook.server.ai.AiProtocol
import org.ezbook.server.ai.AiUsageLedger
import org.ezbook.server.ai.TokenUsage
import org.ezbook.server.constant.AnalysisTaskStatus
import org.ezbook.server.constant.BillType
import org.ezbook.server.constant.DefaultData
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.model.AnalysisTaskModel
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.ledger.yimu.FakeYiMuMcpServer
import org.ezbook.server.ledger.yimu.parseTime
import org.ezbook.server.runtime.CoreRuntime
import org.ezbook.server.settings.AiPrompt
import org.ezbook.server.testing.CoreTestBase
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class AnalysisTaskServiceTest : CoreTestBase() {
    private val dao get() = db.analysisTaskDao()

    private suspend fun enableSummary(mock: MockWebServer) {
        CoreRuntime.setApiKeyProvider { "test" }
        assertTrue(SettingAPI.setBatch(mapOf(
            Setting.FEATURE_AI_AVAILABLE to "true",
            Setting.AI_MONTHLY_SUMMARY to "true",
            Setting.API_PROVIDER to "ChatGPT",
            Setting.API_MODEL to "test",
            Setting.API_URI to mock.url("/").toString().trimEnd('/'),
        )))
    }

    private fun response(content: String) = MockResponse().setHeader("Content-Type", "application/json")
        .setBody("""{"choices":[{"message":{"role":"assistant","content":${Gson().toJson(content)}}}]}""")

    private suspend fun awaitTerminal(id: Long): AnalysisTaskModel = withTimeout(5_000) {
        db.invalidationTracker.createFlow("AnalysisTaskModel")
            .map { checkNotNull(dao.getById(id)) }
            .first { it.status == AnalysisTaskStatus.COMPLETED || it.status == AnalysisTaskStatus.FAILED }
    }

    @Test fun reportsUseTheAssistantEvenWhenPausedAndFollowRecognitionIfUnassigned() = runBlocking<Unit> {
        MockWebServer().use { recognition ->
            MockWebServer().use { assistant ->
                enableSummary(recognition)
                val base = AiModelProfile("base", "识别", AiProtocol.OPENAI_CHAT, recognition.url("/").toString(), "base")
                val manual = base.copy(id = "report", model = "report", baseUrl = assistant.url("/").toString(),
                    budget = AiBudgetConfig(1.0, period = AiBudgetPeriod.MONTHLY,
                        limitAmount = 0.001, pauseBackgroundOnLimit = true))
                AiUsageLedger.record(manual, TokenUsage(1000))
                assertTrue(AiUsageLedger.backgroundPaused(manual))
                val notices = mutableListOf<String>()
                CoreRuntime.setAiProfileProvider { base to "primary-fixture" }
                CoreRuntime.setAssistantProfileProvider { manual to "secondary-fixture" }
                CoreRuntime.setAiNoticeHandler { _, code -> notices.add(code) }
                try {
                    db.billInfoDao().insert(BillInfoModel(money = 8.0, time = 1L))
                    val answer = response("""{"period":"本月"}""")
                    assistant.enqueue(answer)
                    assistant.enqueue(MockResponse().setResponseCode(403))
                    recognition.enqueue(answer)
                    suspend fun submit(end: Long) = awaitTerminal(checkNotNull(AnalysisTaskAPI.createTask("本月", 1, end)))
                    assertEquals(AnalysisTaskStatus.COMPLETED, submit(2).status)
                    assertEquals("Bearer secondary-fixture", assistant.takeRequest(2, TimeUnit.SECONDS)?.getHeader("Authorization"))
                    assertEquals(2L, AiUsageLedger.snapshot(manual).requests)
                    assertEquals(0, recognition.requestCount)
                    assertEquals(AnalysisTaskStatus.FAILED, submit(3).status)
                    assertTrue(notices.isEmpty())
                    CoreRuntime.setAssistantProfileProvider { null }
                    assertEquals(AnalysisTaskStatus.COMPLETED, submit(4).status)
                    assertEquals("Bearer primary-fixture", recognition.takeRequest(2, TimeUnit.SECONDS)?.getHeader("Authorization"))
                    assertEquals(1L, AiUsageLedger.snapshot(base).requests)
                } finally {
                    CoreRuntime.setAiProfileProvider(null)
                    CoreRuntime.setAssistantProfileProvider(null)
                    CoreRuntime.setAiNoticeHandler(null)
                }
            }
        }
    }

    @Test fun duplicateTimeRangesAreClaimedOnlyOnce() = runBlocking<Unit> {
        assertTrue(AnalysisTaskAPI.getAllTasks().isEmpty())
        MockWebServer().use { mock ->
            val arrived = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            val valid = """{"period":"本月"}"""
            mock.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    arrived.complete(Unit)
                    if (!release.await(15, TimeUnit.SECONDS)) return MockResponse().setResponseCode(504)
                    return response(valid)
                }
            }
            mock.start()
            enableSummary(mock)
            db.billInfoDao().insert(BillInfoModel(money = 3.0, time = 1L))

            // 只有活动任务占用时间段。等全部申请返回后才放行首个模型响应。
            val id = try {
                withTimeout(10_000) {
                    val requests = List(6) { async { AnalysisTaskAPI.createTask("本月", 1, 2) } }
                    arrived.await()
                    val ids = requests.awaitAll()
                    val activeId = ids.filterNotNull().single()
                    val task = AnalysisTaskAPI.getTaskById(activeId)!!
                    assertEquals("本月", task.title)
                    assertEquals(AnalysisTaskStatus.PROCESSING, task.status)
                    assertEquals(1, dao.countByTimeRange(1, 2))
                    assertNull(AnalysisTaskAPI.createTask("本月", 1, 2))
                    assertEquals(activeId, AnalysisTaskAPI.getAllTasks().single().id)
                    assertEquals(1, mock.requestCount)
                    activeId
                }
            } finally {
                release.countDown()
            }
            val completed = awaitTerminal(id)
            assertEquals(AnalysisTaskStatus.COMPLETED, completed.status)
            assertEquals(valid, completed.resultHtml)
            assertEquals(1, mock.requestCount)
        }
    }

    @Test fun httpErrorReportsCauseAndStatusWithoutRawBody() = runBlocking<Unit> {
        MockWebServer().use { mock ->
            repeat(4) {
                mock.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "0")
                    .setBody("""{"error":{"message":"private body"}}"""))
            }
            enableSummary(mock)
            db.billInfoDao().insert(BillInfoModel(money = 4.0, time = 1L))
            val task = awaitTerminal(checkNotNull(AnalysisTaskAPI.createTask("本月", 1, 2)))
            assertEquals(AnalysisTaskStatus.FAILED, task.status)
            val error = task.errorMessage.orEmpty()
            assertTrue("HTTP 429" in error && "限流" in error)
            assertFalse("private body" in error)
            assertEquals(4, mock.requestCount)
        }
    }

    @Test fun failedTimeRangeCanBeRetriedWithoutDeletingHistory() = runBlocking<Unit> {
        assertTrue(SettingAPI.setBatch(mapOf(Setting.FEATURE_AI_AVAILABLE to "false")))
        suspend fun submit(): Long {
            val id = checkNotNull(AnalysisTaskAPI.createTask("本月", 1, 2))
            val task = awaitTerminal(id)
            assertEquals("本月", AnalysisTaskAPI.getTaskById(id)!!.title)
            assertEquals(AnalysisTaskStatus.FAILED, task.status)
            assertEquals("AI功能未启用", task.errorMessage)
            assertEquals(0, dao.countByTimeRange(1, 2))
            return id
        }
        val id = submit()
        val retryId = submit()
        assertNotEquals(id, retryId)
        assertEquals(2, AnalysisTaskAPI.getAllTasks().size)
        assertTrue(AnalysisTaskAPI.deleteTask(id))
        assertNull(AnalysisTaskAPI.getTaskById(id))
        assertEquals(retryId, AnalysisTaskAPI.getAllTasks().single().id)
        assertTrue(AnalysisTaskAPI.clearAllTasks())
        assertTrue(AnalysisTaskAPI.getAllTasks().isEmpty())
        assertEquals(0, dao.getCount())
    }

    @Test fun pageClampsBoundsAndExpiresOnlyUnfinishedTasks() = runBlocking<Unit> {
        val states = listOf(AnalysisTaskStatus.PENDING, AnalysisTaskStatus.PROCESSING, AnalysisTaskStatus.COMPLETED)
        val ids = states.map { state ->
            dao.insert(AnalysisTaskModel().apply {
                status = state
                updateTime = System.currentTimeMillis() - 31 * 60_000
            })
        }
        val page = AnalysisTaskAPI.getPage(-1, 2)!!
        assertEquals(1, page.page)
        assertEquals(2, page.size)
        assertEquals(3, page.total)
        assertEquals(2, page.totalPages)
        assertEquals(2, page.tasks.size)
        assertEquals(1, AnalysisTaskAPI.getTasksPage(2, 2).size)
        assertEquals(100, AnalysisTaskAPI.getPage(1, 1000)!!.size)
        assertEquals(1, AnalysisTaskAPI.getPage(1, 0)!!.size)
        ids.take(2).forEach {
            assertEquals(AnalysisTaskStatus.FAILED, dao.getById(it)!!.status)
            assertEquals("任务超时", dao.getById(it)!!.errorMessage)
        }
        assertEquals(AnalysisTaskStatus.COMPLETED, dao.getById(ids.last())!!.status)
    }

    @Test fun lateProgressCannotRewriteTimedOutTask() = runBlocking<Unit> {
        val id = dao.insert(AnalysisTaskModel().apply {
            status = AnalysisTaskStatus.PROCESSING
            progress = 50
            updateTime = System.currentTimeMillis() - 31 * 60_000L
        })
        val failed = AnalysisTaskAPI.getTasksPage(1, 10).single { it.id == id }
        assertEquals(AnalysisTaskStatus.FAILED, failed.status)
        dao.updateProgress(id, 90, failed.updateTime + 1000)
        val after = dao.getById(id)!!
        assertEquals(50, after.progress)
        assertEquals(failed.updateTime, after.updateTime)
        assertEquals("任务超时", after.errorMessage)
        assertNull(after.resultHtml)
    }

    @Test fun blankSummarySendsBuiltInSystemPromptWithRuntimeData() = runBlocking<Unit> {
        MockWebServer().use { mock ->
            mock.enqueue(response("""{"period":"示例期"}"""))
            enableSummary(mock)
            db.settingDao().set(Setting.AI_SUMMARY_PROMPT, "  \n\t")
            db.billInfoDao().insert(BillInfoModel(money = 3.0, time = 1L))
            val task = awaitTerminal(checkNotNull(AnalysisTaskAPI.createTask("示例期", 1, 2)))
            assertEquals(task.errorMessage, AnalysisTaskStatus.COMPLETED, task.status)
            val body = checkNotNull(mock.takeRequest(1, TimeUnit.SECONDS)).body.readUtf8()
            val messages = com.google.gson.JsonParser.parseString(body).asJsonObject["messages"].asJsonArray
            assertEquals("system", messages[0].asJsonObject["role"].asString)
            assertEquals(DefaultData.AI_SUMMARY_PROMPT, messages[0].asJsonObject["content"].asString)
            val user = messages[1].asJsonObject["content"].asString
            assertTrue("示例期" in user && "basicStats" in user)
        }
    }

    @Test fun summaryPreviewMatchesTheUserMessageForTheSameSyntheticPeriod() = runBlocking<Unit> {
        val preview = PromptExamples.userInput(AiPrompt.SUMMARY)
        val zone = ZoneId.systemDefault()
        val first = LocalDate.of(2026, 4, 1)
        val start = first.atStartOfDay(zone).toInstant().toEpochMilli()
        val end = first.plusMonths(1).atStartOfDay(zone).toInstant().toEpochMilli() - 1
        db.billInfoDao().insert(BillInfoModel(
            type = BillType.Expend, money = 18.0, currency = "CNY",
            time = first.withDayOfMonth(18).atTime(12, 30).atZone(zone).toInstant().toEpochMilli(),
            cateName = "餐饮 - 咖啡", shopName = "晴川咖啡", shopItem = "燕麦拿铁",
        ))
        MockWebServer().use { mock ->
            mock.enqueue(response("""{"period":"2026 年 4 月"}"""))
            enableSummary(mock)
            val task = awaitTerminal(checkNotNull(AnalysisTaskAPI.createTask("2026 年 4 月", start, end)))
            assertEquals(task.errorMessage, AnalysisTaskStatus.COMPLETED, task.status)
            val body = checkNotNull(mock.takeRequest(1, TimeUnit.SECONDS)).body.readUtf8()
            val messages = com.google.gson.JsonParser.parseString(body).asJsonObject["messages"].asJsonArray
            val user = messages.single { it.asJsonObject["role"].asString == "user" }
            assertEquals(preview, user.asJsonObject["content"].asString)
        }
    }

    @Test fun pendingTaskResumesAndRetriesMalformedJsonExactlyOnce() = runBlocking<Unit> {
        MockWebServer().use { mock ->
            mock.start()
            val valid = """{"period":"本周"}"""
            mock.enqueue(response("""{"period":"""))
            mock.enqueue(response(valid))
            enableSummary(mock)
            db.billInfoDao().insert(BillInfoModel(money = 3.0, time = 1L))
            val id = dao.insert(AnalysisTaskModel().apply {
                title = "本周"
                startTime = 1
                endTime = 2
            })
            coroutineScope {
                repeat(2) { launch { AnalysisTaskService.resumePendingTasks() } }
            }
            val task = dao.getById(id)!!
            assertEquals(task.errorMessage, AnalysisTaskStatus.COMPLETED, task.status)
            assertEquals(100, task.progress)
            assertEquals(valid, task.resultHtml)
            assertEquals(2, mock.requestCount)
        }
    }

    @Test fun invalidAnalysisAfterRetryExposesOnlyTheParsingFailure() = runBlocking<Unit> {
        MockWebServer().use { mock ->
            mock.start()
            repeat(2) { mock.enqueue(response("unparseable-private-output")) }
            enableSummary(mock)
            db.billInfoDao().insert(BillInfoModel(money = 3.0, time = 1L))
            val id = dao.insert(AnalysisTaskModel().apply { startTime = 1; endTime = 2 })
            AnalysisTaskService.resumePendingTasks()
            val task = dao.getById(id)!!
            assertEquals(AnalysisTaskStatus.FAILED, task.status)
            assertEquals(2, mock.requestCount)
            assertNull(task.resultHtml)
            assertTrue("解析失败" in task.errorMessage.orEmpty())
            assertFalse("private" in task.errorMessage.orEmpty())
        }
    }

    @Test fun restartResolvesInterruptedTasksAndOnlyLiveStatesBlockResubmission() = runBlocking<Unit> {
        val id = dao.insert(AnalysisTaskModel().apply { startTime = 10; endTime = 20; status = AnalysisTaskStatus.PROCESSING })
        assertEquals(1, dao.countByTimeRange(10, 20))
        AnalysisTaskService.resumePendingTasks()
        assertEquals(AnalysisTaskStatus.FAILED, dao.getById(id)!!.status)
        assertEquals(0, dao.countByTimeRange(10, 20))
        dao.updateStatus(id, AnalysisTaskStatus.COMPLETED)
        assertEquals(0, dao.countByTimeRange(10, 20))
        dao.updateStatus(id, AnalysisTaskStatus.FAILED)
        assertNotNull(AnalysisTaskAPI.createTask("again", 10, 20))
    }

    @Test fun pendingTaskSendsOnlyTheSelectedLedgerAndNeverAnalyzesIncompletePages() = runBlocking<Unit> {
        val time = parseTime("2026-04-23 12:00")!!
        db.billInfoDao().insert(BillInfoModel(money = 27.0, time = time, shopName = "local-draft"))
        val original = AnalysisLedger.provider
        try {
            MockWebServer().use { model ->
                model.start()
                enableSummary(model)
                model.enqueue(response("""{"period":"本日"}"""))
                FakeYiMuMcpServer().use { ledger ->
                    val config = ledger.config()
                    AnalysisLedger.provider = { config.analysisLedger() }
                    ledger.respond = { name, _ ->
                        if (name == "query_bills") """{"bills":[{"id":"E","type":"expense","time":$time,"amount":81.25}]}"""
                        else null
                    }
                    val id = checkNotNull(AnalysisTaskAPI.createTask("本日", time, time + 1))
                    assertEquals(AnalysisTaskStatus.COMPLETED, awaitTerminal(id).status)
                    val body = model.takeRequest(1, TimeUnit.SECONDS)!!.body.readUtf8()
                    assertTrue(body.contains("81.25"))
                    assertFalse(body.contains("local-draft"))
                    ledger.respond = { _, _ -> """{"bills":[],"truncated":true}""" }
                    val failed = checkNotNull(AnalysisTaskAPI.createTask("本日", time, time + 2))
                    val task = awaitTerminal(failed)
                    assertEquals(AnalysisTaskStatus.FAILED, task.status)
                    assertTrue("一木" in task.errorMessage.orEmpty())
                    assertEquals(1, model.requestCount)
                }
            }
        } finally {
            AnalysisLedger.provider = original
        }
    }

    @Test fun noAiRequestWhenBothTotalsAreEmpty() = runBlocking<Unit> {
        MockWebServer().use { mock ->
            mock.start()
            mock.enqueue(MockResponse().setResponseCode(500))
            enableSummary(mock)
            val id = dao.insert(AnalysisTaskModel().apply { startTime = 10; endTime = 20 })
            AnalysisTaskService.resumePendingTasks()
            assertEquals(AnalysisTaskStatus.FAILED, dao.getById(id)!!.status)
            assertEquals("收支数据为空", dao.getById(id)!!.errorMessage)
            assertEquals(0, mock.requestCount)
        }
    }
}
