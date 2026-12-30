/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */

package net.ankio.auto.ui.screen.common

import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import net.ankio.auto.BuildConfig
import net.ankio.auto.R
import net.ankio.auto.adapter.AppAdapterManager
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.testing.TestTheme
import net.ankio.auto.ui.screen.apppick.AppClick
import net.ankio.auto.ui.screen.apppick.AppEntry
import net.ankio.auto.ui.screen.apppick.AppPicker
import net.ankio.auto.ui.screen.apppick.AppPickerTags
import net.ankio.auto.ui.screen.home.home.cards.book.BookAppCard
import net.ankio.auto.ui.screen.home.home.cards.book.BookCardTags
import net.ankio.auto.ui.screen.intro.IntroViewModel
import net.ankio.auto.ui.screen.intro.app.AppScreen
import net.ankio.auto.ui.screen.intro.app.AppViewModel
import net.ankio.auto.utils.PrefManager
import okhttp3.mockwebserver.MockResponse
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = TestApp::class, qualifiers = "zh-rCN-w360dp-h800dp")
class BookAppIconTest : AppServerTestBase() {
    @get:Rule val compose = createComposeRule()

    private fun awaitIcon(tag: String) {
        compose.waitUntil(6000) {
            ShadowLooper.idleMainLooper()
            compose.onAllNodesWithTag("bookIcon:$tag", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test fun manifestQueriesEveryExternalAdapter() {
        val manifest = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File("src/main/AndroidManifest.xml"))
        val queries = manifest.getElementsByTagName("queries").item(0).childNodes
        val packages = (0 until queries.length).map { queries.item(it) }.filter { it.nodeName == "package" }
            .map { it.attributes.getNamedItem("android:name").nodeValue }.toSet()
        val expected = AppAdapterManager.adapterList().map { it.pkg }.toSet() - BuildConfig.APPLICATION_ID
        assertEquals(4, expected.size)
        assertEquals(expected, packages.intersect(expected))
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun pickerPrefersLauncherThenApplicationAndOnlyOwnPackageUsesBeaconArtwork() {
        val pm = shadowOf(app.packageManager)
        val activity = ComponentName("demo.alias", "demo.alias.Start")
        pm.addActivityIfNotPresent(activity)
        pm.addIntentFilterForActivity(activity, IntentFilter(Intent.ACTION_MAIN).apply { addCategory(Intent.CATEGORY_LAUNCHER) })
        pm.addActivityIcon(activity, ColorDrawable(Color.BLUE))
        pm.setApplicationIcon("demo.alias", ColorDrawable(Color.RED))
        pm.setApplicationIcon("demo.plain", ColorDrawable(Color.GREEN))
        val entries = listOf(BuildConfig.APPLICATION_ID, "demo.alias", "demo.plain", "demo.missing").map {
            AppEntry(it, it, "", license.url("/$it").toString(), "", installed = it != "demo.missing")
        }
        license.enqueue(MockResponse().setResponseCode(404))
        compose.setContent { TestTheme { AppPicker(entries, "demo.alias") {} } }
        fun center(tag: String): Int {
            awaitIcon(tag)
            val pixels = compose.onNodeWithTag("bookIcon:$tag", useUnmergedTree = true).captureToImage().toPixelMap()
            return pixels[pixels.width / 2, pixels.height / 2].toArgb()
        }
        assertEquals(Color.BLUE, center("local:demo.alias"))
        assertEquals(Color.GREEN, center("local:demo.plain"))
        assertNotEquals(center("self:${BuildConfig.APPLICATION_ID}"), center("fallback:demo.missing"))
        assertEquals(1, license.requestCount)
        assertEquals("/demo.missing", license.takeRequest().path)
    }

    @Test fun uninstalledPickerEntryShowsRemoteArtworkAndOpensWebsite() {
        val bytes = app.resources.openRawResource(R.drawable.cate_icon_coffee).use { it.readBytes() }
        license.enqueue(MockResponse().setBody(Buffer().write(bytes)))
        val entry = AppEntry("demo.external", "示例", "", license.url("/icon").toString(),
            "https://example.org/", installed = false)
        var clicked: AppClick? = null
        compose.setContent { TestTheme { AppPicker(listOf(entry), "") { clicked = it } } }
        awaitIcon("remote:${entry.pkg}")
        compose.onNodeWithTag(AppPickerTags.row(entry.pkg)).performClick()
        assertEquals(AppClick.OpenLink(entry.link), clicked)
        assertEquals(1, license.requestCount)
    }

    @Test fun homeUsesRemoteWhenLocalLookupFailsAndPreservesBothActions() {
        val bytes = app.resources.openRawResource(R.drawable.cate_icon_coffee).use { it.readBytes() }
        license.enqueue(MockResponse().setHeader("Content-Type", "image/webp").setBody(Buffer().write(bytes)))
        val actions = mutableListOf<String>()
        val icon = license.url("/accounting.webp").toString()
        compose.setContent {
            TestTheme {
                BookAppCard("示例记账", "sample.ledger", showSync = true, iconUrl = icon,
                    onAppClick = { actions += "select" }, onSync = { actions += "sync" })
            }
        }
        awaitIcon("remote:sample.ledger")
        compose.onNodeWithTag(BookCardTags.APP).performClick()
        compose.onNodeWithTag(BookCardTags.SYNC).performClick()
        assertEquals(listOf("select", "sync"), actions)
        assertEquals(1, license.requestCount)
    }

    @Test fun introductionUsesSameIconsAndPersistsSelectionOnNext() {
        val intro = IntroViewModel()
        val apps = AppViewModel()
        val external = apps.apps.filterNot { it.pkg == BuildConfig.APPLICATION_ID }
        external.forEach { shadowOf(app.packageManager).setApplicationIcon(it.pkg, ColorDrawable(Color.BLUE)) }
        var next = false
        compose.setContent { TestTheme { AppScreen(intro, {}, { next = true }, apps) } }
        awaitIcon("self:${BuildConfig.APPLICATION_ID}")
        external.forEach { awaitIcon("local:${it.pkg}") }
        compose.onNodeWithText(external.first().name).performClick()
        compose.onNodeWithText(app.getString(R.string.action_next)).performClick()
        assertEquals(true, next)
        assertEquals(external.first().pkg, PrefManager.bookApp)
    }
}
