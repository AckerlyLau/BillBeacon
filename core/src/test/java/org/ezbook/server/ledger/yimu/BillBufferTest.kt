package org.ezbook.server.ledger.yimu

import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import net.ankio.auto.http.api.BillAPI
import net.ankio.auto.http.api.YiMuMcpAPI
import org.ezbook.server.analysis.DuplicateDetector
import org.ezbook.server.analysis.toDedupCandidate
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.constant.DataType
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.model.AppDataModel
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.CurrencyModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.db.model.McpWriteAuditModel
import org.ezbook.server.db.model.RefundMatchModel
import org.ezbook.server.ledger.DuplicateResolution.*
import org.ezbook.server.ledger.LedgerSyncOptions
import org.ezbook.server.ledger.mcp.McpException
import org.ezbook.server.ledger.mcp.McpJsonRpc
import org.ezbook.server.testing.CoreTestBase
import org.junit.Assert.*
import org.junit.Test
import org.ezbook.server.tools.parseTime

class BillBufferTest : CoreTestBase() {
    private val time = parseTime("2026-06-02 00:03")!!
    private val local = BillInfoModel(type = BillType.Expend, time = time, money = 27.0,
        accountNameFrom = "尾号1234", bookName = "家庭", shopName = "商户", shopItem = "商品", tags = "新",
        cateName = "餐饮-午餐", state = BillState.Edited, syncError = "上次同步失败")
    private val remote = ExternalBillModel(source = "yimu_mcp", remoteId = "manual", time = time - 240_000,
        money = 27.0, type = "expense", account = "卡1234", bookName = "家庭", category = "其他", tagsJson = """["旧"]""")
    private val assets = LedgerSyncOptions(featureAssetManage = true)
    private val notices = mutableListOf<ExternalBillModel>()
    private val dao get() = db.externalBillDao()
    private val links get() = db.mcpWriteAuditDao()

    private fun scenario(test: suspend FakeYiMuMcpServer.() -> Unit) = runBlocking {
        FakeYiMuMcpServer().use { fake ->
            YiMuReviewPipeline.onPending = { notices.add(it) }
            fake.respond = { tool, _ -> if (tool == "query_bills") remote.queryResponse() else null }
            try { fake.test() } finally { YiMuReviewPipeline.onPending = null }
        }
    }

    private fun ExternalBillModel.audit(): MergeAudit {
        val data = reviewData()
        assertEquals(setOf("appDataId", "categoryTrace", "mergeAudit"), data.keySet())
        assertEquals("manual", reviewTrace()?.method)
        return McpJsonRpc.gson.fromJson(data["mergeAudit"], MergeAudit::class.java).also {
            assertEquals("manual", it.mergeMode)
        }
    }

    private suspend fun save(bill: BillInfoModel = local) = BillAPI.get(BillAPI.put(bill.copy()))!!
    private suspend fun FakeYiMuMcpServer.submit(bill: BillInfoModel, cfg: YiMuMcpConfig = config()) =
        YiMuAdapter { cfg }.syncBill(bill, LedgerSyncOptions()) { error("unexpected URI") }

    private suspend fun FakeYiMuMcpServer.detect(bill: BillInfoModel): ExternalBillModel {
        // 以下用例验证人工决议，关闭自动补全，让待修订的分类留在缓冲区。
        val result = submit(bill, config().copy(mergeLevel = "off"))
        assertFalse(result.success)
        assertTrue(result.duplicateSuspected && result.reason.contains("账单缓冲区"))
        assertEquals(bill, BillAPI.get(bill.id))
        return YiMuMcpAPI.bufferReviews(Long.MAX_VALUE).single()
    }

    @Test fun doubleSubmitCreatesOneTraceAndKeepRemoteArchivesWithoutWriting() = scenario {
        val source = db.dataDao().insert(AppDataModel().apply { app = "original" })
        val bill = save(local.copy(appDataId = source))
        val row = detect(bill)
        assertEquals(row, detect(bill))
        assertEquals(listOf("query_bills"), calls.map { it.first })
        assertEquals("2026-06-01", last("query_bills").str("start_date"))
        assertEquals("2026-06-02", last("query_bills").str("end_date"))
        assertEquals(row.id, notices.single().id)
        val patch = JsonParser.parseString(row.suggestedPatchJson).asJsonObject
        assertEquals(bill.id, patch["localBillId"].asLong)
        assertEquals("pre_insert", patch.str("origin"))
        assertEquals("local", patch.str("recommended"))
        assertEquals(bill.shopName, patch.str("shopName"))
        val data = db.dataDao().byId(patch["appDataId"].asLong)!!
        assertEquals(DataType.DATA, data.type)
        assertEquals("com.wangc.bill", data.app)
        assertEquals("一木·疑似重复", data.rule)
        assertTrue(data.match)
        assertEquals(remote.remoteId, JsonParser.parseString(data.data).str("remoteId"))
        assertEquals(source, BillAPI.get(bill.id)!!.appDataId)
        assertTrue(YiMuMcpAPI.resolveDuplicate(config(), row.id, KEEP_REMOTE).success)
        assertEquals(bill.copy(state = BillState.Synced, syncError = ""), BillAPI.get(bill.id))
        assertEquals("ignored", dao.byId(row.id)!!.reviewState)
        val audit = dao.byId(row.id)!!.audit()
        assertEquals("merged", audit.kind)
        assertEquals("remote", audit.winnerSide)
        assertEquals(data.id, audit.winnerSnapshot.appDataId)
        assertEquals(bill.id, audit.localBillId)
        assertEquals(source, audit.loserSnapshot.appDataId)
        assertEquals(bill.ruleName, audit.loserSnapshot.ruleName)
        assertEquals(bill.shopItem, audit.loserSnapshot.shopItem)
        assertEquals("", audit.loserSnapshot.syncError)
        assertEquals(remote.remoteId, links.activeForBill(bill.id).single().remoteBillId)
        assertFalse(YiMuMcpAPI.resolveDuplicate(config(), row.id, KEEP_BOTH).success)
        assertEquals(listOf("query_bills", "query_bills"), calls.map { it.first })
    }

