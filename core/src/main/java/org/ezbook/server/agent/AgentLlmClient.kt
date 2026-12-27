package org.ezbook.server.agent

import com.google.gson.JsonObject
import org.ezbook.server.ai.AiFailure
import org.ezbook.server.log.ServerLog
import org.ezbook.server.ai.AiHttp
import org.ezbook.server.ai.AiHttp.execute
import org.ezbook.server.ai.AiHttp.MAX_RESPONSE
import com.google.gson.JsonParser
import okhttp3.HttpUrl
import java.util.Collections
import com.google.gson.JsonStreamParser
import okio.BufferedSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

sealed interface AgentDelta {
    data class Thinking(val text: String) : AgentDelta
    data class Text(val text: String) : AgentDelta
    data object Finished : AgentDelta
}

class AgentLlmClient(
    val profile: AgentProfile,
    internal val capabilities: AgentCapabilities = AgentCapabilities(),
) {
    private companion object {
        val noStreamOptions = Collections.synchronizedSet(linkedSetOf<String>())
    }

    /** 探测只让模型返回一个无参数工具请求；不执行工具、不发送任何真实目录。 */
    suspend fun probe(): Boolean {
        val messages = listOf(Turn("user", "Call list_catalog with empty arguments now."))
        val reply = ModelReply(profile.thinking)
        val supported = try {
            stream(messages, true, reply).collect {}
            reply.calls.any { it.name == "list_catalog" }
        } catch (e: AiFailure) {
            if (e.code != "tools_unsupported") throw e
            stream(messages, false, ModelReply(profile.thinking)).collect {}
            false
        }
        capabilities.record(profile, supported)
        return supported
    }

    fun stream(prompt: String, native: Boolean = profile.mode != "react"): Flow<AgentDelta> =
        stream(listOf(Turn("user", prompt)), native, ModelReply(profile.thinking))

    private val id by lazy { profile.cacheId() }

    private fun request(url: HttpUrl) = AiHttp.request(url, profile.key, profile.gemini)

    suspend fun fetchModelLimits(): ModelLimitsResult {
        val urls = try { profile.modelUrls() } catch (_: IllegalArgumentException) { emptyList() }
        for ((index, url) in urls.withIndex()) {
            try {
                val result = execute(request(url).header("Accept", "application/json").build()) { response ->
                    if (!response.isSuccessful) return@execute null
                    val source = requireNotNull(response.body).source()
                    if (source.request(MAX_RESPONSE + 1)) return@execute null
                    JsonParser.parseString(source.readUtf8()).limits(profile.model, listing = index > 0)
                }
                if (result != null) return result
            } catch (_: AiFailure) {
                // 端点可能只支持模型目录，后续继续尝试。取消由调用方协程接管。
            } catch (_: IllegalArgumentException) {
                break
            }
        }
        return estimatedLimits(profile.model)
    }

    internal fun stream(turns: List<Turn>, native: Boolean, reply: ModelReply): Flow<AgentDelta> =
        stream(profile.request(turns, native), native, reply)

    internal fun stream(payload: JsonObject, native: Boolean, reply: ModelReply): Flow<AgentDelta> = channelFlow {
        val builder = try {
            request(profile.url()).header("Accept", "text/event-stream, application/json")
        } catch (_: IllegalArgumentException) {
            throw AiFailure("configuration")
        }
        if (!profile.gemini && id in noStreamOptions) payload.remove("stream_options")
        fun emit(delta: AgentDelta) {
            if (trySendBlocking(delta).isFailure) throw CancellationException()
        }
        while (true) {
            val post = builder.post(payload.toString().toRequestBody("application/json".toMediaType())).build()
            try {
                execute(post) { res ->
                    if (!res.isSuccessful) throw failure(res, native, payload.has("stream_options"))
                    val source = requireNotNull(res.body).source()
                    if (res.header("Content-Type").orEmpty().contains("text/event-stream", true) ||
                        res.peekBody(1).string() in listOf("d", ":")) {
                        readEvents(source, MAX_RESPONSE, reply, ::emit)
                    } else {
                        if (source.request(MAX_RESPONSE + 1)) throw AiFailure("limit")
                        reply.frame(JsonParser.parseString(source.readUtf8()).asJsonObject, ::emit)
                    }
                    reply.finish(::emit)
                }
                break
            } catch (e: AiFailure) {
                if (e.code != "stream_options" || payload.remove("stream_options") == null) {
                    if (e.code !in setOf("tools_unsupported", "context_overflow")) {
                        ServerLog.w("AI chat: ${e.message}")
                    }
                    throw e
                }
                synchronized(noStreamOptions) {
                    noStreamOptions.add(id)
                    if (noStreamOptions.size > 64) noStreamOptions.remove(noStreamOptions.first())
                }
            }
        }
    }

    private fun failure(res: Response, native: Boolean, streamOptions: Boolean): AiFailure {
        val httpError = AiFailure("http_${res.code}")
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
    private fun readEvents(source: BufferedSource, max: Long, reply: ModelReply, emit: (AgentDelta) -> Unit) {
        var remaining = max
        val data = StringBuilder()
        fun dispatch() {
            if (data.isBlank()) return
            // 兼容部分网关将多个完整 JSON 帧连续发送而省略空行的情况。
            val frames = JsonStreamParser(data.toString())
            data.clear()
            while (frames.hasNext()) reply.frame(frames.next().asJsonObject, emit)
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
            } else if (line.startsWith("data:")) {
                val value = line.substringAfter(':').removePrefix(" ")
                if (value.trim() == "[DONE]") break
                data.append(value).append('\n')
            }
        }
        dispatch()
    }
}
