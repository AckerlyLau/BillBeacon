package org.ezbook.server.ledger.yimu

import com.google.gson.JsonParser
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import net.ankio.auto.http.api.YiMuMcpAPI
import org.ezbook.server.analysis.seedExpenseBook
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.CategoryMapModel
import org.ezbook.server.db.model.CategoryRuleModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.db.model.McpWriteAuditModel
import org.ezbook.server.db.model.RefundMatchModel
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.testing.CoreTestBase
import org.junit.Assert.*
import org.junit.Test
import org.ezbook.server.tools.parseTime

class YiMuReviewPipelineTest : CoreTestBase() {
    private val time = parseTime("2026-06-02 00:03")!!
    private val remote = ExternalBillModel(source = "yimu_mcp", remoteId = "E", type = "expense",
        time = time, money = 18.0, category = "餐饮", account = "钱包", tagsJson = """["旧"]""")
    private val local = BillInfoModel(type = BillType.Expend, time = time, money = 18.0, accountNameFrom = "钱包")

    @Test fun mergedCategorySpellingNeedsNeitherReviewNorLinkedBillUpdate() = runBlocking<Unit> {
        db.seedExpenseBook("账本甲", "食品餐饮 - 午餐", "其他")
        db.categoryRuleDao().insert(CategoryRuleModel().apply {
            js = """return {category: "食品餐饮 - 午餐"};"""
        })
        FakeYiMuMcpServer().use { fake ->
            fake.respond = { tool, _ ->
                if (tool == "query_bills") """
                    {"book_name":"账本甲","bills":[
                      {"bill_id":501,"type":"expense","amount":12,"time":"2026-06-02 00:03","category":"食品餐饮-午餐"},
                      {"bill_id":502,"type":"expense","amount":12,"time":"2026-06-02 00:03","category":"食品餐饮 - 午餐"}
                    ]}
                """ else null
            }
            val client = YiMuMcpClient(fake.config())
            val input = BillInfoModel(
                type = BillType.Expend, money = 12.0, time = time, bookName = "账本甲", cateName = "食品餐饮 - 午餐",
            ).asInput()
            val pipe = YiMuReviewPipeline(client)
            val rows = client.queryBills().bills
            assertEquals(2, rows.size)
            // 先证明规则确实命中，防止分类脚本未执行也被当成无差异。
            val control = rows.first().copy(category = "其他", subCategory = "")
            val patch = reviewRules(control).changes(control)
            assertEquals("食品餐饮", patch.fields.category)
            assertEquals("午餐", patch.fields.subCategory)
            for (bill in rows) {
                val saved = pipe.process(bill)!!
                assertEquals("reviewed", saved.reviewState)
                assertEquals("rule", saved.reviewTrace()?.method)
                assertEquals("食品餐饮 - 午餐", saved.reviewTrace()?.result)
                assertEquals("食品餐饮", saved.category)
                assertEquals("午餐", saved.subCategory)
                client.updateLinkedBill(bill.remoteId, 0, input, assetEnabled = true)
            }
            assertTrue(YiMuMcpAPI.pendingReviews().isEmpty())
            assertEquals(listOf("query_bills"), fake.calls.map { it.first })
        }
    }

