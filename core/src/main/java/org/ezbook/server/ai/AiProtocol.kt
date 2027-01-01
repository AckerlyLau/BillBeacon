/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.ai

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.ezbook.server.log.credentialField
import org.ezbook.server.settings.SettingUtils

enum class AiProtocol(val id: String) {
    OPENAI_CHAT("openai_chat"),
    OPENAI_RESPONSES("openai_responses"),
    GEMINI("gemini"),
    ANTHROPIC("anthropic");

    val defaultBaseUrl: String get() = when (this) {
        OPENAI_CHAT, OPENAI_RESPONSES -> "https://api.openai.com/v1"
        GEMINI -> "https://generativelanguage.googleapis.com/v1beta"
        ANTHROPIC -> "https://api.anthropic.com"
    }

    companion object {
        /** 旧的 OpenAI 兼容厂商名称也统一落到 Chat。具体默认地址只在升级档案时补。 */
        fun from(value: String): AiProtocol = when (value.trim().lowercase()) {
            "gemini", "google gemini" -> GEMINI
            "anthropic", "claude", "anthropic claude" -> ANTHROPIC
            "openai_responses", "responses" -> OPENAI_RESPONSES
            else -> OPENAI_CHAT
        }
    }
}

/** 仅公开元数据，密钥由宿主在请求开始时配对提供。 */
data class AiModelProfile(
    val id: String, val name: String, val protocol: AiProtocol, val baseUrl: String, val model: String,
    val budget: AiBudgetConfig? = null,
)

/** 由应用启动入口安装。只保留提供者，不另行缓存密钥。 */
internal object AiRuntime {
    @Volatile var secrets: (() -> Collection<String>)? = null
    @Volatile var active: (() -> Pair<AiModelProfile, String>?)? = null
    @Volatile var assistant: (() -> Pair<AiModelProfile, String>?)? = null
    @Volatile var noticeHandler: ((String, String) -> Unit)? = null
    fun registeredSecrets() = secrets?.invoke().orEmpty()

    fun notify(profileId: String, code: String) {
        try {
            noticeHandler?.invoke(profileId, code)
        } catch (_: Exception) {
            // 通知失败不影响已完成的请求，也不向日志传递回调异常。
        }
    }
}

internal class AiTarget(val profile: AiModelProfile, val key: String) {
    val protocol get() = profile.protocol
    val model get() = profile.model
    val endpoint by lazy { AiEndpoint(protocol, profile.baseUrl) }
}

/** 每轮只读一次宿主快照，避免切换档案时把另一档案的密钥发给旧端点。 */
internal suspend fun activeAiTarget(): AiTarget {
    AiRuntime.active?.invoke()?.let { (profile, key) -> return AiTarget(profile, key.trim()) }
    val provider = SettingUtils.apiProvider()
    val uri = SettingUtils.apiUri("")
    val profile = AiModelProfile("", provider.trim(), AiProtocol.from(provider), uri.trim(), SettingUtils.apiModel("").trim())
    return AiTarget(profile, SettingUtils.boundApiKey(provider, uri).trim())
}

private val version = Regex("""v\d+(?:\.\d+)?(?:beta\d*|alpha\d*)?""")
private val geminiModel = Regex("""[a-zA-Z0-9_.-]+""")

/** 只替换路径。目录、模型详情、单轮及流式请求共用相同网关前缀和非敏感查询参数。 */
internal class AiEndpoint(private val protocol: AiProtocol, baseUrl: String) {
    private val base = requireNotNull(baseUrl.trim().toHttpUrlOrNull()).also { require(it.safeAiUrl()) }
    private val suffix = when (protocol) {
        AiProtocol.OPENAI_CHAT -> "/chat/completions"
        AiProtocol.OPENAI_RESPONSES -> "/responses"
        AiProtocol.GEMINI -> ""
        AiProtocol.ANTHROPIC -> "/messages"
    }
    private val root: String

    init {
        val path = base.encodedPath.trimEnd('/')
        val gemini = protocol == AiProtocol.GEMINI
        val prefix = if (gemini) path.substringBefore("/models/").removeSuffix("/models") else path.removeSuffix(suffix)
        root = when {
            prefix != path || version.matches(prefix.substringAfterLast('/')) -> prefix
            gemini -> "$prefix/v1beta"
            protocol != AiProtocol.ANTHROPIC && (prefix.endsWith("/openai") || "/openai/deployments/" in prefix) -> prefix
            else -> "$prefix/v1"
        }
    }

    private fun path(tail: String) = base.newBuilder().encodedPath(root + tail).apply {
        if (protocol == AiProtocol.GEMINI) removeAllQueryParameters("alt")
    }

    fun models(): HttpUrl = path("/models").build()

    fun completion(model: String, stream: Boolean): HttpUrl {
        require(model.isNotBlank() && model.length < 300)
        if (protocol != AiProtocol.GEMINI) return path(suffix).build()
        val name = model.removePrefix("models/")
        require(name.matches(geminiModel))
        val method = if (stream) "streamGenerateContent" else "generateContent"
        return path("/models/$name:$method").apply {
            if (stream) addQueryParameter("alt", "sse")
        }.build()
    }
}

internal fun HttpUrl.safeAiUrl() = username.isEmpty() && password.isEmpty() && fragment == null &&
    queryParameterNames.none { credentialField(it) || it.lowercase() in setOf("key", "auth", "pwd", "signature") }
