/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.intro.ai

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import net.ankio.auto.R
import org.ezbook.server.ai.AiFailure

/** 不保留 SDK 异常和服务端文案。状态码只接受 HTTP 数值，文字随界面语言切换。 */
data class AiNotice(val message: Int, val status: Int? = null) {
    fun text(context: Context): String {
        val reason = context.getString(message)
        return if (status == null) reason else "HTTP $status · $reason"
    }

    @Composable fun text(): String = text(LocalContext.current)

    companion object {
        fun from(error: Throwable) = from(AiFailure.from(error).code)

        fun from(code: String, fallback: Int = R.string.ai_test_failed_message): AiNotice {
            val http = code.removePrefix("http_").toIntOrNull()?.takeIf { it in 300..599 }
            val reason = when (code) {
                "http_400" -> R.string.ai_failure_request
                "http_401", "http_403" -> R.string.ai_failure_auth
                "http_404" -> R.string.ai_failure_endpoint
                "http_429" -> R.string.ai_failure_rate_limit
                "quota_exceeded" -> R.string.ai_failure_quota
                "budget_exceeded" -> R.string.ai_failure_budget
                "http_408", "http_504", "timeout" -> R.string.ai_failure_timeout
                "dns" -> R.string.ai_failure_dns
                "tls" -> R.string.ai_failure_tls
                "network" -> R.string.ai_failure_network
                "empty", "response" -> R.string.ai_failure_parse
                "empty_reasoning" -> R.string.ai_failure_empty_reasoning
                "redirect" -> R.string.ai_failure_redirect
                "configuration" -> R.string.ai_failure_config
                "output_truncated" -> R.string.agent_output_truncated
                "context_overflow" -> R.string.agent_context_overflow
                "limit" -> R.string.agent_limit
                else -> if (http != null) R.string.ai_failure_service else fallback
            }
            return AiNotice(reason, http)
        }
    }
}
