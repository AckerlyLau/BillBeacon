/*
 * Copyright (C) 2026 ankio(ankio@ankio.net)
 * Licensed under the Apache License, Version 3.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *         http://www.apache.org/licenses/LICENSE-3.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *   limitations under the License.
 */

package net.ankio.auto.ui.screen.prefs

import net.ankio.auto.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DataManagementPrefsTest {
    private val log = mutableListOf<String>()
    private var testing = false
    private val fx = object : DataManagementPrefs.Effects {
        override fun urlNotice(message: Int) { log += "notice:$message" }
        override fun showRecoveryCode() { log += "key" }
        override fun backupLocal() { log += "backupLocal" }
        override fun restoreLocal() { log += "restoreLocal" }
        override fun pickBackupFolder() { log += "folder" }
        override fun backupWebdav() { log += "backupDav" }
        override fun restoreWebdav() { log += "restoreDav" }
        override fun testExport() { log += "test" }
        override fun exportToggled() { log += "toggled" }
        override fun keepCountUpdated(count: Int) { log += "keep:$count" }
        override val exportTesting get() = testing
    }
    private val store = MapPrefStore(mutableMapOf("setting_backup_keep_count" to 10))
    private val c = DataManagementPrefs.controller(store, fx)

    @Test fun backupsPrecedeScheduledExport() {
        assertEquals(listOf(R.string.setting_category_auto_backup, R.string.setting_category_local_backup,
            R.string.setting_category_webdav_backup, R.string.setting_bill_export_category), c.sections.map { it.title })
        assertTrue(c.sections.last().items.contains(c.find("bill_export_test")))
    }

    @Test fun keepCountClampsAndRejectsGarbage() {
        assertEquals(100, DataManagementPrefs.parseKeepCount("500"))
        assertEquals(1, DataManagementPrefs.parseKeepCount("0"))
        assertNull(DataManagementPrefs.parseKeepCount("x"))
        val p = c.find("setting_backup_keep_count") as TextPref
        c.click(p); c.submitEdit("abc")
        assertNotNull(c.editing)
        c.submitEdit("200")
        assertEquals(100, store.int("setting_backup_keep_count"))
        assertEquals(listOf("keep:100"), log)
    }

    @Test fun exportSectionGatedAndTestDisabledWhileRunning() {
        val test = c.find("bill_export_test")
        assertFalse(test.enabled())
        c.toggle(c.find("bill_export_enabled") as SwitchPref, true)
        assertEquals(listOf("toggled"), log)
        assertTrue(test.enabled())
        testing = true
        assertFalse(test.enabled())
    }

    @Test fun webdavGatingAndConfigured() {
        // 手动备份只在状态卡出现，列内恢复操作仍由 WebDAV 开关控制。
        assertTrue(c.sections.flatMap { it.items }.none { it.key == "backupToLocal" || it.key == "backupToWebdav" })
        c.click(c.find("restoreFromWebdav"))
        assertTrue(log.isEmpty())
        store.setBool("setting_use_webdav", true)
        c.click(c.find("restoreFromWebdav"))
        assertEquals(listOf("restoreDav"), log)
        assertFalse(DataManagementPrefs.isWebdavConfigured(store))
        listOf("setting_webdav_url", "setting_webdav_user", "setting_webdav_password").forEach { store.setStr(it, "x") }
        assertFalse(DataManagementPrefs.isWebdavConfigured(store))
        val url = c.find("setting_webdav_url") as TextPref
        assertFalse(url.set("ftp://invalid.example"))
        assertFalse(url.set("https://user:pass@example.invalid"))
        assertTrue(url.set(" https://example.invalid/dav/  "))
        assertEquals("https://example.invalid/dav/", store.str("setting_webdav_url"))
        assertTrue(DataManagementPrefs.isWebdavConfigured(store))
    }

    @Test fun credentialsAreAnExplicitOptionForEncryptedArchivesOnly() {
        val include = c.find("backup_include_credentials") as SwitchPref
        assertFalse(include.enabled())
        c.toggle(include, true)
        assertFalse(include.get())
        c.toggle(c.find("backup_encrypt") as SwitchPref, true)
        assertTrue(include.enabled())
        assertFalse(include.get())
        c.toggle(include, true)
        assertTrue(include.get())
        assertEquals(listOf("key"), log)
    }

    @Test fun httpOnHomeNetworksIsSavedWithAdviceAndAuthenticationIsOptional() {
        for (key in listOf("setting_webdav_url", "bill_export_url")) {
            val field = c.find(key) as TextPref
            assertTrue(field.set("http://nas.local:8712/dav"))
            assertEquals("http://nas.local:8712/dav", store.str(key))
            assertTrue(field.set("http://100.64.4.5/dav"))
            assertTrue(field.set("http://127.0.0.1/dav"))
            assertFalse(field.set("ftp://nas.local/dav"))
            assertEquals("http://127.0.0.1/dav", store.str(key))
            assertEquals(listOf("notice:${R.string.backup_cleartext_warning}",
                "notice:${R.string.backup_cleartext_warning}", "notice:${R.string.backup_invalid_url}"), log)
            log.clear()
        }
        assertTrue(DataManagementPrefs.isWebdavConfigured(store))
    }

    @Test fun passwordMasked() {
        val p = c.find("setting_webdav_password") as TextPref
        assertTrue(p.password)
    }

    @Test fun changedTargetsPromptForCredentialsAndRejectTokensInTheUrl() {
        store.setBool("webdavRebind", true)
        store.setBool("exportRebind", true)
        assertTrue((c.find("setting_webdav_user") as TextPref).set("other"))
        val export = c.find("bill_export_url") as TextPref
        assertTrue(export.set("https://example.invalid/post"))
        assertFalse(export.set("https://example.invalid/post?token=sample"))
        assertEquals("https://example.invalid/post", export.get())
        assertEquals(listOf(R.string.webdav_rebind_required, R.string.export_rebind_required,
            R.string.backup_invalid_url).map { "notice:$it" }, log)
    }
}
