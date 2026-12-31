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

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.ezbook.server.constant.LogLevel
import org.ezbook.server.db.model.LogModel
import org.ezbook.server.tools.runCatchingExceptCancel

import org.ezbook.server.db.Db
import org.ezbook.server.platform.CoreProcess

object LogAPI {
    // 导出时固定自增 ID 上限，并推迟旧行清理。新日志仍可入库，文件写入期间无需锁住整个数据库。
    private val cleanupMutex = Mutex()
    private val writeMutex = Mutex()

    suspend fun <T> withExportSnapshot(export: suspend (maxId: Int) -> T): T = cleanupMutex.withLock {
        export(Db.get().logDao().latestId())
    }

    suspend fun countThrough(maxId: Int): Int = Db.get().logDao().countThrough(maxId)

    // 日志缓冲队列
    private val buffer = mutableListOf<LogModel>()
    private var lastFlushTime = System.currentTimeMillis()
    private var pending: Job? = null
    // takeAllLocked 先卸下计时器再执行 IO，关库前也要等待这段已经开始的发送。
    private val timers = mutableSetOf<Job>()

    suspend fun resetForTest() {
        val jobs = synchronized(buffer) {
            buffer.clear()
            lastFlushTime = System.currentTimeMillis()
            pending = null
            timers.toList()
        }
        jobs.forEach { it.cancel() }
        jobs.forEach { it.join() }
    }

    // 批量发送参数：达到50条或超过3秒则发送
    private const val BATCH_SIZE = 50
    private const val FLUSH_INTERVAL = 3000L

    /**
     * 添加日志
     */
    suspend fun add(level: LogLevel, app: String, location: String, message: String) = withContext(Dispatchers.IO) {
        val log = LogModel(level = level, app = app, location = location, message = message)
        add(logModel = log)
    }

    /**
     * 添加日志（支持批量缓冲）
     * 当缓冲区达到BATCH_SIZE或距离上次发送超过FLUSH_INTERVAL时自动批量发送
     */
    suspend fun add(logModel: LogModel) = withContext(Dispatchers.IO) {
        val flushNow = synchronized(buffer) {
            buffer.add(logModel)
            val full = buffer.size >= BATCH_SIZE || System.currentTimeMillis() - lastFlushTime > FLUSH_INTERVAL
            if (!full && pending == null) {
                pending = CoreProcess.scope.launch {
                    delay(FLUSH_INTERVAL)
                    send(coroutineContext[Job])
                }.also { job ->
                    timers.add(job)
                    job.invokeOnCompletion { synchronized(buffer) { timers.remove(job) } }
                }
            }
            full
        }
        if (flushNow) send()
    }

    suspend fun flush() = withContext(Dispatchers.IO) { send() }

    private fun takeAllLocked(timer: Job? = null): List<LogModel> {
        if (timer != null && pending !== timer) return emptyList()
        if (pending !== timer) pending?.cancel()
        pending = null
        val snapshot = buffer.toList()
        buffer.clear()
        lastFlushTime = System.currentTimeMillis()
        return snapshot
    }

    // 先拿写锁再取快照，防止 clear 后被较早的延时批次写回。
    private suspend fun send(timer: Job? = null) {
        val dao = writeMutex.withLock {
            val logs = synchronized(buffer) { takeAllLocked(timer) }
            if (logs.isEmpty()) return
            runCatchingExceptCancel {
                Db.get().logDao().also { it.insert(logs) }
            }.onFailure { Log.e("LogAPI", "Failed to store logs") }.getOrNull()
        } ?: return
        runCatchingExceptCancel {
            cleanupMutex.withLock { dao.clearOld() }
        }.onFailure { Log.e("LogAPI", "Failed to prune logs") }
    }

    suspend fun list(
        page: Int = 1, limit: Int = 10, appFilter: String = "", levelFilter: List<String> = emptyList(),
        maxId: Int = Int.MAX_VALUE,
    ): List<LogModel> = coreCall(emptyList()) {
        val validPage = page.coerceAtLeast(1)
        val validLimit = limit.coerceIn(1, 1000)
        val offset = (validPage - 1).toLong() * validLimit
        if (offset > Int.MAX_VALUE) return@coreCall emptyList()
        Db.get().logDao().loadPage(validLimit, offset.toInt(), appFilter, levelFilter.ifEmpty { null }, maxId)
    }

    suspend fun getApps(): List<String> = coreCall(emptyList()) { Db.get().logDao().getApps() }

    suspend fun clear() = coreCall(Unit) {
        cleanupMutex.withLock {
            writeMutex.withLock {
                synchronized(buffer) { takeAllLocked() }
                Db.get().logDao().clear()
            }
        }
    }
}
