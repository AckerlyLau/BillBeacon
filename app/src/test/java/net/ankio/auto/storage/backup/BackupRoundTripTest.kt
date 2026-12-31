package net.ankio.auto.storage.backup

import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import com.google.gson.JsonParser
import net.ankio.auto.BuildConfig
import net.ankio.auto.adapter.AppAdapterManager
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import net.ankio.auto.http.api.BillAPI
import net.ankio.auto.http.api.DatabaseAPI
import org.ezbook.server.db.model.BillInfoModel
import net.ankio.auto.exceptions.RestoreBackupException
import net.ankio.auto.storage.ZipUtils
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.ui.screen.prefs.AiAssistantPrefs
import net.ankio.auto.ui.screen.prefs.PromptEntry
import net.ankio.auto.utils.BillResultClickAction
import net.ankio.auto.utils.PrefManager
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.ezbook.server.ai.AiBudgetConfig
import org.ezbook.server.ai.AiBudgetPeriod
import org.ezbook.server.ai.AiModelProfile
import org.ezbook.server.ai.AiProtocol
import org.ezbook.server.ai.AiUsageLedger
import org.ezbook.server.ai.TokenUsage
import org.ezbook.server.constant.DefaultData
import org.ezbook.server.db.Db
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.model.AppDataModel
import org.ezbook.server.db.model.ExternalBillModel
import org.ezbook.server.settings.SettingUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class BackupRoundTripTest : AppServerTestBase() {

    private fun setting(k: String) = runBlocking { Db.get().settingDao().query(k)?.value }

    private fun reloadPreferences(): SharedPreferences {
        // 模拟重启，避免继续使用恢复前缓存的偏好对象。
        val installed = app.dataDir.resolve("shared_prefs/settings.xml")
        installed.copyTo(installed.resolveSibling("restored-settings.xml"))
        return app.getSharedPreferences("restored-settings", 0).also { PrefManager.useForTest(it) }
    }

    @Test fun promptDefaultsAndCustomTextSurviveBackupAndRestore() {
        val store = AiAssistantPrefs.store()
        val prefs = app.getSharedPreferences("it", 0)
        val expected = mapOf(
            PromptEntry.BILL to "识别 <通知> & 图片\n只返回 JSON",
            PromptEntry.ASSET to "",
            PromptEntry.CATEGORY to "先看相似订单",
            PromptEntry.SUMMARY to "",
            PromptEntry.AGENT to "  先给结论\n\n    用表格比较 <本期> & <上期>  \n",
        )
        assertEquals(PromptEntry.entries.toSet(), expected.keys)
        assertFalse(Setting.AI_AGENT_EXTRA_PROMPT in Setting.credentialKeys)
        expected.forEach { (entry, text) -> store.setStr(entry.key, text) }
        // 模拟升级后立即备份，打包本身也要规范化旧值。
        prefs.edit().putString(PromptEntry.ASSET.type.key, "   ")
            .putString(PromptEntry.SUMMARY.type.key, PromptEntry.SUMMARY.type.defaultText).apply()
        val archive = File(app.cacheDir, "prompts.pk")
        drive { BackupFileManager(app).packData(archive.path) }
        expected.keys.forEach { store.setStr(it.key, "恢复前的值") }
        drive { BackupFileManager(app).unpackData(archive) }
        val restored = reloadPreferences()
        expected.forEach { (entry, text) ->
            assertEquals(text, restored.getString(entry.type.key, null))
            assertEquals(text, store.str(entry.key))
            assertNull(setting(entry.type.key))
            assertEquals(text, drive { SettingUtils.getRawOrNull(entry.type.key) })
        }
        assertEquals(expected.getValue(PromptEntry.AGENT), drive { SettingUtils.aiAgentExtraPrompt() })
    }

    @Test fun legacyV203RestoresPromptsAndNormalizesOnlyDefaultsOnStartup() {
        val custom = "  分类说明\n\n    保留 <原文> & 缩进  \n"
        // 固定旧键名，直接生成旧版 XML，绕过新版 packData 的提示词规范化。
        val legacy = mapOf(
            "ai_bill_recognition_prompt" to "",
            "ai_asset_mapping_prompt" to " \t\n　",
            "ai_category_recognition_prompt" to custom,
            "ai_summary_prompt" to DefaultData.AI_SUMMARY_PROMPT,
        )
        val source = app.cacheDir.resolve("v127-prompts").apply { mkdirs() }
        source.resolve("auto.index").writeText(
            """{"version":203,"versionName":"1.2.7","packageName":"com.ackerly.billbeacon"}"""
        )
        PreferencesSnapshot.backup(app.dataDir, source, legacy)
        drive {
            val snapshot = source.resolve("auto.db")
            DatabaseAPI.exportSnapshot(snapshot)
            // 旧库中残留的设置与 XML 冲突，必须以用户实际备份的偏好为准。
            android.database.sqlite.SQLiteDatabase.openDatabase(
                snapshot.path, null, android.database.sqlite.SQLiteDatabase.OPEN_READWRITE
            ).use { copy ->
                copy.execSQL("INSERT INTO SettingModel (`key`, value) VALUES (?, ?)",
                    arrayOf("ai_summary_prompt", "旧库中过期的副本"))
            }
        }
        val archive = app.cacheDir.resolve("v127-prompts.pk")
        ZipUtils.zipAll(source, archive.path, excludeRootDir = true)
        PrefManager.aiAgentExtraPrompt = "恢复前的附加指令"
        drive { BackupFileManager(app).unpackData(archive) }
        val restored = reloadPreferences()
        assertEquals(legacy.keys, PromptEntry.entries.filterNot { it.type.appendOnly }.map { it.type.key }.toSet())
        assertFalse(restored.contains(Setting.AI_AGENT_EXTRA_PROMPT))
        assertEquals("", PrefManager.aiAgentExtraPrompt)
        assertNull(setting("ai_summary_prompt"))

        val store = AiAssistantPrefs.store()
        for (entry in PromptEntry.entries) {
            val expected = if (entry == PromptEntry.CATEGORY) custom else ""
            if (entry == PromptEntry.AGENT) assertFalse(restored.contains(entry.type.key))
            else assertEquals(expected, restored.getString(entry.type.key, null))
            assertEquals(expected, store.str(entry.key))
            assertNull(setting(entry.type.key))
            assertEquals(expected, drive { SettingUtils.getRawOrNull(entry.type.key) }.orEmpty())
        }
        drive {
            assertEquals(DefaultData.AI_BILL_RECOGNITION_PROMPT, SettingUtils.aiBillRecognitionPrompt())
            assertEquals(DefaultData.AI_ASSET_MAPPING_PROMPT, SettingUtils.aiAssetMappingPrompt())
            assertEquals(custom, SettingUtils.aiCategoryRecognitionPrompt())
            assertEquals(DefaultData.AI_SUMMARY_PROMPT, SettingUtils.aiSummaryPrompt())
            assertEquals("", SettingUtils.aiAgentExtraPrompt())
        }
    }

    @Test fun billResultDestinationRoundTripsAsAnOrdinarySettingWithoutRoom() {
        val key = Setting.BILL_RESULT_CLICK_ACTION
        val manager = BackupFileManager(app)
        val archive = app.cacheDir.resolve("notification.pk")
        PrefManager.billResultClickAction = BillResultClickAction.BUFFER
        assertNull(setting(key))
        drive { manager.packData(archive.path) }
        PrefManager.billResultClickAction = BillResultClickAction.BILLS
        drive { manager.unpackData(archive) }
        val restored = reloadPreferences()
        assertEquals("buffer", restored.getString(key, null))
        assertEquals(BillResultClickAction.BUFFER, PrefManager.billResultClickAction)
        assertNull(setting(key))
    }

    @Test fun v129BackupRestoresNotificationsWithoutInheritingANewerTapDestination() {
        val source = app.cacheDir.resolve("v129-notifications").apply { mkdirs() }
        source.resolve("auto.index").writeText(
            """{"version":203,"versionName":"1.2.9","packageName":"com.ackerly.billbeacon"}"""
        )
        PreferencesSnapshot.backup(app.dataDir, source, mapOf(
            "setting_bill_result_notification" to false,
            "bill_live_update" to true,
        ))
        drive { DatabaseAPI.exportSnapshot(source.resolve("auto.db")) }
        val archive = app.cacheDir.resolve("v129-notifications.pk")
        ZipUtils.zipAll(source, archive.path, excludeRootDir = true)

        PrefManager.billResultClickAction = BillResultClickAction.BILLS
        drive { BackupFileManager(app).unpackData(archive) }
        assertFalse(reloadPreferences().contains(Setting.BILL_RESULT_CLICK_ACTION))
        assertEquals("book_app", PrefManager.billResultClickAction)
        assertFalse(PrefManager.billResultNotification)
        assertTrue(PrefManager.billLiveUpdate)
    }

    @Test fun liveUpdatePreferenceRoundTripsWithoutMirroringIntoRoom() {
        PrefManager.billLiveUpdate = true
        assertNull(setting(Setting.BILL_LIVE_UPDATE))
        val archive = File(app.cacheDir, "live.pk")
        drive { BackupFileManager(app).packData(archive.path) }
        PrefManager.billLiveUpdate = false
        drive { BackupFileManager(app).unpackData(archive) }
        reloadPreferences()
        assertTrue(PrefManager.billLiveUpdate)
        assertNull(setting(Setting.BILL_LIVE_UPDATE))
    }

    @Test fun recognitionRetentionParticipatesInSettingsBackup() = runBlocking<Unit> {
        PrefManager.localBillCacheDays = 7
        check(app.getSharedPreferences("it", 0).edit().commit())
        val out = File(app.cacheDir, "retention.pk")
        drive { BackupFileManager(app).packData(out.absolutePath) }
        val extracted = app.cacheDir.resolve("retention-check")
        ZipUtils.unzip(out.path, extracted.path)
        val stored = extracted.resolve(PreferencesSnapshot.SNAPSHOT_PREFS_PATH).resolve("settings.xml")
        assertTrue(stored.readText().contains(Setting.LOCAL_BILL_CACHE_DAYS))
        PrefManager.localBillCacheDays = 30
        drive { BackupFileManager(app).unpackData(out) }
        reloadPreferences()
        assertNull(setting(Setting.LOCAL_BILL_CACHE_DAYS))
        assertEquals(7, PrefManager.localBillCacheDays)
    }

    @Test fun packThenRestoreBringsDatabaseBack() = runBlocking {
        db.settingDao().set(Setting.HASH_BILL, "before-backup")
        val out = File(app.cacheDir, "b.pk").apply { delete() }
        drive { BackupFileManager(app).packData(out.absolutePath) }

        val unz = File(app.cacheDir, "chk").apply { deleteRecursively() }
        ZipUtils.unzip(out.absolutePath, unz.absolutePath)
        val index = unz.resolve("auto.index").readText()
        assertTrue(index, index.contains("\"version\":${BackupFileManager.SUPPORT_VERSION}"))
        val manifest = JsonParser.parseString(index).asJsonObject
        assertEquals("com.ackerly.billbeacon", manifest["packageName"].asString)
        assertEquals(BuildConfig.VERSION_NAME, manifest["versionName"].asString)
        assertTrue(unz.resolve("auto.db").length() > 0)

        db.settingDao().set(Setting.HASH_BILL, "after-backup")
        drive { BackupFileManager(app).unpackData(out) }
        assertEquals("before-backup", setting(Setting.HASH_BILL))
        assertTrue("source archive consumed", !out.exists())
    }

    @Test fun oldPackagePlainV203RestoresLocalLedger() = restoreOldPackage("net.ankio.auto", false)

    @Test fun oldPackageEncryptedV203RestoresLocalLedger() = restoreOldPackage("net.ankio.auto", true)

    @Test fun oldPackageV203PreservesExternalLedger() = restoreOldPackage("com.wangc.bill", true)

    private fun restoreOldPackage(selected: String, encrypted: Boolean) {
        val manager = BackupFileManager(app)
        val archive = app.cacheDir.resolve("old-package.pk")
        val source = app.cacheDir.resolve("old-unpacked")
        val id = drive {
            val id = BillAPI.put(BillInfoModel(money = 12.5))
            manager.packData(archive.path)
            BillAPI.remove(id)
            id
        }
        ZipUtils.unzip(archive.path, source.path)
        val index = source.resolve("auto.index")
        val manifest = JsonParser.parseString(index.readText()).asJsonObject
        assertEquals(203, manifest["version"].asInt)
        manifest.addProperty("packageName", "net.ankio.auto")
        manifest.addProperty("versionName", "4.0.2-custom.10")
        index.writeText(manifest.toString())
        val settings = source.resolve(PreferencesSnapshot.SNAPSHOT_PREFS_PATH).apply { mkdirs() }
        settings.resolve("settings.xml").writeText(
            """<map><string name="${Setting.BOOK_APP_ID}">$selected</string>
                <boolean name="${Setting.AUTO_GROUP}" value="false"/>
                <int name="${Setting.AUTO_GROUP_TIME_THRESHOLD}" value="123"/>
                <long name="${Setting.LAST_BACKUP_TIME}" value="4294967297"/>
            </map>"""
        )
        val recovery = if (encrypted) "x".repeat(32) else null
        ZipUtils.zipAll(source, archive.path, recovery, excludeRootDir = true,
            comment = recovery?.let { BackupKey.ARCHIVE_TAG })
        net.lingala.zip4j.ZipFile(archive).use { assertEquals(encrypted, it.isEncrypted) }
        assertNull(drive { BillAPI.get(id) })
        PrefManager.billResultClickAction = BillResultClickAction.BILLS
        app.getSharedPreferences("settings", 0).edit()
            .putString(Setting.BILL_RESULT_CLICK_ACTION, BillResultClickAction.BILLS).commit()
        drive { manager.unpackData(archive, recovery) }
        assertEquals(12.5, drive { BillAPI.get(id) }!!.money, 0.0)
        val restored = reloadPreferences()
        assertEquals(selected, restored.getString(Setting.BOOK_APP_ID, null))
        assertFalse(PrefManager.autoGroup)
        assertFalse(drive { SettingUtils.autoGroup() })
        assertEquals(123, drive { SettingUtils.autoGroupTimeThreshold() })
        assertEquals(4294967297L, PrefManager.lastBackupTime)
        assertNull(setting(Setting.AUTO_GROUP))
        assertNull(setting(Setting.AUTO_GROUP_TIME_THRESHOLD))
        assertFalse(restored.contains(Setting.BILL_RESULT_CLICK_ACTION))
        assertEquals("book_app", PrefManager.billResultClickAction)
        val expected = if (selected == "net.ankio.auto") BuildConfig.APPLICATION_ID else selected
        assertEquals(expected, PrefManager.bookApp)
        assertEquals(expected, AppAdapterManager.adapter().pkg)
        assertFalse(PrefManager.enableUpstreamRuleReport)
    }

    @Test fun restoresV203WithRealV21SchemaAndOriginalBill() = restoreLegacy(21)
    @Test fun restoresV203WithRealV22SchemaAndOriginalBill() = restoreLegacy(22)
    @Test fun restoresV203WithRealV23SchemaAndOriginalBill() = restoreLegacy(23)
    @Test fun restoresV203WithRealV24SchemaAndExternalBill() = restoreLegacy(24)
    @Test fun restoresV203WithRealV25SchemaAndExternalBill() = restoreLegacy(25)

    @Test fun ruleAuditBufferAndExternalFieldsSurviveV25Backup() = runBlocking<Unit> {
        val audit = org.ezbook.server.db.model.RuleChangeAuditModel(
            summary = "test", operationsJson = "[]", beforeJson = "{}", afterJson = "{}"
        )
        val id = db.ruleChangeAuditDao().insert(audit)
        val source = db.dataDao().insert(AppDataModel().apply { data = "Synthetic source" })
        val bill = BillInfoModel(money = 32.1, appDataId = source, syncError = "Offline",
            categoryTrace = """{"method":"rule","result":"餐饮"}""")
        val billId = BillAPI.put(bill)
        val mirror = ExternalBillModel(source = "yimu_mcp", remoteId = "77", type = "expense",
            money = 32.1, isNotBudget = true, location = "示例地点", currency = "USD")
        val remoteId = db.externalBillDao().insert(mirror)
        val out = File(app.cacheDir, "audit.pk")
        drive { BackupFileManager(app).packData(out.absolutePath) }
        db.ruleChangeAuditDao().markUndone(id)
        db.externalBillDao().delete(mirror.source, mirror.remoteId)
        BillAPI.remove(billId)
        db.dataDao().delete(source)
        drive { BackupFileManager(app).unpackData(out) }
        assertEquals(audit.copy(id = id), Db.get().ruleChangeAuditDao().get(id))
        assertEquals(source, BillAPI.get(billId)!!.appDataId)
        assertEquals("Synthetic source", Db.get().dataDao().byId(source)?.data)
        assertEquals("Offline", BillAPI.get(billId)!!.syncError)
        assertEquals(bill.categoryTrace, BillAPI.get(billId)!!.categoryTrace)
        assertEquals(mirror.copy(id = remoteId), Db.get().externalBillDao().find(mirror.source, mirror.remoteId))
    }

    private fun restoreLegacy(version: Int) = runBlocking<Unit> {
        val manager = BackupFileManager(app)
        val id = BillAPI.put(BillInfoModel(money = 108.75, remark = "旧版账单"))
        val oldMirror = ExternalBillModel(source = "yimu_mcp", remoteId = "501", type = "expense",
            money = 11.5, bookName = "日常账本", category = "食品餐饮", subCategory = "午餐", isExcluded = true,
            isNotBudget = version == 25, currency = if (version == 25) "CAD" else "")
        val mirrorId = if (version >= 24) db.externalBillDao().insert(oldMirror) else null
        val out = File(app.cacheDir, "export.pk")
        drive { manager.packData(out.absolutePath) }
        val temp = File(app.cacheDir, "legacy").apply { mkdirs() }
        ZipUtils.unzip(out.absolutePath, temp.absolutePath)
        val index = temp.resolve("auto.index")
        val manifest = JsonParser.parseString(index.readText()).asJsonObject
        assertEquals(203, manifest["version"].asInt)
        manifest.addProperty("packageName", "net.ankio.auto")
        index.writeText(manifest.toString())
        val schema = com.google.gson.JsonParser.parseString(
            File("../core/schemas/org.ezbook.server.db.AppDatabase/$version.json").readText()
        ).asJsonObject.getAsJsonObject("database")
        SQLiteDatabase.openDatabase(temp.resolve("auto.db").path, null, SQLiteDatabase.OPEN_READWRITE).use { file ->
            file.execSQL("ALTER TABLE BillInfoModel DROP COLUMN categoryTrace")
            if (version < 24) {
                file.execSQL("ALTER TABLE BillInfoModel DROP COLUMN appDataId")
                file.execSQL("ALTER TABLE BillInfoModel DROP COLUMN syncError")
            }
            if (version in 22..24) {
                file.execSQL("ALTER TABLE external_bill DROP COLUMN isNotBudget")
                file.execSQL("ALTER TABLE external_bill DROP COLUMN location")
                file.execSQL("ALTER TABLE external_bill DROP COLUMN currency")
            }
            if (version < 23) file.execSQL("DROP TABLE rule_change_audit")
            if (version == 21) listOf("external_bill", "refund_match", "mcp_write_audit", "ledger_sync_state").forEach {
                file.execSQL("DROP TABLE $it")
            }
            schema.getAsJsonArray("setupQueries").forEach { file.execSQL(it.asString) }
            file.version = version
        }
        val old = File(app.cacheDir, "old-v203.pk")
        ZipUtils.zipAll(temp, old.absolutePath, excludeRootDir = true)
        db.settingDao().set(Setting.HASH_BILL, "live")
        db.externalBillDao().delete(oldMirror.source, oldMirror.remoteId)
        drive { manager.unpackData(old) }
        assertEquals(null, setting(Setting.HASH_BILL))
        assertEquals(108.75, BillAPI.get(id)!!.money, 0.0)
        assertEquals("旧版账单", BillAPI.get(id)!!.remark)
        assertEquals(0L, BillAPI.get(id)!!.appDataId)
        assertEquals("", BillAPI.get(id)!!.syncError)
        assertEquals("", BillAPI.get(id)!!.categoryTrace)
        assertEquals(26, Db.get().openHelper.readableDatabase.version)
        assertEquals(listOfNotNull(mirrorId?.let { oldMirror.copy(id = it) }), Db.get().externalBillDao().list())
    }

    @Test fun v203WithMissingBillTableCannotReplaceLiveLedger() = runBlocking<Unit> {
        val manager = BackupFileManager(app)
        db.settingDao().set(Setting.HASH_BILL, "archive")
        val out = File(app.cacheDir, "archive.pk")
        drive { manager.packData(out.absolutePath) }
        val temp = File(app.cacheDir, "broken").apply { mkdirs() }
        ZipUtils.unzip(out.absolutePath, temp.absolutePath)
        SQLiteDatabase.openDatabase(temp.resolve("auto.db").path, null, SQLiteDatabase.OPEN_READWRITE).use {
            it.execSQL("DROP TABLE BillInfoModel")
        }
        val damaged = File(app.cacheDir, "damaged.pk")
        ZipUtils.zipAll(temp, damaged.absolutePath, excludeRootDir = true)
        db.settingDao().set(Setting.HASH_BILL, "live")
        val id = BillAPI.put(BillInfoModel(money = 88.0))
        val error = runCatching { drive { manager.unpackData(damaged) } }.exceptionOrNull()
        assertTrue(error.toString(), error is RestoreBackupException)
        assertTrue(damaged.isFile)
        assertEquals("live", setting(Setting.HASH_BILL))
        assertEquals(88.0, BillAPI.get(id)!!.money, 0.0)
    }

    @Test fun rejectsTooOldBackup() = runBlocking {
        val dir = File(app.cacheDir, "old").apply { deleteRecursively(); mkdirs() }
        dir.resolve("auto.index").writeText("""{"version":100,"versionName":"1.0"}""")
        val zip = File(app.cacheDir, "old.pk").apply { delete() }
        ZipUtils.zipAll(dir, zip.absolutePath, excludeRootDir = true)
        try {
            drive { BackupFileManager(app).unpackData(zip) }; fail("expected rejection")
        } catch (e: RestoreBackupException) {
            assertTrue(e.message!!, e.message!!.contains("1.0"))
        }
    }

    @Test fun webdavBackupUploadsAndMapsAuthErrors() = runBlocking {
        val puts = mutableListOf<String>()
        var auth = true
        license.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (!auth) return MockResponse().setResponseCode(401)
                if (request.method == "PUT") puts += request.path!!
                return MockResponse().setResponseCode(if (request.method == "PROPFIND") 207 else 201)
                    .setBody("<d:multistatus xmlns:d=\"DAV:\"></d:multistatus>")
            }
        }
        PrefManager.lastBackupTime = 0L
        PrefManager.webdavUrl = license.url("/dav").toString()
        PrefManager.webdavUser = "u"; PrefManager.webdavPassword = "p"
        val ok = drive { BackupManager(app).createWebDAVBackup() }
        assertTrue(ok.toString(), ok is BackupResult.Success)
        assertTrue("manual webdav backup should update lastBackupTime", PrefManager.lastBackupTime > 0L)
        assertTrue(puts.toString(), puts.any { it.endsWith(".pk") })

        auth = false
        val bad = drive { BackupManager(app).createWebDAVBackup() }
        assertTrue(bad.toString(), bad is BackupResult.Failure && bad.message.contains("401"))
    }

    @Test fun localBackupWithoutPermissionFailsFast() = runBlocking {
        PrefManager.localBackupPath = "content://x/tree/none"
        val r = drive { BackupManager(app).createLocalBackup() }
        assertTrue(r is BackupResult.Failure)
    }

    // 还原历史版本已经写入磁盘的凭据。现版 DAO 必须在写入前拒绝它们。
    private fun insertLegacyCredential(key: String, value: String) {
        db.openHelper.writableDatabase.execSQL(
            "INSERT INTO SettingModel (`key`, value) VALUES (?, ?)", arrayOf(key, value)
        )
    }

    @Test fun deviceMigrationScrubsPreferencesRoomAndExportWithoutBreakingTheLiveProfile() {
        val prefs = app.getSharedPreferences("it", 0)
        prefs.edit().putString(Setting.BILL_EXPORT_TOKEN, "private-old-export").commit()
        drive { insertLegacyCredential(Setting.BILL_EXPORT_TOKEN, "private-old-export") }
        assertEquals("private-old-export", PrefManager.billExportToken)
        assertTrue(!prefs.contains(Setting.BILL_EXPORT_TOKEN))
        PrefManager.billExportToken = "private-new-export"
        PrefManager.yimuMcpToken = "private-mcp"
        PrefManager.token = "private-license"
        PrefManager.webdavPassword = "private-dav"
        PrefManager.apiKey = "private-api"
        PrefManager.agentApiKey = "private-agent"
        val out = File(app.cacheDir, "secure.pk")
        drive { BackupFileManager(app).packData(out.absolutePath) }
        assertNull(setting(Setting.API_KEY))
        assertEquals("private-api", PrefManager.apiKey)
        for (key in listOf(Setting.TOKEN, Setting.WEBDAV_PASSWORD, Setting.BILL_EXPORT_TOKEN,
            Setting.YIMU_MCP_TOKEN, Setting.AGENT_API_KEY)) assertEquals(null, setting(key))
        val target = app.cacheDir.resolve("opened")
        ZipUtils.unzip(out.path, target.path)
        for (file in target.walk().filter { it.isFile }) {
            assertTrue(file.name, !file.readBytes().toString(Charsets.ISO_8859_1).contains("private-"))
        }
        assertEquals("private-new-export", PrefManager.billExportToken)
    }

    @Test fun backupNeedsTheSeparateRecoveryCodeAndFailurePreservesLiveData() {
        val out = File(app.cacheDir, "portable.pk")
        val manager = BackupFileManager(app)
        PrefManager.backupEncrypt = true
        val key = BackupKey.current()
        drive {
            db.settingDao().set(Setting.HASH_BILL, "old")
            manager.packData(out.path)
            db.settingDao().set(Setting.HASH_BILL, "live")
        }
        net.lingala.zip4j.ZipFile(out).use { zip ->
            assertTrue(zip.fileHeaders.filterNot { it.isDirectory }.all { it.isEncrypted })
        }
        val failure = runCatching { drive { manager.unpackData(out, "a".repeat(32)) } }.exceptionOrNull()
        assertEquals(app.getString(net.ankio.auto.R.string.restore_password_error), failure?.message)
        assertEquals("live", setting(Setting.HASH_BILL))
        assertEquals(key, BackupKey.current())
        drive { manager.unpackData(out, key) }
        assertEquals("old", setting(Setting.HASH_BILL))
    }

    @Test fun backupGateSerializesOwnersAndRemovesEveryPrivateWorkspace() {
        var concurrent = 0
        val directories = mutableSetOf<File>()
        drive {
            kotlinx.coroutines.coroutineScope { (1..5).map {
                async(kotlinx.coroutines.Dispatchers.IO) {
                    BackupGate.run(app) { dir ->
                        assertEquals(1, ++concurrent)
                        assertTrue(directories.add(dir))
                        dir.resolve("copy.pk").writeText("copy")
                        delay(15)
                        concurrent--
                    }
                }
            }.awaitAll() }
        }
        assertEquals(5, directories.size)
        assertTrue(directories.none(File::exists))
    }

    @Test fun localRestoreFailureAndBadArchivesLeaveNoTemporaryFiles() {
        val bad = File(app.cacheDir, "damaged.pk").apply { writeText("broken") }
        val target = File(app.cacheDir, "extract")
        assertTrue(runCatching { ZipUtils.unzip(bad.path, target.path) }.isFailure)
        assertTrue(runCatching { ZipUtils.zipAll(target.resolve("absent"), bad.path) }.isFailure)
        val failure = drive { RestoreManager(app).restoreFromLocal(android.net.Uri.fromFile(bad)) }
        assertTrue(failure.isFailure)
        assertEquals("broken", bad.readText())
        assertTrue(app.cacheDir.listFiles().orEmpty().none { it.name.startsWith("backup-") })
    }

    @Test fun legacyMcpAliasNeverTravelsInXmlOrRoomSnapshot() {
        val key = "yimu_mcp_token"
        val value = "old-device-credential"
        val settings = app.getSharedPreferences("settings", 0)
        settings.edit().putString(key, value).putString("keep", "yes").commit()
        val prefs = app.getSharedPreferences("it", 0)
        prefs.edit().putString(key, value).commit()
        val archive = app.cacheDir.resolve("legacy-token.pk")
        drive {
            insertLegacyCredential(key, value)
            BackupFileManager(app).packData(archive.path)
            assertNull(db.settingDao().query(key))
        }
        assertFalse(settings.contains(key) || prefs.contains(key))
        assertEquals("yes", settings.getString("keep", ""))
        val output = app.cacheDir.resolve("legacy-open")
        ZipUtils.unzip(archive.path, output.path)
        output.walk().filter { it.isFile }.forEach {
            assertFalse(it.readBytes().toString(Charsets.ISO_8859_1).contains(value))
        }
    }

    @Test fun defaultArchiveIsPortableAndRestorePreservesExistingDeviceCredentials() {
        val manager = BackupFileManager(app)
        val archive = app.cacheDir.resolve("portable-default.pk")
        assertFalse(PrefManager.backupEncrypt)
        PrefManager.apiUri = "https://a.invalid"
        PrefManager.apiKey = "private-model-key"
        drive { manager.packData(archive.path) }
        net.lingala.zip4j.ZipFile(archive).use { assertFalse(it.isEncrypted) }
        PrefManager.agentApiKey = "private-assistant-key"
        PrefManager.billExportToken = "private-export"
        PrefManager.webdavPassword = "private-dav"
        PrefManager.yimuMcpToken = "private-yimu"
        drive { manager.unpackData(archive) }
        assertEquals(listOf("private-model-key", "private-assistant-key", "private-export", "private-dav", "private-yimu"),
            listOf(PrefManager.apiKey, PrefManager.agentApiKey, PrefManager.billExportToken,
                PrefManager.webdavPassword, PrefManager.yimuMcpToken))
    }

    @Test fun normalAndEncryptedPackagesKeepAllProfileMetadataButOnlyOptInTransfersKeys() {
        val manager = BackupFileManager(app)
        val budget = AiBudgetConfig(1.5, 4.0, 0.0, "USD", AiBudgetPeriod.QUARTERLY, 120.0, 70, true)
        val chat = AiModelProfile("a", "First", AiProtocol.OPENAI_RESPONSES, license.url("/a/v1").toString(), "m1", budget)
        val other = AiModelProfile("b", "Second", AiProtocol.ANTHROPIC, license.url("/b").toString(), "m2")
        val keys = listOf("primary-fixture", "secondary-fixture")
        PrefManager.saveAiProfile(chat, keys[0])
        PrefManager.saveAiProfile(other, keys[1])
        PrefManager.activateAiProfile("b")
        PrefManager.selectAgentAiProfile("a")
        val localTokens = 917_346_521L
        AiUsageLedger.record(chat, TokenUsage(cachedInput = localTokens))
        assertEquals(localTokens, AiUsageLedger.snapshot(chat).tokens.cachedInput)
        assertTrue(app.noBackupFilesDir.resolve("ai-usage.json").isFile)
        val copies = (0..2).map { index ->
            PrefManager.backupEncrypt = index > 0
            PrefManager.backupIncludeCredentials = index != 1
            val file = app.cacheDir.resolve("models-$index.pk")
            drive { manager.packData(file.path) }
            val opened = app.cacheDir.resolve("models-$index")
            val code = if (index == 0) null else BackupKey.current()
            val encrypted = ZipUtils.unzip(file.path, opened.path, code)
            val settings = opened.resolve(PreferencesSnapshot.SNAPSHOT_PREFS_PATH).resolve("settings.xml")
            assertTrue(Setting.AI_PROFILES in settings.readText())
            assertTrue(Setting.AI_AGENT_PROFILE_ID in settings.readText())
            assertFalse(Setting.AI_PROFILE_KEYS in settings.readText())
            assertTrue("quarterly" in settings.readText())
            val payload = opened.resolve(RestoreHandoff.CREDENTIALS)
            assertEquals(index == 2, payload.exists())
            assertEquals(index == 2, RestoreHandoff.CREDENTIALS in encrypted)
            for (part in opened.walk().filter { it.isFile }) {
                val text = part.readBytes().toString(Charsets.ISO_8859_1)
                assertFalse(part.name, part.name == "ai-usage.json" || localTokens.toString() in text)
                if (part != payload) assertTrue(part.name, keys.none { it in text })
            }
            if (index == 2) {
                val values = JsonParser.parseString(payload.readText()).asJsonObject
                val map = JsonParser.parseString(values[Setting.AI_PROFILE_KEYS].asString).asJsonObject
                assertEquals(keys, listOf(map["a"].asString, map["b"].asString))
            }
            Triple(file, settings, code)
        }
        AiUsageLedger.reset(chat)
        for ((index, copy) in copies.withIndex()) {
            val (file, settings, code) = copy
            // The test process has a JVM preference store in place of native MMKV. Open the
            // actual settings.xml as the destination store before consuming the .pk handoff.
            val destination = "restored-models-$index"
            settings.copyTo(app.dataDir.resolve("shared_prefs/$destination.xml"))
            val restored = app.getSharedPreferences(destination, 0)
            PrefManager.useForTest(restored)
            assertEquals("", PrefManager.apiKey)
            drive { manager.unpackData(file, code) }
            PrefManager.useForTest(restored)
            assertEquals(listOf(chat, other), PrefManager.aiProfiles)
            assertEquals(0L, AiUsageLedger.snapshot(chat).requests)
            assertEquals("b", PrefManager.activeAiProfileId)
            assertEquals("a", PrefManager.agentAiProfileId)
            assertEquals(chat, PrefManager.effectiveAgentAiProfile()?.first)
            assertEquals(if (index == 2) keys[0] else "", PrefManager.effectiveAgentAiProfile()?.second)
            assertEquals("m2", PrefManager.apiModel)
            assertEquals(if (index == 2) keys[1] else "", PrefManager.apiKey)
            assertEquals(if (index == 2) keys[0] else "", PrefManager.aiProfileKey("a"))
            assertNull(setting(Setting.AI_PROFILE_KEYS))
            assertNull(setting(Setting.API_KEY))
        }
    }

    @Test fun restoredProfileLibraryDropsAnOrphanedAssistantId() {
        val profile = AiModelProfile("retained", "Example", AiProtocol.OPENAI_CHAT, license.url("/v1").toString(), "m")
        PrefManager.saveAiProfile(profile, "fixture-retained")
        val prefs = app.getSharedPreferences("it", 0)
        prefs.edit().putString(Setting.AI_AGENT_PROFILE_ID, "missing").commit()
        PrefManager.migrateAiProfiles(emptyMap(), listOf(profile))
        assertEquals("", prefs.getString(Setting.AI_AGENT_PROFILE_ID, null))
        assertEquals(profile, PrefManager.effectiveAgentAiProfile()?.first)
        assertEquals("", drive { SettingUtils.getRawOrNull(Setting.AI_AGENT_PROFILE_ID) })
        assertNull(setting(Setting.AI_AGENT_PROFILE_ID))
    }

    @Test fun encryptedLegacyArchiveImportsSharedAndFormerAssistantExactlyOnce() {
        val manager = BackupFileManager(app)
        val file = app.cacheDir.resolve("legacy-models.pk")
        with(PrefManager) {
            apiProvider = "DeepSeek"
            apiModel = "old-billing"
            apiKey = "billing-credential"
            agentUseCustomModel = true
            agentApiProvider = "Gemini"
            agentApiUri = license.url("/g/v1beta").toString()
            agentApiModel = "old-assistant"
            agentApiKey = "former-credential"
            backupEncrypt = true
            backupIncludeCredentials = true
        }
        drive { manager.packData(file.path) }
        val recovery = BackupKey.current()
        val out = app.cacheDir.resolve("legacy-models")
        ZipUtils.unzip(file.path, out.path, recovery)
        val xml = out.resolve(PreferencesSnapshot.SNAPSHOT_PREFS_PATH).resolve("settings.xml").readText()
        assertFalse(Setting.AI_PROFILES in xml)
        assertTrue(Setting.AGENT_API_MODEL in xml)
        assertFalse("-credential" in xml)
        val keys = JsonParser.parseString(out.resolve(RestoreHandoff.CREDENTIALS).readText()).asJsonObject
        assertEquals(setOf(Setting.API_KEY, Setting.AGENT_API_KEY), keys.keySet())
        PrefManager.agentApiKey = ""
        PrefManager.apiKey = ""
        drive { manager.unpackData(file, recovery) }
        val original = PrefManager.aiProfiles
        assertEquals(listOf("old-billing", "old-assistant"), original.map { it.model })
        assertEquals(AiProtocol.GEMINI, original.last().protocol)
        assertEquals("billing-credential", PrefManager.apiKey)
        assertEquals("former-credential", PrefManager.aiProfileKey(original.last().id))
        assertFalse(PrefManager.agentUseCustomModel)
        assertNull(RestoreHandoff(app).onStartup())
        assertEquals(original, PrefManager.aiProfiles)
        assertEquals(original.last().id, PrefManager.agentAiProfileId)
        assertEquals("old-assistant", PrefManager.effectiveAgentAiProfile()?.first?.model)
        assertEquals("old-billing", PrefManager.apiModel)
    }

    @Test fun plainRestoreKeepsOnlyKeysBelongingToTheSameProfileAndServer() {
        val row = AiModelProfile("known", "Example", AiProtocol.OPENAI_CHAT, license.url("/a").toString(), "m")
        PrefManager.saveAiProfile(row, "device-ai-credential")
        val handoff = RestoreHandoff(app)
        handoff.install(handoff.prepare(app.cacheDir, null))
        assertNull(handoff.onStartup())
        assertEquals("device-ai-credential", PrefManager.apiKey)
        val prepared = handoff.prepare(app.cacheDir, null)
        val incoming = row.copy(baseUrl = license.url("/different").toString())
        app.getSharedPreferences("it", 0).edit().putString(Setting.AI_PROFILES,
            net.ankio.auto.utils.AiProfiles.encode(listOf(incoming))).commit()
        handoff.install(prepared)
        assertNull(handoff.onStartup())
        assertEquals(incoming, PrefManager.aiProfiles.single())
        assertEquals("", PrefManager.apiKey)
        assertEquals("", PrefManager.aiProfileKey(row.id))
    }

    @Test fun restoringBlankSettingsCannotTurnThePreviousKeyIntoALegacyAccount() {
        val row = AiModelProfile("old", "Example", AiProtocol.ANTHROPIC, license.url("/old").toString(), "m")
        PrefManager.saveAiProfile(row, "old-model-credential")
        val handoff = RestoreHandoff(app)
        val prepared = handoff.prepare(app.cacheDir, null)
        app.getSharedPreferences("it", 0).edit().clear().commit()
        handoff.install(prepared)
        repeat(2) {
            assertNull(handoff.onStartup())
            assertTrue(PrefManager.aiProfiles.isEmpty())
            assertTrue(PrefManager.apiKey.isEmpty())
            assertTrue(PrefManager.aiProfileKey(row.id).isEmpty())
        }
    }

    @Test fun typedXmlIgnoresDeadMmkvAndDoesNotScanBillsForPasswordSubstrings() {
        val manager = BackupFileManager(app)
        val file = app.cacheDir.resolve("active.pk")
        val password = "123456"
        PrefManager.webdavPassword = password
        PrefManager.backupIncludeCredentials = true // no effect without encryption
        PrefManager.localBillCacheDays = 7
        PrefManager.lastBackupTime = 4_000_000_000L
        PrefManager.autoBackup = true
        PrefManager.aiBillRecognitionPrompt = "A < B & C\n你好"
        app.getSharedPreferences("it", 0).edit().putBoolean("_mmkv_migrated_v1", true)
            .putString(Setting.BILL_RESULT_CLICK_ACTION, "unknown").commit()
        app.filesDir.resolve("mmkv").apply { mkdirs() }.resolve("settings").writeText("dead-$password")
        val id = drive {
            val id = BillAPI.put(BillInfoModel(money = 23.0, remark = "order-$password"))
            manager.packData(file.path)
            id
        }
        val out = app.cacheDir.resolve("active")
        ZipUtils.unzip(file.path, out.path)
        assertFalse(out.resolve(RestoreHandoff.CREDENTIALS).exists())
        assertFalse(out.resolve(PreferencesSnapshot.SNAPSHOT_MMKV_PATH).exists())
        val xml = out.resolve(PreferencesSnapshot.SNAPSHOT_PREFS_PATH).resolve("settings.xml")
        assertFalse(password in xml.readText())
        xml.copyTo(app.dataDir.resolve("shared_prefs/fresh.xml"))
        val prefs = app.getSharedPreferences("fresh", 0)
        assertEquals(7, prefs.getInt(Setting.LOCAL_BILL_CACHE_DAYS, 0))
        assertEquals(4_000_000_000L, prefs.getLong(Setting.LAST_BACKUP_TIME, 0L))
        assertTrue(prefs.getBoolean(Setting.AUTO_BACKUP, false))
        assertEquals(PrefManager.aiBillRecognitionPrompt, prefs.getString(Setting.AI_BILL_RECOGNITION_PROMPT, ""))
        assertEquals("book_app", prefs.getString(Setting.BILL_RESULT_CLICK_ACTION, null))
        assertFalse(prefs.contains("_mmkv_migrated_v1"))
        assertTrue(Setting.credentialKeys.none(prefs::contains))
        drive { manager.unpackData(file) }
        assertEquals("order-$password", drive { BillAPI.get(id) }!!.remark)
    }

    @Test fun encryptedCredentialsRequireOptInAndOnlyReplaceIncludedSlots() {
        val manager = BackupFileManager(app)
        val archive = app.cacheDir.resolve("portable-credentials.pk")
        PrefManager.backupEncrypt = true
        assertFalse(PrefManager.backupIncludeCredentials)
        PrefManager.apiKey = "source-api"
        PrefManager.webdavPassword = "pin"
        drive { manager.packData(archive.path) }
        net.lingala.zip4j.ZipFile(archive).use { assertNull(it.getFileHeader(RestoreHandoff.CREDENTIALS)) }
        PrefManager.backupIncludeCredentials = true
        drive { manager.packData(archive.path) }
        val code = BackupKey.current()
        val opened = app.cacheDir.resolve("portable-open")
        val encrypted = ZipUtils.unzip(archive.path, opened.path, code)
        assertTrue(RestoreHandoff.CREDENTIALS in encrypted)
        val values = JsonParser.parseString(opened.resolve(RestoreHandoff.CREDENTIALS).readText()).asJsonObject
        assertEquals(setOf(Setting.API_KEY, Setting.WEBDAV_PASSWORD), values.keySet())
        PrefManager.apiKey = "device-api"
        PrefManager.billExportToken = "device-export"
        PrefManager.webdavPassword = ""
        drive { manager.unpackData(archive, code) }
        assertEquals("source-api", PrefManager.apiKey)
        assertEquals("pin", PrefManager.webdavPassword)
        assertEquals("device-export", PrefManager.billExportToken)
        assertFalse(app.noBackupFilesDir.resolve("restore-pending.json").exists())

        // Even an index copied from an opted-in archive cannot authorize a plaintext credential file.
        PrefManager.apiKey = "keep-api"
        ZipUtils.zipAll(opened, archive.path, excludeRootDir = true)
        drive { manager.unpackData(archive) }
        assertEquals("keep-api", PrefManager.apiKey)
        val index = opened.resolve("auto.index")
        index.writeText(JsonParser.parseString(index.readText()).asJsonObject.apply {
            remove("includeCredentials")
        }.toString())
        ZipUtils.zipAll(opened, archive.path, code, excludeRootDir = true)
        drive { manager.unpackData(archive, code) }
        assertEquals("keep-api", PrefManager.apiKey)
    }

    @Test fun handoffIsPrivateConsumedOnceAndDoesNotAdoptLegacyMmkvCredentials() {
        val handoff = RestoreHandoff(app)
        val prefs = app.getSharedPreferences("it", 0)
        PrefManager.yimuMcpToken = "keep-local"
        prefs.edit().putString(Setting.API_KEY, "stale").putString(Setting.YIMU_MCP_TOKEN, "old").commit()
        val candidate = handoff.prepare(app.cacheDir, null)
        handoff.install(candidate)
        assertNull(handoff.onStartup())
        assertEquals("", PrefManager.apiKey)
        assertEquals("keep-local", PrefManager.yimuMcpToken)
        val credentials = app.cacheDir.resolve("values.json")
        credentials.writeText("""{"${Setting.API_KEY}":"explicit"}""")
        handoff.install(handoff.prepare(app.cacheDir, credentials))
        assertTrue(app.noBackupFilesDir.resolve("restore-pending.json").exists())
        try {
            BackupGate.closed = true
            handoff.rollback()
        } finally {
            BackupGate.closed = false
        }
        assertFalse(app.noBackupFilesDir.resolve("restore-pending.json").exists())
        assertEquals(net.ankio.auto.R.string.restore_rolled_back, handoff.onStartup())
        assertNull(handoff.onStartup())
        assertEquals("", PrefManager.apiKey)
    }

    @Test fun restoreConsumesRecoveryOnlyAfterLocalCopyOrDavDownload() {
        val manager = RestoreManager(app)
        var uses = 0
        val consume = { uses++; "a".repeat(32) }
        val missing = app.cacheDir.resolve("missing.pk")
        assertTrue(drive { manager.restoreFromLocal(android.net.Uri.fromFile(missing), consume) }.isFailure)
        PrefManager.webdavUrl = license.url("/dav").toString()
        license.enqueue(MockResponse().setResponseCode(404))
        assertTrue(drive { manager.restoreFromWebDAV("renamed.pk", consume) }.isFailure)
        assertEquals(0, uses)
        license.enqueue(MockResponse().setBody("broken archive"))
        val bad = drive { manager.restoreFromWebDAV("renamed.pk", consume) } as BackupResult.Failure
        assertEquals(app.getString(net.ankio.auto.R.string.restore_extract_failed), bad.message)
        assertEquals(1, uses)
    }

    @Test fun corruptRecoveryKeyDoesNotRegenerateOrOverwriteIt() {
        val key = app.noBackupFilesDir.resolve("backup-key").apply { writeText("damaged") }
        PrefManager.backupEncrypt = true
        assertTrue(runCatching { BackupKey.current() }.isFailure)
        val error = runCatching { drive { BackupFileManager(app).packData(app.cacheDir.resolve("bad.pk").path) } }.exceptionOrNull()
        assertEquals(app.getString(net.ankio.auto.R.string.backup_key_damaged), error?.message)
        assertEquals("damaged", key.readText())
    }

    @Test fun davAnonymousRestoresManualNamesAndDistinguishesCollectionFromUploadErrors() {
        PrefManager.webdavUrl = license.url("/dav/").toString()
        val dav = WebDAVManager()
        val old = "backup_4.0(203)_1700000000001.pk"
        val latest = "backup_1.0(203)_1800000000001.pk"
        val name = "手工 + 副本.pk"
        val xml = listOf("other.txt", "%E6%89%8B%E5%B7%A5%20+%20%E5%89%AF%E6%9C%AC.pk", latest, old).joinToString("") {
            "<response><href>/dav/AutoAccounting/$it</href></response>"
        }
        license.enqueue(MockResponse().setResponseCode(207).setBody("""<multistatus xmlns="DAV:">$xml</multistatus>"""))
        assertEquals(listOf(latest, old, name), drive { dav.listBackups().getOrThrow() })
        val list = license.takeRequest()
        assertNull(list.getHeader("Authorization"))
        assertEquals("/dav/AutoAccounting", list.path)
        license.enqueue(MockResponse().setBody("archive"))
        drive { dav.download(name, app.cacheDir.resolve("manual.pk")).getOrThrow() }
        val get = license.takeRequest()
        assertEquals(name, get.requestUrl!!.pathSegments.last())
        assertNull(get.getHeader("Authorization"))
        val file = app.cacheDir.resolve("save.pk").apply { writeText("unused") }
        license.enqueue(MockResponse().setResponseCode(403).setBody("private body"))
        val mk = drive { dav.upload(file, latest) }.exceptionOrNull()!!.message.orEmpty()
        assertTrue("MKCOL" in mk && "403" in mk && "private body" !in mk)
        assertEquals(3, license.requestCount)
        license.enqueue(MockResponse().setResponseCode(405))
        license.enqueue(MockResponse().setResponseCode(507))
        val put = drive { dav.upload(file, latest) }.exceptionOrNull()!!.message.orEmpty()
        assertTrue("PUT" in put && "507" in put)
    }

    @Test fun incompatibleManifestAndUnwritablePreferencesNeverReplaceTheLiveDatabase() {
        val manager = BackupFileManager(app)
        val archive = app.cacheDir.resolve("source.pk")
        val unpacked = app.cacheDir.resolve("unpacked")
        drive { manager.packData(archive.path) }
        ZipUtils.unzip(archive.path, unpacked.path)
        val index = unpacked.resolve("auto.index")
        val original = index.readText()
        val id = drive { BillAPI.put(BillInfoModel(money = 327.0)) }
        fun reject(manifest: String) {
            index.writeText(manifest)
            ZipUtils.zipAll(unpacked, archive.path, excludeRootDir = true)
            val error = runCatching { drive { manager.unpackData(archive) } }.exceptionOrNull()
            assertTrue(error is RestoreBackupException)
            assertEquals(327.0, drive { BillAPI.get(id) }!!.money, 0.0)
            assertTrue(archive.isFile)
        }
        reject("""{"version":999}""")
        reject("""{"version":203,"packageName":"other"}""")
        reject("""{"version":203,"packageName":"net.ankio.auto.other"}""")
        reject("""{"version":203,"packageName":null}""")
        reject("""{"version":203,"packageName":"net.ankio.auto","backupType":"bad"}""")
        reject("""{"version":203,"backupType":"bad"}""")
        reject("""{"version":203.5}""")
        val shared = File(app.applicationInfo.dataDir, "shared_prefs").apply { mkdirs() }
        unpacked.resolve(PreferencesSnapshot.SNAPSHOT_PREFS_PATH).mkdirs()
        check(shared.setWritable(false, false))
        try { reject(original) } finally { check(shared.setWritable(true, true)) }
    }

    @Test fun failedPreferenceInstallRollsBackBothDirectoriesAndDatabase() {
        val archive = app.cacheDir.resolve("snapshot.db")
        val local = app.cacheDir.resolve("local")
        val snapshot = app.cacheDir.resolve("candidate")
        val workspace = app.cacheDir.resolve("staging").apply { mkdirs() }
        fun File.write(path: String, value: String) = resolve(path).apply {
            parentFile!!.mkdirs()
            writeText(value)
        }
        val live = local.write("shared_prefs/settings.xml", "old")
        val kv = local.write("files/mmkv/settings", "original")
        snapshot.write("data_dir/shared_prefs/settings.xml", "new")
        snapshot.write("data_dir/files/mmkv/settings", "replacement")
        val replacement = PreferencesSnapshot.stage(snapshot, local, workspace)
        workspace.resolve("old-mmkv").mkdir()
        workspace.resolve("old-mmkv/occupied").writeText("occupied")
        drive {
            // 回滚需要真实的 SQLite 文件，不能让 close() 丢弃内存数据库。
            Db.init(app)
            check(net.ankio.auto.http.api.DatabaseAPI.export(archive))
            val id = BillAPI.put(BillInfoModel(money = 11.25))
            var attempted = false
            val ok = net.ankio.auto.http.api.DatabaseAPI.import(archive) {
                attempted = true
                replacement.install()
            }
            assertTrue(attempted)
            assertFalse(ok)
            assertEquals(11.25, BillAPI.get(id)!!.money, 0.0)
        }
        assertEquals("old", live.readText())
        assertEquals("original", kv.readText())
    }

    @Test fun strictRetentionOnlyDeletesOwnedBackups() {
        assertTrue(isBackup("backup_4.0-custom(203)_1700000000000.pk"))
        listOf("other.pk", "backup_4(203)_999.pk", "backup_4(203)_0000000000.pk",
            "backup_x(203)_1700000000000.pk.tmp", "backup_4(203)_1700000000000.pk/").forEach {
            assertFalse(isBackup(it))
        }
        assertTrue(validWebDAVUrl("http://127.0.0.1/dav"))
        assertTrue(validWebDAVUrl("http://[::1]:8080/dav"))
        assertTrue(validWebDAVUrl("http://172.31.2.1/dav"))
        assertTrue(validWebDAVUrl("http://172.32.2.1/dav"))
        assertTrue(validWebDAVUrl("http://public.invalid/dav"))
        assertFalse(validWebDAVUrl("https://user:pwd@public.invalid/dav"))
        val removed = java.util.concurrent.CopyOnWriteArrayList<String>()
        var uploaded = ""
        license.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                when (request.method) {
                    "PUT" -> uploaded = path.substringAfterLast("/")
                    "DELETE" -> removed.add(path.substringAfterLast("/"))
                    "PROPFIND" -> {
                        val rows = listOf(uploaded, "other.pk", "manually-renamed.pk", "backup_4(203)_999.pk",
                            "backup_4(203)_1500000000000.pk").joinToString("") {
                            "<d:response><d:href>/dav/AutoAccounting/$it</d:href></d:response>"
                        }
                        return MockResponse().setResponseCode(207)
                            .setBody("""<d:multistatus xmlns:d="DAV:">$rows</d:multistatus>""")
                    }
                }
                return MockResponse().setResponseCode(201)
            }
        }
        PrefManager.webdavUrl = license.url("/dav").toString()
        PrefManager.webdavUser = "tester"
        PrefManager.webdavPassword = "example-secret"
        PrefManager.backupKeepCount = 1
        assertTrue(drive { BackupManager(app).createWebDAVBackup() } is BackupResult.Success)
        assertEquals(listOf("backup_4(203)_1500000000000.pk"), removed.toList())
        assertEquals(uploaded, drive { WebDAVManager().listLatest() }.getOrThrow())
    }
}