    @Test fun threeIndependentSelfWriteGuardsIncludingMinuteRounding() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { fake ->
            val pipe = YiMuReviewPipeline(YiMuMcpClient(fake.config())) { error("self write") }
            db.externalBillDao().insert(remote.copy(origin = "self_written"))
            db.mcpWriteAuditDao().insert(McpWriteAuditModel(localBillId = 88, action = "add_bill", remoteBillId = "audit", writeLogId = "log"))
            YiMuSelfWrites.remember(local.copy(time = time + 32_000), null)
            for (id in listOf("E", "audit", "uri")) {
                assertNull(pipe.process(remote.copy(remoteId = id)))
                assertEquals("self_written", db.externalBillDao().find(remote.source, id)?.origin)
            }
            assertEquals(0, fake.calls.size)
        }
    }

    @Test fun collisionNeverDeletesAutomaticallyAndRefusalKeepsReview() = runBlocking<Unit> {
        db.billInfoDao().insert(local.copy(id = 43, time = time + 180_000, remark = "短信", rawAccountNameFrom = "卡1234"))
        FakeYiMuMcpServer().use { fake ->
            val pipe = YiMuReviewPipeline(YiMuMcpClient(fake.config()), "auto_apply", "aggressive") { ReviewSuggestion() }
            val row = pipe.process(remote.copy(account = "另一张卡5678"))!!
            assertEquals("duplicate_suspected", row.reviewState)
            assertTrue(row.suggestedPatchJson.contains("43"))
            assertTrue(fake.calls.isEmpty())
            assertEquals("reviewed", pipe.process(remote.copy(remoteId = "wrong", type = "income"))?.reviewState)
            assertEquals(row.id, YiMuMcpAPI.pendingReviews().single().id)
            fake.refundOrigin = row
            fake.nextToolResponse = """{"success":false,"message":"拒绝修改"}"""
            val choice = org.ezbook.server.ledger.DuplicateResolution.UPDATE_REMOTE_WITH_LOCAL
            assertFalse(YiMuMcpAPI.resolveDuplicate(fake.config(), row.id, choice).success)
            assertEquals(row.id, YiMuMcpAPI.pendingReviews().single().id)
            assertTrue(YiMuMcpAPI.resolveDuplicate(fake.config(), row.id, choice).success)
            assertEquals("applied", db.externalBillDao().byId(row.id)?.reviewState)
            assertEquals("E", db.mcpWriteAuditDao().list().single().remoteBillId)
        }
    }

    @Test fun sentinelPrefersCompatibleSourceAndDoesNotBorrowAnotherBooksBill() = runBlocking<Unit> {
        val other = db.billInfoDao().insert(local.copy(bookName = "出差"))
        val right = db.billInfoDao().insert(local.copy(bookName = "日常", cateName = "餐饮", time = time + 1_000))
        FakeYiMuMcpServer().use { fake ->
            val pipe = YiMuReviewPipeline(YiMuMcpClient(fake.config())) { ReviewSuggestion() }
            val same = remote.copy(bookName = "日常")
            assertEquals("reviewed", pipe.process(same)!!.reviewState)
            assertEquals(right, db.mcpWriteAuditDao().activeForRemote(same.remoteId).single().localBillId)
            assertTrue(db.mcpWriteAuditDao().activeForBill(other).isEmpty())
            val conflict = pipe.process(remote.copy(remoteId = "second", bookName = "家庭"))!!
            assertEquals("duplicate_suspected", conflict.reviewState)
            assertEquals(other, conflict.duplicateLocalId())
            assertTrue(fake.calls.isEmpty())
        }
    }

    @Test fun diffOnlyApprovalPreservesExistingTagsAndIgnoreSurvivesRepull() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { fake ->
            val client = YiMuMcpClient(fake.config())
            val pipe = YiMuReviewPipeline(client) {
                ReviewSuggestion("交通", account = "钱包", tags = listOf("旧", "新"))
            }
            val row = pipe.process(remote)!!
            assertEquals("pending", row.reviewState)
            val patch = com.google.gson.JsonParser.parseString(row.suggestedPatchJson).asJsonObject
            val source = patch.remove("appDataId").asLong
            assertTrue(source > 0L)
            val trace = patch.remove("categoryTrace").asJsonObject
            assertEquals("交通", trace.str("result"))
            assertEquals(remote.reviewFields().json(), patch.remove("baseline"))
            assertEquals("""{"category":"交通","tags":["新"]}""", patch.toString())
            fake.refundOrigin = remote
            YiMuMcpAPI.applyReview(fake.config(), row.id)
            assertEquals(setOf("category", "id"), fake.last("update_bill").keySet())
            assertEquals("""["新"]""", fake.last("set_bill_tags")["add"].toString())
            assertEquals("""["旧","新"]""", db.externalBillDao().byId(row.id)?.tagsJson)
            assertTrue(db.mcpWriteAuditDao().list().isEmpty())
            val saved = db.externalBillDao().byId(row.id)!!.reviewData()
            assertEquals(args("appDataId" to source, "categoryTrace" to trace), saved)
            val second = pipe.process(remote.copy(remoteId = "E2"))!!
            YiMuMcpAPI.ignoreReview(second.id)
            assertNull(pipe.process(remote.copy(remoteId = "E2")))
            val ignored = db.externalBillDao().byId(second.id)!!
            assertEquals("ignored", ignored.reviewState)
            assertEquals(second.reviewTrace(), ignored.reviewTrace())
            assertEquals(setOf("appDataId", "categoryTrace"), ignored.reviewData().keySet())
            assertTrue(com.google.gson.JsonParser.parseString(ignored.suggestedPatchJson).asJsonObject["appDataId"].asLong > 0)
        }
    }

    @Test fun popupNoDifferenceLowConfidenceAndAutomaticWrites() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { fake ->
            val client = YiMuMcpClient(fake.config())
            val notices = mutableListOf<Pair<String, Int>>()
            YiMuReviewPipeline.onPending = { notices += it.remoteId to fake.calls.size }
            try {
                val popup = YiMuReviewPipeline(client, "popup") { ReviewSuggestion(category = it.category, tags = listOf("旧")) }
                assertEquals("reviewed", popup.process(remote)?.reviewState)
                assertTrue(notices.isEmpty())
                val notify = YiMuReviewPipeline(client, "popup") { ReviewSuggestion(book = "家庭") }
                assertEquals("pending", notify.process(remote.copy(remoteId = "popup"))?.reviewState)
                assertEquals(listOf("popup" to 0), notices)
                val auto = YiMuReviewPipeline(client, "auto_apply") {
                    ReviewSuggestion(tags = listOf("新"), fromRule = true, confidence = if (it.remoteId == "low") 0.8 else 1.0)
                }
                assertEquals("pending", auto.process(remote.copy(remoteId = "low"))?.reviewState)
                fake.refundOrigin = remote.copy(remoteId = "high")
                assertEquals("applied", auto.process(remote.copy(remoteId = "high"))?.reviewState)
                assertEquals(listOf("query_bills", "set_bill_tags"), fake.calls.map { it.first })
                assertEquals(listOf("popup" to 0, "low" to 0), notices)
                fake.refundOrigin = remote.copy(remoteId = "failed")
                fake.nextToolResponse = """{"success":false}"""
                assertEquals("pending", auto.process(remote.copy(remoteId = "failed"))?.reviewState)
                assertEquals(listOf("popup" to 0, "low" to 0, "failed" to 4), notices)
            } finally { YiMuReviewPipeline.onPending = null }
        }
    }

    @Test fun singleSidedReviewRequiresBothExplicitAuthorizationAndHighConfidenceRule() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { fake ->
            val client = YiMuMcpClient(fake.config())
            val rule = ReviewSuggestion(category = "早餐", confidence = 0.85, fromRule = true)
            suspend fun check(id: String, mode: String, suggestion: ReviewSuggestion, write: Boolean = true) =
                YiMuReviewPipeline(client, mode, "aggressive", write) { suggestion }.process(remote.copy(remoteId = id))!!
            assertEquals("pending", check("suggest", "suggest", rule).reviewState)
            assertEquals("pending", check("weak", "auto_apply", rule.copy(confidence = 0.8)).reviewState)
            assertEquals("pending", check("ai", "auto_apply", rule.copy(fromRule = false, fromAi = true)).reviewState)
            assertEquals("pending", check("disabled", "auto_apply", rule, write = false).reviewState)
            assertTrue(fake.calls.isEmpty())
            fake.refundOrigin = remote.copy(remoteId = "approved")
            assertEquals("applied", check("approved", "auto_apply", rule).reviewState)
            assertEquals("approved", fake.last("update_bill").str("id"))
            assertEquals(listOf("query_bills", "update_bill"), fake.calls.map { it.first })
        }
    }

    @Test fun partialManualApprovalReportsRemainingTagsAndRetriesWithoutRepeatingCategory() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { fake ->
            fake.refundOrigin = remote
            fake.respond = { name, _ -> if (name == "set_bill_tags") """{"success":false}""" else null }
            val pipe = YiMuReviewPipeline(YiMuMcpClient(fake.config())) {
                ReviewSuggestion(category = "早餐", tags = listOf("新"), fromRule = true)
            }
            val pending = pipe.process(remote)!!
            val error = runCatching { pipe.applyReviewSuggestion(pending.id) }.exceptionOrNull() as McpException
            assertTrue(error.message.orEmpty().contains("分类已更新"))
            assertTrue(error.message.orEmpty().contains("标签未完成"))
            assertFalse(error.safeToFallback)
            val row = db.externalBillDao().byId(pending.id)!!
            assertEquals("pending", row.reviewState)
            assertEquals("早餐", row.category)
            assertFalse(row.reviewData().has("category"))
            fake.respond = null
            fake.refundOrigin = row
            pipe.applyReviewSuggestion(row.id)
            assertEquals("applied", db.externalBillDao().byId(row.id)!!.reviewState)
            assertEquals(listOf("query_bills", "update_bill", "set_bill_tags", "query_bills", "set_bill_tags"), fake.calls.map { it.first })
        }
    }

    @Test fun singleSidedAutoApplyNeverChangesARefundedOrLinkedOriginal() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { fake ->
            val pipeline = YiMuReviewPipeline(YiMuMcpClient(fake.config()), "auto_apply") {
                ReviewSuggestion(category = "交通", fromRule = true)
            }
            val refunded = remote.copy(refundedAmount = 2.0)
            val linked = remote.copy(remoteId = "linked")
            db.refundMatchDao().insert(RefundMatchModel(targetRemoteId = linked.remoteId, status = "confirmed"))
            assertEquals("pending", pipeline.process(refunded)?.reviewState)
            assertEquals("pending", pipeline.process(linked)?.reviewState)
            assertTrue(fake.calls.isEmpty())
        }
    }

    @Test fun partialAutoApplyNotifiesOnlyTheRemainingTagChange() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { fake ->
            fake.refundOrigin = remote
            fake.respond = { tool, _ -> if (tool == "set_bill_tags") """{"success":false}""" else null }
            val pipe = YiMuReviewPipeline(YiMuMcpClient(fake.config()), "auto_apply") {
                ReviewSuggestion(category = "早餐", tags = listOf("新"), fromRule = true)
            }
            val notices = mutableListOf<ExternalBillModel>()
            YiMuReviewPipeline.onPending = { notices += it }
            try {
                val result = pipe.process(remote)!!
                assertEquals(listOf("query_bills", "update_bill", "set_bill_tags"), fake.calls.map { it.first })
                assertEquals("pending", result.reviewState)
                assertEquals("早餐", result.category)
                val patch = JsonParser.parseString(result.suggestedPatchJson).asJsonObject
                assertEquals(setOf("tags", "appDataId", "categoryTrace"), patch.keySet())
                assertEquals(result, notices.single())
            } finally { YiMuReviewPipeline.onPending = null }
        }
    }

    @Test fun cancellingAutoApplyAfterSavingStillNotifiesThePendingRow() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { fake ->
            fake.refundOrigin = remote
            val ready = CompletableDeferred<Unit>()
            val client = YiMuMcpClient(fake.config()).forSync {
                ready.complete(Unit)
                awaitCancellation()
            }
            val pipe = YiMuReviewPipeline(client, "auto_apply") { ReviewSuggestion(category = "早餐", fromRule = true) }
            val notices = mutableListOf<ExternalBillModel>()
            YiMuReviewPipeline.onPending = { notices += it }
            try {
                val job = async { pipe.process(remote) }
                withTimeout(5000) { ready.await() }
                assertTrue(notices.isEmpty())
                job.cancelAndJoin()
                assertTrue(job.isCancelled)
                assertEquals(YiMuMcpAPI.pendingReviews().single(), notices.single())
                assertEquals(listOf("query_bills"), fake.calls.map { it.first })
            } finally { YiMuReviewPipeline.onPending = null }
        }
    }

    @Test fun invalidDateDoesNotAdvanceCursorOrLoseCorrectedHistory() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { fake ->
            val puller = YiMuBillPuller(YiMuMcpClient(fake.config()), now = { time })
            fun data(date: String) = """{"bills":[{"id":"old","type":"expense","amount":5,"time":"$date"}]}"""
            fake.nextToolResponse = data("invalid")
            assertTrue(runCatching { puller.pullAndReview() }.isFailure)
            assertEquals(0L, db.ledgerSyncStateDao().get()?.lastBillSyncTime ?: 0L)
            fake.nextToolResponse = data("2026-06-01 15:20")
            assertTrue(puller.pullAndReview().newBills.isEmpty())
            val history = db.externalBillDao().find("yimu_mcp", "old")!!
            assertEquals("history", history.origin)
            assertEquals("none", history.reviewState)
            assertEquals(time, db.ledgerSyncStateDao().get()?.lastBillSyncTime)
            assertEquals(listOf("2026-05-26", "2026-05-26"), fake.calls.map { it.second.str("start_date") })
            fake.nextToolResponse = data("2026-06-01 15:20")
            assertEquals(history.id, puller.pullAndReview(7).newBills.single().id)
        }
    }

    @Test fun realCategoryMappingAndPullCursorAreIdempotentUnderConcurrency() = runBlocking<Unit> {
        db.seedExpenseBook("家庭", "餐饮", "早餐")
        db.categoryRuleDao().insert(CategoryRuleModel().apply {
            js = """if (shopName === '豆浆店') return {category:'餐饮'};"""
        })
        db.categoryMapDao().insert(CategoryMapModel().apply { name = "餐饮"; mapName = "早餐" })
        FakeYiMuMcpServer().use { fake ->
            fake.respond = { name, _ -> if (name == "query_bills")
                """{"bills":[{"id":"one","type":"expense","amount":21,"time":"2026-06-02 00:02","remark":"豆浆店","category":"餐饮"}]}"""
                else null }
            val client = YiMuMcpClient(fake.config())
            val puller = YiMuBillPuller(client, YiMuReviewPipeline(client, "auto_apply"), now = { time })
            val results = listOf(async { puller.pullAndReview(7) }, async { puller.pullAndReview() }).awaitAll()
            assertEquals(1, results.sumOf { it.newBills.size })
            assertEquals(1, db.externalBillDao().count())
            assertTrue(YiMuMcpAPI.pendingReviews().isEmpty())
            val corrected = results.flatMap { it.newBills }.single()
            assertEquals("applied", corrected.reviewState)
            assertEquals("早餐", corrected.category)
            assertEquals("早餐", fake.last("update_bill").str("category"))
            assertEquals(listOf("query_bills", "query_bills", "update_bill", "query_bills"), fake.calls.map { it.first })
            val trace = corrected.reviewTrace()!!
            assertEquals("rule", trace.method)
            assertEquals("餐饮", trace.mappedFrom)
            assertEquals("早餐", trace.mappedTo)
            assertEquals(time, db.ledgerSyncStateDao().get()?.lastBillSyncTime)
            assertEquals(listOf("2026-05-26", "2026-06-01"),
                fake.calls.filter { it.first == "query_bills" && !it.second.has("ids") }.map { it.second.str("start_date") })
        }
    }

    @Test fun handEditedPendingCategoryIsRefreshedBeforeAnotherConfirmation() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val pipe = YiMuReviewPipeline(YiMuMcpClient(server.config())) { ReviewSuggestion(category = "交通") }
            val pending = pipe.process(remote)!!
            val changed = pending.copy(category = "购物", remark = "新备注")
            db.externalBillDao().update(changed)
            server.refundOrigin = changed
            val conflict = runCatching { pipe.applyReviewSuggestion(pending.id) }.exceptionOrNull()
            assertTrue(conflict is McpException)
            val refreshed = db.externalBillDao().pending().single()
            assertEquals("购物", refreshed.category)
            assertEquals("购物", refreshed.reviewData()["baseline"].str("category"))
            assertEquals("交通", refreshed.reviewData().str("category"))
            assertEquals(listOf("query_bills"), server.calls.map { it.first })
            pipe.applyReviewSuggestion(refreshed.id)
            val saved = db.externalBillDao().byId(pending.id)!!
            assertEquals("交通", saved.category)
            assertEquals("新备注", saved.remark)
            assertEquals(setOf("id", "category"), server.last("update_bill").keySet())
        }
    }

    @Test fun directionAndCategoryAlreadyCorrectedInYiMuNeedOnlyAnExactRead() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val fields = ReviewFields(type = "income", category = "报销")
            val pending = remote.copy(origin = "external_auto", reviewState = "pending",
                suggestedPatchJson = ExternalReviewPayload(fields = fields, baseline = remote.reviewFields()).encode())
            val dao = db.externalBillDao()
            val id = dao.insert(pending)
            server.serveBills(remote.copy(type = "income", category = "报销", remark = "已调整"))
            YiMuReviewPipeline(YiMuMcpClient(server.config())).applyReviewSuggestion(id)
            assertEquals(listOf("query_bills"), server.calls.map { it.first })
            val saved = dao.byId(id)!!
            assertEquals("applied", saved.reviewState)
            assertEquals("income", saved.type)
            assertEquals("报销", saved.category)
            assertEquals("已调整", saved.remark)
            // 若方向尚未调整，即使分类同名也必须随方向送出。
            assertEquals(BillPatch(type = "income", category = "报销"),
                fields.pendingPatch(ReviewFields(type = "expense", category = "报销"), income = true))
        }
    }

    @Test fun completedChangeDoesNotWriteAgainAndMissingBillCannotStayPending() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val pipe = YiMuReviewPipeline(YiMuMcpClient(server.config())) { ReviewSuggestion(category = "交通") }
            val done = pipe.process(remote)!!
            server.refundOrigin = done.copy(category = "交通", remark = "最新")
            pipe.applyReviewSuggestion(done.id)
            assertEquals(listOf("query_bills"), server.calls.map { it.first })
            assertEquals("最新", db.externalBillDao().byId(done.id)!!.remark)
            assertEquals("applied", db.externalBillDao().byId(done.id)!!.reviewState)
            val pending = pipe.process(remote.copy(remoteId = "gone"))!!
            server.refundOrigin = pending
            server.nextToolResponse = """{"success":false,"message":"账单不存在"}"""
            assertTrue(runCatching { pipe.applyReviewSuggestion(pending.id) }.isFailure)
            assertNull(db.externalBillDao().byId(pending.id))
            assertTrue(db.externalBillDao().pending().isEmpty())
        }
    }

    @Test fun exactEmptyPageDuringPreflightRemovesTheStaleSuggestionWithoutWriting() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val pipe = YiMuReviewPipeline(YiMuMcpClient(server.config())) { ReviewSuggestion(category = "交通") }
            val pending = pipe.process(remote)!!
            server.nextToolResponse = """{"matched_count":0,"bills":[]}"""
            assertTrue(runCatching { pipe.applyReviewSuggestion(pending.id) }.isFailure)
            assertNull(db.externalBillDao().byId(pending.id))
            assertEquals(listOf("query_bills"), server.calls.map { it.first })
        }
    }

    @Test fun incomeOverrideKeepsWholePathAndConcurrentUnrelatedEdits() = runBlocking<Unit> {
        FakeYiMuMcpServer().use { server ->
            val pipe = YiMuReviewPipeline(YiMuMcpClient(server.config())) { ReviewSuggestion(category = "补贴") }
            val pending = pipe.process(remote.copy(type = "income", category = "其他"))!!
            server.refundOrigin = pending.copy(account = "新账户", remark = "新备注")
            pipe.applyReviewSuggestion(pending.id, "工资 - 奖金")
            val patch = server.last("update_bill")
            assertEquals("工资 - 奖金", patch.str("category"))
            assertEquals(setOf("id", "category"), patch.keySet())
            val updated = db.externalBillDao().byId(pending.id)!!
            assertEquals("新账户", updated.account)
            assertEquals("新备注", updated.remark)
        }
    }

    @Test fun endpointChangeDuringDuplicateAnalysisCannotCreateALinkEvenWithoutWriting() = runBlocking<Unit> {
        val id = db.billInfoDao().insert(local)
        val before = db.billInfoDao().queryId(id)
        val previous = YiMuEndpoint.lastChange
        FakeYiMuMcpServer().use { server ->
            val pipe = YiMuReviewPipeline(YiMuMcpClient(server.config()), allowWrite = false) {
                YiMuEndpoint.lastChange = { 1L }
                ReviewSuggestion(remote.category, fromRule = true)
            }
            try {
                assertTrue(runCatching { pipe.process(remote) }.exceptionOrNull() is McpException)
                assertEquals(1L, YiMuEndpoint.lastChange())
                assertEquals(before, db.billInfoDao().queryId(id))
                assertTrue(db.mcpWriteAuditDao().activeForBill(id).isEmpty())
                assertNull(db.externalBillDao().find(remote.source, remote.remoteId))
                assertTrue(server.calls.isEmpty())
            } finally {
                YiMuEndpoint.lastChange = previous
            }
        }
    }

    @Test fun analysisCannotOverwriteAChangedMirrorOrSwitchEndpoints() = runBlocking<Unit> {
        val dao = db.externalBillDao()
        val previous = YiMuEndpoint.lastChange
        FakeYiMuMcpServer().use { server ->
            val client = YiMuMcpClient(server.config())
            val changed = remote.copy(category = "新分类", remark = "手改")
            val concurrent = YiMuReviewPipeline(client, "auto_apply") {
                dao.upsert(changed)
                ReviewSuggestion("交通", fromRule = true)
            }
            assertNull(concurrent.process(remote))
            assertEquals("新分类", dao.find(remote.source, remote.remoteId)?.category)
            try {
                val switched = YiMuReviewPipeline(client) {
                    YiMuEndpoint.lastChange = { 1L }
                    ReviewSuggestion("交通")
                }
                assertNull(switched.process(remote.copy(remoteId = "other")))
                assertNull(dao.find(remote.source, "other"))
            } finally { YiMuEndpoint.lastChange = previous }
            assertTrue(server.calls.isEmpty())
        }
    }
}
