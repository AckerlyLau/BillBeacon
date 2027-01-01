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
import okhttp3.Response

/** 只传递稳定的原因码。上游异常常带完整请求/响应，不能保留为 cause。 */
class AiFailure internal constructor(val code: String) : IOException(description(code)) {
    companion object {
        private val quotaMessages = listOf(
            "insufficient_quota", "quota_exceeded", "exceeded your current quota", "quota exhausted",
            "credit balance", "balance is insufficient", "insufficient balance", "insufficient_balance",
            "insufficient credits", "billing_hard_limit", "billing limit", "billing quota", "billing_not_active",
            "余额不足", "配额不足", "额度不足", "余额已耗尽", "额度已用尽", "配额已用尽", "配额已耗尽", "额度已耗尽",
        )

        /** 仅在本地判别计费错误，不传递响应体或把普通的每分钟限流误作余额耗尽。 */
        internal fun http(response: Response): AiFailure {
            if (response.code == 402) return AiFailure("quota_exceeded")
            if (response.code == 429) {
                val body = response.peekBody(32_768).string().lowercase()
                if (quotaMessages.any { it in body }) return AiFailure("quota_exceeded")
            }
            return AiFailure("http_${response.code}")
        }

        fun from(error: Throwable): AiFailure {
            if (error is CancellationException) throw error
            if (error is AiFailure) return error
            return when {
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
                "http_400" -> "请求参数无效，请检查模型与协议"
                "http_401", "http_403" -> "鉴权失败，请检查密钥和权限"
                "http_404" -> "模型或接口地址不存在"
                "http_429" -> "请求暂时限流，请稍后重试"
                "quota_exceeded" -> "服务商余额或配额不足，请检查计费设置"
                "budget_exceeded" -> "当前档案已达到本地预算，后台 AI 已暂停"
                "http_408", "http_504", "timeout" -> "请求超时"
                "configuration" -> "配置无效，请检查模型和接口地址"
                "dns" -> "无法解析服务器地址"
                "tls" -> "安全连接失败"
                "network" -> "网络连接失败"
                "empty", "response" -> "模型响应解析失败"
                "empty_reasoning" -> "模型仅输出了思考过程，未返回正文或工具调用"
                "redirect" -> "已阻止向其他地址转发模型请求"
                "output_truncated" -> "模型回复达到输出上限，内容未完成"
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
