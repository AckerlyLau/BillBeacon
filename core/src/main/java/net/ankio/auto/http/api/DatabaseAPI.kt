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

package net.ankio.auto.http.api

import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.ezbook.server.db.Db
import org.ezbook.server.runtime.CoreRuntime
import org.ezbook.server.tools.runCatchingExceptCancel

object DatabaseAPI {
    // Backup needs the failure type. Avoid host logging here: preference installation closes MMKV.
    suspend fun exportSnapshot(targetFile: File) = withContext(Dispatchers.IO) {
        Db.export(CoreRuntime.application, targetFile)
    }

    suspend fun restoreSnapshot(sourceFile: File, installPreferences: () -> Unit) =
        Db.import(CoreRuntime.application, sourceFile, installPreferences)

    suspend fun export(targetFile: File): Boolean =
        runCatchingExceptCancel { exportSnapshot(targetFile) }.isSuccess

    suspend fun import(sourceFile: File, installPreferences: () -> Unit = {}): Boolean =
        runCatchingExceptCancel { restoreSnapshot(sourceFile, installPreferences) }.isSuccess

    suspend fun clear() = withContext(Dispatchers.IO) {
        Db.clear(CoreRuntime.application)
    }
}
