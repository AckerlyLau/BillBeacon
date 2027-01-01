/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.agent

import android.app.Notification
import android.content.ContentProvider
import android.content.ContentValues
import android.database.MatrixCursor
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.provider.OpenableColumns
import net.ankio.auto.service.NotificationService
import net.ankio.auto.storage.LogPrivacy
import net.ankio.auto.storage.Logger
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import net.ankio.auto.utils.PrefManager
import org.ezbook.server.constant.BillState
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.ExternalBillModel
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowContentResolver
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/** 系统选择器与短信收件箱只查询声明的列，测试不访问宿主数据。 */
internal class PickerProvider(authority: String, private val records: List<Array<Any>>) : ContentProvider() {
    init {
        ShadowContentResolver.registerProviderInternal(authority, this)
    }

    var requested: Uri? = null
    var sort: String? = null
    lateinit var cursor: MatrixCursor

    override fun query(
        uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?
    ): MatrixCursor {
        requested = uri
        sort = sortOrder
        cursor = MatrixCursor(requireNotNull(projection))
        records.forEach { cursor.addRow(it) }
        return cursor
    }

    override fun onCreate() = true
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri = error("read-only")
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = error("read-only")
    override fun update(
        uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?
    ): Int = error("read-only")
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class AgentPickerDataTest : AppServerTestBase() {
    @Test fun documentStripsUriAndCredentialsBeforeLimitingTextAndRejectsBinaryOrOversize() {
        val uri = Uri.parse("content://synthetic.files/test-private-path")
        val fake = "test-credential-sample"
        val bytes = ("\uFEFF晚餐,36\n验证码 766611\n$fake\n" + "test ".repeat(1400)).encodeToByteArray()
        val resolver = shadowOf(app.contentResolver)
        val provider = PickerProvider("synthetic.files", listOf(arrayOf("2027-$fake.csv")))
        resolver.registerInputStreamSupplier(uri) { bytes.inputStream() }
        LogPrivacy.protect("test-doc", fake)
        try {
            val ref = AgentPickerMedia.document(app.contentResolver, uri, "file")
            assertEquals(listOf(OpenableColumns.DISPLAY_NAME), provider.cursor.columnNames.toList())
            assertTrue(provider.cursor.isClosed)
            assertEquals(RefKind.FILE, ref.kind)
            assertTrue(ref.title.endsWith(".csv"))
            assertTrue(ref.text.startsWith("晚餐,36"))
            assertTrue(ref.text.length <= 6000 && ref.text.endsWith("…"))
            assertTrue(ref.truncated)
            assertTrue(requireNotNull(ContextRef.read(ref.toJson())).truncated)
            val record = ref.toJson().toString()
            for (hidden in listOf("test-private-path", fake, "766611")) assertFalse(hidden in record)
        } finally {
            LogPrivacy.protect("test-doc", "")
        }
        for (data in listOf(byteArrayOf(65, 0, 66), byteArrayOf(-1, -2, 3), ByteArray(256 * 1024 + 1) { 65 })) {
            assertTrue(runCatching { AgentPickerMedia.readText(data.inputStream(), "sample.txt") }.isFailure)
        }
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun albumJpegIsBoundedAndPreservesAspectRatioWithoutOriginalMetadata() {
        val original = Bitmap.createBitmap(1600, 900, Bitmap.Config.ARGB_8888)
        val source = ByteArrayOutputStream()
        original.eraseColor(0xff2d3456.toInt())
        assertTrue(original.compress(Bitmap.CompressFormat.JPEG, 92, source))
        original.recycle()
        // 合成 JPEG COM 段，验证只重编码像素，不透传原图附加信息。
        val data = source.toByteArray()
        val comment = "synthetic-location".encodeToByteArray()
        val input = data.copyOf(2) + byteArrayOf(-1, -2, 0, (comment.size + 2).toByte()) + comment +
            data.copyOfRange(2, data.size)
        val bytes = AgentPickerMedia.jpeg(ImageDecoder.createSource(ByteBuffer.wrap(input)))
        assertTrue(bytes.size in 1..512 * 1024)
        assertEquals(0xff, bytes[0].toInt() and 255)
        assertEquals(0xd8, bytes[1].toInt() and 255)
        assertFalse("synthetic-location" in bytes.decodeToString())
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        assertEquals(1280 to 720, decoded.width to decoded.height)
        decoded.recycle()
    }

    @Test fun dismissedAndActiveNotificationsAreMaskedDeduplicatedAndNeverBecomeCaptureRows() {
        PrefManager.appWhiteList = mutableListOf()
        PrefManager.debugMode = true
        val listener = NotificationService()
        fun add(id: Int) = shadowOf(listener).addActiveNotification(
            "sample.pay", id, Notification.Builder(app, "demo")
                .setContentTitle("付款 13812345678")
                .setContentText("收据 $id 验证码 718291").build()
        )
        val first = add(1)
        listener.onNotificationPosted(listener.getActiveNotifications(arrayOf(first)).single())
        listener.cancelNotification(first)
        val second = add(2)
        listener.onNotificationPosted(listener.getActiveNotifications(arrayOf(second)).single())
        add(3)
        val rows = listener.recentNotifications()
        assertEquals(3, rows.size)
        for (i in 1..3) assertTrue(rows.any { "收据 $i" in it.body })
        assertTrue(rows.none { "13812345678" in it.title || "718291" in it.body })
        assertTrue(drive { db.dataDao().load(1, 0, "", null, null, null) }.isEmpty())
        val log = drive { Logger.packageLogs(app) }.readText()
        assertTrue("Notification skipped" in log)
        assertTrue(listOf("sample.pay", "13812345678", "718291", "收据").none { it in log })
        listener.cancelAllNotifications()
        listener.onDestroy()
        assertTrue(listener.recentNotifications().isEmpty())
    }

    @Test fun searchAndPaginationKeepLocalParentsAndOnlyCurrentEndpointMirror() = drive {
        repeat(55) { i ->
            db.billInfoDao().insert(BillInfoModel(
                id = i + 1L, state = BillState.Synced, time = i + 1L, shopName = "商户 $i"))
        }
        db.billInfoDao().insert(BillInfoModel(id = 142, state = BillState.Edited, time = 100, remark = "咖啡"))
        db.billInfoDao().insert(BillInfoModel(id = 143, groupId = 142, remark = "子单"))
        val mirror = ExternalBillModel(id = 45, source = "yimu_mcp", type = "expense",
            remoteId = "r1", time = 60L, remark = "咖啡", syncedAt = 1001L)
        db.externalBillDao().insert(mirror)
        db.externalBillDao().insert(mirror.copy(id = 46, remoteId = "r2", syncedAt = 1000L))
        db.externalBillDao().insert(mirror.copy(id = 47, remoteId = "r3", source = "yimu_file"))
        val first = app.billPage(PickerFilter.SYNCED, "", 1, 1000L)
        val second = app.billPage(PickerFilter.SYNCED, "", 2, 1000L)
        val third = app.billPage(PickerFilter.SYNCED, "", 3, 1000L)
        assertTrue(first.more && second.more && !third.more)
        val keys = (first.rows + second.rows + third.rows).map(PickerRow::key)
        assertEquals(listOf("yimu:45") + (55 downTo 1).map { "bill:$it" }, keys)
        assertEquals(listOf("bill:142"), app.billPage(PickerFilter.ALL, "咖啡", 1, null).rows.map { it.key })
        assertEquals(listOf("bill:142", "yimu:45"),
            app.billPage(PickerFilter.ALL, "咖啡", 1, 1000L).rows.map { it.key })
        assertTrue(app.billPage(PickerFilter.LOCAL, "子单", 1, 1000L).rows.isEmpty())
    }
}
