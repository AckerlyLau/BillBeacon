/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.storage.backup

import android.content.ContentProvider
import android.content.ContentValues
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import net.ankio.auto.exceptions.RestoreBackupException
import net.ankio.auto.testing.AppServerTestBase
import net.ankio.auto.testing.TestApp
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestApp::class)
class LocalBackupDocumentTest : AppServerTestBase() {
    private val authority = "example.test.backups"
    private val directory = DocumentsContract.buildTreeDocumentUri(authority, "backups")

    /** 文件名可能由提供方改写。只允许删除 createDocument 实际返回的 URI。 */
    class Documents : ContentProvider() {
        lateinit var created: Uri
        val deleted = mutableListOf<Uri>()
        override fun onCreate() = true
        override fun call(method: String, arg: String?, extras: Bundle?): Bundle = Bundle().apply {
            when (method) {
                "android:createDocument" -> putParcelable("uri", created)
                "android:deleteDocument" -> deleted.add(requireNotNull(extras?.getParcelable("uri", Uri::class.java)))
                else -> error(method)
            }
        }
        override fun getType(uri: Uri): String? = null
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
            selectionArgs: Array<out String>?, sortOrder: String?) = null
        override fun insert(uri: Uri, values: ContentValues?) = null
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    }

    @Test fun failedCloseDiscardsOnlyTheFreshFileAndKeepsTheLastGoodBackup() {
        val documents = Robolectric.buildContentProvider(Documents::class.java).create(authority).get()
        val good = DocumentsContract.buildDocumentUriUsingTree(directory, "good")
        val failed = DocumentsContract.buildDocumentUriUsingTree(directory, "interrupted")
        val resolver = shadowOf(app.contentResolver)
        val stored = ByteArrayOutputStream()
        resolver.registerOutputStreamSupplier(good) { stored }
        resolver.registerOutputStreamSupplier(failed) {
            object : ByteArrayOutputStream() {
                override fun close() = throw IOException("No space left")
            }
        }
        val file = app.cacheDir.resolve("archive.pk").apply { writeText("sample") }
        val manager = BackupManager(app)
        documents.created = good
        manager.saveToUserDirectory(file, "old.pk", directory)
        assertArrayEquals(file.readBytes(), stored.toByteArray())
        documents.created = failed
        assertThrows(RestoreBackupException::class.java) {
            manager.saveToUserDirectory(file, "new.pk", directory)
        }
        assertEquals(listOf(failed), documents.deleted)
    }
}
