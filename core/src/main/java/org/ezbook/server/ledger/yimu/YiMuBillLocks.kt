/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.ledger.yimu

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

/**
 * 只在登记/释放目标时同步。等待者可取消；无关账单不等待对方的网络或用户复核。
 * 需要逐步取得目标时总是本地父单在先，再一次认领所有已知远端 ID。
 * 同一流程的下层写操作复用已认领的目标（如保留两笔、无原单退款转普通同步）。
 */
internal object YiMuBillLocks {
    private class Held(val keys: Set<String>) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<Held>
    }

    private val active = mutableMapOf<String, CompletableDeferred<Unit>>()

    /** 被动刷新只在短事务内探测占用，不能持有数据库事务等待正在联网的写操作。 */
    fun isRemoteLocked(id: String): Boolean = synchronized(active) { "remote:$id" in active }

    suspend fun <T> run(
        localId: Long = 0, remoteIds: Collection<String> = emptyList(), logId: String = "",
        block: suspend () -> T,
    ): T = YiMuSyncBatch.run batch@{
        val held = coroutineContext[Held]?.keys.orEmpty()
        val missing = buildSet {
            if (localId > 0) add("local:$localId")
            for (id in remoteIds) if (id.isNotBlank()) add("remote:$id")
            if (logId.isNotBlank()) add("log:$logId")
        } - held
        if (missing.isEmpty()) return@batch block()

        val done = CompletableDeferred<Unit>()
        while (true) {
            coroutineContext.ensureActive()
            val busy = synchronized(active) {
                val owner = missing.firstNotNullOfOrNull { active[it] }
                if (owner == null) missing.forEach { active[it] = done }
                owner
            }
            if (busy == null) break
            busy.await()
        }
        try {
            withContext(Held(held + missing)) { block() }
        } finally {
            synchronized(active) { missing.forEach { active.remove(it) } }
            done.complete(Unit)
        }
    }
}