    @Test fun staleCategoryIgnoreCannotBypassDuplicateReview() = scenario {
        val parent = save()
        val row = detect(parent)
        val failure = runCatching { YiMuMcpAPI.ignoreReview(row.id) }.exceptionOrNull()
        assertTrue(failure is McpException)
        assertEquals(row, dao.pending().single())
        assertEquals(parent, BillAPI.get(parent.id))
        assertTrue(links.activeForBill(parent.id).isEmpty())
    }

    @Test fun ignoreDuplicateClosesTheGroupOfflineWithoutRetryingOrWriting() = scenario {
        val parent = save()
        val child = save(local.copy(groupId = parent.id))
        val row = detect(parent)
        val snapshot = DuplicateSnapshot(row, parent)
        val offline = config().copy(enabled = false)
        assertFalse(YiMuMcpAPI.ignoreDuplicate(offline, row.id, snapshot, assets.copy(isCurrent = { false })).success)
        assertEquals(parent, BillAPI.get(parent.id))
        assertEquals(row, dao.pending().single())
        assertTrue(YiMuMcpAPI.ignoreDuplicate(offline, row.id, snapshot).success)
        assertTrue(links.activeForBill(parent.id).isEmpty())
        assertFalse(YiMuMcpAPI.ignoreDuplicate(offline, row.id, snapshot).success)
        assertTrue(dao.pending().isEmpty())
        val archived = dao.byId(row.id)!!
        assertEquals("ignored", archived.reviewState)
        assertFalse(archived.reviewData().has("mergeAudit"))
        assertEquals(parent, BillAPI.get(parent.id))
        assertEquals(child, BillAPI.get(child.id))
        assertEquals(parent.id, BillAPI.uncommitted().single().id)
        assertNull(YiMuReviewPipeline(YiMuMcpClient(config())).process(remote))
        assertTrue(links.activeForBill(parent.id).isEmpty())
        assertEquals(listOf("query_bills"), calls.map { it.first })
    }

    @Test fun keepRemoteComparesTheDraftWithTheDisplayedFieldsInsteadOfOverwritingNewerDetails() = scenario {
        val bill = save()
        val row = detect(bill)
        val refreshed = row.copy(remark = "复核期间已改备注")
        dao.update(refreshed)
        val snapshot = DuplicateSnapshot(row, bill)
        val displayed = row.toDisplayBill()
        assertFalse(YiMuMcpAPI.resolveDuplicate(config(), row.id, KEEP_REMOTE, assets, corrections(displayed), snapshot).success)
        assertEquals(refreshed, dao.pending().single())
        // 无编辑也须看到当前版本。明确查无此单时只清失效镜像，不能伪造关联。
        assertFalse(YiMuMcpAPI.resolveDuplicate(config(), row.id, KEEP_REMOTE, assets, displayed, snapshot).success)
        nextToolResponse = """{"matched_count":0,"bills":[]}"""
        assertFalse(YiMuMcpAPI.resolveDuplicate(config(), row.id, KEEP_REMOTE).success)
        assertEquals(bill, BillAPI.get(bill.id))
        assertTrue(links.activeForBill(bill.id).isEmpty())
        assertNull(dao.byId(row.id))
        // 重新拉取后，仍可正常核验并保留真实的远端账单。
        dao.insert(refreshed)
        refundOrigin = refreshed
        assertTrue(YiMuMcpAPI.resolveDuplicate(config(), row.id, KEEP_REMOTE).success)
        val archived = dao.byId(row.id)!!
        assertEquals(refreshed.remark, archived.remark)
        assertEquals(refreshed.remark, archived.audit().winnerSnapshot.remark)
        assertEquals(listOf("query_bills", "query_bills", "query_bills"), calls.map { it.first })
    }

    @Test fun keepBothRetriesRefusedSubmissionWithoutRecheckingOrPrematureArchive() = scenario {
        val bill = save()
        val row = detect(bill)
        failWrite = true
        val failure = YiMuMcpAPI.resolveDuplicate(config(), row.id, KEEP_BOTH)
        assertFalse(failure.success)
        assertTrue(failure.reason.isNotBlank())
        assertEquals(row, dao.byId(row.id))
        assertEquals(bill, BillAPI.get(bill.id))
        assertTrue(links.list().isEmpty())
        failWrite = false
        val result = YiMuMcpAPI.resolveDuplicate(config(), row.id, KEEP_BOTH)
        assertTrue(result.success)
        assertEquals(listOf("query_bills", "add_bill", "add_bill"), calls.map { it.first })
        assertNotEquals(remote.remoteId, result.remoteId)
        assertEquals(result.remoteId, links.activeForBill(bill.id).single().remoteBillId)
        assertEquals("ignored", dao.byId(row.id)!!.reviewState)
        assertEquals(BillState.Synced, BillAPI.get(bill.id)!!.state)
        assertEquals("", BillAPI.get(bill.id)!!.syncError)
        assertEquals(1, notices.size)
    }

    @Test fun resolvingWithLocalEditsRepairsTheStoredFxSnapshotBeforeCheckingTheVersion() = scenario {
        val bill = save()
        val row = detect(bill)
        val old = org.ezbook.server.db.model.CurrencyModel("USD", "CNY", 0.0)
        db.billInfoDao().update(bill.copy(money = 3.0, currency = old.toJson()))
        val edits = bill.copy(cateName = "交通")
        suspend fun apply() = YiMuMcpAPI.resolveDuplicate(config(), row.id, UPDATE_REMOTE_WITH_LOCAL, editedBill = edits)
        assertFalse(apply().success)
        assertEquals(listOf("query_bills"), calls.map { it.first })
        db.settingDao().set(Setting.SETTING_CURRENCY_MANAGER, "true")
        db.settingDao().set("currency_rates_CNY",
            """{"baseCurrency":"CNY","day":"${java.time.LocalDate.now()}","updatedAt":${System.currentTimeMillis()},"rates":{"USD":7.2}}""")
        assertTrue(apply().success)
        val saved = BillAPI.get(bill.id)!!
        assertEquals(7.2, saved.currencyModel().rate, 0.0)
        assertEquals(BillState.Synced, saved.state)
        assertEquals("交通", saved.cateName)
        assertEquals(21.6, last("update_bill").number("amount"), 0.0)
    }

