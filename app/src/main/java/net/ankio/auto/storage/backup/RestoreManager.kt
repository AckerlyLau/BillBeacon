/*
 * Copyright (C) 2024 ankio(ankio@ankio.net)
 * Licensed under the Apache License, Version 3.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *         http://www.apache.org/licenses/LICENSE-3.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *   limitations under the License.
 */

package net.ankio.auto.storage.backup

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import net.ankio.auto.R
import net.ankio.auto.ui.utils.LoadingUtils
import java.io.File

class RestoreManager(private val context: Context) {
    suspend fun restoreFromLocal(uri: Uri, consumeCode: () -> String? = { null }): BackupResult<Unit> =
        restore(R.string.restore_preparing, consumeCode) { file ->
            val input = context.backupStep(R.string.restore_error_open_file) {
                checkNotNull(context.contentResolver.openInputStream(uri))
            }
            context.backupStep(R.string.restore_error_read_file) {
                input.use { source -> file.outputStream().use { source.copyTo(it) } }
            }
        }

    suspend fun restoreFromWebDAV(filename: String, consumeCode: () -> String? = { null }): BackupResult<Unit> =
        restore(R.string.restore_webdav, consumeCode) { file ->
            WebDAVManager().download(filename, file).getOrThrow()
        }

    private suspend fun restore(
        title: Int, consumeCode: () -> String?, copy: suspend (File) -> Unit
    ): BackupResult<Unit> = try {
        BackupGate.run(context) { workspace ->
            val loadingUtils = withContext(Dispatchers.Main.immediate) {
                runCatching { LoadingUtils(context) }.getOrNull()
            }
            val target = File(workspace, "restore.pk")
            try {
                loadingUtils?.show(title)
                copy(target)
                currentCoroutineContext().ensureActive()
                BackupFileManager(context).unpack(workspace, target, loadingUtils, consumeCode())
                BackupResult.Success(Unit)
            } finally {
                target.delete()
                if (!BackupGate.closed) loadingUtils?.close()
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        BackupResult.Failure(context.backupFailure(R.string.restore_archive_failed, e))
    }
}
