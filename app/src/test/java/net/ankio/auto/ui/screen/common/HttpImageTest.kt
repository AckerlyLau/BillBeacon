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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import coil3.decode.DataSource
import coil3.imageLoader
import coil3.request.CachePolicy
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import net.ankio.auto.R
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper

private fun imageResponse(app: Application): MockResponse {
    val bytes = app.resources.openRawResource(R.drawable.cate_icon_pet).use { it.readBytes() }
    return MockResponse().setHeader("Content-Type", "image/webp").setBody(Buffer().write(bytes))
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = TestApp::class)
class HttpImageFetcherTest : AppServerTestBase() {
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun plainUrlAndExplicitRequestShareMemoryAndDisk() {
        val url = license.url("/shared.webp")
        license.enqueue(imageResponse(app))
        val request = ImageRequest.Builder(app).data(url.toString()).size(64).build()
        fun source(req: ImageRequest) = when (val result = drive { app.imageLoader.execute(req) }) {
            is ErrorResult -> throw result.throwable
            is SuccessResult -> result.dataSource
        }
        assertEquals(DataSource.NETWORK, source(request))
        val explicit = httpImageRequest(app, url).newBuilder().size(64).build()
        assertEquals(DataSource.MEMORY_CACHE, source(explicit))
        app.imageLoader.memoryCache!!.clear()
        assertEquals(DataSource.DISK, source(request.newBuilder().networkCachePolicy(CachePolicy.DISABLED).build()))
        assertEquals(1, license.requestCount)
    }

    @Test fun chunkedBodyWithoutContentLengthStillHasSizeLimit() {
        val bytes = app.resources.openRawResource(R.drawable.cate_icon_pet).use { it.readBytes() }
        val body = Buffer().write(bytes).write(ByteArray(2 * 1024 * 1024))
        license.enqueue(MockResponse().setChunkedBody(body, 65536))
        val request = ImageRequest.Builder(app).data(license.url("/large").toString()).build()
        val result = drive { app.imageLoader.execute(request) }
        assertTrue(result is ErrorResult)
        assertEquals("Image too large", (result as ErrorResult).throwable.message)
    }

    @Test fun userInfoIsRejectedBeforeConnectingAndFailuresAreNotCached() {
        val url = license.url("/retry")
        val invalid = url.newBuilder().username("sample").password("invalid").build()
        fun load(data: String) = drive { app.imageLoader.execute(ImageRequest.Builder(app).data(data).build()) }
        license.enqueue(MockResponse().setResponseCode(404))
        license.enqueue(imageResponse(app))
        assertTrue(load(invalid.toString()) is ErrorResult)
        assertTrue(load(invalid.newBuilder().scheme("https").build().toString()) is ErrorResult)
        assertEquals(0, license.requestCount)
        assertTrue(load(url.toString()) is ErrorResult)
        assertTrue(load(url.toString()) is SuccessResult)
        assertEquals(2, license.requestCount)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class UrlIconTest {
    @get:Rule val compose = createComposeRule()

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun plainApplicationLoadsRemoteIconsAndPreviewsThenReturnsToTintedFallback() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        MockWebServer().use { server ->
            server.enqueue(imageResponse(app))
            server.enqueue(imageResponse(app))
            server.enqueue(MockResponse().setResponseCode(404))
            val url = mutableStateOf<String?>(null)
            compose.setContent {
                Row {
                    UrlIcon(url.value, R.drawable.ic_apps, Modifier.size(48.dp).testTag("icon"), fallbackTint = Color.Magenta)
                    ImagePreview(server.url("/preview").toString(), Modifier.size(48.dp))
                }
            }
            fun colors(tag: String): Set<Int> {
                val pixels = compose.onNodeWithTag(tag).captureToImage().toPixelMap()
                return buildSet {
                    for (x in 0 until pixels.width) for (y in 0 until pixels.height) add(pixels[x, y].toArgb())
                }
            }
            val fallback = colors("icon")
            assertTrue(Color.Magenta.toArgb() in fallback)
            compose.runOnIdle { url.value = server.url("/icon").toString() }
            compose.waitUntil(6000) {
                ShadowLooper.idleMainLooper()
                val icon = colors("icon")
                icon.size > 100 && Color.Magenta.toArgb() !in icon && colors(IMAGE_PREVIEW_TAG).size > 100
            }
            compose.runOnIdle { url.value = server.url("/missing").toString() }
            compose.waitUntil(6000) {
                ShadowLooper.idleMainLooper()
                server.requestCount == 3 && colors("icon") == fallback
            }
        }
    }
}
