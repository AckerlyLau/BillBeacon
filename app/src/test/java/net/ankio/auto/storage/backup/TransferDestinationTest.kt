/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */

package net.ankio.auto.storage.backup

import net.ankio.auto.R
import net.ankio.auto.export.BillExportFailure
import net.ankio.auto.export.BillExporter
import net.ankio.auto.storage.ZipUtils
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.utils.PrefManager
import okhttp3.Credentials
import okhttp3.mockwebserver.MockResponse
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.model.BillInfoModel
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class TransferDestinationTest : AppServerTestBase() {
    private val day = LocalDate.of(2026, 4, 2)
    private fun configure(path: String) = with(PrefManager) {
        billExportEnabled = true
        billExportUrl = license.url("/$path/post").toString()
        billExportToken = "sample-token-$path"
        useWebdav = true
        webdavUrl = license.url("/$path/dav").toString()
        webdavUser = "sample"
        webdavPassword = "sample-password-$path"
    }

    /** Reopen the actual archived XML, preserving the same device-only credential namespace. */
    private fun restoreSnapshot(paired: Boolean, change: () -> Unit): Int? {
        PrefManager.backupEncrypt = paired
        PrefManager.backupIncludeCredentials = paired
        val archive = app.cacheDir.resolve("transfer.pk")
        drive { BackupFileManager(app).packData(archive.path) }
        val unpacked = app.cacheDir.resolve("inspect")
        ZipUtils.unzip(archive.path, unpacked.path, if (paired) BackupKey.current() else null)
        val settings = unpacked.resolve(PreferencesSnapshot.SNAPSHOT_PREFS_PATH).resolve("settings.xml")
        assertFalse("sample-token" in settings.readText() || "sample-password" in settings.readText())
        val keys = unpacked.resolve(RestoreHandoff.CREDENTIALS)
        assertEquals(paired, keys.exists())
        change()
        val handoff = RestoreHandoff(app)
        val pending = handoff.prepare(app.cacheDir, keys.takeIf { paired })
        settings.copyTo(app.dataDir.resolve("shared_prefs/reopened.xml"))
        val loaded = app.getSharedPreferences("reopened", 0)
        val prefs = app.getSharedPreferences("it", 0)
        val edit = prefs.edit().clear()
        loaded.all.forEach { (name, value) ->
            when (value) {
                is String -> edit.putString(name, value)
                is Boolean -> edit.putBoolean(name, value)
            }
        }
        check(edit.commit())
        handoff.install(pending)
        return handoff.onStartup()
    }

    private fun seed() = drive {
        db.billInfoDao().insert(BillInfoModel(time = day.atTime(12, 0).atZone(ZoneId.of("Asia/Shanghai"))
            .toInstant().toEpochMilli(), money = 7.0, state = BillState.Synced))
    }

    private fun checkBoundRequests(path: String, credentials: String) {
        license.enqueue(MockResponse())
        assertEquals(1, drive { BillExporter.exportDay(day) }.getOrThrow().posted)
        val post = license.takeRequest()
        assertEquals("/$path/post", post.path)
        assertEquals("Bearer sample-token-$credentials", post.getHeader("Authorization"))
        license.enqueue(MockResponse().setResponseCode(207).setBody("<multistatus/>"))
        drive { WebDAVManager().listBackups().getOrThrow() }
        val dav = license.takeRequest()
        assertEquals("/$path/dav/AutoAccounting", dav.path)
        assertEquals(Credentials.basic("sample", "sample-password-$credentials"), dav.getHeader("Authorization"))
    }

    @Test fun ordinaryRestorePausesBothServicesWhenTheDeviceMovedElsewhere() {
        seed()
        configure("old")
        assertEquals(R.string.restore_destination_changed, restoreSnapshot(false) { configure("current") })
        val failure = drive { BillExporter.exportDay(day) }.exceptionOrNull() as BillExportFailure
        assertEquals("rebind_required", failure.kind)
        assertTrue(failure.stateCounts.isEmpty())
        val dav = drive { BackupManager(app).createWebDAVBackup() }
        assertTrue(dav is BackupResult.Failure && dav.message == app.getString(R.string.webdav_rebind_required))
        assertEquals(0, license.requestCount)
        assertTrue(PrefManager.billExportToken.isEmpty() && PrefManager.webdavPassword.isEmpty())
        val keys = PrefManager.credentialsForBackup()
        assertFalse(Setting.BILL_EXPORT_TOKEN in keys || Setting.WEBDAV_PASSWORD in keys)
        assertNull(drive { db.settingDao().query(Setting.BILL_EXPORT_TOKEN) })
        assertNull(drive { db.settingDao().query(Setting.WEBDAV_PASSWORD) })
        PrefManager.billExportToken = "sample-token-confirmed"
        PrefManager.webdavPassword = "sample-password-confirmed"
        checkBoundRequests("old", "confirmed")
    }

    @Test fun sameDestinationPlainRestoreKeepsCurrentDeviceCredentials() {
        seed()
        configure("same")
        assertNull(restoreSnapshot(false) {
            PrefManager.billExportToken = "sample-token-latest"
            PrefManager.webdavUrl += "/"
            PrefManager.webdavPassword = "sample-password-latest"
        })
        checkBoundRequests("same", "latest")
    }

    @Test fun encryptedPairedKeysFollowRestoredTargets() {
        seed()
        configure("saved")
        assertNull(restoreSnapshot(true) { configure("current") })
        checkBoundRequests("saved", "saved")
    }

    @Test fun restoredAnonymousDestinationNeedsConfirmationBeforeSendingAnything() {
        PrefManager.useWebdav = true
        PrefManager.webdavUrl = license.url("/old").toString()
        assertEquals(R.string.restore_destination_changed, restoreSnapshot(false) {
            PrefManager.webdavUrl = license.url("/new").toString()
            PrefManager.webdavPassword = ""
        })
        assertTrue(runCatching { WebDAVManager() }.isFailure)
        assertEquals(0, license.requestCount)
        PrefManager.webdavPassword = ""
        license.enqueue(MockResponse().setResponseCode(207).setBody("<multistatus/>"))
        drive { WebDAVManager().listBackups().getOrThrow() }
        val request = license.takeRequest()
        assertEquals("/old/AutoAccounting", request.path)
        assertNull(request.getHeader("Authorization"))
        PrefManager.webdavUser = "another"
        assertTrue(runCatching { WebDAVManager() }.isFailure)
        assertEquals(1, license.requestCount)
    }
}
