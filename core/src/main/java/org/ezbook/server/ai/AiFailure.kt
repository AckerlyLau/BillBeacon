/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.ai

import com.google.gson.JsonParseException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import kotlinx.coroutines.CancellationException
import net.ankio.ai.AiEnv

/** 只传递稳定的原因码。上游异常常带完整请求/响应，不能保留为 cause。 */
class AiFailure internal constructor(val code: String) : IOException(description(code)) {
    companion object {
        private val sdkStatus = Regex("""^(?:HTTP |Request failed: |Failed to get models: )([45]\d{2})\b""")

        fun from(error: Throwable, status: Int? = null): AiFailure {
            if (error is CancellationException) throw error
            if (error is AiFailure) return error
            val http = status ?: sdkStatus.find(error.message.orEmpty())?.groupValues?.get(1)?.toInt()
            return when {
                http != null && http in 400..599 -> AiFailure("http_$http")
                error is AiEnv.CrossOriginRedirect -> AiFailure("redirect")
                error is InterruptedIOException -> AiFailure("timeout")
                error is SSLException -> AiFailure("tls")
                error is UnknownHostException -> AiFailure("dns")
                error is JsonParseException || error is IllegalStateException ||
                    error is ClassCastException || error is IndexOutOfBoundsException -> AiFailure("response")
                error is IOException -> AiFailure("network")
                error is IllegalArgumentException -> AiFailure("configuration")
                else -> AiFailure("unavailable")
            }
        }

        private fun description(code: String): String {
            val reason = when (code) {
                "http_401", "http_403" -> "鉴权失败，请检查密钥和权限"
                "http_404" -> "模型或接口地址不存在"
                "http_429" -> "触发限流或配额不足"
                "http_408", "http_504", "timeout" -> "请求超时"
                "configuration" -> "配置无效，请检查模型和接口地址"
                "dns" -> "无法解析服务器地址"
                "tls" -> "安全连接失败"
                "network" -> "网络连接失败"
                "empty", "response" -> "模型响应解析失败"
                "redirect" -> "已阻止向其他地址转发模型请求"
                "context_overflow" -> "对话超过模型上下文上限"
                "limit" -> "已达到调用或内容上限"
                else -> if (code.matches(Regex("""http_[345]\d{2}"""))) "服务端请求失败"
                    else return "AI 服务不可用"
            }
            val http = if (code.startsWith("http_")) "HTTP ${code.removePrefix("http_")} " else ""
            return "AI $http$reason"
        }
    }
}
