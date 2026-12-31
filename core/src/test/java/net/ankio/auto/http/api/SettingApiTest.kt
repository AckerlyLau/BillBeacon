package net.ankio.auto.http.api

import kotlinx.coroutines.runBlocking
import org.ezbook.server.testing.CoreTestBase
import org.ezbook.server.constant.*
import org.ezbook.server.runtime.CoreRuntime
import org.ezbook.server.preferences.SettingsProvider
import org.ezbook.server.settings.SettingUtils
import org.junit.Assert.*
import org.junit.Test

class SettingApiTest : CoreTestBase() {
    @Test fun batchUpsertsAndPreservesOtherKeys() = runBlocking<Unit> {
        SettingAPI.set("keep", "retained")
        SettingAPI.set("replace", "old")
        SettingAPI.set("empty", "")
        assertTrue(SettingAPI.setBatch(mapOf("replace" to "new", "prompt" to "中文\n&=")))
        assertTrue(SettingAPI.setBatch(emptyMap()))
        val saved = SettingAPI.list().associate { it.key to it.value }
        assertEquals("retained", saved["keep"])
        assertEquals("new", saved["replace"])
        assertEquals("", saved["empty"])
        assertEquals("中文\n&=", saved["prompt"])
        assertEquals("default", SettingAPI.get("missing", "default"))
    }

    @Suppress("UNCHECKED_CAST")
    @Test fun invalidBatchDoesNotApplyPartialChanges() = runBlocking<Unit> {
        for ((key, value) in listOf("" to "", "  " to "v", "bad" to null, "bad" to 1, null to "v")) {
            val invalid = linkedMapOf("first" to "x", key to value)
            assertFalse(SettingAPI.setBatch(invalid as Map<String, String>))
            assertNull(db.settingDao().query("first"))
        }
    }

    @Test fun failureDuringWriteRollsBackEntireBatch() = runBlocking<Unit> {
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER reject BEFORE INSERT ON SettingModel WHEN NEW.key='bad' BEGIN SELECT RAISE(ABORT,'bad'); END"
        )
        assertFalse(SettingAPI.setBatch(linkedMapOf("first" to "x", "bad" to "y")))
        assertNull(db.settingDao().query("first"))
    }

    @Test fun livePreferencesOverrideOldMirrorsWithoutTouchingCoreState() = runBlocking<Unit> {
        val dao = db.settingDao()
        dao.set(Setting.NOTE_FORMAT, "过期")
        dao.set(Setting.MANAGED_CATEGORIES, "[]")
        val live = mutableMapOf<String, String?>()
        CoreRuntime.setSettingsProvider(object : SettingsProvider {
            override fun get(key: String) = live[key]
            override fun update(values: Map<String, String?>) { live.putAll(values) }
        })
        try {
            assertNull(SettingUtils.getRawOrNull(Setting.NOTE_FORMAT))
            assertEquals("缺省", SettingAPI.get(Setting.NOTE_FORMAT, "缺省"))
            live[Setting.NOTE_FORMAT] = "即时"
            assertEquals("即时", SettingUtils.noteFormat())
            assertTrue(SettingAPI.setBatch(mapOf(Setting.AUTO_GROUP to "true", Setting.JS_COMMON to "script")))
            assertTrue(SettingUtils.autoGroup())
            assertEquals("script", SettingUtils.jsCommon())
            assertNull(live[Setting.JS_COMMON])
            assertEquals(listOf(Setting.JS_COMMON), SettingAPI.list().map { it.key })
            SettingUtils.setBoolean(Setting.AUTO_GROUP, false)
            assertEquals("false", live[Setting.AUTO_GROUP])
            for (key in Setting.credentialKeys) {
                assertFalse(SettingAPI.setBatch(mapOf(Setting.AUTO_GROUP to "true", key to "blocked")))
                assertNull(live[key])
            }
            assertEquals("false", live[Setting.AUTO_GROUP])
            assertTrue(runCatching { dao.set(Setting.AUTO_GROUP, "true") }.isFailure)
            SettingAPI.clearLocalSecrets()
            assertNull(dao.query(Setting.AUTO_GROUP))
            assertNull(dao.query(Setting.NOTE_FORMAT))
            assertEquals("[]", dao.query(Setting.MANAGED_CATEGORIES)?.value)
            assertEquals("script", dao.query(Setting.JS_COMMON)?.value)
        } finally {
            CoreRuntime.setSettingsProvider(null)
        }
    }
}
