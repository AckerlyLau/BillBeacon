/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.settings

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.ezbook.server.constant.Setting

/** Room 事务成功后，将本次变更的采集项同步交给宿主，不依赖页面或进程重启。 */
object CaptureConfigMirror {
    val keys = setOf(Setting.DATA_FILTER, Setting.DATA_FILTER_BLACKLIST, Setting.LISTENER_APP_LIST, Setting.NOTE_FORMAT)

    // 启动同步、旧的单键异步任务和审批事务共用一个顺序。试跑期间不持锁。
    private val commits = Mutex()

    suspend fun <T> serialized(block: suspend () -> T): T = commits.withLock { block() }

    @Volatile private var write: ((Map<String, String>) -> Unit)? = null

    fun install(receiver: ((Map<String, String>) -> Unit)?) {
        write = receiver
    }

    fun publish(values: Map<String, String>) {
        require(keys.containsAll(values.keys))
        if (values.isNotEmpty()) write?.invoke(values)
    }
}
