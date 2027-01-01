/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.utils

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.ezbook.server.ai.AiBudgetConfig
import org.ezbook.server.ai.AiBudgetPeriod
import org.ezbook.server.ai.AiModelProfile
import org.ezbook.server.ai.AiProtocol
import org.ezbook.server.log.redactSensitiveFields

/** Explicit portable format. Neither enum names nor obfuscated JVM field names enter backups. */
internal object AiProfiles {
    fun encode(profiles: List<AiModelProfile>): String = JsonArray().apply {
        profiles.forEach { p ->
            add(JsonObject().apply {
                addProperty("id", p.id)
                addProperty("name", p.name)
                addProperty("protocol", p.protocol.id)
                addProperty("baseUrl", p.baseUrl)
                addProperty("model", p.model)
                p.budget?.normalized()?.let { add("budget", it.encode()) }
            })
        }
    }.toString()

    fun decode(value: String): List<AiModelProfile> {
        val items = runCatching { JsonParser.parseString(value).asJsonArray }.getOrNull() ?: return emptyList()
        return items.mapNotNull { item ->
            runCatching {
                val row = item.asJsonObject
                AiModelProfile(
                    row["id"].asString, row["name"].asString, AiProtocol.from(row["protocol"].asString),
                    cleanEndpoint(row["baseUrl"].asString), row["model"].asString,
                    row["budget"]?.takeIf { it.isJsonObject }?.asJsonObject?.decodeBudget(),
                ).takeIf { it.id.isNotBlank() && it.safeMetadata() }
            }.getOrNull()
        }.distinctBy { it.id }
    }

    private fun AiBudgetConfig.encode() = JsonObject().also { row ->
        inputPricePerMillion?.let { row.addProperty("inputPricePerMillion", it) }
        outputPricePerMillion?.let { row.addProperty("outputPricePerMillion", it) }
        cachedInputPricePerMillion?.let { row.addProperty("cachedInputPricePerMillion", it) }
        row.addProperty("currency", currency)
        row.addProperty("period", period.id)
        limitAmount?.let { row.addProperty("limitAmount", it) }
        row.addProperty("warningPercent", warningPercent)
        row.addProperty("pauseBackgroundOnLimit", pauseBackgroundOnLimit)
    }

    private fun JsonObject.decodeBudget(): AiBudgetConfig {
        fun field(key: String) = get(key)?.takeIf { it.isJsonPrimitive }?.asString
        return AiBudgetConfig(
            inputPricePerMillion = field("inputPricePerMillion")?.toDoubleOrNull(),
            outputPricePerMillion = field("outputPricePerMillion")?.toDoubleOrNull(),
            cachedInputPricePerMillion = field("cachedInputPricePerMillion")?.toDoubleOrNull(),
            currency = field("currency") ?: "CNY",
            period = AiBudgetPeriod.from(field("period").orEmpty()),
            limitAmount = field("limitAmount")?.toDoubleOrNull(),
            warningPercent = field("warningPercent")?.toIntOrNull() ?: 80,
            pauseBackgroundOnLimit = field("pauseBackgroundOnLimit")?.toBooleanStrictOrNull() == true,
        ).normalized()
    }

    fun keys(value: String): Map<String, String> {
        val entries = runCatching { JsonParser.parseString(value).asJsonObject }.getOrNull() ?: return emptyMap()
        return entries.entrySet().filter { it.value.isJsonPrimitive && it.value.asJsonPrimitive.isString }
            .associate { it.key to it.value.asString }
    }

    private val sensitive = Regex("(?i)(authorization|auth|key|pwd|signature|.*(?:token|password|passwd|secret|api[_ +\\-]*key))")