    @Test fun updateDecisionResumesAfterTagFailureAndLinksOnlyOnSuccess() = scenario {
        val bill = save()
        val row = detect(bill)
        refundOrigin = row
        respond = { tool, _ -> if (tool == "set_bill_tags") """{"ok":false}""" else null }
        assertFalse(YiMuMcpAPI.resolveDuplicate(config(), row.id, UPDATE_REMOTE_WITH_LOCAL).success)
        assertEquals("duplicate_suspected", dao.byId(row.id)!!.reviewState)
        assertEquals(bill, BillAPI.get(bill.id))
        assertTrue(links.list().isEmpty())
        respond = null
        refundOrigin = dao.byId(row.id)!!
        assertTrue(YiMuMcpAPI.resolveDuplicate(config(), row.id, UPDATE_REMOTE_WITH_LOCAL).success)
        assertEquals(listOf("query_bills", "query_bills", "update_bill", "set_bill_tags", "query_bills", "set_bill_tags"), calls.map { it.first })
        val stored = dao.byId(row.id)!!
        assertEquals("applied", stored.reviewState)
        assertEquals(listOf("旧", "新"), stored.tagNames())
        assertTrue(last("set_bill_tags").items("remove").isEmpty())
        assertEquals("餐饮", stored.category)
        assertEquals("午餐", stored.subCategory)
        val audit = stored.audit()
        assertEquals("local", audit.winnerSide)
        assertEquals(stored.path(), audit.winnerSnapshot.cateName)
        assertEquals(remote.category, audit.loserSnapshot.cateName)
        assertEquals(remote.tagNames(), audit.loserSnapshot.getTagList())
        assertEquals("manual", links.activeForBill(bill.id).single().remoteBillId)
        assertEquals(BillState.Synced, BillAPI.get(bill.id)!!.state)
    }

    @Test fun cacheNeverClaimsAnUnverifiedBillAndOnlySafeHandshakeFailureCanUseUri() = scenario {
        dao.insert(remote)
        val bill = save()
        val cfg = config().copy(token = "incorrect", fallbackUri = false)
        val result = submit(bill, cfg)
        assertFalse(result.success || result.duplicateSuspected)
        assertTrue(result.reason.contains("401"))
        assertTrue(calls.isEmpty() && notices.isEmpty() && dao.pending().isEmpty())
        var launches = 0
        val uri = YiMuAdapter { cfg.copy(fallbackUri = true) }.syncBill(bill, LedgerSyncOptions()) { launches++; true }
        assertTrue(uri.success)
        assertEquals(1, launches)
        assertEquals(bill, BillAPI.get(bill.id))
        assertTrue(links.list().isEmpty())
    }

    @Test fun unavailableDuplicateCheckDoesNotAddOrClaimEvenOnRetry() = scenario {
        val bill = save()
        respond = { _, _ -> """{"success":false,"message":"查询被拒绝"}""" }
        assertFalse(submit(bill).success)
        dao.insert(remote)
        assertFalse(submit(bill).success)
        assertEquals(listOf("query_bills", "query_bills"), calls.map { it.first })
        assertTrue(dao.pending().isEmpty() && links.list().isEmpty())
        assertEquals(bill, BillAPI.get(bill.id))
    }

    @Test fun keepRemoteRequiresTheDisplayedLocalAndLiveRemoteToStillMatch() = scenario {
        val bill = save()
        val row = detect(bill)
        val snapshot = DuplicateSnapshot(row, bill)
        suspend fun decide() = YiMuMcpAPI.resolveDuplicate(config(), row.id, KEEP_REMOTE,
            editedBill = row.toDisplayBill().copy(remark = "已修订"), snapshot = snapshot)
        db.billInfoDao().update(bill.copy(money = 100.0))
        assertFalse(YiMuMcpAPI.ignoreDuplicate(config(), row.id, snapshot).success)
        assertFalse(decide().success)
        assertEquals(1, calls.size)
        db.billInfoDao().update(bill)
        nextToolResponse = """{"matched_count":1,"bills":[]}"""
        assertFalse(decide().success)
        assertEquals(row, dao.byId(row.id))
        nextToolResponse = remote.copy(currency = "USD").queryResponse()
        assertFalse(decide().success)
        assertEquals("USD", dao.pending().single().currency)
        assertFalse(decide().success)
        assertEquals(3, calls.size)
        assertEquals(bill, BillAPI.get(bill.id))
        assertTrue(links.list().isEmpty())
    }

    @Test fun endpointSwitchHidesOldReviewsAndRejectsAStillOpenDecision() = scenario {
        val bill = save()
        val row = detect(bill)
        val switched = config().copy(endpointChangedAt = row.syncedAt)
        assertTrue(YiMuMcpAPI.pendingReviews(switched.endpointChangedAt).isEmpty())
        assertTrue(YiMuMcpAPI.bufferReviews(0, switched.endpointChangedAt).isEmpty())
        val result = YiMuMcpAPI.resolveDuplicate(switched, row.id, KEEP_REMOTE, snapshot = DuplicateSnapshot(row, bill))
        assertFalse(result.success)
        assertFalse(YiMuMcpAPI.ignoreDuplicate(switched, row.id, DuplicateSnapshot(row, bill)).success)
        assertFalse(discard(row, bill, switched).success)
        assertEquals(listOf("query_bills"), calls.map { it.first })
        assertEquals(row, dao.pending().single())
        assertEquals(bill, BillAPI.get(bill.id))
        assertTrue(links.list().isEmpty())
    }

    @Test fun keepBothOmitsDisabledAssetsWithoutChangingTheOriginalAccount() = scenario {
        val bill = save()
        val row = detect(bill)
        assertTrue(YiMuMcpAPI.resolveDuplicate(config(), row.id, KEEP_BOTH,
            LedgerSyncOptions(featureAssetManage = false)).success)
        assertFalse(last("add_bill").has("account"))
        assertEquals(bill.accountNameFrom, BillAPI.get(bill.id)!!.accountNameFrom)
    }

