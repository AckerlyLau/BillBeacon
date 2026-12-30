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
import org.ezbook.server.constant.AssetIconCatalog
import org.ezbook.server.constant.AssetsType
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper
import java.io.File

class AssetIconResolverTest {
    @Test fun resourcesMatchCatalogExactly() {
        val icons = AssetIconResolver.icons
        val files = File("src/main/res/drawable-nodpi").listFiles()!!
            .filter { it.name.startsWith("asset_icon_") && it.extension == "webp" }
        assertEquals(AssetIconCatalog.entries.map { it.key }, icons.map { it.key })
        assertEquals(files.map { "builtin:${it.nameWithoutExtension}" }.sorted(), icons.map { it.value }.sorted())
        assertEquals(icons.size, icons.distinctBy { it.drawable }.size)
        assertEquals(icons.size, icons.distinctBy { it.label }.size)
        for (icon in icons) assertSame(icon, AssetIconResolver.builtin(icon.value))
        assertNull(AssetIconResolver.builtin("builtin:cate_icon_gold"))
        assertNull(AssetIconResolver.builtin("https://example.invalid/asset_icon_gold.webp"))
    }

    @Test fun specificPurposesWinBeforeTheAccountTypeAndWalletFallbacks() {
        for ((name, key) in mapOf(
            "银行工资卡" to "salary", "医保账户" to "social_security", "支付宝花呗" to "credit_line",
            "京东白条" to "credit_line", "企业微信" to "mobile_pay", "支付宝" to "mobile_pay",
            "云闪付" to "mobile_pay", "微信零钱" to "mobile_pay", "招行信用卡" to "credit_card",
            "招商银行" to "bank_card", "报销专户" to "reimburse", "借出应收" to "receivable",
            "校园饭卡" to "campus_card", "公司 ETC" to "transit_card", "Gold" to "gold",
            "活期余额" to "balance", "零钱通" to "balance", "备用" to "wallet", "" to "wallet",
        )) assertEquals(name, key, AssetIconResolver.match(name).key)
        assertEquals("credit_card", AssetIconResolver.match("某银行", AssetsType.CREDIT).key)
        assertEquals("credit_card", AssetIconResolver.match("主卡", AssetsType.CREDIT).key)
        assertEquals("receivable", AssetIconResolver.match("", AssetsType.BORROWER).key)
        assertEquals("payable", AssetIconResolver.match("朋友", AssetsType.CREDITOR).key)
        assertEquals("reimburse", AssetIconResolver.match("垫付报销", AssetsType.BORROWER).key)
        assertTrue(AssetIconResolver.match("银行卡").matches("debit"))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AssetUrlIconTest {
    @get:Rule val compose = createComposeRule()

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun explicitAndRemoteImagesOverrideTheNameAndFailedImagesFallBackToIt() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        MockWebServer().use { server ->
            val bytes = app.resources.openRawResource(R.drawable.asset_icon_gold).use { it.readBytes() }
            server.enqueue(MockResponse().setBody(Buffer().write(bytes)).setHeader("Content-Type", "image/webp"))
            server.enqueue(MockResponse().setResponseCode(404))
            val source = mutableStateOf<String?>("builtin:asset_icon_salary")
            compose.setContent {
                Row {
                    AssetUrlIcon(source.value, "某银行", AssetsType.CREDIT, Modifier.size(48.dp).testTag("actual"))
                    AssetUrlIcon(null, "工资卡", AssetsType.NORMAL, Modifier.size(48.dp).testTag("salary"))
                    AssetUrlIcon("builtin:asset_icon_credit_card", "", AssetsType.NORMAL, Modifier.size(48.dp).testTag("credit"))
                }
            }
            fun colors(tag: String): Set<Int> {
                val pixels = compose.onNodeWithTag(tag).captureToImage().toPixelMap()
                return buildSet {
                    for (x in 0 until pixels.width) for (y in 0 until pixels.height) add(pixels[x, y].toArgb())
                }
            }
            val salary = colors("salary")
            val credit = colors("credit")
            assertNotEquals(credit, salary)
            assertEquals(salary, colors("actual"))
            compose.runOnIdle { source.value = server.url("/image").toString() }
            compose.waitUntil(6000) {
                ShadowLooper.idleMainLooper()
                val actual = colors("actual")
                server.requestCount == 1 && actual.size > 100 && actual != credit && actual != salary
            }
            compose.runOnIdle { source.value = server.url("/missing").toString() }
            compose.waitUntil(6000) {
                ShadowLooper.idleMainLooper()
                server.requestCount == 2 && colors("actual") == credit
            }
        }
    }
}
