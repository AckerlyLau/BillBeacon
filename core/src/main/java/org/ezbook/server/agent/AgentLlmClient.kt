package org.ezbook.server.agent

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import okhttp3.HttpUrl
import org.ezbook.server.ai.AiFailure
import org.ezbook.server.ai.AiHttp
import org.ezbook.server.ai.AiHttp.MAX_RESPONSE
import org.ezbook.server.ai.AiHttp.execute
import org.ezbook.server.ai.AiWire
import org.ezbook.server.ai.ModelDelta
import org.ezbook.server.ai.ModelReply
import org.ezbook.server.ai.Turn

sealed interface AgentDelta {
    data class Thinking(val text: String) : AgentDelta
    data class Text(val text: String) : AgentDelta
    data object Finished : AgentDelta
}

class AgentLlmClient(
    val profile: AgentProfile,
    internal val capabilities: AgentCapabilities = AgentCapabilities(),
) {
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

    fun stream(prompt: String, native: Boolean = profile.mode != "react"): Flow<AgentDelta> {
        val context = ConversationContext(this, AgentPrivacy(profile.key, ""), emptyList(), "", prompt)
        return stream(context.payload(native), native, ModelReply(profile.thinking))
    }

    private val id by lazy { profile.cacheId() }

    private fun request(url: HttpUrl) = AiHttp.request(url, profile.key, profile.protocol)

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

    internal fun stream(payload: JsonObject, native: Boolean, reply: ModelReply): Flow<AgentDelta> =
        AiWire.exchange(profile.target, payload, reply, streaming = true, native = native, cacheId = id).map {
            when (it) {
                is ModelDelta.Thinking -> AgentDelta.Thinking(it.text)
                is ModelDelta.Text -> AgentDelta.Text(it.text)
                ModelDelta.Finished -> AgentDelta.Finished
            }
        }
}