    @Test fun conflictingCardIsSeparateButDisabledLocalGroupingStillChecksYiMu() = scenario {
        val other = save(local.copy(accountNameFrom = "卡9876"))
        assertFalse(DuplicateDetector.isPotentialDuplicate(other.toDedupCandidate("CNY")!!,
            remote.toDedupCandidate()!!, 300_000))
        assertTrue(submit(other, config().copy(mergeLevel = "aggressive")).duplicateSuspected)
        val conflict = notices.single()
        assertEquals(other.id, conflict.duplicateLocalId())
        assertTrue(links.activeForBill(other.id).isEmpty())
        assertEquals(listOf("query_bills"), calls.map { it.first })
        assertTrue(YiMuMcpAPI.resolveDuplicate(config(), conflict.id, KEEP_BOTH).success)
        db.settingDao().set(Setting.AUTO_GROUP, "false")
        respond = { tool, _ -> if (tool == "query_bills") remote.copy(remoteId = "second").queryResponse() else null }
        val pending = detect(save())
        assertEquals(listOf(conflict, pending), notices)
        assertEquals(listOf("query_bills", "add_bill", "query_bills"), calls.map { it.first })
    }

    @Test fun sentinelRespectsConfiguredWindowAndKeepsBothAlreadySubmittedRecords() = scenario {
        val synced = save(local.copy(state = BillState.Synced, syncError = ""))
        linkBill(synced.id, "own")
        db.settingDao().set(Setting.AUTO_GROUP_TIME_THRESHOLD, "220")
        val pipe = YiMuReviewPipeline(YiMuMcpClient(config())) { ReviewSuggestion() }
        assertEquals("reviewed", pipe.process(remote.copy(remoteId = "far"))!!.reviewState)
        db.settingDao().set(Setting.AUTO_GROUP_TIME_THRESHOLD, "250")
        val puller = YiMuBillPuller(YiMuMcpClient(config()), pipe) { time }
        val review = puller.pullAndReview(1).newBills.single()
        assertEquals("duplicate_suspected", review.reviewState)
        assertEquals(0, puller.pullAndReview().newBills.size)
        assertEquals(1, notices.size)
        assertTrue(YiMuMcpAPI.resolveDuplicate(config(), review.id, KEEP_BOTH).success)
        assertEquals(listOf("query_bills", "query_bills"), calls.map { it.first })
        assertEquals(synced, BillAPI.get(synced.id))
        assertEquals("own", links.activeForBill(synced.id).single().remoteBillId)
    }

    private suspend fun FakeYiMuMcpServer.linkedReview(): Pair<BillInfoModel, ExternalBillModel> {
        val synced = save(local.copy(state = BillState.Synced, syncError = ""))
        linkBill(synced.id, "own")
        val review = YiMuReviewPipeline(YiMuMcpClient(config())).process(remote)!!
        assertEquals(synced.id, review.duplicateLocalId())
        val other = remote.copy(remoteId = "own")
        dao.insert(other)
        refundOrigin = other
        return synced to review
    }

    private suspend fun FakeYiMuMcpServer.discard(
        row: ExternalBillModel, bill: BillInfoModel?, cfg: YiMuMcpConfig = config(),
    ) = YiMuMcpAPI.resolveDuplicate(cfg, row.id, DISCARD_BOTH, assets, corrections(local),
        DuplicateSnapshot(row, bill, links.activeForBill(bill?.id ?: 0, cfg.endpointChangedAt).map { it.remoteBillId }),
        prepareForSync = { error("不能提交账单") }) { error("不能调起 URI") }

    @Test fun discardRequiresFreshConfirmationIfTheLinkedTargetChanges() = scenario {
        val (bill, row) = linkedReview()
        val snapshot = DuplicateSnapshot(row, bill, listOf("own"))
        links.deleteForBill(bill.id)
        linkBill(bill.id, "replacement")
        val result = YiMuMcpAPI.resolveDuplicate(config(), row.id, DISCARD_BOTH, snapshot = snapshot)
        assertFalse(result.success)
        assertTrue(methods.isEmpty())
        assertEquals(row, dao.byId(row.id))
        assertEquals(bill, BillAPI.get(bill.id))
        assertEquals("replacement", links.activeForBill(bill.id).single().remoteBillId)
    }

    @Test fun ignoreLinkedDuplicatePreservesTheExistingReceiptAndSyncedBill() = scenario {
        val (bill, row) = linkedReview()
        val receipt = links.activeForBill(bill.id).single()
        assertTrue(YiMuMcpAPI.ignoreDuplicate(config(), row.id, DuplicateSnapshot(row, bill)).success)
        assertEquals("ignored", dao.byId(row.id)!!.reviewState)
        assertEquals(bill, BillAPI.get(bill.id))
        assertEquals(listOf(receipt), links.activeForBill(bill.id))
        assertTrue(methods.isEmpty())
    }

