/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.ai

import com.google.gson.JsonParser
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/** 本地测试端与一木一样显式走 IPv4。避免首个 IPv6 地址失败且 POST 禁止重试。 */
internal class AiDns(private val system: Dns = Dns.SYSTEM) : Dns {
    override fun lookup(hostname: String) = if (hostname.equals("localhost", ignoreCase = true))
        listOf(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))) else system.lookup(hostname)
}

/** 助手请求、模型列表和能力查询使用同一取消、超时和凭据策略。 */
internal object AiHttp {
    const val MAX_RESPONSE = 2_097_152L
    private val http = OkHttpClient.Builder()
        .dns(AiDns())
        .connectTimeout(10, TimeUnit.SECONDS).readTimeout(180, TimeUnit.SECONDS)
        .callTimeout(180, TimeUnit.SECONDS).retryOnConnectionFailure(false)
        .followRedirects(false)
        .addInterceptor { sameOrigin(it) }
        .build()

    /** 同源代理的 301/302 也保留 POST 与请求体。跨源既不转发认证头，也不转发账单。 */
    private fun sameOrigin(chain: Interceptor.Chain): Response {
        var request = chain.request()
        val base = request.url
        repeat(5) {
            val response = chain.proceed(request)
            if (response.code !in listOf(301, 302, 307, 308)) return response
            val target = response.use { it.header("Location")?.let(request.url::resolve) }
            if (target == null || !target.safeAiUrl() || target.scheme != base.scheme ||
                target.host != base.host || target.port != base.port) throw AiFailure("redirect")
            request = request.newBuilder().url(target).build()
        }
        throw AiFailure("redirect")
    }

    fun request(url: HttpUrl, key: String, protocol: AiProtocol) = Request.Builder().url(url).apply {
        if (protocol == AiProtocol.ANTHROPIC) header("anthropic-version", "2023-06-01")
        if (key.isNotBlank()) when (protocol) {
            AiProtocol.GEMINI -> header("x-goog-api-key", key)
            AiProtocol.ANTHROPIC -> header("x-api-key", key)
            else -> header("Authorization", "Bearer $key")
        }
    }

    suspend fun listModels(target: AiTarget): List<String> {
        val gemini = target.protocol == AiProtocol.GEMINI
        val request = request(target.endpoint.models(), target.key, target.protocol).build()
        return execute(request) { response ->
            if (!response.isSuccessful) throw AiFailure("http_${response.code}")
            val body = requireNotNull(response.body).source()
            if (body.request(MAX_RESPONSE + 1)) throw AiFailure("limit")
            val result = JsonParser.parseString(body.readUtf8()).asJsonObject
            val rows = result[if (gemini) "models" else "data"]
            if (rows?.isJsonArray != true) throw AiFailure("response")
            rows.asJsonArray.mapNotNull { row ->
                row.takeIf { it.isJsonObject }?.asJsonObject?.get(if (gemini) "name" else "id")
                    ?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.takeIf { it.isNotBlank() }
            }.distinct()
        }
    }

    /** 元数据和对话共用请求取消及响应生命周期，不把响应原文附到异常。 */
    suspend fun <T> execute(request: Request, read: (Response) -> T): T =
        suspendCancellableCoroutine { continuation ->
            val call = http.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resumeWithException(AiFailure.from(e))
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        continuation.resume(response.use(read))
                    } catch (e: Exception) {
                        continuation.resumeWithException(if (e is IOException) AiFailure.from(e) else AiFailure("response"))
                    }
                }
            })
        }
}
