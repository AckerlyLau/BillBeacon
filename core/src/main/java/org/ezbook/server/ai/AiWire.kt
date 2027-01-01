/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.ai

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonStreamParser
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Collections
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSource
import org.ezbook.server.ai.AiHttp.MAX_RESPONSE
import org.ezbook.server.ai.AiHttp.execute
import org.ezbook.server.log.ServerLog

internal object AiWire {
    private val noStreamOptions = Collections.synchronizedSet(linkedSetOf<String>())

    private fun retryDelay(header: String?, attempt: Int, now: () -> Long): Long {
        val value = header?.trim()
        value?.toLongOrNull()?.takeIf { it >= 0 }?.let { return it.coerceAtMost(15) * 1_000 }
        if (!value.isNullOrEmpty()) {
            try {
                val until = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME)
                return (until.toInstant().toEpochMilli() - now()).coerceIn(0, 15_000)
            } catch (_: DateTimeParseException) {
                // 无效 Retry-After 与未提供时使用同一退避策略。
            }
        }
        return (1_000L shl attempt) + Random.nextLong(251)
    }

    /** 共享请求和解码通道。单轮不经过工具调度、历史压缩或能力探测。 */
    fun exchange(
        target: AiTarget, payload: JsonObject, reply: ModelReply, streaming: Boolean,
        native: Boolean = false, cacheId: String? = null,
        now: () -> Long = System::currentTimeMillis, pause: suspend (Long) -> Unit = { delay(it) },
    ): Flow<ModelDelta> = channelFlow {
        val builder = try {
            AiHttp.request(target.endpoint.completion(target.model, streaming), target.key, target.protocol)
                .header("Accept", if (streaming) "text/event-stream, application/json" else "application/json")
        } catch (_: IllegalArgumentException) {
            throw AiFailure("configuration")
        }
        if (cacheId != null && payload.has("stream_options") && cacheId in noStreamOptions) payload.remove("stream_options")
        fun emit(delta: ModelDelta) {
            if (delta == ModelDelta.Finished) AiUsageLedger.record(target.profile, reply.usage)
            if (trySendBlocking(delta).isFailure) throw CancellationException()
        }
        var retries = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            val post = builder.post(payload.toString().toRequestBody("application/json".toMediaType())).build()
            try {
                val wait = execute<Long?>(post) { res ->
                    if (!res.isSuccessful) {
                        val failure = failure(res, native, payload.has("stream_options"))
                        if (failure.code == "http_429" && !reply.hasOutput && retries < 3) {
                            return@execute retryDelay(res.header("Retry-After"), retries, now)
                        }
                        throw failure
                    }
                    try {
                        readReply(res, reply, ::emit)
                    } catch (failure: AiFailure) {
                        // 达到输出上限等情况没有 Finished，但服务商已经给出本次用量。
                        reply.usage?.let { AiUsageLedger.record(target.profile, it) }
                        throw failure
                    }
                    null
                }
                if (wait == null) break
                retries++
                pause(wait)
            } catch (e: AiFailure) {
                if (e.code != "stream_options" || reply.hasOutput || payload.remove("stream_options") == null) {
                    if (cacheId != null && e.code !in setOf("tools_unsupported", "context_overflow")) {
                        ServerLog.w("AI chat: code=${e.code} ${e.message}")
                    }
                    throw e
                }
                if (cacheId != null) synchronized(noStreamOptions) {
                    noStreamOptions.add(cacheId)
                    if (noStreamOptions.size > 64) noStreamOptions.remove(noStreamOptions.first())
                }
            }
        }
    }

    private fun readReply(res: Response, reply: ModelReply, emit: (ModelDelta) -> Unit) {
        val source = requireNotNull(res.body).source()
        if (res.header("Content-Type").orEmpty().contains("text/event-stream", true) ||
            res.peekBody(1).string() in listOf("d", ":", "e")) {
            readEvents(source, MAX_RESPONSE, reply, emit)
        } else {
            if (source.request(MAX_RESPONSE + 1)) throw AiFailure("limit")
            reply.frame(JsonParser.parseString(source.readUtf8()).asJsonObject, emit)
        }
        reply.finish(emit)
    }

    private fun failure(res: Response, native: Boolean, streamOptions: Boolean): AiFailure {
        val httpError = AiFailure.http(res)
        if (res.code !in listOf(400, 413, 422)) return httpError
        val error = res.peekBody(32_768).string().lowercase()
        if (res.code != 422 && listOf("context_length_exceeded", "maximum context length", "too many tokens",
                "exceeds the maximum", "prompt is too long", "request too large", "context window exceeded",
                "上下文长度超限", "超出最大上下文").any { it in error }) return AiFailure("context_overflow")
        if (res.code == 413) return httpError
        if (streamOptions && ("stream_options" in error || "include_usage" in error)) return AiFailure("stream_options")
        val unsupported = ("tool" in error || "function" in error || "工具" in error || "函数" in error) &&
            listOf("unsupported", "not support", "not available", "not allowed", "unknown",
                "not permitted", "doesn't support", "unrecognized", "不支持", "not implemented",
                "not enabled", "cannot use", "does not accept", "not compatible").any { it in error }
        return if (native && unsupported) AiFailure("tools_unsupported") else httpError
    }

    /** SSE 以空行分隔事件。同一个事件中的 data 行先拼合，不能把内层对象的右括号当成事件边界。 */
    private fun readEvents(source: BufferedSource, max: Long, reply: ModelReply, emit: (ModelDelta) -> Unit) {
        var remaining = max
        val data = StringBuilder()
        var event = ""
        fun dispatch() {
            val type = event
            event = ""
            if (data.isBlank()) return
            // 兼容部分网关将多个完整 JSON 帧连续发送而省略空行的情况。
            val frames = JsonStreamParser(data.toString())
            data.clear()
            while (frames.hasNext()) {
                val element = frames.next()
                if (!element.isJsonObject) continue
                val frame = element.asJsonObject
                if (type.isNotBlank() && !frame.has("type")) frame.addProperty("type", type)
                reply.frame(frame, emit)
            }
        }

        while (!source.exhausted()) {
            // 只向前探测剩余字节预算。EOF 可结束最后一行，不能无界读取长行。
            val end = source.indexOf('\n'.code.toByte(), 0L, remaining + 1)
            val bytes = if (end == -1L) source.buffer.size else end + 1
            if (bytes > remaining) throw AiFailure("limit")
            val raw = source.readUtf8Line() ?: break
            val line = if (remaining == max) raw.removePrefix("\uFEFF") else raw
            remaining -= bytes
            if (line.isBlank()) {
                dispatch()
            } else if (line.startsWith("event:")) {
                event = line.substringAfter(':').trim()
            } else if (line.startsWith("data:")) {
                val value = line.substringAfter(':').removePrefix(" ")
                if (value.trim() == "[DONE]") break
                data.append(value).append('\n')
            }
        }
        dispatch()
    }
}
