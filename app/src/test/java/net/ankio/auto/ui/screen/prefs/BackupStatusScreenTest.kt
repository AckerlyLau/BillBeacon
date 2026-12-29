package net.ankio.auto.ui.screen.prefs

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import net.ankio.auto.testing.TestTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class BackupStatusScreenTest {
    @get:Rule val compose = createComposeRule()

    @Test fun neverBackedUpAndButtons() {
        val log = mutableListOf<String>()
        compose.setContent { TestTheme { BackupStatusCard(0, webdav = false, onLocal = { log += "local" }, onWebdav = { log += "dav" }) } }
        compose.onNodeWithText("No backup yet", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("Default destination · This device").assertExists()
        compose.onNodeWithTag(BackupStatusTags.NOW).assertDoesNotExist()
        compose.onNodeWithTag(BackupStatusTags.LOCAL).performClick()
        assertEquals(listOf("local"), log)
    }

    @Config(qualifiers = "zh-rCN-w320dp-h680dp")
    @Test fun webdavSwitchRoutesEachTapToExactlyOneDestination() {
        var useDav by mutableStateOf(false)
        val calls = mutableListOf<String>()
        compose.setContent {
            TestTheme {
                BackupStatusCard(0, useDav, onLocal = { calls += "local" }, onWebdav = { calls += "dav" })
            }
        }
        val local = compose.onNodeWithText("备份到本地")
        val dav = compose.onNodeWithText("备份到 WebDAV")
        dav.assertDoesNotExist()
        compose.runOnIdle { useDav = true }
        compose.onNodeWithText("默认备份目标 · WebDAV").assertIsDisplayed()
        assertTrue(local.getUnclippedBoundsInRoot().right <= dav.getUnclippedBoundsInRoot().left)
        local.performTouchInput { click() }
        compose.runOnIdle { assertEquals(listOf("local"), calls) }
        dav.performTouchInput { click() }
        compose.runOnIdle {
            assertEquals(listOf("local", "dav"), calls)
            useDav = false
        }
        compose.onNodeWithText("默认备份目标 · 本地").assertIsDisplayed()
        dav.assertDoesNotExist()
        local.performTouchInput { click() }
        compose.runOnIdle { assertEquals(listOf("local", "dav", "local"), calls) }
    }

    @Test fun webdavLastBackup() {
        compose.setContent { TestTheme { BackupStatusCard(1_700_000_000_000, webdav = true, onLocal = {}, onWebdav = {}) } }
        compose.onNodeWithText("Default destination · WebDAV", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("Last backup", substring = true, useUnmergedTree = true).assertExists()
    }

    @Test fun refreshesWhenTimeChanges() {
        var t by androidx.compose.runtime.mutableLongStateOf(0L)
        compose.setContent { TestTheme { BackupStatusCard(t, webdav = false, onLocal = {}, onWebdav = {}) } }
        compose.onNodeWithText("No backup yet", useUnmergedTree = true).assertExists()
        compose.runOnIdle { t = 1_700_000_000_000 }
        compose.onNodeWithText("Last backup", substring = true, useUnmergedTree = true).assertExists()
    }
}