    /** Clean old settings before showing or copying them. New edits with embedded auth are rejected. */
    fun cleanEndpoint(raw: String): String {
        val value = raw.trim()
        val url = value.toHttpUrlOrNull() ?: return value.substringBefore('?').substringBefore('#').takeUnless {
            '@' in it || redactSensitiveFields(it, false) != it
        }.orEmpty()
        val privateNames = url.queryParameterNames.filter { sensitive.matches(it) }
        val clean = if (privateNames.isEmpty() && url.username.isEmpty() && url.password.isEmpty() && url.fragment == null)
            value
        else url.newBuilder().username("").password("").fragment(null).apply {
            privateNames.forEach { removeAllQueryParameters(it) }
        }.build().toString()
        return clean.takeIf { redactSensitiveFields(it, false) == it }.orEmpty()
    }

    enum class EndpointError { INVALID_FORMAT, CONTAINS_SECRET }

    /** 区分地址格式错误与夹带凭据，不再把填错的地址误报成未填写。 */
    fun endpointError(raw: String): EndpointError? {
        val value = raw.trim()
        val url = value.toHttpUrlOrNull() ?: return EndpointError.INVALID_FORMAT
        val hasSecret = url.username.isNotEmpty() || url.password.isNotEmpty() ||
            url.queryParameterNames.any { sensitive.matches(it) } ||
            redactSensitiveFields(value, false) != value
        if (hasSecret) return EndpointError.CONTAINS_SECRET
        if (url.fragment != null) return EndpointError.INVALID_FORMAT
        return null
    }

    fun validEndpoint(value: String) = endpointError(value) == null

    fun legacyKey(raw: String): String {
        val url = raw.toHttpUrlOrNull() ?: return ""
        val slot = url.queryParameterNames.firstOrNull { sensitive.matches(it) } ?: return ""
        return url.queryParameter(slot).orEmpty()
    }

    /** These are migration defaults only. New profiles always require an explicit server. */
    fun legacyBase(provider: String, raw: String): String {
        val old = cleanEndpoint(raw)
        val vendor = provider.trim().lowercase()
        if (vendor in setOf("智谱清言", "智谱", "zhipu", "bigmodel", "glm") &&
            (raw.isBlank() || old.trimEnd('/') == "https://open.bigmodel.cn/api")
        ) return "https://open.bigmodel.cn/api/paas/v4"
        if (raw.isNotBlank()) return old
        return when (vendor) {
            "deepseek" -> "https://api.deepseek.com"
            "chatgpt", "openai" -> "https://api.openai.com"
            "kimi", "moonshot" -> "https://api.moonshot.cn"
            "openrouter" -> "https://openrouter.ai/api"
            "qwen", "通义", "通义千问" -> "https://dashscope.aliyuncs.com/compatible-mode"
            "siliconflow", "硅基流动" -> "https://api.siliconflow.cn"
            "mimo", "小米 mimo", "小米mimo" -> "https://api.xiaomimimo.com"
            "doubao", "豆包" -> "https://ark.cn-beijing.volces.com/api/v3"
            "minimax" -> "https://api.minimaxi.com/v1"
            "step", "阶跃星辰" -> "https://api.stepfun.com/v1"
            "yi", "零一万物" -> "https://api.lingyiwanwu.com/v1"
            "baichuan", "百川智能" -> "https://api.baichuan-ai.com/v1"
            "mistral" -> "https://api.mistral.ai/v1"
            "groq" -> "https://api.groq.com/openai/v1"
            "together", "together ai" -> "https://api.together.xyz/v1"
            "github", "github models" -> "https://models.inference.ai.azure.com"
            "nvidia", "nvidia nim" -> "https://integrate.api.nvidia.com/v1"
            "ollama", "自定义", "custom" -> "http://127.0.0.1:11434/v1"
            "lmstudio", "lm studio" -> "http://127.0.0.1:1234/v1"
            "gemini", "google gemini" -> "https://generativelanguage.googleapis.com/v1beta"
            "anthropic", "anthropic claude", "claude" -> "https://api.anthropic.com"
            else -> ""
        }
    }
}

internal fun AiModelProfile.safeMetadata(secrets: Collection<String> = emptyList()) =
    listOf(id, name, baseUrl, model).all { redactSensitiveFields(it, false, secrets) == it }
