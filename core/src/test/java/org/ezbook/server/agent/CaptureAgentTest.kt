/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.agent

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import org.ezbook.server.analysis.AnalysisParams
import org.ezbook.server.analysis.BillService
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.DataType
import org.ezbook.server.constant.DefaultData
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.model.AppDataModel
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.CategoryMapModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.ledger.yimu.YiMuEndpoint
import org.ezbook.server.db.model.RuleChangeAuditModel
import org.ezbook.server.db.model.RuleModel
import org.ezbook.server.rule.LocalRuleCompiler
import org.ezbook.server.runtime.CoreRuntime
import org.ezbook.server.preferences.SettingsProvider
import org.ezbook.server.testing.CoreTestBase
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class CaptureAgentTest : CoreTestBase() {
    private val pkg = "com.example.receipt"
    private val validator by lazy { RuleChangeValidator(db, DryRunEvaluator(hostJs)) }
    private val tools by lazy { AgentToolRegistry(db, validator) }
    private val executor by lazy { RuleChangeExecutor(db, validator) }

    @After fun resetProvider() = CoreRuntime.setSettingsProvider(null)

    private class CapturePrefs : SettingsProvider {
        val values = mutableMapOf<String, String>()
        val writes = mutableListOf<Map<String, String?>>()

        override fun get(key: String) = values[key]

        override fun update(values: Map<String, String?>) {
            writes.add(values)
            values.forEach { (key, value) ->
                if (value == null) this.values.remove(key) else this.values[key] = value
            }
        }
    }

    private suspend fun sample(
        value: String, matched: Boolean = false, source: String = pkg, channel: DataType = DataType.NOTICE,
    ) = db.dataDao().insert(AppDataModel().apply {
        app = source
        type = channel
        match = matched
        rule = if (matched) "旧规则" else ""
        data = obj("content" to value).toString()
        image = "SIMULATED_IMAGE"
    })

    private suspend fun read(name: String, args: JsonObject = obj()) =
        JsonParser.parseString(tools.call(name, args).content).asJsonObject

    private suspend fun propose(vararg operations: JsonObject) =
        tools.call(PROPOSE, obj("summary" to "调整采集", "operations" to operations.toList()))

    private suspend fun plan(vararg operations: JsonObject) = requireNotNull(propose(*operations).plan)

    private fun record(id: Long? = null) = obj(
        "type" to "CREATE_LOCAL_RULE", "appDataId" to id, "rule" to obj(
            "app" to pkg, "name" to "消费", "type" to "NOTICE", "action" to "record",
            "regex" to """content:在(.+)支付([0-9.]+)元""",
            "billType" to "Expend", "money" to "$2", "shopName" to "$1",
            "accountNameFrom" to "零钱", "time" to "08:30",
        ),
    )

    private fun config(key: String, add: String) = obj(
        "type" to "UPDATE_CAPTURE_CONFIG", "key" to key, "add" to listOf(add),
    )

    private suspend fun legacy(creator: String): Int {
        val row = RuleModel().apply {
            app = pkg
            type = "NOTICE"
            this.creator = creator
            name = if (creator == "user") "本地报文" else "云报文"
            js = "original_script_$creator"
            struct = obj("type" to "Income", "rule_type" to "NOTICE", "regex" to """入账(\d+)元""",
                "money" to "$1", "shopItem" to "结算", "js" to "nested_script",
                "testData" to "private_message").toString()
            systemRuleName = "old_$creator"
            autoRecord = creator == "system"
        }
        return db.ruleDao().insert(row).toInt()
    }

    @Test fun rawDataSupportsIdAndFilteredPagesWithoutImagesOrSensitiveValues() = runBlocking<Unit> {
        sample("旁路支付", source = "com.example.other")
        sample("截图支付", channel = DataType.OCR)
        sample("未识别支付")
        val id = sample("已支付8元 1234 5678 9012 3456，482915 是您的支付验证码。Bearer sample_credential", matched = true)
        val result = read(RAW_DATA, obj("app" to pkg, "type" to "NOTICE", "keyword" to "支付", "matched" to "true"))
        val row = result["items"].asJsonArray.single().asJsonObject
        assertEquals(id, row["id"].asLong)
        assertTrue("已支付8元" in row["data"].asString)
        assertEquals(result, read(RAW_DATA, obj("id" to id)))
        assertFalse(listOf("sample_credential", "1234", "482915", "SIMULATED_IMAGE").any { it in result.toString() })
        assertEquals(0, read(RAW_DATA, obj("id" to id, "matched" to false))["items"].asJsonArray.size())
        assertEquals("validation", read(RAW_DATA, obj("type" to "SMS"))["error"].asString)
        repeat(52) { sample("新消息$it") }
        val first = read(RAW_DATA)
        assertEquals(20, first["items"].asJsonArray.size())
        assertEquals(20, first["nextOffset"].asInt)
        assertEquals(50, read(RAW_DATA, obj("limit" to 99))["items"].asJsonArray.size())
        assertEquals(36, read(RAW_DATA, obj("offset" to 20, "limit" to 50))["items"].asJsonArray.size())
        repeat(4) { sample("支付".repeat(1300)) }
        val large = read(RAW_DATA)
        assertTrue(large.toString().toByteArray().size <= MAX_TOOL_BYTES)
        assertTrue(large["truncated"].asBoolean)
        assertTrue(large["nextOffset"].asInt > 0)
    }

    @Test fun rulesExposeOnlySafeFormAndSystemMetadata() = runBlocking<Unit> {
        val user = legacy("user")
        val system = legacy("system")
        val result = read(RECOGNITION_RULES, obj("app" to pkg, "type" to "NOTICE", "keyword" to "报文"))
        val rows = result["items"].asJsonArray.associate { it.asJsonObject["id"].asInt to it.asJsonObject }
        assertEquals(setOf(user, system), rows.keys)
        assertEquals("Income", rows.getValue(user)["billType"].asString)
        assertEquals("record", rows.getValue(user)["action"].asString)
        assertEquals("结算", rows.getValue(user)["shopItem"].asString)
        assertTrue("regex" !in rows.getValue(system).keySet())
        assertTrue(rows.getValue(system)["autoRecord"].asBoolean)
        assertFalse(listOf("script", "private_message", "systemRuleName", "struct").any { it in result.toString() })
        assertEquals(user, read(RECOGNITION_RULES, obj("creator" to "user"))["items"]
            .asJsonArray.single().asJsonObject["id"].asInt)
        assertTrue(executor.history().isEmpty())
    }

    @Test fun rawJsonPatternsMatchTheTargetAndCountEachOtherMessageOnce() = runBlocking<Unit> {
        val id = sample("在茶馆支付12.50元")
        sample("在书店支付8元")
        val op = record(id).apply {
            getAsJsonObject("rule").addProperty("regex", """"content":"在(.+)支付([0-9.]+)元""")
        }
        val result = requireNotNull(plan(op).changes.single().impact.recognition)
        assertEquals("茶馆", result.extracted["shopName"])
        assertEquals(1, result.tested)
        assertEquals(1, result.hits)
    }

    @Test fun targetIdWinsAndOtherSamplesAreLimitedToLatestFiftySameAppAndType() = runBlocking<Unit> {
        val target = sample("在茶馆支付12.50元")
        sample("在已过期样例支付20元")
        repeat(48) { sample("普通通知") }
        sample("在卡号1234567890123456支付8元", matched = true)
        sample("在书店支付5元")
        sample("在其他平台支付8元", source = "com.example.another")
        sample("在其他来源支付9元", channel = DataType.DATA)
        val op = record(target).apply { getAsJsonObject("rule").addProperty("testData", "不匹配") }
        val draft = plan(op)
        val change = draft.changes.single()
        val preview = requireNotNull(change.impact.recognition)
        assertEquals(true, preview.targetMatched)
        assertFalse(preview.ignored)
        assertEquals(mapOf("type" to "Expend", "money" to "12.5", "shopName" to "茶馆",
            "accountNameFrom" to "零钱", "time" to "08:30"), preview.extracted)
        assertEquals(50, preview.tested)
        assertEquals(2, preview.hits)
        assertEquals(1, preview.possibleFalsePositives)
        assertTrue("***" in preview.examples.first())
        assertFalse("1234567890123456" in preview.toString())
        assertFalse("get(data)" in change.after!!)
        assertTrue(db.ruleDao().queryApps().isEmpty())
        assertTrue(executor.history().isEmpty())
        val applied = executor.apply(draft, setOf(1))
        val rule = db.ruleDao().loadAllEnabledByCreator(pkg, "NOTICE", "user").single()
        assertEquals("消费", rule.name)
        assertEquals("$2", LocalRuleCompiler.fromRule(rule).money)
        val audit = executor.history().single()
        assertFalse(listOf(audit.operationsJson, audit.beforeJson, audit.afterJson).any { "茶馆" in it })
        executor.rollback(applied.auditId)
        assertTrue(db.ruleDao().queryApps().isEmpty())
    }

    @Test fun editingRuleCountsOnlyOtherRulesAsRisksEvenWhenRenamed() = runBlocking<Unit> {
        val changes = listOf("咖啡", "面包").map { name ->
            obj("type" to "CREATE_LOCAL_RULE", "rule" to obj(
                "app" to pkg, "name" to name, "regex" to "${name}付款([0-9]+)元", "money" to "$1",
            ))
        }
        executor.apply(plan(*changes.toTypedArray()), setOf(1, 2))
        val rule = db.ruleDao().loadAllEnabled(pkg, "NOTICE").single { it.name == "咖啡" }
        val ids = BillService(db).use { service ->
            listOf("咖啡付款12元", "咖啡付款15元", "面包付款8元").map { text ->
                val result = service.analyze(AnalysisParams(pkg, "NOTICE", false, obj("content" to text).toString()), app)
                requireNotNull(result.data).billInfoModel.appDataId
            }
        }
        assertEquals("通知·咖啡", db.dataDao().byId(ids[1])!!.rule)
        suspend fun preview(field: String, value: String): RecognitionPreview {
            val op = obj("type" to "UPDATE_LOCAL_RULE", "id" to rule.id, "appDataId" to ids.first(),
                "rule" to obj(field to value))
            return requireNotNull(plan(op).changes.single().impact.recognition)
        }
        val renamed = preview("name", "咖啡消费")
        assertEquals(1, renamed.hits)
        assertEquals(0, renamed.possibleFalsePositives)
        val broadened = preview("regex", "(?:咖啡|面包)付款([0-9]+)元")
        assertEquals(2, broadened.hits)
        assertEquals(1, broadened.possibleFalsePositives)
        assertTrue(broadened.examples.first().startsWith("#${ids.last()} "))
    }

    @Test fun uncertainProposalExtractsFieldsAndStaysManualAcrossConfirmationAndToggles() = runBlocking<Unit> {
        val id = sample("在茶馆支付12.50元")
        sample("在书店支付8元")
        val create = record(id).apply {
            getAsJsonObject("rule").apply {
                addProperty("action", "uncertain")
                addProperty("autoRecord", true)
                remove("billType")
            }
        }
        val draft = plan(create)
        val change = draft.changes.single()
        val preview = requireNotNull(change.impact.recognition)
        assertTrue(preview.uncertain && !preview.ignored && preview.targetMatched == true)
        assertEquals("12.5", preview.extracted["money"])
        assertEquals("茶馆", preview.extracted["shopName"])
        assertEquals("Expend", preview.extracted["type"])
        assertEquals(1, preview.hits)
        assertTrue("uncertain" in change.after.orEmpty() && "autoRecord=false" in change.after.orEmpty())
        assertTrue(db.ruleDao().queryApps().isEmpty())
        val audit = executor.apply(draft, setOf(1))
        val row = db.ruleDao().loadAllEnabled(pkg, "NOTICE").single()
        assertTrue(LocalRuleCompiler.isUncertain(row))
        assertFalse(row.autoRecord)
        val form = read(RECOGNITION_RULES)["items"].asJsonArray.single().asJsonObject
        assertEquals("uncertain", form["action"].asString)
        assertFalse(form["autoRecord"].asBoolean)
        fun toggle(enabled: Boolean) = obj("type" to "TOGGLE_RECOGNITION_RULE", "id" to row.id,
            "enabled" to enabled, "autoRecord" to true)
        assertNull(propose(toggle(true)).plan)
        val toggleAudit = executor.apply(plan(toggle(false)), setOf(1))
        val disabled = db.ruleDao().byIds(listOf(row.id)).single()
        assertFalse(disabled.enabled || disabled.autoRecord)
        executor.rollback(toggleAudit.auditId)
        executor.rollback(audit.auditId)
        assertTrue(db.ruleDao().queryApps().isEmpty())
    }

    @Test fun convertingAutomaticRuleToUncertainValidatesTemplatesAndRestoresExactly() = runBlocking<Unit> {
        val id = legacy("user")
        db.ruleDao().updateFlags(id, enabled = true, autoRecord = true)
        suspend fun current() = db.ruleDao().byIds(listOf(id)).single()
        val original = current().recognitionRow()
        fun update(money: String, type: String = "Income") = obj("type" to "UPDATE_LOCAL_RULE", "id" to id,
            "rule" to obj("action" to "uncertain", "testData" to "入账18元", "money" to money, "billType" to type))
        for (op in listOf(update(""), update("$2"), update("$1", "invalid"))) assertNull(propose(op).plan)
        val draft = plan(update("$1"))
        val preview = requireNotNull(draft.changes.single().impact.recognition)
        assertTrue(preview.uncertain)
        assertEquals("Income", preview.extracted["type"])
        assertEquals("18", preview.extracted["money"])
        val audit = executor.apply(draft, setOf(1))
        assertFalse(current().autoRecord)
        assertTrue(LocalRuleCompiler.isUncertain(current()))
        executor.rollback(audit.auditId)
        assertEquals(original, current().recognitionRow())
    }

    @Test fun ignoreIsTestedAgainstRealMessagesAndDoesNotFabricateAnAmount() = runBlocking<Unit> {
        val id = sample("促销提醒")
        sample("促销已开始", matched = true)
        sample("已付款")
        val ignore = obj("type" to "CREATE_LOCAL_RULE", "appDataId" to id, "rule" to obj(
            "app" to pkg, "name" to "活动", "action" to "ignore", "regex" to "促销"))
        val draft = plan(ignore)
        val preview = draft.changes.single().impact.recognition!!
        assertTrue(preview.ignored && preview.targetMatched == true)
        assertTrue(preview.extracted.isEmpty())
        assertEquals(2, preview.tested)
        assertEquals(1, preview.hits)
        assertEquals(1, preview.possibleFalsePositives)
        assertFalse(db.dataDao().byId(id)!!.match)
        val audit = executor.apply(draft, setOf(1))
        val stored = db.ruleDao().loadAllEnabled(pkg, "NOTICE").single()
        assertTrue(LocalRuleCompiler.isIgnore(stored))
        executor.rollback(audit.auditId)
        assertTrue(db.ruleDao().loadAllEnabled(pkg, "NOTICE").isEmpty())
    }

    @Test fun legacyFormCanBeUpdatedAndDeletedButCloudOnlyAllowsFlags() = runBlocking<Unit> {
        val local = legacy("user")
        val cloud = legacy("system")
        val ids = listOf(local, cloud)
        fun update(id: Int) = obj("type" to "UPDATE_LOCAL_RULE", "id" to id,
            "rule" to obj("testData" to "入账18元", "shopName" to "茶馆"))
        fun delete(id: Int) = obj("type" to "DELETE_LOCAL_RULE", "id" to id)
        suspend fun snapshot() = db.ruleDao().byIds(ids).map { it.recognitionRow() }
        val original = snapshot()
        for (bad in listOf(update(cloud), delete(cloud))) assertNull(propose(bad).plan)
        val toggle = obj("type" to "TOGGLE_RECOGNITION_RULE", "id" to cloud, "enabled" to false, "autoRecord" to false)
        val draft = plan(update(local), toggle)
        val extracted = draft.changes.first().impact.recognition!!.extracted
        assertEquals("Income", extracted["type"])
        assertEquals("18", extracted["money"])
        assertEquals("结算", extracted["shopItem"])
        assertEquals("茶馆", extracted["shopName"])
        assertFalse("script" in draft.changes.toString())
        val audit = executor.apply(draft, setOf(1, 2))
        val changed = snapshot()
        val previous = original.last()
        assertEquals(previous.copy(enabled = false, recognition = previous.recognition.copy(autoRecord = false)), changed.last())
        assertFalse("script" in executor.details(executor.history().single()).toString())
        assertEquals(0, read(RECOGNITION_RULES, obj("creator" to "system", "enabledOnly" to true))["items"].asJsonArray.size())
        val removed = executor.apply(plan(delete(local)), setOf(1))
        assertEquals(listOf(cloud.toLong()), snapshot().map { it.id })
        executor.rollback(removed.auditId)
        assertEquals(changed, snapshot())
        executor.rollback(audit.auditId)
        assertEquals(original, snapshot())
    }

    @Test fun rejectsScriptsUnknownTypesUnsafePatternsAndWrongTargetsBeforeWriting() = runBlocking<Unit> {
        val id = sample("在书店支付5元", source = "com.example.another")
        val bad = listOf(
            record(id),
            record().apply { addProperty("js", "bad") },
            record().apply { getAsJsonObject("rule").addProperty("js", "bad") },
            record().apply { getAsJsonObject("rule").add("money", obj("js" to "bad")) },
            record().apply { getAsJsonObject("rule").add("extra", obj("nested" to obj("js" to "bad"))) },
            record().apply { getAsJsonObject("rule").addProperty("type", "SMS") },
            record().apply { getAsJsonObject("rule").addProperty("action", "run") },
            record().apply { getAsJsonObject("rule").addProperty("app", "a;return") },
            record().apply { getAsJsonObject("rule").addProperty("money", "") },
            record().apply { getAsJsonObject("rule").addProperty("money", "$3") },
            record().apply { getAsJsonObject("rule").addProperty("regex", ".*") },
            record().apply { getAsJsonObject("rule").addProperty("regex", "(a+)+$") },
            record().apply { getAsJsonObject("rule").addProperty("regex", """(?i)(pay)(\d+)""") },
        )
        for (input in bad) {
            val failed = propose(input)
            assertNull(failed.plan)
            assertTrue("validation" in failed.content)
        }
        assertTrue(db.ruleDao().queryApps().isEmpty())
        assertTrue(executor.history().isEmpty())
    }

    @Test fun captureConfigOnlyExposesFourKeysAndRejectsArbitraryUpdates() = runBlocking<Unit> {
        db.settingDao().set(Setting.API_PROVIDER, "UNRELATED")
        val loaded = read(CAPTURE_CONFIG)
        assertEquals(CaptureKey.entries.map { it.field }.toSet(), loaded.keySet())
        assertFalse("UNRELATED" in loaded.toString())
        assertEquals(DefaultData.NOTE_FORMAT, loaded["noteFormat"].asString)
        assertEquals(DefaultData.DATA_FILTER.csvEntries(), loaded["dataFilterWhitelist"].asJsonArray.map { it.asString })
        assertEquals(DefaultData.APP_FILTER.csvEntries(), loaded["listenerApps"].asJsonArray.map { it.asString })
        assertEquals("validation", read(CAPTURE_CONFIG, obj("key" to Setting.API_PROVIDER))["error"].asString)
        val bad = listOf(
            config("apiKey", "change"), config(Setting.NOTE_FORMAT, "模板"),
            config("listenerApps", "不是包名"), config("dataFilterWhitelist", "甲,乙"),
            config("noteFormat", "不能增量"),
            config("dataFilterBlacklist", "词").apply { addProperty("js", "forbidden") },
        )
        for (op in bad) assertNull(propose(op).plan)
        assertEquals("UNRELATED", db.settingDao().query(Setting.API_PROVIDER)!!.value)
        assertTrue(executor.history().isEmpty())
    }

    @Test fun mixedProposalOnlyPublishesSelectedChangesAfterCommitAndRestoresMissingDefaults() = runBlocking<Unit> {
        db.seedDirectory()
        val prefs = CapturePrefs()
        prefs.values[Setting.DATA_FILTER] = "甲,乙"
        CoreRuntime.setSettingsProvider(prefs)
        val published = prefs.writes
        val draft = plan(
            config("dataFilterWhitelist", "丙").apply { add("remove", json.toJsonTree(listOf("甲"))) },
            record(), mapOp(), config("dataFilterBlacklist", "促销"), config("listenerApps", "com.example.app"),
        )
        assertNull(draft.changes[1].impact.recognition!!.targetMatched)
        assertEquals("甲,乙", prefs.get(Setting.DATA_FILTER))
        assertTrue(published.isEmpty())
        assertTrue(db.ruleDao().queryApps().isEmpty())
        assertTrue(db.ruleRows().isEmpty())
        val saved = executor.apply(draft, setOf(1, 2, 3, 4))
        assertEquals(mapOf(Setting.DATA_FILTER to "乙,丙", Setting.DATA_FILTER_BLACKLIST to "促销"), published.single())
        assertNull(prefs.get(Setting.LISTENER_APP_LIST))
        assertEquals("促销", prefs.get(Setting.DATA_FILTER_BLACKLIST))
        assertEquals(1, db.ruleRows().size)
        assertEquals(listOf(pkg), db.ruleDao().queryApps())
        executor.rollback(saved.auditId)
        executor.rollback(saved.auditId)
        assertEquals(2, published.size)
        assertEquals(mapOf(Setting.DATA_FILTER to "甲,乙",
            Setting.DATA_FILTER_BLACKLIST to null), published.last())
        assertNull(db.settingDao().query(Setting.DATA_FILTER))
        assertEquals("甲,乙", prefs.get(Setting.DATA_FILTER))
        assertNull(prefs.get(Setting.DATA_FILTER_BLACKLIST))
        assertTrue(db.ruleRows().isEmpty())
        assertTrue(db.ruleDao().queryApps().isEmpty())
        assertTrue(executor.history().single().undone)
    }

    @Test fun failedOrStaleTransactionsNeverPublishAndRollbackPreservesLaterManualEdit() = runBlocking<Unit> {
        val prefs = CapturePrefs()
        CoreRuntime.setSettingsProvider(prefs)
        val values = prefs.writes
        val note = obj("type" to "UPDATE_CAPTURE_CONFIG", "key" to "noteFormat", "value" to "【金额】")
        val draft = plan(record(), note)
        val sql = db.openHelper.writableDatabase
        sql.execSQL("CREATE TRIGGER fail_capture BEFORE INSERT ON rule_change_audit BEGIN SELECT RAISE(ABORT,'stop'); END")
        try {
            assertTrue(runCatching { executor.apply(draft, setOf(1, 2)) }.isFailure)
        } finally {
            sql.execSQL("DROP TRIGGER fail_capture")
        }
        assertTrue(db.ruleDao().queryApps().isEmpty())
        assertNull(db.settingDao().query(Setting.NOTE_FORMAT))
        assertTrue(values.isEmpty())
        prefs.values[Setting.NOTE_FORMAT] = "手动"
        assertTrue(runCatching { executor.apply(draft, setOf(1, 2)) }.exceptionOrNull() is RuleValidationError)
        assertTrue(values.isEmpty())
        val saved = executor.apply(plan(record(), note), setOf(1, 2))
        assertEquals(mapOf(Setting.NOTE_FORMAT to "【金额】"), values.single())
        prefs.values[Setting.NOTE_FORMAT] = "再次更新"
        assertTrue(runCatching { executor.rollback(saved.auditId) }.exceptionOrNull() is RuleValidationError)
        assertEquals(listOf(pkg), db.ruleDao().queryApps())
        assertEquals("再次更新", prefs.get(Setting.NOTE_FORMAT))
        assertNull(db.settingDao().query(Setting.NOTE_FORMAT))
        assertFalse(executor.history().single().undone)
        assertEquals(1, values.size)
    }

    @Test fun preUpgradeAuditRowsStillRenderAndRestore() = runBlocking<Unit> {
        val id = db.categoryMapDao().insert(CategoryMapModel().also { it.name = "旧名"; it.mapName = "新分类" })
        val snapshot = """[{"table":"CATEGORY","id":$id,"name":"旧名","mapName":"新分类","regex":false,"sort":0,"enabled":true,"creator":"user","js":"","element":""}]"""
        val audit = db.ruleChangeAuditDao().insert(RuleChangeAuditModel(
            summary = "历史操作", operationsJson = "[]", beforeJson = "[]", afterJson = snapshot,
        ))
        assertEquals(listOf("+  旧名 → 新分类"), executor.details(executor.history().single()))
        executor.rollback(audit)
        assertTrue(db.categoryMapDao().loadWithoutLimit().isEmpty())
    }

    @Test fun oldEndpointDuplicateCannotHideCurrentLocalBillFromBufferSearch() = runBlocking<Unit> {
        val localId = db.billInfoDao().insert(BillInfoModel(appDataId = 14, state = BillState.Edited))
        val previous = ExternalBillModel(source = "yimu_mcp", remoteId = "old", syncedAt = 100,
            reviewState = "duplicate_suspected", suggestedPatchJson = obj(
                "localBillId" to localId, "appDataId" to 15, "recommended" to "local",
            ).toString())
        db.externalBillDao().insert(previous)
        db.externalBillDao().insert(previous.copy(remoteId = "new", syncedAt = 101, reviewState = "pending",
            suggestedPatchJson = obj("appDataId" to 16, "category" to "餐饮").toString()))
        val saved = YiMuEndpoint.lastChange
        try {
            YiMuEndpoint.lastChange = { 100L }
            val items = read(BUFFER_PENDING)["items"].asJsonArray.map { it.asJsonObject }
            assertEquals(setOf(14L, 16L), items.map { it["appDataId"].asLong }.toSet())
            assertEquals(localId, items.single { it.has("state") }["localBillId"].asLong)
            assertEquals(2, db.externalBillDao().pending().size)
        } finally {
            YiMuEndpoint.lastChange = saved
        }
    }

    @Test fun pendingBufferPairsBothSidesAndKeepsErrorsAndSourceIdsWithoutPrivateSnapshots() = runBlocking<Unit> {
        val local = db.billInfoDao().insert(BillInfoModel(
            appDataId = 15, state = BillState.Edited, money = 5.0, shopName = "茶馆", syncError = "稍后再试",
        ))
        db.billInfoDao().insert(BillInfoModel(state = BillState.Wait2Edit, appDataId = 16).apply {
            setFlag(BillInfoModel.FLAG_UNCERTAIN, true)
        })
        db.billInfoDao().insert(BillInfoModel(state = BillState.Edited, appDataId = 17, syncError = "未连接"))
        db.billInfoDao().insert(BillInfoModel(state = BillState.Synced, remark = "已提交"))
        val external = ExternalBillModel(source = "yimu_mcp", remoteId = "A", money = 5.0, type = "expense",
            reviewState = "pending", suggestedPatchJson = obj("category" to "餐饮", "sub_category" to "茶点",
                "appDataId" to 18, "mergeAudit" to obj("secret" to "private_snapshot")).toString())
        val dao = db.externalBillDao()
        dao.insert(external)
        dao.insert(external.copy(remoteId = "B", reviewState = "duplicate_suspected", remark = "一木版",
            suggestedPatchJson = obj("localBillId" to local, "recommended" to "local", "appDataId" to 19,
                "originalLocal" to obj("data" to "private_snapshot")).toString()))
        dao.insert(external.copy(remoteId = "C", reviewState = "ignored", remark = "已忽略"))
        val expired = BillInfoModel(id = 101, appDataId = 21, shopName = "已归档商户", extendData = "private_snapshot")
        dao.insert(external.copy(remoteId = "D", suggestedPatchJson = obj(
            "appDataId" to 20, "category" to "出行", "mergeAudit" to obj(
                "localBillId" to 101, "winnerSide" to "remote",
                "loserSnapshot" to expired, "winnerSnapshot" to BillInfoModel(),
            ),
        ).toString()))
        val result = read(BUFFER_PENDING)
        assertFalse(listOf("private_snapshot", "已提交", "已忽略").any { it in result.toString() })
        val items = result["items"].asJsonArray.map { it.asJsonObject }.associateBy { it["appDataId"].asLong }
        assertEquals(setOf(16L, 17L, 18L, 19L, 20L), items.keys)
        assertEquals("Wait2Edit", items.getValue(16)["state"].asString)
        assertTrue(items.getValue(16)["uncertain"].asBoolean)
        assertFalse(items.getValue(17).has("uncertain"))
        assertEquals("未连接", items.getValue(17)["syncError"].asString)
        assertEquals("茶点", items.getValue(18)["suggestedPatch"].asJsonObject["sub_category"].asString)
        val duplicate = items.getValue(19)
        assertEquals("local", duplicate["recommended"].asString)
        assertEquals("一木版", duplicate["remote"].asJsonObject["remark"].asString)
        assertEquals("茶馆", duplicate["local"].asJsonObject["shopName"].asString)
        assertEquals(15L, duplicate["local"].asJsonObject["appDataId"].asLong)
        assertEquals("稍后再试", duplicate["local"].asJsonObject["syncError"].asString)
        val archive = items.getValue(20)["local"].asJsonObject
        assertEquals("已归档商户", archive["shopName"].asString)
        assertEquals(21L, archive["appDataId"].asLong)
        assertEquals(3, dao.pending().size)
        assertEquals(3, db.billInfoDao().loadUncommitted().size)
        assertTrue(executor.history().isEmpty())
    }
}
