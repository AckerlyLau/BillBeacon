/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.bookedit

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.util.Base64
import net.ankio.auto.http.api.BookNameAPI
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.model.BookNameModel
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class BookEditIntegrationTest : AppServerTestBase() {
    @Test fun defaultRenameUpdatesLivePreferenceAndOtherRenamesDoNotSwitchBooks() = drive {
        val repository = BookEditRepository.Default
        PrefManager.defaultBook = "公用"
        repository.add(BookNameModel().apply { name = "公用" })
        repository.add(BookNameModel().apply { name = "旅行" })
        val book = BookNameAPI.getBook("公用")
        repository.update(book.apply { name = "家庭" })
        repository.update(BookNameAPI.getBook("旅行").apply { name = "差旅" })
        assertEquals("家庭", PrefManager.defaultBook)
        assertEquals("家庭", org.ezbook.server.settings.SettingUtils.bookName())
        assertEquals(null, db.settingDao().query(Setting.DEFAULT_BOOK_NAME))
        assertEquals(book.id, BookNameAPI.getDefaultBook().id)
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun albumSelectionDownsamplesAndProducesSingleLineDataUri() {
        assertEquals(1 to 512, BookIconEncoder.scaledSize(1, 8192))
        val png = ByteArrayOutputStream()
        val input = Bitmap.createBitmap(1800, 1200, Bitmap.Config.ARGB_8888)
        assertTrue(input.compress(Bitmap.CompressFormat.PNG, 100, png))
        // Robolectric 不支持文件描述符解码，使用同一解码器的内存源。
        val source = ImageDecoder.createSource(ByteBuffer.wrap(png.toByteArray()))
        val image = requireNotNull(BookIconEncoder.encode(source))
        assertTrue(image.startsWith("data:image/jpeg;base64,"))
        assertFalse(image.any { it.isWhitespace() })
        val bytes = Base64.decode(image.substringAfter(','), Base64.NO_WRAP)
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        assertEquals(512 to 341, decoded.width to decoded.height)
    }
}
