/*
 * Copyright (C) 2025 ankio(ankio@ankio.net)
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

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.ankio.auto.R
import net.ankio.auto.autoApp
import net.ankio.auto.http.RequestsUtils
import net.ankio.auto.storage.Logger
import net.ankio.auto.utils.PrefManager
import okhttp3.Credentials
import okhttp3.HttpUrl
import org.ezbook.server.constant.Setting
import org.ezbook.server.tools.runCatchingExceptCancel
import java.io.File

class WebDAVManager {

    private val requestUtils = RequestsUtils()
    private val directory: HttpUrl
    private val backupUrl get() = directory.toString()

    init {
        val (url, user, password) = synchronized(PrefManager) {
            autoApp.backupStep(R.string.webdav_rebind_required) {
                check(!PrefManager.requiresRebind(Setting.WEBDAV_PASSWORD))
            }
            Triple(PrefManager.webdavUrl.trim(), PrefManager.webdavUser, PrefManager.webdavPassword)
        }
        directory = autoApp.backupStep(R.string.setting_webdav_config_incomplete) {
            requireNotNull(configuredHttpUrl(url)).newBuilder().addPathSegment("AutoAccounting").build()
        }
        if (user.isNotBlank() || password.isNotEmpty()) {
            requestUtils.addHeader("Authorization", Credentials.basic(user, password))
        }
    }

    private fun isArchive(name: String) =
        name.endsWith(".pk", ignoreCase = true) && '/' !in name && '\\' !in name

    private fun fileUrl(filename: String): String {
        require(isArchive(filename))
        return directory.newBuilder().addPathSegment(filename).build().toString()
    }

    suspend fun upload(file: File, filename: String): Result<Unit> = withContext(Dispatchers.IO) {

        runCatchingExceptCancel {
            autoApp.backupStep(R.string.webdav_mkcol_failed) {
                // WebDAV returns 405 when the collection already exists.
                requestUtils.mkcol(backupUrl).onFailure {
                    if ((it as? RequestsUtils.HttpException)?.code != 405) throw it
                }
            }
            autoApp.backupStep(R.string.webdav_put_failed) {
                requestUtils.put(fileUrl(filename), file).getOrThrow()
            }
            cleanupOldBackups(filename)
            Unit
        }
    }

    suspend fun download(filename: String, targetFile: File): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatchingExceptCancel {
                autoApp.backupStep(R.string.webdav_get_failed) {
                    requestUtils.download(fileUrl(filename), targetFile).getOrThrow()
                }
            }
        }

    suspend fun listBackups(): Result<List<String>> = withContext(Dispatchers.IO) {
        runCatchingExceptCancel {
            autoApp.backupStep(R.string.webdav_list_failed) {
                requestUtils.dir(backupUrl).getOrThrow().distinct().filter(::isArchive)
                    .sortedWith(backupOrder.reversed())
            }
        }
    }

    suspend fun listLatest(): Result<String?> = listBackups().map { it.firstOrNull(::isBackup) }

    /**
     * 清理旧备份，只保留用户配置数量的文件
     */
    private suspend fun cleanupOldBackups(created: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatchingExceptCancel {
            val keepCount = PrefManager.backupKeepCount.coerceAtLeast(1)
            val backupFiles = listBackups().getOrThrow().filter(::isBackup)
            if (created in backupFiles.take(keepCount) && backupFiles.size > keepCount) {
                val filesToDelete = backupFiles.drop(keepCount)
                Logger.d("清理WebDAV备份: 保留${keepCount}个，删除${filesToDelete.size}个旧文件")
                var deletedCount = 0
                filesToDelete.forEach { filename -> if (deleteFile(filename).isSuccess) deletedCount++ }
                Logger.d("清理完成: 成功删除${deletedCount}个文件")
            }
            Unit
        }.onFailure { Logger.w("清理旧备份失败") }
    }

    /**
     * 删除单个文件
     * @return 是否删除成功
     */
    private suspend fun deleteFile(filename: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatchingExceptCancel {
            requestUtils.delete(fileUrl(filename)).getOrThrow()
        }.map { Unit }.onFailure { Logger.w("WebDAV DELETE failed: ${it.javaClass.simpleName}") }
    }
}