    @Test fun discardBothDeletesDistinctTargetsAndTheWholeLocalGroup() = scenario {
        val (bill, row) = linkedReview()
        val child = save(local.copy(groupId = bill.id))
        linkBill(bill.id, row.remoteId)
        links.insert(McpWriteAuditModel(localBillId = bill.id, remoteBillId = "own", action = "add_bill"))
        links.insert(McpWriteAuditModel(localBillId = child.id, remoteBillId = "old", undone = true))
        val unrelated = save(local.copy(money = 41.0))
        YiMuMcpAPI.withSyncBatch {
            assertTrue(discard(row, bill).success)
            assertTrue(YiMuSyncBatch.stale(row.remoteId) && YiMuSyncBatch.stale("own"))
            assertTrue(YiMuSyncBatch.detached(bill.id))
        }
        assertEquals(listOf("query_bills", "query_bills", "delete_bill", "delete_bill"), calls.map { it.first })
        assertEquals(listOf(row.remoteId, "own"), calls.take(2).map { it.second["ids"].asJsonArray.single().asString })
        assertEquals(listOf(row.remoteId, "own"), calls.drop(2).map { it.second.str("id") })
        assertEquals(0, dao.count())
        assertNull(BillAPI.get(bill.id))
        assertNull(BillAPI.get(child.id))
        assertEquals(unrelated, BillAPI.get(unrelated.id))
        db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM mcp_write_audit").use {
            assertTrue(it.moveToFirst())
            assertEquals(0, it.getInt(0))
        }
        assertFalse(discard(row, bill).success)
        assertEquals(4, calls.size)
    }

    @Test fun discardAfterManualDeletionDoesNotSendASecondDelete() = scenario {
        val bill = save()
        val row = detect(bill)
        nextToolResponse = """{"matched_count":0,"bills":[]}"""
        assertTrue(discard(row, bill).success)
        assertEquals(listOf("query_bills", "query_bills"), calls.map { it.first })
        assertNull(BillAPI.get(bill.id))
        assertNull(dao.byId(row.id))
    }

    @Test fun discardContinuesAfterAnExplicitlyMissingRemote() = scenario {
        val (bill, row) = linkedReview()
        respond = { tool, args ->
            when {
                tool == "query_bills" -> remote.queryResponse()
                tool == "delete_bill" && args.str("id") == row.remoteId -> """{"success":false,"message":"原账单已删除"}"""
                else -> null
            }
        }
        assertTrue(discard(row, bill).success)
        assertEquals(listOf(row.remoteId, "own"), calls.filter { it.first == "delete_bill" }.map { it.second.str("id") })
        assertNull(BillAPI.get(bill.id))
        assertTrue(links.list().isEmpty())
        assertEquals(0, dao.count())
    }

    @Test fun discardSecondRefusalOnlyRemovesTheConfirmedMirror() = scenario {
        val (bill, row) = linkedReview()
        val child = save(local.copy(groupId = bill.id))
        val own = dao.find(row.source, "own")
        respond = { tool, args ->
            if (tool == "query_bills") remote.queryResponse()
            else if (args.str("id") == "own") """{"success":false,"message":"没有删除权限"}""" else null
        }
        val result = discard(row, bill)
        assertFalse(result.success)
        assertEquals("没有删除权限", result.reason)
        assertEquals(listOf(row.remoteId, "own"), calls.filter { it.first == "delete_bill" }.map { it.second.str("id") })
        assertNull(dao.byId(row.id))
        assertEquals(own, dao.find(row.source, "own"))
        assertEquals("own", links.activeForBill(bill.id).single().remoteBillId)
        assertEquals(bill, BillAPI.get(bill.id))
        assertEquals(child, BillAPI.get(child.id))
    }

    @Test fun discardStopsIfTheLocalBillChangedWhileDeletingTheFirstRemote() = scenario {
        val (bill, row) = linkedReview()
        val edited = bill.copy(remark = "重新编辑")
        respond = { name, _ ->
            if (name == "delete_bill") runBlocking { db.billInfoDao().update(edited) }
            if (name == "query_bills") remote.queryResponse() else null
        }
        assertFalse(discard(row, bill).success)
        assertEquals(listOf(row.remoteId), calls.filter { it.first == "delete_bill" }.map { it.second.str("id") })
        assertNull(dao.byId(row.id))
        assertNotNull(dao.find(row.source, "own"))
        assertEquals("own", links.activeForBill(bill.id).single().remoteBillId)
        assertEquals(edited, BillAPI.get(bill.id))
    }

    @Test fun discardNeverSendsPreviousEndpointLinksToTheCurrentLedger() = scenario {
        val bill = save()
        val row = detect(bill)
        val cutoff = row.syncedAt - 1
        links.insert(McpWriteAuditModel(localBillId = bill.id, remoteBillId = "old", createdAt = cutoff))
        dao.insert(remote.copy(remoteId = "old", syncedAt = cutoff))
        assertTrue(discard(row, bill, config().copy(endpointChangedAt = cutoff)).success)
        assertEquals(listOf(row.remoteId), calls.filter { it.first == "delete_bill" }.map { it.second.str("id") })
        assertNotNull(dao.find(row.source, "old"))
        assertNull(BillAPI.get(bill.id))
        assertTrue(links.activeForBill(bill.id).isEmpty())
    }

    @Test fun discardPreflightsRefundsOnTheSecondTargetBeforeDeletingEither() = scenario {
        val (bill, row) = linkedReview()
        val own = dao.find(row.source, "own")!!
        dao.update(own.copy(refundedAmount = 2.0))
        assertTrue("退款" in discard(row, bill).reason)
        dao.update(own)
        db.refundMatchDao().insert(RefundMatchModel(targetRemoteId = "own", status = "confirmed"))
        assertTrue("退款" in discard(row, bill).reason)
        assertTrue(methods.isEmpty())
        assertEquals(own, dao.find(row.source, "own"))
        assertEquals(row, dao.pending().single())
        assertEquals(bill, BillAPI.get(bill.id))
    }

    @Test fun discardDoesNotNeedAnExchangeRateOrFallBackWhenMcpFails() = scenario {
        val saved = save()
        val row = detect(saved)
        val bill = saved.copy(currency = CurrencyModel("USD", "CNY", 0.0).toJson())
        db.billInfoDao().update(bill)
        assertFalse(discard(row, saved).success)
        val offline = discard(row, bill, config().copy(enabled = false))
        assertEquals("一木 MCP 未启用", offline.reason)
        assertEquals(listOf("query_bills"), calls.map { it.first })
        refundOrigin = remote
        nextToolResponse = """{"success":false,"message":"not found"}"""
        assertFalse(discard(row, bill).success)
        assertEquals(row, dao.pending().single())
        assertEquals(bill, BillAPI.get(bill.id))
        assertTrue(discard(row, bill).success)
        assertNull(BillAPI.get(bill.id))
        assertEquals(listOf("query_bills", "query_bills", "delete_bill", "query_bills", "delete_bill"), calls.map { it.first })
    }

    @Test fun discardWithoutLocalOnlyDeletesTheReviewedRemote() = scenario {
        val bill = save()
        val row = detect(bill)
        BillAPI.remove(bill.id)
        val other = save(local.copy(money = 51.0))
        linkBill(other.id, "other")
        assertTrue(discard(row, null).success)
        assertEquals(row.remoteId, last("delete_bill").str("id"))
        assertEquals(listOf("query_bills", "query_bills", "delete_bill"), calls.map { it.first })
        assertEquals(other, BillAPI.get(other.id))
        assertEquals("other", links.activeForBill(other.id).single().remoteBillId)
        assertEquals(0, dao.count())
    }

    @Test fun sentinelRetainingLinkedOriginalOnlyDeletesRedundantRemoteAfterVerification() = scenario {
        val synced = save(local.copy(state = BillState.Synced, syncError = ""))
        linkBill(synced.id, "own")
        val review = YiMuReviewPipeline(YiMuMcpClient(config())).process(remote)!!
        assertFalse(YiMuMcpAPI.resolveDuplicate(config(), review.id, UPDATE_REMOTE_WITH_LOCAL).success)
        assertEquals(1, dao.pending().size)
        refundOrigin = remote.copy(remoteId = "own")
        assertTrue(YiMuMcpAPI.resolveDuplicate(config(), review.id, UPDATE_REMOTE_WITH_LOCAL).success)
        assertEquals(listOf("query_bills", "query_bills", "query_bills", "delete_bill"), calls.map { it.first })
        assertEquals("manual", last("query_bills").items("ids").single().asString)
        assertEquals("manual", last("delete_bill").str("id"))
        assertNull(dao.byId(review.id))
        val audit = dao.find(remote.source, "own")!!.audit()
        assertEquals(synced.id, audit.localBillId)
        assertEquals("local", audit.winnerSide)
        assertEquals("own", links.activeForBill(synced.id).single().remoteBillId)
        assertEquals(synced, BillAPI.get(synced.id))
    }

    @Test fun missingMirrorDoesNotLetAnUnrelatedLinkedRemoteAuthorizeDeletion() = scenario {
        val synced = save(local.copy(state = BillState.Synced, syncError = ""))
        linkBill(synced.id, "own")
        val review = YiMuReviewPipeline(YiMuMcpClient(config())).process(remote)!!
        refundOrigin = remote.copy(remoteId = "own", money = 126.0)
        val result = YiMuMcpAPI.resolveDuplicate(config(), review.id, UPDATE_REMOTE_WITH_LOCAL,
            snapshot = DuplicateSnapshot(review, synced))
        assertFalse(result.success)
        assertEquals(listOf("query_bills"), calls.map { it.first })
        assertEquals(review.id, dao.pending().single().id)
        assertEquals("own", links.activeForBill(synced.id).single().remoteBillId)
    }

    @Test fun changedSecondRemoteIsRefreshedForReviewAndNeverDeleted() = scenario {
        val synced = save(local.copy(state = BillState.Synced, syncError = ""))
        linkBill(synced.id, "own")
        val review = YiMuReviewPipeline(YiMuMcpClient(config())).process(remote)!!
        refundOrigin = remote.copy(remoteId = "own")
        respond = { _, _ -> remote.copy(money = 150.0).queryResponse() }
        val decision = YiMuMcpAPI.resolveDuplicate(config(), review.id, UPDATE_REMOTE_WITH_LOCAL,
            snapshot = DuplicateSnapshot(review, synced))
        assertFalse(decision.success)
        assertEquals(listOf("query_bills", "query_bills"), calls.map { it.first })
        assertEquals(150.0, dao.pending().single().money, 0.0)
        assertEquals("own", links.activeForBill(synced.id).single().remoteBillId)
    }

    @Test fun silentWindowRefreshKeepsOutstandingReviewsAndAllowsLaterSentinel() = scenario {
        val cfg = config().copy(silentWrite = false)
        val capabilities = YiMuAdapter { cfg }.capabilities
        assertTrue(capabilities.isBidirectionalMcp && capabilities.supportsDirectRemoteEdit)
        assertFalse(YiMuAdapter { cfg.copy(enabled = false) }.capabilities.isBidirectionalMcp)
        dao.insert(remote.copy(remoteId = "gone"))
        dao.insert(remote.copy(remoteId = "pending", reviewState = "pending"))
        val reader = YiMuLedgerReader(cfg)
        val view = reader.listGrouped(year = 2026, month = 6)
        assertTrue(view.fromRemote && !view.degraded)
        assertNull(dao.find(remote.source, "gone"))
        assertNotNull(dao.find(remote.source, "pending"))
        assertEquals("history", dao.find(remote.source, remote.remoteId)!!.origin)
        val pipe = YiMuReviewPipeline(YiMuMcpClient(cfg), "suggest") { ReviewSuggestion(category = "新分类") }
        val row = pipe.process(remote)!!
        assertEquals("pending", row.reviewState)
        reader.listGrouped(year = 2026, month = 6)
        assertNull(pipe.process(remote))
        val patch = JsonParser.parseString(row.suggestedPatchJson).asJsonObject
        assertEquals("一木·分类复核", db.dataDao().byId(patch["appDataId"].asLong)!!.rule)
        assertEquals(row.id, notices.single().id)
        assertEquals(row.suggestedPatchJson, dao.byId(row.id)!!.suggestedPatchJson)
        assertTrue(calls.all { it.first == "query_bills" })
    }

    @Test fun transferCannotBePatchedButCanBeKeptSeparatelyAfterConfirmation() = scenario {
        val transfer = remote.copy(type = "transfer", account = "卡5678", toAccount = "余额")
        respond = { name, _ -> if (name == "query_bills") transfer.queryResponse() else null }
        val bill = save(local.copy(type = BillType.Transfer, accountNameTo = "余额", state = BillState.Wait2Edit))
        val row = detect(bill)
        val unsupported = YiMuMcpAPI.resolveDuplicate(config(), row.id, UPDATE_REMOTE_WITH_LOCAL)
        assertFalse(unsupported.success)
        assertTrue("转账" in unsupported.reason)
        assertEquals(row, dao.byId(row.id))
        assertEquals(bill, BillAPI.get(bill.id))
        assertTrue(YiMuMcpAPI.resolveDuplicate(config(), row.id, KEEP_BOTH, assets).success)
        assertEquals(listOf("query_bills", "query_bills", "add_transfer"), calls.map { it.first })
        assertEquals("余额", last("add_transfer").str("to_account"))
        assertEquals(BillState.Synced, BillAPI.get(bill.id)!!.state)
    }

    @Test fun ordinaryFailureDoesNotReserveTheBillAndRetryChecksForRemoteAgain() = scenario {
        respond = { tool, _ -> if (tool == "query_bills") """{"bills":[]}""" else null }
        val bill = save()
        failWrite = true
        val rejected = submit(bill)
        assertFalse(rejected.success || rejected.duplicateSuspected)
        assertTrue(rejected.reason.isNotBlank())
        assertTrue(links.list().isEmpty())
        failWrite = false
        assertTrue(submit(bill).success)
        assertEquals(listOf("query_bills", "add_bill", "query_bills", "add_bill"), calls.map { it.first })
        val link = links.activeForBill(bill.id).single()
        assertEquals("", link.summary + link.beforeJson + link.afterJson + link.writeLogId)
        assertTrue(link.remoteBillId.isNotBlank())
    }

    @Test fun categoryReviewBecomesOnePendingPairKeepingItsOriginalSource() = scenario {
        val pipe = YiMuReviewPipeline(YiMuMcpClient(config())) { ReviewSuggestion(category = "午餐") }
        val initial = pipe.process(remote)!!
        fun source(row: ExternalBillModel) = JsonParser.parseString(row.suggestedPatchJson).asJsonObject["appDataId"].asLong
        val bill = save()
        val pending = detect(bill)
        assertEquals(initial.id, pending.id)
        assertEquals(source(initial), source(pending))
        assertEquals("一木·疑似重复", db.dataDao().byId(source(pending))!!.rule)
        assertNull(pipe.process(remote))
        assertEquals(listOf("pending", "duplicate_suspected"), notices.map { it.reviewState })
    }

    @Test fun explicitKeepBothFromSentinelRequiresMcpConfirmationEvenWithoutAutomaticSubmission() = scenario {
        val bill = save()
        val cfg = config().copy(silentWrite = false, mergeLevel = "off")
        val row = YiMuReviewPipeline(YiMuMcpClient(cfg), mergeLevel = cfg.mergeLevel, allowWrite = false)
            .process(remote)!!
        val result = YiMuMcpAPI.resolveDuplicate(cfg, row.id, KEEP_BOTH) { error("unexpected URI") }
        assertTrue(result.success)
        assertEquals(listOf("add_bill"), calls.map { it.first })
        assertEquals(result.remoteId, links.activeForBill(bill.id).single().remoteBillId)
        assertEquals(BillState.Synced, BillAPI.get(bill.id)!!.state)
    }

    private fun corrections(bill: BillInfoModel) = bill.copy(
        cateName = "购物 - 用品", bookName = "日常", accountNameFrom = "零钱", remark = "改备注",
        money = 1.0, time = time + 800_000, type = BillType.Income, tags = "不能覆盖",
    )

    @Test fun correctedRemoteOnlyWritesEditableFieldsAndArchivesTheWholeGroup() = scenario {
        val bill = save()
        val child = save(local.copy(groupId = bill.id))
        val row = detect(bill)
        val selection = remote.toDisplayBill()
        val edits = corrections(selection)
        val result = YiMuMcpAPI.resolveDuplicate(config(), row.id, KEEP_REMOTE, assets, editedBill = edits)
        assertTrue(result.success)
        assertEquals(listOf("query_bills", "query_bills", "update_bill"), calls.map { it.first })
        val patch = last("update_bill")
        assertEquals(setOf("id", "book", "category", "sub_category", "account", "remark"), patch.keySet())
        val saved = dao.byId(row.id)!!
        assertEquals("用品", saved.subCategory)
        assertEquals("购物", saved.category)
        assertEquals(edits.bookName, saved.bookName)
        assertEquals(edits.accountNameFrom, saved.account)
        assertEquals(edits.remark, saved.remark)
        assertEquals(remote.tagsJson, saved.tagsJson)
        assertEquals(remote.time, saved.time)
        assertEquals(remote.money, saved.money, 0.0)
        assertEquals("expense", saved.type)
        val audit = saved.audit()
        assertEquals("remote", audit.winnerSide)
        assertEquals(edits.cateName, audit.winnerSnapshot.cateName)
        assertEquals(edits.accountNameFrom, audit.winnerSnapshot.accountNameFrom)
        assertEquals(remote.money, audit.winnerSnapshot.money, 0.0)
        assertEquals(bill.cateName, audit.loserSnapshot.cateName)
        val parents = YiMuMcpAPI.linkedLocalBills(row.remoteId)
        assertEquals(listOf(bill.id), parents.map { it.id })
        for (id in listOf(bill.id, child.id)) {
            assertEquals(BillState.Synced, BillAPI.get(id)!!.state)
            assertEquals("", BillAPI.get(id)!!.syncError)
        }
    }

    @Test fun unchangedRemoteSnapshotDoesNotWriteAndRefusalKeepsTheChoice() = scenario {
        val bill = save()
        val row = detect(bill)
        respond = { name, _ -> if (name == "update_bill") """{"success":false}""" else remote.queryResponse() }
        val target = row.toDisplayBill()
        assertFalse(YiMuMcpAPI.resolveDuplicate(config(), row.id, KEEP_REMOTE, assets, editedBill = corrections(target)).success)
        assertEquals(bill, BillAPI.get(bill.id))
        assertEquals(row, dao.byId(row.id))
        assertTrue(YiMuMcpAPI.resolveDuplicate(config(), row.id, KEEP_REMOTE, assets, editedBill = target).success)
        assertEquals(listOf("query_bills", "query_bills", "update_bill", "query_bills"), calls.map { it.first })
    }

    @Test fun correctedKeepBothAddsTheLocalSelectionOnly() = scenario {
        val bill = save()
        val row = detect(bill)
        val edits = corrections(bill)
        val result = YiMuMcpAPI.resolveDuplicate(config(), row.id, KEEP_BOTH, assets, editedBill = edits)
        assertTrue(result.success)
        assertEquals(listOf("query_bills", "add_bill"), calls.map { it.first })
        assertEquals(local.money, last("add_bill").number("amount"), 0.0)
        assertEquals("expense", last("add_bill").str("type"))
        val added = dao.find(remote.source, result.remoteId)!!
        assertEquals("用品", added.subCategory)
        assertEquals(listOf("新"), added.tagNames())
        assertEquals(edits.accountNameFrom, added.account)
        assertEquals(edits.remark, added.remark)
        assertEquals(remote.category, dao.byId(row.id)!!.category)
        val audit = dao.byId(row.id)!!.audit()
        assertEquals("kept_both", audit.kind)
        assertEquals(remote.category, audit.winnerSnapshot.cateName)
        assertEquals(edits.cateName, audit.loserSnapshot.cateName)
        assertEquals(bill.money, audit.loserSnapshot.money, 0.0)
        assertEquals(bill.copy(cateName = edits.cateName, bookName = edits.bookName,
            accountNameFrom = edits.accountNameFrom, remark = edits.remark, state = BillState.Synced,
            syncError = ""), BillAPI.get(bill.id))
    }

    @Test fun correctedLocalWriteKeepsTagsFromBothSources() = scenario {
        val bill = save()
        val row = detect(bill)
        val edits = corrections(bill)
        val result = YiMuMcpAPI.resolveDuplicate(config(), row.id, UPDATE_REMOTE_WITH_LOCAL, assets, editedBill = edits)
        assertTrue(result.success)
        val saved = dao.byId(row.id)!!
        assertEquals(local.money, saved.money, 0.0)
        assertEquals(local.time, saved.time)
        assertEquals(edits.bookName, saved.bookName)
        assertEquals("用品", saved.subCategory)
        assertEquals(listOf("旧", "新"), saved.tagNames())
        val audit = saved.audit()
        assertEquals("local", audit.winnerSide)
        assertEquals(saved.tagNames(), audit.winnerSnapshot.getTagList())
        assertEquals(edits.cateName, audit.winnerSnapshot.cateName)
        assertEquals(remote.category, audit.loserSnapshot.cateName)
        assertEquals(remote.account, audit.loserSnapshot.accountNameFrom)
        assertEquals(edits.cateName, BillAPI.get(bill.id)?.cateName)
        assertEquals(listOf("query_bills", "query_bills", "update_bill", "set_bill_tags"), calls.map { it.first })
    }

    @Test fun categoryOverrideReplacesSuggestionIncludingClearingOldChild() = scenario {
        val review = YiMuReviewPipeline(YiMuMcpClient(config())) {
            ReviewSuggestion(category = "餐饮", subCategory = "午餐")
        }
        val one = review.process(remote.copy(category = "购物", subCategory = "日用"))!!
        refundOrigin = one
        YiMuMcpAPI.applyReview(config(), one.id, categoryOverride = "交通")
        assertEquals("交通", last("update_bill").str("category"))
        assertEquals("", last("update_bill")["sub_category"].asString)
        assertEquals("", dao.byId(one.id)?.subCategory)
        assertEquals("manual", dao.byId(one.id)?.reviewTrace()?.method)
        assertEquals("交通", dao.byId(one.id)?.reviewTrace()?.result)
        val two = review.process(remote.copy(remoteId = "second"))!!
        refundOrigin = two
        YiMuMcpAPI.applyReview(config(), two.id, "出行 - 地铁")
        assertEquals("出行", dao.byId(two.id)?.category)
        assertEquals("地铁", dao.byId(two.id)?.subCategory)
        assertTrue(YiMuMcpAPI.pendingReviews().isEmpty())
    }

    @Test fun discardPreflightsAPreviouslyUnseenRemoteRefundAcrossTheWholeGroup() = scenario {
        val (bill, row) = linkedReview()
        refundOrigin = remote.copy(remoteId = "own", refundedAmount = 1.0)
        assertFalse(discard(row, bill).success)
        assertEquals(listOf("query_bills", "query_bills"), calls.map { it.first })
        assertEquals(row, dao.pending().single())
        assertEquals(bill, BillAPI.get(bill.id))
        assertEquals("own", links.activeForBill(bill.id).single().remoteBillId)
    }

    @Test fun localDecisionNeedsAnUnchangedLiveBillAndClearsAConfirmedMissingTarget() = scenario {
        val parent = save()
        val row = detect(parent)
        refundOrigin = remote.copy(money = 55.0)
        assertFalse(YiMuMcpAPI.resolveDuplicate(config(), row.id, UPDATE_REMOTE_WITH_LOCAL).success)
        assertEquals(55.0, dao.pending().single().money, 0.0)
        assertEquals(parent, BillAPI.get(parent.id))
        assertTrue(calls.all { it.first == "query_bills" })
        nextToolResponse = """{"success":false,"message":"原账单已删除"}"""
        assertFalse(YiMuMcpAPI.resolveDuplicate(config(), row.id, UPDATE_REMOTE_WITH_LOCAL).success)
        assertNull(dao.byId(row.id))
        assertEquals(parent, BillAPI.get(parent.id))
        assertTrue(links.activeForBill(parent.id).isEmpty())
    }

    @Test fun standaloneRefundCanBeKeptAsIncomeInALocalDecision() = scenario {
        val source = save(local.copy(type = BillType.IncomeRefund, remark = "退回"))
        val income = remote.copy(type = "income")
        respond = { name, _ -> if (name == "query_bills") income.queryResponse() else null }
        val row = detect(source)
        assertTrue(YiMuMcpAPI.resolveDuplicate(config(), row.id, UPDATE_REMOTE_WITH_LOCAL).success)
        val stored = dao.byId(row.id)!!
        assertEquals("income", stored.type)
        assertEquals("退款", stored.category)
        assertTrue("退款" in stored.tagNames())
        assertEquals(BillState.Synced, BillAPI.get(source.id)?.state)
        assertEquals(0, calls.count { it.first == "add_bill" })
    }
}
