/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */

package net.ankio.auto.storage.backup

import android.app.Activity
import android.os.Looper
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.core.app.ActivityOptionsCompat
import net.ankio.auto.R
import net.ankio.auto.storage.ZipUtils
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.testing.field
import net.ankio.auto.ui.page.settings.DataManagementPreferencePage
import net.ankio.auto.ui.page.settings.YiMuMcpPage
import net.ankio.auto.ui.screen.common.ConfirmTags
import net.ankio.auto.ui.screen.prefs.PrefsTags
import net.ankio.auto.utils.PrefManager
import okhttp3.mockwebserver.MockResponse
import okio.Buffer
import org.ezbook.server.db.Db
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class BackupPageTest : AppServerTestBase() {
    @get:Rule val compose = createComposeRule()

    private fun click(key: String) {
        compose.onNodeWithTag(PrefsTags.item(key)).performScrollTo().performClick()
    }

    private fun waitFor(condition: () -> Boolean) = compose.waitUntil(8000) {
        shadowOf(Looper.getMainLooper()).idle()
        condition()
    }

    private fun edit(key: String, value: String) {
        click(key)
        compose.field(PrefsTags.EDIT_FIELD).performTextReplacement(value)
        compose.onNodeWithTag(PrefsTags.EDIT_OK).performClick()
    }

    @Test fun cancelledPickerAndFailedListingKeepRecoveryCodeForSelectedRenamedArchive() {
        val file = app.cacheDir.resolve("test.pk")
        val folder = app.cacheDir.resolve("repack")
        val code = "x".repeat(32)
        drive {
            db.settingDao().set(org.ezbook.server.constant.Setting.HASH_BILL, "backup")
            BackupFileManager(app).packData(file.path)
            db.settingDao().set(org.ezbook.server.constant.Setting.HASH_BILL, "device")
        }
        ZipUtils.unzip(file.path, folder.path)
        ZipUtils.zipAll(folder, file.path, code, excludeRootDir = true)
        PrefManager.useWebdav = true
        PrefManager.webdavUrl = license.url("/dav").toString()
        license.enqueue(MockResponse().setResponseCode(503))
        license.enqueue(MockResponse().setResponseCode(207).setBody("""
            <multistatus xmlns="DAV:">
             <response><href>/dav/AutoAccounting/backup_1.0(203)_1700000000000.pk</href></response>
             <response><href>/dav/AutoAccounting/renamed.pk</href></response>
            </multistatus>
        """.trimIndent()))
        license.enqueue(MockResponse().setBody(Buffer().write(file.readBytes())))
        val page = DataManagementPreferencePage()
        val picker = object : ActivityResultRegistryOwner {
            var opens = 0
            override val activityResultRegistry = object : ActivityResultRegistry() {
                override fun <I, O> onLaunch(
                    requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?,
                ) {
                    opens++
                    dispatchResult(requestCode, Activity.RESULT_CANCELED, null)
                }
            }
        }
        compose.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides picker) { page.Render(null) }
        }
        edit("importBackupKey", code)
        click("restoreFromLocal")
        assertEquals(1, picker.opens)
        click("restoreFromWebdav")
        waitFor { "503" in ShadowToast.getTextOfLatestToast().orEmpty() }
        click("restoreFromWebdav")
        waitFor { compose.onAllNodesWithText("renamed.pk").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("renamed.pk").performClick()
        waitFor { app.getString(R.string.restore_success) == ShadowToast.getTextOfLatestToast() }
        assertEquals("PROPFIND", license.takeRequest().method)
        assertEquals("PROPFIND", license.takeRequest().method)
        assertEquals("/dav/AutoAccounting/renamed.pk", license.takeRequest().path)
        assertEquals("backup", drive { Db.get().settingDao().query(org.ezbook.server.constant.Setting.HASH_BILL)?.value })
    }

    @Test fun unreadableRecoveryCodeShowsAnErrorWithoutReplacingTheKey() {
        val key = app.noBackupFilesDir.resolve("backup-key").apply { writeText("damaged") }
        val page = DataManagementPreferencePage()
        compose.setContent { page.Render(null) }
        click("showBackupKey")
        compose.waitForIdle()
        assertEquals(app.getString(R.string.backup_key_damaged), ShadowToast.getTextOfLatestToast())
        assertEquals("damaged", key.readText())
    }

    @Test fun acceptingLoopbackSuggestionPreservesPastedToken() {
        val page = YiMuMcpPage()
        compose.setContent { page.Render(null) }
        edit("paste", "http://192.168.1.5:8067/mcp Bearer synthetic-token")
        compose.onNodeWithTag(ConfirmTags.OK).performClick()
        compose.waitForIdle()
        assertEquals("http://127.0.0.1:8067/mcp", PrefManager.yimuMcpUrl)
        assertEquals("synthetic-token", PrefManager.yimuMcpToken)
    }
}
