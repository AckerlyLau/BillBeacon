/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.http

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Response

/** 从连接到消费响应体期间都将取消传给 OkHttp，不把未关闭的流传出 IO 线程。 */
internal suspend fun <T> Call.consumeResponse(read: (Response) -> T): T = withContext(Dispatchers.IO) {
    suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { cancel() }
        if (continuation.isActive) continuation.resumeWith(runCatching { execute().use(read) })
    }
}
