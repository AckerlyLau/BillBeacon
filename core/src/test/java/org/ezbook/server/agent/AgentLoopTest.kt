package org.ezbook.server.agent

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.ezbook.server.ai.Turn
import org.ezbook.server.constant.AssetIconCatalog
import org.ezbook.server.constant.AssetsType
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BookIconCatalog
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.model.AssetsMapModel
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.CategoryRuleModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.db.model.McpWriteAuditModel
import org.ezbook.server.ledger.yimu.FakeYiMuMcpServer
import org.ezbook.server.ledger.yimu.YiMuEndpoint
import org.ezbook.server.ledger.yimu.YiMuMcpConfig
import org.ezbook.server.rule.CategoryRuleCompiler
import org.ezbook.server.rule.CategoryRuleSpec
import org.ezbook.server.testing.CoreTestBase
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.robolectric.shadows.ShadowLog
import java.net.ServerSocket
import java.net.SocketException
import java.util.concurrent.TimeUnit

class AgentLoopTest : CoreTestBase() {
    private val server = MockWebServer()
    private val key = "mock-credential-\"slash\\segment=="
    private var saved = ""
    private val capabilities = AgentCapabilities({ saved }, { saved = it })
    private lateinit var registry: AgentToolRegistry

    @Before fun start() = runBlocking {
        server.start()
        db.seedDirectory()
        registry = AgentToolRegistry(db, RuleChangeValidator(db, DryRunEvaluator(hostJs)))
    }
    @After fun end() = server.shutdown()

    private fun client(mode: String = "auto", provider: String = "DeepSeek", thought: Boolean = true) =
        AgentLlmClient(AgentProfile(provider, server.url("/v1").toString(), key, "model-A", true, 0.3, thought, mode),
            capabilities)

