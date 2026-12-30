/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.common

import android.app.Application
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import net.ankio.auto.R
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.ezbook.server.constant.BookIconCatalog
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper
import java.io.File

class BookIconResolverTest {
    @Test fun resourcesMatchCatalogExactly() {
        val icons = BookIconResolver.icons
        val files = File("src/main/res/drawable-nodpi").listFiles()!!
            .filter { it.name.startsWith("book_icon_") && it.extension == "webp" }
        assertEquals(BookIconCatalog.entries.map { it.key }, icons.map { it.key })
        assertEquals(files.map { "builtin:${it.nameWithoutExtension}" }.sorted(), icons.map { it.value }.sorted())
        assertEquals(icons.size, icons.distinctBy { it.drawable }.size)
        assertEquals(icons.size, icons.distinctBy { it.label }.size)
        for (icon in icons) assertSame(icon, BookIconResolver.builtin(icon.value))
        assertNull(BookIconResolver.builtin("builtin:cate_icon_food"))
        assertNull(BookIconResolver.builtin("https://example.invalid/book_icon_travel.webp"))
    }

    @Test fun longerTermsWinAndUnrecognizedNamesFallBackToDaily() {
        for ((name, key) in mapOf(
            "吃喝拉撒" to "food", "预付报销" to "advance", "可报销款" to "reimburse",
            "大额购物" to "shopping", "家庭生活" to "family", "周末旅行" to "travel",
            "工作差旅报销" to "reimburse", "AA 制" to "shared", "SIDE HUSTLE" to "side_hustle",
            "Card" to "daily", "一本账" to "daily", "" to "daily",
        )) assertEquals(name, key, BookIconResolver.match(name).key)
        assertTrue(BookIconResolver.match("旅行").matches("holiday"))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class BookUrlIconTest {
    @get:Rule val compose = createComposeRule()

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun explicitAndRemoteImagesOverrideTheNameAndFailedImagesFallBackToIt() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        MockWebServer().use { server ->
            val bytes = app.resources.openRawResource(R.drawable.book_icon_home).use { it.readBytes() }
            server.enqueue(MockResponse().setBody(Buffer().write(bytes)).setHeader("Content-Type", "image/webp"))
            server.enqueue(MockResponse().setResponseCode(404))
            val source = mutableStateOf<String?>("builtin:book_icon_shopping")
            compose.setContent {
                Row {
                    BookUrlIcon(source.value, "吃喝拉撒", Modifier.size(48.dp).testTag("actual"))
                    BookUrlIcon(null, "大额购物", Modifier.size(48.dp).testTag("shopping"))
                    BookUrlIcon("builtin:book_icon_food", "", Modifier.size(48.dp).testTag("food"))
                }
            }
            fun colors(tag: String): Set<Int> {
                val pixels = compose.onNodeWithTag(tag).captureToImage().toPixelMap()
                return buildSet {
                    for (x in 0 until pixels.width) for (y in 0 until pixels.height) add(pixels[x, y].toArgb())
                }
            }
            val shopping = colors("shopping")
            val food = colors("food")
            assertNotEquals(food, shopping)
            assertEquals(shopping, colors("actual"))
            compose.runOnIdle { source.value = server.url("/image").toString() }
            compose.waitUntil(6000) {
                ShadowLooper.idleMainLooper()
                val actual = colors("actual")
                server.requestCount == 1 && actual.size > 100 && actual != food && actual != shopping
            }
            compose.runOnIdle { source.value = server.url("/missing").toString() }
            compose.waitUntil(6000) {
                ShadowLooper.idleMainLooper()
                server.requestCount == 2 && colors("actual") == food
            }
        }
    }
}
