package org.ezbook.server.db

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.BillType
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * 迁移测试：以导出的 v21 schema 为基准，去掉 18→21 新增的列得到 v18 结构，
 * 写入旧数据后用生产 Db.init（含全部迁移）打开；Room 会在迁移后按实体校验表结构，
 * 不一致即抛出异常。同时校验旧数据保留、新列默认值正确。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MigrationTest {
    private val app: Application = ApplicationProvider.getApplicationContext()

    /** 18→19 flag；19→20 rawAccountNameFrom/To；20→21 AppDataModel.image */
    private val addedAfter18 = mapOf(
        "BillInfoModel" to listOf("flag", "rawAccountNameFrom", "rawAccountNameTo"),
        "AppDataModel" to listOf("image"),
    )

    private fun schema(version: Int) =
        JsonParser.parseString(File("schemas/org.ezbook.server.db.AppDatabase/$version.json").readText())
            .asJsonObject.getAsJsonObject("database")

    private fun statements(version: Int): List<String> {
        return schema(maxOf(version, 21)).getAsJsonArray("entities").flatMap { e ->
            val o = e.asJsonObject
            val table = o.get("tableName").asString
            var sql = o.get("createSql").asString.replace("\${TABLE_NAME}", table)
            if (version == 18) addedAfter18[table].orEmpty().forEach { col ->
                val before = sql
                sql = sql.replace(Regex(""",\s*`$col`[^,)]*"""), "")
                check(sql != before) { "column $col not found in $table" }
            }
            listOf(sql) + (o.getAsJsonArray("indices")?.map { it.asJsonObject.get("createSql").asString.replace("\${TABLE_NAME}", table) } ?: emptyList())
        }
    }

    @After fun close() { if (Db.isAvailable()) Db.get().close() }

    @Test fun replacingWalDatabasePreservesTheCurrentDataOnRollbackAndUsesTheImportedSnapshotOnSuccess() = runBlocking {
        Db.init(app)
        val snapshot = File(app.cacheDir, "prior.db")
        val key = "testSnapshot"
        Db.get().settingDao().set(key, "before")
        Db.export(app, snapshot)
        Db.get().openHelper.setWriteAheadLoggingEnabled(true)
        Db.get().settingDao().set(key, "latest")
        val error = runCatching { Db.import(app, snapshot) { error("preference install failed") } }.exceptionOrNull()
        assertEquals("preference install failed", error?.message)
        assertEquals("latest", Db.get().settingDao().query(key)?.value)
        Db.import(app, snapshot)
        assertEquals("before", Db.get().settingDao().query(key)?.value)
    }

    @Test fun interruptedReplaceReopensOnlyTheCheckpointedOriginal() = runBlocking<Unit> {
        val file = app.getDatabasePath("autoAccount.db")
        val backup = app.getDatabasePath("autoAccount.db.backup")
        Db.init(app)
        Db.get().settingDao().set("restoreMarker", "original")
        Db.get().close()
        assertTrue(file.renameTo(backup))
        val stage = app.getDatabasePath("db_backup.db").apply { writeText("incomplete") }
        Db.init(app)
        assertFalse(backup.exists())
        assertEquals("original", Db.get().settingDao().query("restoreMarker")?.value)
        assertEquals("incomplete", stage.readText())
        Db.get().close()
        backup.writeText("stale")
        Db.init(app)
        assertEquals("original", Db.get().settingDao().query("restoreMarker")?.value)
        assertEquals("stale", backup.readText())
        Db.clear(app)
        assertFalse(backup.exists())
        assertEquals(null, Db.get().settingDao().query("restoreMarker"))
    }

    @Test fun unverifiedRollbackDoesNotCreateAnEmptyDatabaseOrConsumeEitherFile() {
        val file = app.getDatabasePath("autoAccount.db")
        val backup = app.getDatabasePath("autoAccount.db.backup").apply {
            parentFile!!.mkdirs()
            writeText("truncated")
        }
        val stage = app.getDatabasePath("db_backup.db").apply { writeText("pending") }
        assertThrows(Db.RecoveryRequired::class.java) { Db.init(app) }
        assertFalse(file.exists())
        assertEquals("truncated", backup.readText())
        assertEquals("pending", stage.readText())
    }

    @Test fun migratesActual21WithoutChangingOldTables() = migrateTo26(21)
    @Test fun migratesActual22WithoutChangingOldTables() = migrateTo26(22)
    @Test fun migratesActual23WithoutChangingOldTables() = migrateTo26(23)

    @Test fun migratesActual24AndImportsExternalBillWithoutLosingReview() = migrateTo26(24)

    @Test fun migratesActual25WithAnEmptyTraceAndIntactMirrors() = migrateTo26(25)

    private fun migrateTo26(version: Int) {
        val file = app.getDatabasePath("autoAccount.db").apply { parentFile!!.mkdirs(); delete() }
        val old = schema(version)
        val current = schema(26)
        val tables = current.getAsJsonArray("entities").associateBy { it.asJsonObject["tableName"].asString }
        for (entry in old.getAsJsonArray("entities")) {
            val name = entry.asJsonObject["tableName"].asString
            val latest = tables.getValue(name).asJsonObject
            val added = when {
                name == "BillInfoModel" -> buildList {
                    if (version < 24) addAll(listOf("appDataId", "syncError"))
                    add("categoryTrace")
                }
                name == "external_bill" && version < 25 -> listOf("isNotBudget", "location", "currency")
                else -> emptyList()
            }
            if (added.isEmpty()) {
                assertEquals(entry, latest)
            } else {
                val fields = entry.asJsonObject.getAsJsonArray("fields").toList()
                assertEquals(fields, latest.getAsJsonArray("fields").take(fields.size))
                assertEquals(added, latest.getAsJsonArray("fields").drop(fields.size).map { it.asJsonObject["columnName"].asString })
                assertEquals(entry.asJsonObject["indices"], latest["indices"])
                assertEquals(entry.asJsonObject["primaryKey"], latest["primaryKey"])
            }
        }
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            statements(version).forEach { db.execSQL(it) }
            old.getAsJsonArray("setupQueries").forEach { db.execSQL(it.asString) }
            db.execSQL("INSERT INTO SettingModel(`key`, value) VALUES('legacy', '账本')")
            db.execSQL("""
                INSERT INTO BillInfoModel (
                    id,type,currency,money,fee,time,shopName,shopItem,cateName,extendData,bookName,
                    accountNameFrom,accountNameTo,app,groupId,channel,state,remark,auto,ruleName,tags,flag,
                    rawAccountNameFrom,rawAccountNameTo
                ) VALUES (
                    41,'Expend','CNY',19.8,-0.1,100,'商户','商品','餐饮','补充','日常','现金','',
                    'demo',-1,'短信','Edited','备注',0,'规则','标签',1,'原账户',''
                )
            """)
            if (version >= 22) {
                db.execSQL("INSERT INTO mcp_write_audit(writeLogId,action,localBillId,remoteBillId,summary,createdAt) VALUES ('w','add_bill',41,'R','old',10)")
            }
            if (version >= 23) {
                db.execSQL("INSERT INTO rule_change_audit VALUES (1,'历史','[]','[]','[]',11,0)")
            }
            if (version >= 24) {
                db.execSQL("UPDATE BillInfoModel SET appDataId=11, syncError='离线' WHERE id=41")
                db.execSQL("""
                    INSERT INTO external_bill (
                        id,source,remoteId,bookName,type,money,refundedAmount,category,subCategory,account,
                        toAccount,fee,remark,tagsJson,time,isExcluded,isReimburse,origin,reviewState,
                        suggestedPatchJson,fingerprint,syncedAt
                    ) VALUES (
                        71,'yimu_mcp','R','日常账本','expense',19.8,1.5,'食品餐饮','午餐','现金',
                        '',-0.1,'示例商户','["示例"]',100,1,0,'external_auto','pending',
                        '{"category":"餐饮"}','sample',101
                    )
                """)
            }
            if (version == 25) {
                db.execSQL("UPDATE external_bill SET isNotBudget=1, location='示例地点', currency='JPY' WHERE id=71")
            }
            db.version = version
        }
        val archived = file.copyTo(File(app.cacheDir, "legacy-$version.db"))
        val original = archived.readBytes()
        Db.init(app)
        runBlocking {
            val db = Db.get()
            assertEquals("账本", db.settingDao().query("legacy")!!.value)
            assertEquals(26, db.openHelper.readableDatabase.version)
            val bill = db.billInfoDao().queryId(41)!!
            assertEquals(BillInfoModel(
                id = 41L, type = BillType.Expend, currency = "CNY", money = 19.8, fee = -0.1,
                time = 100L, shopName = "商户", shopItem = "商品", cateName = "餐饮", extendData = "补充",
                bookName = "日常", accountNameFrom = "现金", app = "demo", channel = "短信", state = BillState.Edited,
                remark = "备注", ruleName = "规则", tags = "标签", flag = 1, rawAccountNameFrom = "原账户",
                appDataId = if (version >= 24) 11L else 0L, syncError = if (version >= 24) "离线" else "",
            ), bill)
            assertEquals("", bill.categoryTrace)
            val expected = if (version >= 23) listOf("历史") else emptyList()
            assertEquals(expected, db.ruleChangeAuditDao().list().map { it.summary })
            val mirrors = if (version >= 24) listOf(ExternalBillModel(
                id = 71, source = "yimu_mcp", remoteId = "R", bookName = "日常账本", type = "expense",
                money = 19.8, refundedAmount = 1.5, category = "食品餐饮", subCategory = "午餐", account = "现金",
                fee = -0.1, remark = "示例商户", tagsJson = """["示例"]""", time = 100, isExcluded = true,
                origin = "external_auto", reviewState = "pending", suggestedPatchJson = """{"category":"餐饮"}""",
                fingerprint = "sample", syncedAt = 101, isNotBudget = version == 25,
                location = if (version == 25) "示例地点" else "", currency = if (version == 25) "JPY" else "",
            )) else emptyList()
            assertEquals(mirrors, db.externalBillDao().list())
            assertEquals(null, db.ledgerSyncStateDao().get())
            val links = db.mcpWriteAuditDao().list()
            if (version >= 22) {
                assertEquals("R", links.single().remoteBillId)
                assertEquals("old", links.single().summary)
                assertEquals(bill, db.mcpWriteAuditDao().contexts(listOf("R")).single().local)
            } else assertEquals(0, links.size)
            assertEquals(0, db.refundMatchDao().byLocalBill(1).size)

            // 用迁移前的原文件走真实暂存、校验和替换流程，恢复后旧备份仍可再次使用。
            db.billInfoDao().clear()
            db.externalBillDao().delete("yimu_mcp", "R")
            Db.import(app, archived)
            val restored = Db.get()
            assertEquals(26, restored.openHelper.readableDatabase.version)
            assertEquals(bill, restored.billInfoDao().queryId(41))
            assertEquals(links, restored.mcpWriteAuditDao().list())
            assertEquals(mirrors, restored.externalBillDao().list())
            assertEquals(expected, restored.ruleChangeAuditDao().list().map { it.summary })
            assertArrayEquals(original, archived.readBytes())
        }
    }

    @Test fun migrates18To25PreservingData() {
        val file = app.getDatabasePath("autoAccount.db").apply { parentFile!!.mkdirs(); delete() }
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            statements(18).forEach { db.execSQL(it) }
            val billCols = db.rawQuery("PRAGMA table_info(BillInfoModel)", null).use { c ->
                generateSequence { if (c.moveToNext()) c.getString(1) else null }.toList()
            }
            check("flag" !in billCols)
            db.execSQL("INSERT INTO SettingModel(`key`, value) VALUES('legacy', 'kept')")
            db.version = 18
        }

        val archived = file.copyTo(File(app.cacheDir, "legacy-18.db"))
        Db.init(app)
        runBlocking {
            assertEquals("kept", Db.get().settingDao().query("legacy")?.value)
            val id = Db.get().billInfoDao().insert(org.ezbook.server.db.model.BillInfoModel().apply { money = 1.5 })
            val bill = Db.get().billInfoDao().queryId(id)!!
            assertEquals(0, bill.flag)
            assertEquals("", bill.rawAccountNameFrom)
            assertEquals(26, Db.get().openHelper.readableDatabase.version)
            Db.import(app, archived)
            assertEquals("kept", Db.get().settingDao().query("legacy")?.value)
            assertEquals(null, Db.get().billInfoDao().queryId(id))
        }
        Db.get().openHelper.readableDatabase.query("PRAGMA user_version").use { c -> c.moveToFirst(); assertEquals(26, c.getInt(0)) }
        Db.get().openHelper.readableDatabase.query("SELECT image FROM AppDataModel").close()
    }
}
