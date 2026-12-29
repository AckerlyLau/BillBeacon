package org.ezbook.server.agent

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import okhttp3.HttpUrl
import org.ezbook.server.ai.AiModelProfile
import org.ezbook.server.ai.AiProtocol
import org.ezbook.server.ai.AiTarget
import org.ezbook.server.ai.activeAiTarget
import org.ezbook.server.constant.DefaultData
import java.security.MessageDigest

class AgentOptions(
    val custom: Boolean = false,
    val provider: String = "",
    val uri: String = "",
    val key: String = "",
    val model: String = "",
    val temperature: String = "0.2",
    val thinking: Boolean = true,
    val mode: String = "auto",
    val contextLength: Int = DefaultData.AGENT_CONTEXT_LENGTH,
    val maxOutputTokens: Int = DefaultData.AGENT_MAX_OUTPUT_TOKENS,
    val compactThreshold: Int = DefaultData.AGENT_COMPACT_THRESHOLD,
    val extraInstructions: String = "",
)

class AgentProfile(
    val provider: String, val endpoint: String, internal val key: String, val model: String,
    val custom: Boolean = false, val temperature: Double = 0.2,
    val thinking: Boolean = true, val mode: String = "auto",
    val contextLength: Int = DefaultData.AGENT_CONTEXT_LENGTH,
    val maxOutputTokens: Int = DefaultData.AGENT_MAX_OUTPUT_TOKENS,
    val compactThreshold: Int = DefaultData.AGENT_COMPACT_THRESHOLD,
    val profileId: String = "",
    val extraInstructions: String = "",
    profile: AiModelProfile? = null,
) {
    internal val outputLimit = maxOutputTokens.takeIf { it in 1 until contextLength }
    val maxOutputReserve = outputReserve(contextLength, maxOutputTokens)
    val compactTriggerTokens = compactTriggerTokens(contextLength, maxOutputTokens, compactThreshold)

    val protocol = AiProtocol.from(provider)
    val gemini get() = protocol == AiProtocol.GEMINI
    internal val target = AiTarget(profile ?: AiModelProfile(profileId, "", protocol, endpoint, model), key)
    internal val address get() = target.endpoint
    internal fun url(): HttpUrl = address.completion(model, stream = true)

    internal fun cacheId(): String {
        val input = "${protocol.id}\n${url()}\n$model".toByteArray()
        return MessageDigest.getInstance("SHA-256").digest(input).joinToString("") { "%02x".format(it) }
    }
}

private fun outputReserve(contextLength: Int, maxOutputTokens: Int): Int =
    maxOutputTokens.takeIf { it in 1 until contextLength } ?: minOf(8192, contextLength / 4).coerceAtLeast(256)

fun compactTriggerTokens(contextLength: Int, maxOutputTokens: Int, compactThreshold: Int): Int {
    val available = contextLength.toLong() - outputReserve(contextLength, maxOutputTokens)
    return (available * compactThreshold / 100L).coerceIn(1024L, Int.MAX_VALUE.toLong()).toInt()
}

object AgentProfileResolver {
    suspend fun resolve(
        options: AgentOptions = AgentOptions(),
        selected: Pair<AiModelProfile, String>? = null,
    ): AgentProfile {
        // 使用宿主已配对的档案与凭据。没有档案时仍支持旧版共享配置和独立草稿。
        val current = selected?.let { (profile, key) -> AiTarget(profile, key) }
            ?: if (options.custom) null else activeAiTarget()
        val profile = current?.profile
        return AgentProfile(
            profile?.protocol?.id ?: AiProtocol.from(options.provider).id,
            (profile?.baseUrl ?: options.uri).trim(),
            (current?.key ?: options.key).trim(),
            (profile?.model ?: options.model).trim(),
            options.custom, options.temperature.toDoubleOrNull()?.takeIf { it in 0.0..1.5 } ?: 0.2,
            options.thinking, options.mode.takeIf { it in listOf("auto", "native", "react") } ?: "auto",
            options.contextLength.takeIf { it in 4096..2_000_000 } ?: DefaultData.AGENT_CONTEXT_LENGTH,
            options.maxOutputTokens,
            options.compactThreshold.takeIf { it in 50..95 } ?: DefaultData.AGENT_COMPACT_THRESHOLD,
            profileId = profile?.id.orEmpty(),
            extraInstructions = options.extraInstructions.ifBlank { "" },
            profile = profile,
        )
    }
}

/** 缓存只含端点与模型的摘要、能力布尔值。由宿主提供 MMKV 读写。 */
class AgentCapabilities(
    private val load: () -> String = { "" }, private val save: (String) -> Unit = {},
) {
    private fun entries() = runCatching { JsonParser.parseString(load()).asJsonObject }.getOrNull() ?: JsonObject()

    fun supports(profile: AgentProfile): Boolean? = entries()[profile.cacheId()]?.takeIf {
        it.isJsonPrimitive && it.asJsonPrimitive.isBoolean
    }?.asBoolean

    @Synchronized
    fun record(profile: AgentProfile, supported: Boolean) {
        val map = entries()
        map.addProperty(profile.cacheId(), supported)
        while (map.size() > 64) map.remove(map.keySet().first())
        save(map.toString())
    }
}
