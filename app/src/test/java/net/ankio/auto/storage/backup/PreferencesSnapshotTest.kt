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

package net.ankio.auto.storage.backup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** 备份 / 恢复用户配置 */
class PreferencesSnapshotTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun File.write(path: String, text: String) =
        File(this, path).apply { parentFile?.mkdirs(); writeText(text) }

    @Test
    fun backup_keepsIndependentXmlButReplacesLegacySettingsAndExcludesMmkv() {
        val dataDir = tmp.newFolder("data")
        dataDir.write("shared_prefs/settings.xml", "<map><string name=\"stale\">old</string></map>")
        dataDir.write("shared_prefs/theme_prefs.xml", "<map><string name=\"appearance\">light</string></map>")
        dataDir.write("files/mmkv/settings", "mmkv-bin")
        dataDir.write("files/mmkv/settings.crc", "mmkv-crc")
        dataDir.write("files/other.txt", "skip")
        dataDir.write("cache/big.bin", "x")
        val backupDir = tmp.newFolder("backup")

        PreferencesSnapshot.backup(dataDir, backupDir, mapOf("live" to "new"))
        val settings = backupDir.resolve("data_dir/shared_prefs/settings.xml").readText()
        assertTrue("live" in settings && "stale" !in settings)
        assertTrue(backupDir.resolve("data_dir/shared_prefs/theme_prefs.xml").isFile)
        assertFalse(backupDir.resolve("data_dir/files/mmkv").exists())
        assertFalse(File(backupDir, "data_dir/cache").exists())
        assertFalse(File(backupDir, "data_dir/files/other.txt").exists())
    }

    @Test
    fun transferUrlsInOldSettingsDoNotCopyCredentialsIntoPlainBackups() {
        val backup = tmp.newFolder("backup")
        PreferencesSnapshot.backup(tmp.newFolder("data"), backup, mapOf(
            "bill_export_url" to "https://nas.invalid/export?token=sample-token&format=json",
            "setting_webdav_url" to "https://sample-user:sample-pass@dav.invalid/files",
        ))
        val settings = backup.resolve("data_dir/shared_prefs/settings.xml").readText()
        assertFalse("sample-" in settings)
        assertTrue("https://nas.invalid/export?format=json" in settings)
        assertTrue("https://dav.invalid/files" in settings)
    }

    @Test
    fun backup_withOnlyMmkvUsesTypedSnapshot() {
        val dataDir = tmp.newFolder("data")
        dataDir.write("files/mmkv/settings", "mmkv-only")
        val backupDir = tmp.newFolder("backup")

        PreferencesSnapshot.backup(dataDir, backupDir, mapOf("days" to 7))
        assertTrue(backupDir.resolve("data_dir/shared_prefs/settings.xml").readText().contains("<int"))
        assertFalse(backupDir.resolve("data_dir/files/mmkv").exists())
    }

    @Test
    fun backup_withoutPrefsStillSuppliesAnEmptySettingsMap() {
        val backup = tmp.newFolder("backup")
        PreferencesSnapshot.backup(tmp.newFolder("data"), backup, emptyMap())
        assertTrue(backup.resolve("data_dir/shared_prefs/settings.xml").readText().contains("<map"))
    }

    @Test
    fun restore_legacySharedPrefsSnapshotClearsMmkvAndBakFiles() {
        val backupDir = tmp.newFolder("backup")
        backupDir.write("data_dir/shared_prefs/settings.xml", "new")
        val dataDir = tmp.newFolder("data")
        dataDir.write("shared_prefs/settings.xml", "old")
        dataDir.write("shared_prefs/settings.xml.bak", "stale-bak")
        dataDir.write("shared_prefs/other.xml", "keep")
        dataDir.write("files/mmkv/settings", "stale-mmkv")
        dataDir.write("files/mmkv/settings.crc", "stale-crc")
        dataDir.write("files/runtime.txt", "keep")

        assertEquals(PreferencesSnapshot.RestoreResult.Snapshot, PreferencesSnapshot.restore(backupDir, dataDir))
        assertEquals("new", File(dataDir, "shared_prefs/settings.xml").readText())
        assertFalse(File(dataDir, "shared_prefs/settings.xml.bak").exists())
        assertEquals("keep", File(dataDir, "shared_prefs/other.xml").readText())
        assertFalse("legacy XML restore must clear MMKV so migration reruns", File(dataDir, "files/mmkv").exists())
        assertEquals("keep", File(dataDir, "files/runtime.txt").readText())
    }

    @Test
    fun restore_mmkvSnapshotRestoresMmkvAndSharedPrefsAndRemovesStaleMmkvFiles() {
        val backupDir = tmp.newFolder("backup")
        backupDir.write("data_dir/shared_prefs/theme_prefs.xml", "theme-new")
        backupDir.write("data_dir/files/mmkv/settings", "mmkv-new")
        backupDir.write("data_dir/files/mmkv/settings.crc", "crc-new")
        val dataDir = tmp.newFolder("data")
        dataDir.write("shared_prefs/theme_prefs.xml", "theme-old")
        dataDir.write("files/mmkv/settings", "mmkv-old")
        dataDir.write("files/mmkv/stale_id", "should-be-removed")
        dataDir.write("files/runtime.txt", "keep")

        assertEquals(PreferencesSnapshot.RestoreResult.Snapshot, PreferencesSnapshot.restore(backupDir, dataDir))
        assertEquals("theme-new", File(dataDir, "shared_prefs/theme_prefs.xml").readText())
        assertEquals("mmkv-new", File(dataDir, "files/mmkv/settings").readText())
        assertEquals("crc-new", File(dataDir, "files/mmkv/settings.crc").readText())
        assertFalse(File(dataDir, "files/mmkv/stale_id").exists())
        assertEquals("keep", File(dataDir, "files/runtime.txt").readText())
    }

    @Test
    fun restore_legacyBackupRestoresSettingsXmlAndClearsMmkv() {
        val backupDir = tmp.newFolder("backup")
        backupDir.write("settings.xml", "legacy")
        val dataDir = tmp.newFolder("data")
        dataDir.write("shared_prefs/settings.xml.bak", "stale-bak")
        dataDir.write("files/mmkv/settings", "stale-mmkv")

        assertEquals(PreferencesSnapshot.RestoreResult.Legacy, PreferencesSnapshot.restore(backupDir, dataDir))
        assertEquals("legacy", File(dataDir, "shared_prefs/settings.xml").readText())
        assertFalse(File(dataDir, "shared_prefs/settings.xml.bak").exists())
        assertFalse(File(dataDir, "files/mmkv").exists())
        assertFalse(File(backupDir, "settings.xml").exists())
    }

    @Test
    fun restore_emptyBackupDoesNothing() {
        val dataDir = tmp.newFolder("data")
        assertEquals(PreferencesSnapshot.RestoreResult.Nothing, PreferencesSnapshot.restore(tmp.newFolder("backup"), dataDir))
        assertFalse(File(dataDir, "shared_prefs").exists())
    }

    @Test
    fun backupThenRestore_roundTrip() {
        val src = tmp.newFolder("src")
        src.write("shared_prefs/theme_prefs.xml", "<map><string name=\"appearance\">dark</string></map>")
        src.write("files/mmkv/settings", "mmkv-roundtrip")
        src.write("files/mmkv/settings.crc", "crc-roundtrip")
        val backupDir = tmp.newFolder("backup")
        PreferencesSnapshot.backup(src, backupDir, mapOf("active" to true))

        val dst = tmp.newFolder("dst")
        PreferencesSnapshot.restore(backupDir, dst)
        assertEquals(
            File(src, "shared_prefs/theme_prefs.xml").readText(),
            File(dst, "shared_prefs/theme_prefs.xml").readText()
        )
        assertFalse(File(dst, "files/mmkv/settings").exists())
        assertTrue(dst.resolve("shared_prefs/settings.xml").readText().contains("active"))
    }
}