    private fun choice(delta: JsonObject) = obj("choices" to listOf(obj("index" to 0, "delta" to delta)))
    private fun reply(text: String) = choice(obj("content" to text))
    private fun enqueue(vararg frames: JsonObject) {
        val sse = frames.joinToString("") { "data: $it\n\n" } + "data: [DONE]\n\n"
        server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setChunkedBody(sse, 7))
    }
    private fun call(name: String, args: String = "{}", index: Int = 0) =
        obj("index" to index, "id" to "fn$index", "type" to "function",
            "function" to obj("name" to name, "arguments" to args))
    private fun addBillProposal() = obj("summary" to "新增一笔", "operations" to listOf(
        obj("action" to "add_bill", "amount" to 13, "type" to "expense", "category" to "餐饮")))
    private fun next() = JsonParser.parseString(server.takeRequest(2, TimeUnit.SECONDS)!!.body.readUtf8()).asJsonObject

    private fun List<AgentEvent>.assertToolPairs(count: Int, vararg failed: Int) {
        val trace = filter { it is AgentEvent.ToolRunning || it is AgentEvent.ToolFinished }
        assertEquals(count * 2, trace.size)
        trace.chunked(2).forEachIndexed { index, (start, end) ->
            val id = index + 1
            assertEquals(id, (start as AgentEvent.ToolRunning).callId)
            assertEquals(AgentEvent.ToolFinished(id, id in failed), end)
        }
    }

    @Test fun profileUsesMigratedEndpointAndIsolatesTemporaryGemini() = runBlocking {
        db.settingDao().set(Setting.API_PROVIDER, "DeepSeek")
        org.ezbook.server.runtime.CoreRuntime.setApiKeyProvider { "fast" }
        db.settingDao().set(Setting.API_URI, server.url("/").toString())
        db.settingDao().set(Setting.API_MODEL, "fast")
        val default = AgentProfileResolver.resolve()
        assertEquals("fast", default.key)
        assertEquals(server.url("/v1/chat/completions"), default.url())
        db.settingDao().set(Setting.API_URI, "https://example.invalid/compatible/v1/")
        db.settingDao().set(Setting.API_MODEL, "override")
        val shared = AgentProfileResolver.resolve(AgentOptions(false, "Gemini", "unused", key, "own", thinking = false))
        assertEquals("override", shared.model)
        assertEquals("/compatible/v1/chat/completions", shared.url().encodedPath)
        assertFalse(shared.thinking)
        val independent = AgentProfileResolver.resolve(AgentOptions(true, "Gemini", server.url("/").toString(), key, "gemini-2.5-flash"))
        assertTrue(independent.gemini && independent.thinking)
        assertEquals(key, independent.key)
        assertTrue(independent.url().encodedPath.startsWith("/v1beta/models/gemini"))
        assertFalse(independent.toString().contains("mock-credential"))
        assertNull(db.settingDao().query(Setting.API_KEY))
        assertEquals(0.2, independent.temperature, 0.0)
        assertNotEquals(independent.cacheId(), shared.cacheId())
    }

    @Test fun realReadOnlyToolsRedactLimitAndNeverSendJsOrReceiptIds() = runBlocking {
        val rule = CategoryRuleSpec(listOf(CategoryRuleCompiler.text("shopItem", false, "茶", "茶")), "日常", "餐饮")
        db.categoryRuleDao().insert(CategoryRuleModel().apply {
            js = "RAW_SCRIPT"
            element = rule.build().second
        })
        for (i in 1..2) db.assetsMapDao().insert(AssetsMapModel().apply { name = "卡$i"; mapName = if (i == 1) "" else "现金" })
        repeat(55) { db.billInfoDao().insert(BillInfoModel(time = System.currentTimeMillis() - it, shopName = "茶 6222022222222222",
            shopItem = "Authorization Bearer $key", accountNameFrom = "卡", remark = "敏感备注", cateName = "餐饮")) }
        db.externalBillDao().insert(ExternalBillModel(source = "yimu_mcp", remoteId = "HIDE_REMOTE", type = "expense",
            time = System.currentTimeMillis(), category = "镜像", account = "卡", remark = "原始商户报文"))
        suspend fun query(name: String, args: JsonObject = JsonObject()): String = registry.call(name, args).content
        val directory = query("list_catalog")
        assertTrue(directory.contains("餐饮 - 饮品"))
        val rules = query("search_category_rules", obj("enabledOnly" to true, "keyword" to "茶"))
        assertTrue("conditions" in rules && "RAW_SCRIPT" !in rules && "\"js\"" !in rules)
        assertTrue("卡1" in query("search_asset_maps", obj("emptyOnly" to true)))
        assertFalse("卡2" in query("search_asset_maps", obj("emptyOnly" to true)))
        assertTrue("items" in query("search_category_maps"))
        val recent = query("search_recent_bills", obj("account" to "卡", "limit" to 99))
        assertEquals(50, JsonParser.parseString(recent).asJsonObject.getAsJsonArray("items").size())
        assertEquals(30, JsonParser.parseString(query("search_recent_bills")).asJsonObject.getAsJsonArray("items").size())
        assertTrue("镜像" in recent)
        assertTrue("敏感备注" in recent && "原始商户报文" in recent)
        val byRemark = query("search_recent_bills", obj("keyword" to "原始商户报文"))
        assertTrue("镜像" in byRemark && "敏感备注" !in byRemark)
        listOf("6222022", "HIDE_REMOTE", "Authorization", "mock-credential").forEach {
            assertFalse(recent.contains(it))
        }
        assertEquals(3, db.ruleRows().size)
        assertEquals(0, db.ruleChangeAuditDao().list().size)
    }

    @Test fun nativeFragmentedArgumentsMultipleReadsAndInvalidProposalSelfCorrects() = runBlocking {
        val calls = toolLabels.keys.take(4).mapIndexed { i, name -> call(name, index = i) }
        enqueue(choice(obj("tool_calls" to calls, "reasoning_content" to "核查")))
        fun proposal(category: String) = obj("summary" to "调整分类", "operations" to listOf(createRule(category = category))).toString()
        enqueue(choice(obj("tool_calls" to listOf(call(PROPOSE, proposal("餐饮 - 饮"))))))
        val valid = proposal("餐饮 - 饮品")
        enqueue(choice(obj("tool_calls" to listOf(call(PROPOSE, valid.take(23))))),
            choice(obj("tool_calls" to listOf(obj("index" to 0, "function" to obj("arguments" to valid.drop(23)))))))
        val events = AgentLoop(client(), registry).run("调整").toList()
        assertEquals(AgentEvent.Finished, events.last())
        assertEquals("调整分类", events.filterIsInstance<AgentEvent.PlanReady>().single().plan.summary)
        assertEquals(6, events.filterIsInstance<AgentEvent.ToolRunning>().size)
        events.assertToolPairs(6, 5)
        val first = next()
        assertEquals(14, first.getAsJsonArray("tools").size())
        assertFalse(first.has("thinking") || first.has("enable_thinking"))
        val sent = next().getAsJsonArray("messages").toList()
        assertEquals("核查", sent.first { it.asJsonObject.has("tool_calls") }.asJsonObject["reasoning_content"].asString)
        assertEquals(4, sent.count { it.asJsonObject["role"].asString == "tool" })
        val retry = next().getAsJsonArray("messages").last().asJsonObject
        assertTrue(retry["content"].asString.contains("餐饮 - 饮品"))
        assertTrue(db.ruleRows().isEmpty())
        assertTrue(db.ruleChangeAuditDao().list().isEmpty())
    }

    @Test fun iconToolsAreScopedToIconQuestionsAndFollowUpsInBothProtocols() {
        val profile = client().profile
        val task = listOf(Turn("user", "换一下我的早餐图标"))
        val followUp = task + Turn("assistant", "好的") + Turn("user", "换成吐司")
        for (native in listOf(false, true)) {
            val normal = profile.request(listOf(Turn("user", "本月支出")), native).toString()
            val first = profile.request(task, native).toString()
            val second = profile.request(followUp, native).toString()
            val english = profile.request(listOf(Turn("user", "Match category icons")), native).toString()
            for (field in listOf(BUILTIN_ICONS, CATEGORY_ICONS, "UPDATE_CATEGORY_ICON", "iconKey")) {
                assertFalse(field in normal)
                assertTrue(field in first && field in second && field in english)
            }
        }
    }

    @Test fun iconCatalogIsOnlySentOnRequestAndProposalsStopBeforeWriting() = runBlocking {
        val target = db.categoryDao().all().single { it.name == "饮品" }
        val calls = listOf(call(BUILTIN_ICONS), call(CATEGORY_ICONS, index = 1))
        enqueue(choice(obj("tool_calls" to calls)))
        val op = obj("type" to "UPDATE_CATEGORY_ICON", "id" to target.id, "iconKey" to "coffee")
        val args = obj("summary" to "给饮品配图", "operations" to listOf(op))
        enqueue(choice(obj("tool_calls" to listOf(call(PROPOSE, args.toString())))))
        val events = AgentLoop(client(), registry).run("给饮品配图").toList()
        val plan = events.filterIsInstance<AgentEvent.PlanReady>().single().plan
        assertEquals(AgentEvent.Finished, events.last())
        assertEquals(CategoryIconPreview("餐饮 - 饮品", "日常", "", "builtin:cate_icon_coffee"),
            plan.changes.single().categoryIcon)
        val first = next()
        val tools = first.getAsJsonArray("tools").map { it.asJsonObject["function"].asJsonObject }
            .associateBy { it["name"].asString }
        assertTrue(tools.getValue(BUILTIN_ICONS).toString().contains("keyword"))
        assertTrue(tools.getValue(CATEGORY_ICONS).toString().contains("missingOnly"))
        assertTrue(tools.getValue(PROPOSE).toString().contains("iconKey"))
        val sample = org.ezbook.server.constant.CategoryIconCatalog.byKey("coffee")!!.keywords
        assertFalse(first.toString().contains(sample))
        assertFalse(systemPrompt(native = false).contains(sample))
        val results = next().getAsJsonArray("messages").map { it.asJsonObject }
            .filter { it["role"].asString == "tool" }
            .map { JsonParser.parseString(it["content"].asString).asJsonObject.getAsJsonArray("items") }
        assertEquals(97, results.first().size())
        assertTrue(results.last().any { it.asJsonObject["id"].asLong == target.id })
        assertNull(db.categoryDao().getById(target.id)!!.icon)
        assertTrue(db.ruleChangeAuditDao().list().isEmpty())
    }

    @Test fun bookIconToolsFollowTheLatestIntentAndNeverInjectTheCatalog() {
        val profile = client().profile
        val task = Turn("user", "帮我给所有账本配上合适的小图标")
        for (native in listOf(false, true)) {
            fun request(vararg turns: Turn) = profile.request(turns.toList(), native).toString()
            val ordinary = request(Turn("user", "本月各账本消费统计"))
            val category = request(task, Turn("user", "再给家庭账本里的分类配图"))
            val queries = listOf(request(task), request(task, Turn("user", "改成美食")),
                request(task, Turn("user", "再换个图标")),
                request(Turn("user", "Match missing ledger icons")),
                request(Turn("user", "用 list_book_icons 查找并从 list_builtin_book_icons 匹配")))
            for (name in listOf(BUILTIN_BOOK_ICONS, BOOK_ICONS, "UPDATE_BOOK_ICON")) {
                assertFalse(name in ordinary || name in category)
                assertTrue(queries.all { name in it })
            }
            for (name in listOf(BUILTIN_ICONS, CATEGORY_ICONS, "UPDATE_CATEGORY_ICON")) {
                assertTrue(name in category)
                assertTrue(queries.none { name in it })
            }
            val keywords = requireNotNull(BookIconCatalog.byKey("food")).keywords
            assertTrue(queries.none { keywords in it })
        }
    }

    @Test fun nativeBookIconCallsSendOnlyPublicValuesAndWaitForUserConfirmation() = runBlocking {
        val book = db.bookNameDao().load().first()
        val url = "https://icons.example.invalid/household.png"
        db.bookNameDao().updateIcon(book.id, url)
        val calls = listOf(call(BUILTIN_BOOK_ICONS), call(BOOK_ICONS, obj("missingOnly" to false).toString(), 1))
        enqueue(choice(obj("tool_calls" to calls)))
        val op = obj("type" to "UPDATE_BOOK_ICON", "id" to book.id, "iconKey" to "family")
        val args = obj("summary" to "换成家庭图标", "operations" to listOf(op))
        enqueue(choice(obj("tool_calls" to listOf(call(PROPOSE, args.toString())))))
        val events = AgentLoop(client(), registry).run("帮我换掉家庭账本图标").toList()
        assertEquals(AgentEvent.Finished, events.last())
        val plan = events.filterIsInstance<AgentEvent.PlanReady>().single().plan
        assertEquals(BookIconPreview(book.name, "external", "builtin:book_icon_family"),
            plan.changes.single().bookIcon)
        assertEquals(listOf(BUILTIN_BOOK_ICONS, BOOK_ICONS, PROPOSE),
            events.filterIsInstance<AgentEvent.ToolRunning>().map { it.name })
        val first = next().toString()
        assertFalse(url in first)
        assertTrue("UPDATE_BOOK_ICON" in first && "UPDATE_CATEGORY_ICON" !in first)
        val second = next()
        assertFalse(url in second.toString())
        val results = second.getAsJsonArray("messages").map { it.asJsonObject }
            .filter { it["role"].asString == "tool" }
            .map { JsonParser.parseString(it["content"].asString).asJsonObject.getAsJsonArray("items") }
        assertEquals(28, results.first().size())
        assertTrue("external" in results.last().toString())
        assertEquals(url, db.bookNameDao().getById(book.id)!!.icon)
        assertTrue(db.ruleChangeAuditDao().list().isEmpty())
    }

    @Test fun reactBookSkillRecoversFromWrongKindOfIconProposal() = runBlocking {
        fun submit(operation: JsonObject) = enqueue(reply(obj("action" to "tool", "name" to PROPOSE,
            "args" to obj("summary" to "配图", "operations" to listOf(operation))).toString()))
        val bookId = db.bookNameDao().load().first().id
        submit(obj("type" to "UPDATE_CATEGORY_ICON", "id" to db.categoryDao().all().first().id, "iconKey" to "coffee"))
        submit(obj("type" to "UPDATE_BOOK_ICON", "id" to bookId, "iconKey" to "food"))
        val events = AgentLoop(client("react"), registry).run("用 list_book_icons 给账本配图").toList()
        events.assertToolPairs(2, 1)
        assertEquals(ChangeType.UPDATE_BOOK_ICON,
            events.filterIsInstance<AgentEvent.PlanReady>().single().plan.changes.single().type)
        assertFalse(next().has("tools"))
        assertTrue("validation" in next().toString())
        assertTrue(db.ruleChangeAuditDao().list().isEmpty())
    }

    @Test fun assetIconsAreOptInAndScopedAcrossFollowUpsAndTopicChanges() {
        val profile = client().profile
        val task = Turn("user", "帮我的资产账户补齐图标")
        val keywords = requireNotNull(AssetIconCatalog.byKey("cash")).keywords
        for (native in listOf(true, false)) {
            fun request(vararg turns: Turn) = profile.request(turns.toList(), native).toString()
            val assets = listOf(request(task), request(task, Turn("user", "再换个图标")),
                request(Turn("user", "给支付宝配张图")), request(Turn("user", "Match account icons")),
                request(Turn("user", "用 list_asset_icons 和 list_builtin_asset_icons 为我匹配")))
            for (payload in assets) {
                assertTrue(BUILTIN_ASSET_ICONS in payload && ASSET_ICONS in payload && "UPDATE_ASSET_ICON" in payload)
                assertFalse(BOOK_ICONS in payload || CATEGORY_ICONS in payload || keywords in payload)
            }
            val mapping = request(Turn("user", "查一下资产映射"))
            assertTrue("search_asset_maps" in mapping && "UPSERT_ASSET_MAP" in mapping)
            val books = request(task, Turn("user", "再给现金账本配图"))
            val categories = request(task, Turn("user", "接下来替餐饮分类选图标"))
            assertTrue(BOOK_ICONS in books && CATEGORY_ICONS in categories)
            for (other in listOf(mapping, books, categories)) {
                assertFalse(ASSET_ICONS in other || BUILTIN_ASSET_ICONS in other || "UPDATE_ASSET_ICON" in other)
            }
        }
    }

    @Test fun assetToolCallsRedactImagesAndCardNumbersBeforeTheNextModelRequest() = runBlocking {
        val card = db.assetsDao().load().single().apply {
            name = "信用卡 6222 0000 1111 2222"
            type = AssetsType.CREDIT
            extras = "private-card-extras"
            icon = "data:image/png;base64,c3ludGhldGlj"
        }
        db.assetsDao().update(card)
        val calls = listOf(call(BUILTIN_ASSET_ICONS), call(ASSET_ICONS, obj("missingOnly" to false).toString(), 1))
        enqueue(choice(obj("tool_calls" to calls)))
        val op = obj("type" to "UPDATE_ASSET_ICON", "id" to card.id, "iconKey" to "credit_card")
        val args = obj("summary" to "更换信用卡图标", "operations" to listOf(op))
        enqueue(choice(obj("tool_calls" to listOf(call(PROPOSE, args.toString())))))
        val question = "给${card.name}换个图标"
        val loop = AgentLoop(client(), registry)
        val events = loop.run(question).toList()
        assertEquals(AgentEvent.Finished, events.last())
        val plan = events.filterIsInstance<AgentEvent.PlanReady>().single().plan
        assertEquals(AssetIconPreview("信用卡 ***", "external", "builtin:asset_icon_credit_card"),
            plan.changes.single().assetIcon)
        val first = next()
        val second = next()
        enqueue(reply("已切换到账本配图"))
        val history = listOf(ConversationPair(question, "替换原图 https://icons.example.invalid/card.png"))
        assertEquals(AgentEvent.Finished, loop.run("接下来给家庭账本配图", history).toList().last())
        val switched = next().toString()
        assertTrue(BOOK_ICONS in switched && ASSET_ICONS !in switched)
        for (payload in listOf(first.toString(), second.toString(), switched)) {
            assertTrue("信用卡 ***" in payload)
            assertTrue(listOf("6222", "c3ludGhldGlj", "base64", card.extras, "example.invalid").none { it in payload })
        }
        val results = second.getAsJsonArray("messages").map { it.asJsonObject }
            .filter { it["role"].asString == "tool" }
            .map { JsonParser.parseString(it["content"].asString).asJsonObject.getAsJsonArray("items") }
        assertEquals(26, results.first().size())
        assertEquals("external", results.last().single().asJsonObject["currentIcon"].asString)
        assertEquals(card.icon, db.assetsDao().getById(card.id)!!.icon)
        assertTrue(db.ruleChangeAuditDao().list().isEmpty())
    }

    @Test fun reactAssetSkillRejectsBookChangesAndCorrectsInvalidImageWithoutRepeatingIt() = runBlocking {
        fun submit(operation: JsonObject) = enqueue(reply(obj("action" to "tool", "name" to PROPOSE,
            "args" to obj("summary" to "匹配图标", "operations" to listOf(operation))).toString()))
        val id = db.assetsDao().load().single().id
        val url = "https://icons.example.invalid/cash.png"
        submit(obj("type" to "UPDATE_BOOK_ICON", "id" to db.bookNameDao().load().first().id, "iconKey" to "food"))
        submit(obj("type" to "UPDATE_ASSET_ICON", "id" to id, "iconKey" to url))
        submit(obj("type" to "UPDATE_ASSET_ICON", "id" to id, "iconKey" to "cash"))
        val events = AgentLoop(client("react"), registry).run("用 list_asset_icons 查看未配图的账户").toList()
        val change = events.filterIsInstance<AgentEvent.PlanReady>().single().plan.changes.single()
        assertEquals(ChangeType.UPDATE_ASSET_ICON, change.type)
        assertEquals(AssetIconPreview("现金", "", "builtin:asset_icon_cash"), change.assetIcon)
        assertFalse(next().has("tools"))
        assertTrue("validation" in next().toString())
        val retry = next().toString()
        assertTrue("iconKey" in retry && "example.invalid" !in retry)
        assertTrue(db.ruleChangeAuditDao().list().isEmpty())
    }

    @Test fun reasoningAndThinkTagsSplitAcrossChunksDoNotEnterBody() = runBlocking {
        enqueue(choice(obj("reasoning_content" to "思考")), reply("<th"), reply("ink>检查</thi"), reply("nk>正"), reply("文"))
        val events = AgentLoop(client(), registry).run("测试").toList()
        assertEquals("思考检查", events.filterIsInstance<AgentEvent.ThinkingDelta>().joinToString("") { it.text })
        assertEquals("正文", events.filterIsInstance<AgentEvent.TextDelta>().joinToString("") { it.text })
        assertEquals(AgentEvent.Finished, events.last())
        assertEquals("Bearer $key", server.takeRequest().getHeader("Authorization"))
    }

    @Test fun nativeStreamingReclassifiesEachToolPrefaceOnceWithoutReplayingTheAnswer() = runBlocking {
        enqueue(choice(obj("reasoning_content" to "核对")), reply("先查"),
            choice(obj("content" to "分类。", "tool_calls" to listOf(call("list_catalog")))))
        enqueue(choice(obj("reasoning_content" to "比对")), reply("再查"),
            choice(obj("tool_calls" to listOf(call("search_category_rules")))), reply("规则。"))
        enqueue(reply("还没有"), reply("分类规则。"))
        val events = AgentLoop(client(), registry).run("检查分类规则").toList()
        assertEquals(listOf(
            AgentEvent.ThinkingDelta("核对"),
            AgentEvent.TextDelta("先查"), AgentEvent.TextDelta("分类。"),
            AgentEvent.IntermediateText("先查分类。", 1),
            AgentEvent.ToolRunning(CATALOG, toolLabels.getValue(CATALOG), 1),
            AgentEvent.ToolFinished(1, false),
            AgentEvent.ThinkingDelta("比对"),
            AgentEvent.TextDelta("再查"), AgentEvent.TextDelta("规则。"),
            AgentEvent.IntermediateText("再查规则。", 2),
            AgentEvent.ToolRunning(CATEGORY_RULES, toolLabels.getValue(CATEGORY_RULES), 2),
            AgentEvent.ToolFinished(2, false),
            AgentEvent.TextDelta("还没有"), AgentEvent.TextDelta("分类规则。"), AgentEvent.Finished,
        ), events.filterNot { it is AgentEvent.ContextUsage })
        assertEquals(3, server.requestCount)
        repeat(2) { next() }
        // 移入折叠区仅改变展示。后续模型请求仍保留原生工具调用与正文的对应关系。
        val history = next().getAsJsonArray("messages").map { it.asJsonObject }.filter { it.has("tool_calls") }
        assertEquals(listOf("先查分类。", "再查规则。"), history.map { it["content"].asString })
        assertEquals("核对", history.first()["reasoning_content"].asString)
    }

    @Test fun repeatedIdsMalformedArgumentsAndUnknownNamesHaveIndependentSafeResults() = runBlocking {
        val requests = listOf(
            call(CATALOG, obj("keyword" to "sample-marker").toString()),
            call(CATALOG, "[]", 1),
            call("private-tool-marker", index = 2),
            call(STATS, obj("metric" to "invalid").toString(), 3),
        )
        requests.forEach { it.addProperty("id", "upstream-marker") }
        enqueue(choice(obj("tool_calls" to requests)))
        enqueue(reply("继续核对。"), choice(obj("tool_calls" to listOf(call(CATALOG)))))
        enqueue(reply("已核对"))
        val events = AgentLoop(client(), registry).run("核对目录").toList()
        events.assertToolPairs(5, 2, 3, 4)
        val starts = events.filterIsInstance<AgentEvent.ToolRunning>()
        assertEquals(listOf(CATALOG, CATALOG, "unknown", STATS, CATALOG), starts.map { it.name })
        assertTrue(starts[2].label.isNotBlank())
        assertFalse("marker" in events.toString())
        assertEquals(AgentEvent.IntermediateText("继续核对。", 5), events.filterIsInstance<AgentEvent.IntermediateText>().single())
        assertEquals(AgentEvent.Finished, events.last())
        next()
        val retry = next().toString()
        assertTrue("invalid_arguments" in retry && "unknown_tool" in retry && "validation" in retry)
        assertFalse("private-tool-marker" in retry)
    }

    @Test fun toolExceptionEndsTheActiveCallBeforeReportingASafeFailure() = runBlocking {
        enqueue(choice(obj("tool_calls" to listOf(call(BUFFER_PENDING)))))
        val savedEndpoint = YiMuEndpoint.lastChange
        val events = try {
            YiMuEndpoint.lastChange = { error("private settings failure") }
            AgentLoop(client(), registry).run("查缓冲区").toList()
        } finally {
            YiMuEndpoint.lastChange = savedEndpoint
        }
        assertEquals(listOf(
            AgentEvent.ToolRunning(BUFFER_PENDING, toolLabels.getValue(BUFFER_PENDING), 1),
            AgentEvent.ToolFinished(1, true),
            AgentEvent.Failed("unavailable"),
        ), events.afterEstimate())
        assertEquals(1, server.requestCount)
    }

    @Test fun interruptedFinalStreamRetainsPartialAnswerAfterTheCompletedTool() = runBlocking {
        enqueue(reply("先核对。"), choice(obj("tool_calls" to listOf(call(CATALOG)))))
        enqueue(reply("部分回答"), obj("choices" to listOf(obj("finish_reason" to "length"))))
        val events = AgentLoop(client(), registry).run("核对").toList()
        assertEquals(listOf(
            AgentEvent.TextDelta("先核对。"), AgentEvent.IntermediateText("先核对。", 1),
            AgentEvent.ToolRunning(CATALOG, toolLabels.getValue(CATALOG), 1),
            AgentEvent.ToolFinished(1, false), AgentEvent.TextDelta("部分回答"),
            AgentEvent.Failed("output_truncated"),
        ), events.filterNot { it is AgentEvent.ContextUsage })
    }

    @Test fun unsupportedToolsDowngradeOnceAndCacheByEndpointAndModel() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(422).setBody("""{"message":"tools are not supported here"}"""))
        enqueue(reply("""{"action":"tool","name":"list_catalog","args":{}}"""))
        enqueue(reply("{\"action\":\"final\",\"answer\":\"第一"), reply("行\\n第二行\"}"))
        val events = AgentLoop(client(), registry).run("你好").toList()
        assertEquals("第一行\n第二行", events.filterIsInstance<AgentEvent.TextDelta>().joinToString("") { it.text })
        assertTrue(next().has("tools"))
        assertFalse(next().has("tools"))
        assertTrue(next().toString().contains("饮品"))
        assertFalse(saved.contains("mock-credential"))
        assertFalse(saved.contains("127.0.0.1"))
        assertEquals(false, capabilities.supports(client().profile))
        assertNull(capabilities.supports(AgentProfile("P", server.url("/v1").toString(), key, "other")))
        enqueue(reply("""{"action":"final","answer":"OK"}"""))
        AgentLoop(client(), registry).run("again").toList()
        assertFalse(next().has("tools"))
    }

    @Test fun lateFallbackEncodesPastNativeCallsAsTextForBothProtocols() = runBlocking {
        for (provider in listOf("DeepSeek", "Gemini")) {
            enqueue(choice(obj("tool_calls" to listOf(call("list_catalog"), call("search_category_maps", index = 1)))))
            server.enqueue(MockResponse().setResponseCode(422).setBody("function calls unsupported"))
            enqueue(reply("""{"action":"final","answer":"已核对"}"""))
            val events = AgentLoop(client(provider = provider), registry).run("test").toList()
            assertEquals(AgentEvent.Finished, events.last())
            assertEquals(2, events.filterIsInstance<AgentEvent.ToolRunning>().size)
            repeat(2) { assertTrue(next().has("tools")) }
            val fallback = next()
            assertFalse(fallback.has("tools"))
            val turns = fallback.getAsJsonArray(if (provider == "Gemini") "contents" else "messages")
            assertTrue("饮品" in turns.toString())
            assertTrue(turns.none { it.asJsonObject["role"].asString == "tool" })
            for (token in listOf("tool_calls", "tool_call_id", "functionCall", "functionResponse", "thoughtSignature")) {
                assertFalse(token in turns.toString())
            }
        }
    }

    @Test fun geminiFunctionResponseAndThoughtSignatureUseNativeProtocol() = runBlocking {
        fun gemini(vararg parts: JsonObject) = obj("candidates" to listOf(obj("content" to obj("parts" to parts))))
        enqueue(gemini(obj("functionCall" to obj("name" to "list_catalog", "id" to "gem-call", "args" to JsonObject()),
            "thoughtSignature" to "signature")))
        enqueue(gemini(obj("thought" to true, "text" to "核对"), obj("text" to "收到")))
        val events = AgentLoop(client(provider = "Gemini"), registry).run("hi").toList()
        assertEquals("核对", events.filterIsInstance<AgentEvent.ThinkingDelta>().single().text)
        assertEquals("收到", events.filterIsInstance<AgentEvent.TextDelta>().single().text)
        val request = server.takeRequest()
        assertEquals(key, request.getHeader("x-goog-api-key"))
        assertFalse(request.path!!.contains("mock-credential"))
        assertTrue(request.path!!.endsWith("/models/model-A:streamGenerateContent?alt=sse"))
        val second = next()
        val parts = second["contents"].asJsonArray.map { it.asJsonObject["parts"].asJsonArray.first().asJsonObject }
        assertEquals("gem-call", parts[1]["functionCall"].asJsonObject["id"].asString)
        assertEquals("signature", parts[1]["thoughtSignature"].asString)
        assertEquals("gem-call", parts[2]["functionResponse"].asJsonObject["id"].asString)
        assertTrue("饮品" in parts[2].toString())
    }

    @Test fun probeAndForcedReactHaveNoUnintendedCalls() = runBlocking {
        enqueue(choice(obj("tool_calls" to listOf(call("list_catalog")))))
        assertTrue(client().probe())
        assertTrue(next().has("tools"))
        assertEquals(true, capabilities.supports(client().profile))
        enqueue(reply("""{"action":"final","answer":"OK"}"""))
        AgentLoop(client(mode = "react", thought = false), registry).run("test").toList()
        val req = next()
        assertFalse(req.has("tools"))
        assertFalse(req.has("thinking") || req.has("enable_thinking"))
        assertEquals(2, server.requestCount)
    }

    @Test fun nativeAndReactWriteProposalsEndTheTurnWithoutSendingWrites() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { mcp ->
            val tools = AgentToolRegistry(db) { YiMuMcpLedgerAdapter(mcp.config()) }
            val args = addBillProposal()
            for (mode in listOf("native", "react")) {
                val before = mcp.calls.size
                if (mode == "native") enqueue(choice(obj("tool_calls" to listOf(
                    call(PROPOSE_WRITES, args.toString()), call(STATS, index = 1)))))
                else enqueue(reply(obj("action" to "tool", "name" to PROPOSE_WRITES, "args" to args).toString()))
                val events = AgentLoop(client(mode), tools).run("预览").toList()
                val expected = if (mode == "native") listOf(PROPOSE_WRITES, STATS) else listOf(PROPOSE_WRITES)
                assertEquals(expected, events.filterIsInstance<AgentEvent.ToolRunning>().map { it.name })
                val plan = events.filterIsInstance<AgentEvent.WritePlanReady>().single().plan
                assertEquals("add_bill", plan.items.single().action)
                assertEquals(listOf(AgentEvent.WritePlanReady(plan), AgentEvent.Finished), events.takeLast(2))
                assertTrue(events.none { it is AgentEvent.IntermediateText })
                assertTrue(PROPOSE_WRITES in next().toString())
                assertEquals(if (mode == "native") listOf("get_overview") else emptyList(),
                    mcp.calls.drop(before).map { it.first })
                assertEquals(0, db.externalBillDao().count())
            }
            assertEquals(2, server.requestCount)
        }
    }

    @Test fun nativeRuleAndBillProposalsInEitherOrderKeepBothCardsAndFinalExplanation() = runBlocking {
        val rule = PROPOSE to obj("summary" to "咖啡分类", "operations" to listOf(createRule()))
        val write = PROPOSE_WRITES to addBillProposal()
        for (batch in listOf(listOf(rule, write), listOf(write, rule))) {
            val calls = batch.mapIndexed { index, (tool, args) -> call(tool, args.toString(), index) }
            enqueue(reply("请分别确认"), choice(obj("content" to "两项变更。", "tool_calls" to calls)))
            val events = AgentLoop(client(), registry).run("预览咖啡分类规则并记一笔餐饮支出").toList()
            val ruleCard = events.filterIsInstance<AgentEvent.PlanReady>().single()
            val billCard = events.filterIsInstance<AgentEvent.WritePlanReady>().single()
            assertEquals("咖啡分类", ruleCard.plan.summary)
            assertEquals(ChangeType.CREATE_CATEGORY_RULE, ruleCard.plan.changes.single().type)
            assertEquals("新增一笔", billCard.plan.summary)
            assertEquals("add_bill", billCard.plan.items.single().action)
            assertEquals(listOf(
                AgentEvent.TextDelta("请分别确认"), AgentEvent.TextDelta("两项变更。"),
                AgentEvent.ToolRunning(batch.first().first, toolLabels.getValue(batch.first().first), 1),
                AgentEvent.ToolFinished(1, false),
                AgentEvent.ToolRunning(batch.last().first, toolLabels.getValue(batch.last().first), 2),
                AgentEvent.ToolFinished(2, false),
                ruleCard, billCard, AgentEvent.Finished,
            ), events.afterEstimate())
            val prompt = next().getAsJsonArray("messages").first().asJsonObject["content"].asString
            assertTrue("同时调用 $PROPOSE 和 $PROPOSE_WRITES" in prompt)
            assertTrue("分别等待用户确认" in prompt && "不能声称已执行" in prompt)
            assertTrue(db.ruleRows().isEmpty())
            assertTrue(db.ruleChangeAuditDao().list().isEmpty())
            assertTrue(db.billInfoDao().getBillsByTimeRange(0, Long.MAX_VALUE).isEmpty())
        }
        assertEquals(2, server.requestCount)
    }

    @Test fun parallelInvalidRuleCanRetryWithoutDroppingOrRepeatingTheBillCard() = runBlocking {
        fun rule(category: String) = obj("summary" to "分类修正", "operations" to listOf(createRule(category = category)))
        enqueue(reply("先核实两项。"), choice(obj("tool_calls" to listOf(
            call(PROPOSE_WRITES, addBillProposal().toString()), call(PROPOSE, rule("餐饮 - 饮").toString(), 1)))))
        enqueue(choice(obj("tool_calls" to listOf(call("list_catalog")))))
        enqueue(choice(obj("tool_calls" to listOf(call(PROPOSE, rule("餐饮 - 饮品").toString())))))
        val events = AgentLoop(client(), registry).run("生成记账和分类预览").toList()
        assertEquals(AgentEvent.Finished, events.last())
        assertEquals("新增一笔", events.filterIsInstance<AgentEvent.WritePlanReady>().single().plan.summary)
        assertEquals("分类修正", events.filterIsInstance<AgentEvent.PlanReady>().single().plan.summary)
        events.assertToolPairs(4, 2)
        val preface = events.filterIsInstance<AgentEvent.IntermediateText>().single()
        assertEquals(AgentEvent.IntermediateText("先核实两项。", 1), preface)
        assertTrue(events.indexOf(preface) > events.indexOf(AgentEvent.ToolFinished(2, true)))
        assertTrue(events.indexOf(preface) < events.indexOfFirst { it is AgentEvent.ToolRunning && it.callId == 3 })
        next()
        val messages = next().getAsJsonArray("messages").toList().takeLast(2)
        assertTrue("preview" in messages.first().toString())
        assertTrue("餐饮 - 饮品" in messages.last().toString())
        assertTrue(db.ruleRows().isEmpty())
        assertTrue(db.billInfoDao().getBillsByTimeRange(0, Long.MAX_VALUE).isEmpty())
    }

    @Test fun assetIconsOnlyCarryThroughConsecutiveFollowUpsAndDoNotMaskLaterAmounts() {
        val task = ConversationPair("为资产配图", "选好图标")
        val amount = "123456789012"
        fun payload(current: String, history: List<ConversationPair>) =
            ConversationContext(client(), AgentPrivacy("", ""), history, "之前用 list_asset_icons 给资产配图", current)
                .payload(true).toString()
        // 摘要本身提到工具名称，必须核对实际提供给模型的工具列表。
        fun tools(current: String, history: List<ConversationPair>) =
            JsonParser.parseString(payload(current, history)).asJsonObject.getAsJsonArray("tools")
                .map { it.asJsonObject.getAsJsonObject("function").get("name").asString }
        assertTrue(ASSET_ICONS in tools("再换一个", listOf(task)))
        val follow = listOf(task, ConversationPair("换一个", "换成储蓄卡"))
        val chain = follow + ConversationPair("再换一个", "推荐卡号 $amount")
        assertTrue(ASSET_ICONS in tools("再换一个", follow))
        assertTrue(ASSET_ICONS in tools("继续", chain))
        assertFalse(ASSET_ICONS in tools("换一个月查账", chain))
        assertFalse(amount in payload("换一个月查账", chain))
        assertFalse(ASSET_ICONS in tools("继续", chain + List(5) { ConversationPair("换一个", "好") }))
        assertTrue(BOOK_ICONS in tools("账本也配图标", chain))
        for (history in listOf(emptyList(), listOf(task), listOf(task, ConversationPair("上月总额", "二十")))) {
            val normal = payload("继续查询大于 $amount 的收入", history)
            assertFalse("UPDATE_ASSET_ICON" in normal)
            assertTrue(amount in normal)
        }
        assertFalse("UPDATE_ASSET_ICON" in payload("继续", listOf(task, ConversationPair("上月总额", "二十"))))
    }

    @Test fun outOfScopeCategoryIconCannotRideAlongsideAValidBillProposal() = runBlocking {
        val category = db.categoryDao().all().single { it.name == "饮品" }
        val op = obj("type" to "UPDATE_CATEGORY_ICON", "id" to category.id, "iconKey" to "coffee")
        val proposal = obj("summary" to "分类配图", "operations" to listOf(op))
        enqueue(choice(obj("tool_calls" to listOf(
            call(PROPOSE_WRITES, addBillProposal().toString()), call(PROPOSE, proposal.toString(), 1)))))
        enqueue(reply("已保留支出预览。"))
        val events = AgentLoop(client(), registry).run("给账本配图，同时记一笔餐饮支出").toList()
        assertEquals(listOf(PROPOSE_WRITES, PROPOSE), events.filterIsInstance<AgentEvent.ToolRunning>().map { it.name })
        events.assertToolPairs(2, 2)
        assertTrue(events.none { it is AgentEvent.PlanReady })
        assertEquals("add_bill", events.filterIsInstance<AgentEvent.WritePlanReady>().single().plan.items.single().action)
        assertEquals(AgentEvent.Finished, events.last())
        assertEquals(2, server.requestCount)
        next()
        val correction = next().getAsJsonArray("messages").last().asJsonObject
        assertTrue(JsonParser.parseString(correction["content"].asString).asJsonObject["retry"].asBoolean)
        assertTrue(db.ruleChangeAuditDao().list().isEmpty())
        assertTrue(db.billInfoDao().getBillsByTimeRange(0, Long.MAX_VALUE).isEmpty())
    }

    @Test fun schemaDescribesLedgerFieldsSeparatelyFromRuleChanges() {
        val tools = declarations.associate { it["name"].asString to it["parameters"].asJsonObject["properties"].asJsonObject }
        val stats = tools.getValue(STATS)
        assertEquals(17, stats["metric"].asJsonObject["enum"].asJsonArray.size())
        assertTrue(stats.keySet().containsAll(listOf("withSubCategory", "mergeSubTags", "offset", "limit",
            "account", "investment", "includeSettled", "includeInvestments", "includeEnded")))
        assertTrue(tools.getValue(BILLS).keySet().containsAll(listOf("includeExcluded", "sort", "ids")))
        val writes = tools.getValue(PROPOSE_WRITES)["operations"].asJsonObject["items"].asJsonObject
        assertEquals(7, writes["properties"].asJsonObject["action"].asJsonObject["enum"].asJsonArray.size())
        val rule = tools.getValue(PROPOSE)["operations"].asJsonObject["items"].asJsonObject
            .getAsJsonObject("properties").getAsJsonObject("rule").getAsJsonObject("properties")
        assertEquals(listOf("record", "uncertain", "ignore"),
            rule.getAsJsonObject("action").getAsJsonArray("enum").map { it.asString })
        assertFalse("delete_bill" in tools.getValue(PROPOSE).toString())
        assertTrue("本轮工具返回值" in systemPrompt(true))
    }

    @Test fun plainLanguageRepliesKeepBufferFieldsInToolsAndBothWireFormats() = runBlocking {
        val id = db.billInfoDao().insert(BillInfoModel(state = BillState.Wait2Edit, money = 18.0, appDataId = 19))
        val answer = "有一笔 18 元的支出还没有提交。"
        for (native in listOf(true, false)) {
            if (native) {
                enqueue(choice(obj("tool_calls" to listOf(call(BUFFER_PENDING)))))
                enqueue(reply(answer))
            } else {
                enqueue(reply(obj("action" to "tool", "name" to BUFFER_PENDING, "args" to obj()).toString()))
                enqueue(reply(obj("action" to "final", "answer" to answer).toString()))
            }
            val events = AgentLoop(client(if (native) "native" else "react"), registry).run("还有什么待办？").toList()
            assertEquals(listOf(BUFFER_PENDING), events.filterIsInstance<AgentEvent.ToolRunning>().map { it.name })
            assertEquals(answer, events.filterIsInstance<AgentEvent.TextDelta>().joinToString("") { it.text })
            val request = next()
            val prompt = request["messages"].asJsonArray.first().asJsonObject["content"].asString
            for (term in listOf("普通记账用户", "包名", "内部编号", "反引号", "未提交", "疑似重复", "支出")) {
                assertTrue(term, term in prompt)
            }
            assertEquals(native, request.has("tools"))
            if (!native) assertTrue("""{"action":"final","answer":"..."}""" in prompt)
            val result = next()["messages"].asJsonArray.last().asJsonObject["content"].asString
            val row = JsonParser.parseString(result.substringAfter("\n")).asJsonObject["items"].asJsonArray.single().asJsonObject
            assertEquals(id, row["localBillId"].asLong)
            assertEquals(19, row["appDataId"].asInt)
            assertEquals("Wait2Edit", row["state"].asString)
        }
    }

    @Test fun rawMessageToRecognitionPreviewUsesTheSameSchemaAndPrivacyInNativeAndReact() = runBlocking<Unit> {
        val appId = "com.example.receipt"
        val id = db.dataDao().insert(org.ezbook.server.db.model.AppDataModel().apply {
            app = appId
            data = obj("message" to "已支付8.50元", "card" to "1234567890123456", "private" to key).toString()
        })
        fun steps(action: String) = listOf(
            RAW_DATA to obj("id" to id),
            RECOGNITION_RULES to obj("app" to appId, "type" to "DATA"),
            CAPTURE_CONFIG to obj(),
            BUFFER_PENDING to obj(),
            PROPOSE to obj("summary" to "验证报文", "operations" to listOf(obj(
                "type" to "CREATE_LOCAL_RULE", "appDataId" to id,
                "rule" to obj("name" to "模拟消费", "app" to appId, "type" to "DATA", "action" to action,
                    "regex" to """已支付([0-9.]+)元""", "money" to "$1"),
            ))),
        )
        for (mode in listOf("native", "react")) for (action in listOf("record", "uncertain")) {
            val steps = steps(action)
            for ((tool, args) in steps) {
                if (mode == "native") enqueue(choice(obj("tool_calls" to listOf(call(tool, args.toString())))))
                else enqueue(reply(obj("action" to "tool", "name" to tool, "args" to args).toString()))
            }
            val events = AgentLoop(client(mode), registry).run("根据已选报文创建本地规则").toList()
            assertEquals(steps.map { it.first }, events.filterIsInstance<AgentEvent.ToolRunning>().map { it.name })
            val requests = List(steps.size) { next().toString() }
            for ((name, _) in steps) assertTrue(name in requests.first())
            assertTrue("CREATE_LOCAL_RULE" in requests.first() && "UPDATE_CAPTURE_CONFIG" in requests.first())
            assertTrue("已支付8.50元" in requests.last())
            assertFalse(requests.any { "mock-credential" in it || "1234567890123456" in it })
            val plan = events.filterIsInstance<AgentEvent.PlanReady>().single().plan
            val preview = requireNotNull(plan.changes.single().impact.recognition)
            assertEquals("8.5", preview.extracted["money"])
            assertEquals(action == "uncertain", preview.uncertain)
            assertTrue(db.ruleDao().queryApps().isEmpty())
            assertTrue(db.ruleChangeAuditDao().list().isEmpty())
        }
    }

    @Test fun monthlyReviewThroughNativeAndReactIsReadOnlyUntilExplicitApply() = runBlocking {
        val validator = RuleChangeValidator(db, DryRunEvaluator(hostJs))
        val executor = RuleChangeExecutor(db, validator)
        val responses = listOf(RECONCILE to obj(), "list_catalog" to obj(), "search_category_rules" to obj(),
            PROPOSE to obj("summary" to "调整咖啡消费", "operations" to listOf(createRule())))
        FakeYiMuMcpServer().use { mcp ->
            mcp.respond = { _, _ -> obj("bills" to listOf(obj("bill_id" to "secret-id", "type" to "expense",
                "category" to "其他", "time" to System.currentTimeMillis(), "amount" to 16.8, "remark" to "咖啡"))).toString() }
            val tools = AgentToolRegistry(db, validator) { YiMuMcpLedgerAdapter(mcp.config()) }
            for (mode in listOf("native", "react")) {
                for ((tool, args) in responses) {
                    if (mode == "native") enqueue(choice(obj("tool_calls" to listOf(call(tool, args.toString())))))
                    else enqueue(reply(obj("action" to "tool", "name" to tool, "args" to args).toString()))
                }
                val events = AgentLoop(client(mode), tools).run("巡检").toList()
                assertEquals(responses.map { it.first }, events.filterIsInstance<AgentEvent.ToolRunning>().map { it.name })
                val plan = events.filterIsInstance<AgentEvent.PlanReady>().single().plan
                val history = List(4) { next() }.last().toString()
                assertTrue("misclassifiedCandidates" in history && "其他" in history)
                assertTrue("咖啡" in history)
                // 纯镜像可返回备注，但不能将其标作识别到的商户。
                val normalized = history.replace("\\\"", "\"")
                assertTrue(""""remark":"咖啡"""" in normalized)
                assertFalse(""""shopName":"咖啡"""" in normalized)
                assertFalse("secret-id" in history)
                assertTrue(db.ruleRows().isEmpty())
                assertTrue(executor.history().all { it.undone })
                val applied = executor.apply(plan, setOf(1))
                assertEquals(1, db.categoryRuleDao().loadEnabled().size)
                executor.rollback(applied.auditId)
                assertTrue(db.ruleRows().isEmpty())
                assertTrue(executor.history().all { it.undone })
            }
            assertEquals(listOf("query_bills", "query_bills"), mcp.calls.map { it.first })
        }
    }

    @Test fun credentialsNeverReturnToModelInToolCallsResultsOrValidationFailures() = runBlocking {
        val token = "ledger-part\"two\\third==,privateID"
        val tools = AgentToolRegistry(db) { YiMuMcpLedgerAdapter(YiMuMcpConfig(token = token)) }
        db.externalBillDao().insert(ExternalBillModel(source = YIMU, remoteId = "privateID", type = "expense",
            time = System.currentTimeMillis(), category = json.toJson(mapOf("text" to token)), remark = key,
            account = "Authorization: Bearer $key", bookName = "138000012345", tagsJson = json.toJson(listOf(key))))
        for (mode in listOf("native", "react")) {
            val inputs = listOf(obj("keyword" to token), obj("keyword" to key), obj())
            for (args in inputs) {
                if (mode == "native") enqueue(choice(obj("tool_calls" to listOf(call(BILLS, args.toString())))))
                else enqueue(reply(obj("action" to "tool", "name" to BILLS, "args" to args).toString()))
            }
            enqueue(reply(if (mode == "native") "OK" else """{"action":"final","answer":"OK"}"""))
            val events = AgentLoop(client(mode), tools).run("明细").toList()
            assertEquals(AgentEvent.Finished, events.last())
            events.assertToolPairs(3, 1, 2)
            val body = List(4) { next().toString() }.joinToString()
            assertTrue("invalid_arguments" in body && "local_cache" in body)
            for (hidden in listOf("ledger-part", "two\\", "third", "mock-credential", "slash", "Authorization",
                "Bearer", "privateID", "1380000")) assertFalse(hidden in body)
        }
    }

    @Test fun splitCredentialsNeverReachTheNextTurnAsIndividualTags() = runBlocking {
        val modelKey = "firstModelSegment,secondModelSegment"
        val ledgerKey = "firstLedgerSegment,secondLedgerSegment"
        val at = System.currentTimeMillis()
        val tags = (modelKey + "," + ledgerKey).split(",")
        db.externalBillDao().insert(ExternalBillModel(source = YIMU, remoteId = "test", type = "expense",
            time = at, category = "餐饮", tagsJson = json.toJson(tags + "咖啡")))
        db.billInfoDao().insert(BillInfoModel(time = at, tags = ledgerKey, cateName = modelKey.replace(",", "-")))
        FakeYiMuMcpServer().use { mcp ->
            mcp.respond = { _, _ -> obj("bills" to listOf(
                obj("bill_id" to "first", "type" to "income", "amount" to 10, "time" to at, "tags" to modelKey),
                obj("bill_id" to "second", "type" to "income", "amount" to 10, "time" to at, "tags" to "咖啡,早餐")
            )).toString() }
            for (mode in listOf("native", "react")) for (online in listOf(true, false)) {
                val model = AgentLlmClient(AgentProfile("DeepSeek", server.url("/v1").toString(), modelKey, "test", mode = mode))
                val tools = AgentToolRegistry(db) {
                    YiMuMcpLedgerAdapter(if (online) mcp.config() else YiMuMcpConfig(token = ledgerKey))
                }
                if (mode == "native") enqueue(choice(obj("tool_calls" to listOf(call(BILLS)))))
                else enqueue(reply(obj("action" to "tool", "name" to BILLS, "args" to obj()).toString()))
                enqueue(reply(if (mode == "native") "OK" else """{"action":"final","answer":"OK"}"""))
                val events = AgentLoop(model, tools).run("查账").toList()
                assertEquals(AgentEvent.Finished, events.last())
                next()
                val result = next().toString()
                assertTrue("咖啡" in result)
                if (online) assertTrue("早餐" in result)
                tags.forEach { assertFalse(it in result) }
            }
        }
    }

    @Test fun middlePageMetadataCannotHideLinkedBillsFromTheModel() = runBlocking {
        val at = System.currentTimeMillis()
        val id = db.billInfoDao().insert(BillInfoModel(time = at, money = 10.0, state = BillState.Synced))
        FakeYiMuMcpServer().use { mcp ->
            db.mcpWriteAuditDao().insert(McpWriteAuditModel(localBillId = id, action = "add_bill",
                remoteBillId = "row-2", writeLogId = "receipt"))
            mcp.respond = { _, args ->
                val offset = args["offset"].asInt
                val row = obj("bill_id" to "row-$offset", "type" to "expense", "amount" to 10, "time" to at)
                obj("bills" to listOf(row)).apply {
                    when (offset) {
                        0 -> addProperty("truncated", true)
                        1 -> add("meta", obj("pagination" to obj("total" to 3, "has_more" to true, "next_offset" to 2)))
                        else -> addProperty("truncated", false)
                    }
                }.toString()
            }
            val tools = AgentToolRegistry(db, RuleChangeValidator(db, DryRunEvaluator(hostJs))) { YiMuMcpLedgerAdapter(mcp.config()) }
            enqueue(choice(obj("tool_calls" to listOf(call(RECONCILE)))))
            enqueue(reply("OK"))
            assertEquals(AgentEvent.Finished, AgentLoop(client(), tools).run("巡检本月").toList().last())
            assertEquals(listOf(0, 1, 2), mcp.calls.map { it.second["offset"].asInt })
            next()
            val tool = next()["messages"].asJsonArray.last().asJsonObject
            val report = JsonParser.parseString(tool["content"].asString).asJsonObject
            assertTrue(report["yimuOnline"].asBoolean)
            assertEquals(0, report["summary"].asJsonObject["missingInYiMu"].asInt)
            assertEquals(2, report["summary"].asJsonObject["yimuOnly"].asInt)
        }
    }

    @Test fun sixteenParallelCallsShareTheSameLimitAsSequentialSteps() = runBlocking {
        enqueue(choice(obj("tool_calls" to List(16) { call("list_catalog", index = it) })))
        enqueue(reply("完成"))
        val events = AgentLoop(client(), registry).run("读目录").toList()
        assertEquals(16, events.filterIsInstance<AgentEvent.ToolRunning>().size)
        assertEquals(AgentEvent.Finished, events.last())
        assertTrue(db.ruleChangeAuditDao().list().isEmpty())
    }

    @Test fun geminiDeclaresAndRunsFinancialQueryWithRealCrossMonthComparison() = runBlocking {
        FakeYiMuMcpServer().use { mcp ->
            val tools = AgentToolRegistry(db, ledger = { YiMuMcpLedgerAdapter(mcp.config()) })
            fun frame(part: JsonObject) = obj("candidates" to listOf(obj("content" to obj("parts" to listOf(part)))))
            enqueue(frame(obj("functionCall" to obj("name" to STATS, "args" to obj("metric" to "compare_periods")))))
            enqueue(frame(obj("text" to "支出减少了")), frame(obj("text" to "5 元")))
            val events = AgentLoop(client(provider = "Gemini"), tools).run("对比").toList()
            assertEquals("支出减少了5 元", events.filterIsInstance<AgentEvent.TextDelta>().joinToString("") { it.text })
            val declarations = next()["tools"].asJsonArray.single().asJsonObject["functionDeclarations"].asJsonArray
            assertTrue(declarations.map { it.asJsonObject.string("name") }.containsAll(listOf(RECONCILE, STATS, BILLS)))
            val sent = next()["contents"].toString()
            assertTrue("previous" in sent && "yimu_mcp" in sent && "10.0" in sent)
        }
    }

    @Test fun cancellationClosesSocketDuringEveryLedgerToolNotOnlyTheCollector() = runBlocking {
        for (tool in listOf(STATS, BILLS, RECONCILE)) {
            ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { socket ->
                val ready = CompletableDeferred<Unit>()
                val peer = async(Dispatchers.IO) {
                    socket.soTimeout = 10000
                    // MCP 禁止复用空闲回环连接。每一步都接受新的 socket，最终正文挂起时验证对端关闭。
                    fun step(status: Int, body: String, more: Int = 0) = socket.accept().use { connection ->
                        connection.soTimeout = 10000
                        val input = connection.getInputStream().bufferedReader()
                        val output = connection.getOutputStream()
                        var size = 0
                        while (true) {
                            val line = input.readLine() ?: error("early close")
                            if (line.isEmpty()) break
                            if (line.startsWith("Content-Length:", true)) size = line.substringAfter(":").trim().toInt()
                        }
                        repeat(size) { check(input.read() >= 0) }
                        output.write(("HTTP/1.1 $status OK\r\nContent-Type: application/json\r\n" +
                            "Content-Length: ${body.length + more}\r\n\r\n$body").toByteArray())
                        output.flush()
                        if (more == 0) return@use true
                        ready.complete(Unit)
                        try { input.read() == -1 } catch (_: SocketException) { true }
                    }
                    step(200, """{"jsonrpc":"2.0","id":1,"result":{}}""")
                    step(202, "")
                    step(200, "{", more = 300)
                }
                val tools = AgentToolRegistry(db) {
                    YiMuMcpLedgerAdapter(YiMuMcpConfig("http://127.0.0.1:${socket.localPort}/mcp", "mock-ledger", enabled = true))
                }
                enqueue(choice(obj("tool_calls" to listOf(call(tool, if (tool == STATS) """{"metric":"overview"}""" else "{}")))))
                val events = mutableListOf<AgentEvent>()
                val job = async(Dispatchers.IO) { AgentLoop(client(), tools).run("cancel").toList(events) }
                withTimeout(10000) { ready.await() }
                withTimeout(5000) {
                    job.cancelAndJoin()
                    assertTrue(peer.await())
                }
                assertTrue(job.isCancelled)
                // 停止时保留正在执行的调用，由界面标为中断，不能伪报完成或失败。
                assertEquals(listOf(AgentEvent.ToolRunning(tool, toolLabels.getValue(tool), 1)), events.afterEstimate())
            }
        }
        assertEquals(3, server.requestCount)
    }

    @Test fun cancelDuringSseAfterCrossMonthQueryAndContinue() = runBlocking {
        FakeYiMuMcpServer().use { mcp ->
            val tools = AgentToolRegistry(db, ledger = { YiMuMcpLedgerAdapter(mcp.config()) })
            enqueue(choice(obj("tool_calls" to listOf(call(STATS, """{"metric":"compare_periods"}""")))))
            val head = "data: ${reply("支出")}\n\n"
            server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream")
                // 仅写入首帧及填充，挂起等待客户端主动关闭。
                .setBody(head + ":".repeat(8192)).setHeader("Content-Length", 1_048_576))
            val first = CompletableDeferred<Unit>()
            val loop = AgentLoop(client(), tools)
            val job = async(Dispatchers.IO) {
                loop.run("对比").collect { if (it == AgentEvent.TextDelta("支出")) first.complete(Unit) }
            }
            withTimeout(10000) { first.await() }
            withTimeout(5000) { job.cancelAndJoin() }
            assertTrue(job.isCancelled)
            assertEquals("compare_periods", mcp.calls.single().first)
            enqueue(reply("next"))
            assertEquals(AgentEvent.Finished, loop.run("继续").toList().last())
        }
    }

    @Test fun hardCapSixteenRequestsEvenOnInfiniteToolCalls() = runBlocking {
        repeat(16) { enqueue(choice(obj("tool_calls" to listOf(call("list_catalog"))))) }
        val events = AgentLoop(client(), registry).run("repeat").toList()
        assertEquals(16, server.requestCount)
        assertEquals(15, events.filterIsInstance<AgentEvent.ToolRunning>().size)
        events.assertToolPairs(15)
        assertEquals(AgentEvent.Failed("limit"), events.last())
    }

    private fun List<AgentEvent>.afterEstimate(): List<AgentEvent> {
        val first = first() as AgentEvent.ContextUsage
        assertTrue(!first.measured && first.usedTokens > 0 && first.contextLength == 128_000)
        return drop(1)
    }

    @Test fun multilineSseWaitsForEntireObjectAndIgnoresCommentLines() = runBlocking {
        val raw = "\uFEFF: ready\r\n" +
            "data: {\"choices\":[{\"delta\":{\"content\":\"多行消息\"}\r\n" +
            ": ping\r\ndata: }]}\r\n\r\ndata: [DONE]\r\n\r\n"
        server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setChunkedBody(raw, 3))
        assertEquals(listOf(AgentEvent.TextDelta("多行消息"), AgentEvent.Finished),
            AgentLoop(client(), registry).run("test").toList().afterEstimate())
    }

    @Test fun sseSupportsUnterminatedFinalLineAndAdjacentDataFrames() = runBlocking {
        val frames = "data: ${reply("A")}\ndata: ${reply("B")}"
        for (suffix in listOf("", "\n\ndata: [DONE]", "\ndata: [DONE]")) {
            server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(frames + suffix))
            assertEquals(listOf(AgentEvent.TextDelta("A"), AgentEvent.TextDelta("B"), AgentEvent.Finished),
                AgentLoop(client(), registry).run("test").toList().afterEstimate())
        }
    }

    @Test fun cancelledReadDoesNotWaitForTimeout() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val work = async(Dispatchers.IO) { AgentLoop(client(), registry).run("cancel").toList() }
        assertNotNull(server.takeRequest(3, TimeUnit.SECONDS))
        withTimeout(5000) { work.cancelAndJoin() }
        assertTrue(work.isCancelled)
    }

    @Test fun reflectedCredentialIsRejectedBeforeProposal() = runBlocking {
        val args = obj("summary" to "echo $key", "operations" to listOf(assetOp()))
        enqueue(choice(obj("tool_calls" to listOf(call(PROPOSE, args.toString())))))
        enqueue(reply("end"))
        val events = AgentLoop(client(), registry).run("test").toList()
        assertTrue(events.none { it is AgentEvent.PlanReady })
        assertTrue(db.ruleChangeAuditDao().list().isEmpty())
    }

    @Test fun reactStreamSurvivesSplitEscapes() {
        val decoder = ReactAnswer()
        val output = listOf("{\"action\":\"fi", "nal\",\"ans", "wer\":\"a\\", "u4e", "2d\\", "n\\\"", "x\"}")
            .joinToString("") { decoder.delta(it) }
        assertEquals("a中\n\"x", output)
    }

    @Test fun authenticationErrorsNeverEscapeOrTriggerFallback() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401).setBody("Authorization: Bearer $key 敏感账单"))
        val error = AgentLoop(client(), registry).run("test").toList()
        assertEquals(AgentEvent.Failed("http_401"), error.afterEstimate().single())
        val output = error.toString() + ShadowLog.getLogs().joinToString { it.msg } +
            db.logDao().loadPage(300, 0).joinToString { it.message }
        for (secret in listOf("mock-credential", "Authorization", "Bearer ", "敏感账单")) assertFalse(secret in output)
        assertEquals(1, server.requestCount)
    }

    @Test fun reactUnderstandsShortPrefacesToFencedAndPlainObjects() = runBlocking {
        val args = obj("keyword" to "Basic 套餐 @茶店 http://demo.invalid/202604")
        val tool = obj("action" to "tool", "name" to "search_recent_bills", "args" to args)
        for (text in listOf("我先查账：\n```json\n$tool\n```", "我将查询近期账单。$tool")) {
            enqueue(reply(text))
            enqueue(reply("""查询完毕：{"action":"final","answer":"结果 {0}"}"""))
            val events = AgentLoop(client(mode = "react"), registry).run("查账").toList()
            assertEquals("search_recent_bills", events.filterIsInstance<AgentEvent.ToolRunning>().single().name)
            assertEquals("结果 {0}", events.filterIsInstance<AgentEvent.TextDelta>().single().text)
            next()
            val history = next().toString()
            assertTrue("Basic 套餐" in history && "invalid_arguments" !in history)
        }
    }

    @Test fun azureQueryAndSameOriginRedirectRetainAuthenticationButExternalRedirectStops() = runBlocking<Unit> {
        val endpoint = server.url("/openai/deployments/m?api-version=2024-10-21")
        val profile = AgentProfile("ChatGPT", endpoint.toString(), key, "m")
        val query = "api-version=2024-10-21"
        assertTrue(profile.modelUrls().all { it.query == query })
        for (status in listOf(301, 302, 307, 308)) {
            server.enqueue(MockResponse().setResponseCode(status).setHeader("Location", "/target?$query"))
            enqueue(reply("ok"))
            assertEquals(AgentEvent.Finished, AgentLoop(AgentLlmClient(profile), registry).run("查账").toList().last())
            val original = server.takeRequest()
            assertEquals("/openai/deployments/m/chat/completions?$query", original.path)
            val forwarded = server.takeRequest()
            assertEquals("Bearer $key", forwarded.getHeader("Authorization"))
            assertEquals("POST", forwarded.method)
            assertEquals("/target?$query", forwarded.path)
            assertTrue(original.bodySize > 0 && original.body == forwarded.body)
        }
        MockWebServer().use { other ->
            other.enqueue(MockResponse().setResponseCode(401))
            for (provider in listOf("Gemini", "ChatGPT")) {
                server.enqueue(MockResponse().setResponseCode(307).setHeader("Location", other.url("/leak")))
                val events = AgentLoop(client(provider = provider), registry).run("查账").toList()
                assertEquals(AgentEvent.Failed("redirect"), events.last())
                assertFalse(key in events.toString())
            }
            assertEquals(0, other.requestCount)
        }
    }

    @Test fun reactTreatsExamplesAndNonActionObjectsAsText() = runBlocking {
        val examples = listOf("""例子 {"action":"tool","name":"list_catalog"}，请保留。""",
            """{"action":["final"],"answer":17}""", """{"action":4}""", """{"amount":21}""",
            """{"action":"example"}""")
        for (text in examples) {
            enqueue(reply(text))
            val events = AgentLoop(client(mode = "react"), registry).run("说明").toList()
            assertEquals(AgentEvent.Finished, events.last())
            assertEquals(text, events.filterIsInstance<AgentEvent.TextDelta>().joinToString("") { it.text })
            assertTrue(events.none { it is AgentEvent.ToolRunning })
            next()
        }
    }

    @Test fun reactRecoversEscapedPatternsAcrossSseFramesOnce() = runBlocking {
        enqueue(reply("{\"action\":\"final\",\"answer\":\"abc\\"),
            reply("d+\\s"), reply("\\u4"), reply("e2d\"}"))
        val events = AgentLoop(client(mode = "react"), registry).run("说明").toList()
        assertEquals(AgentEvent.Finished, events.last())
        assertEquals("abc\\d+\\s中", events.filterIsInstance<AgentEvent.TextDelta>().joinToString("") { it.text })
        val stream = ReactAnswer()
        assertEquals("\\d\\s", stream.delta("""{"action":"final","answer":"\d\s"""))
        assertEquals("\\'", stream.delta("\\'\"}"))
        assertTrue(stream.completed)
    }

    @Test fun geminiThinkingConfigurationOnlyForCapableModels() {
        fun generation(name: String, enabled: Boolean) =
            AgentProfile("Gemini", server.url("/v1beta").toString(), key, name, thinking = enabled)
                .request(emptyList(), native = true).getAsJsonObject("generationConfig")
        for (name in listOf("gemini-1.5-pro", "gemini-2.0-flash", "gemini-30", "gemini-2.50", "other")) {
            for (enabled in listOf(false, true)) assertFalse(generation(name, enabled).has("thinkingConfig"))
        }
        for (model in listOf("gemini-2.5-flash", "gemini-2.5-pro", "models/gemini-3.1-pro-preview")) {
            assertTrue(generation(model, true).getAsJsonObject("thinkingConfig")["includeThoughts"].asBoolean)
        }
        assertFalse(generation("gemini-2.5-pro-preview", false).has("thinkingConfig"))
        assertEquals(0, generation("gemini-2.5-flash", false).getAsJsonObject("thinkingConfig")["thinkingBudget"].asInt)
        assertEquals("low", generation("gemini-3-flash", false).getAsJsonObject("thinkingConfig")["thinkingLevel"].asString)
    }

    @Test fun reactAcceptsOnlyAnEntireStrictToolEnvelopeAndPreservesPrefixedExamples() = runBlocking {
        val example = """{"action":"final","answer":"示例"}"""
        for (text in listOf(
            "$example 后续解释", "$example 与 $example", "```json\n$example\n```\n实际说明",
            """{"action":tool,"name":"list_catalog","args":{}}""",
            """{"action":"final","action":"tool","name":"list_catalog","args":{}}""",
            """{"action":'tool',"name":"list_catalog","args":{}}""",
            """{"action":"tool","name":"list_catalog","args":{}} {}""",
        )) {
            enqueue(*text.chunked(2).map { reply(it) }.toTypedArray())
            val events = AgentLoop(client(mode = "react"), registry).run("说明").toList()
            assertEquals(AgentEvent.Finished, events.last())
            assertEquals(text, events.filterIsInstance<AgentEvent.TextDelta>().joinToString("") { it.text })
            assertTrue(events.none { it is AgentEvent.ToolRunning })
            next()
        }
    }

    @Test fun reactPreviewsSplitAnswerBeforeItsSingleDefinitiveText() = runBlocking {
        enqueue(reply("{\"action\":\"final\",\"answer\":\"段"), reply("落\\d\"}"))
        val events = AgentLoop(client(mode = "react"), registry).run("说明").toList()
        assertEquals("段", events.filterIsInstance<AgentEvent.PreviewDelta>().first().text)
        assertEquals("段落\\d", events.filterIsInstance<AgentEvent.TextDelta>().single().text)
        assertEquals(AgentEvent.Finished, events.last())
    }
}
