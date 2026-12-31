/*
 * Copyright (C) 2025 ankio(ankio@ankio.net)
 * Licensed under the Apache License, Version 3.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *         http://www.apache.org/licenses/LICENSE-3.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *   limitations under the License.
 */

package net.ankio.auto.http

import com.google.gson.JsonObject
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.ezbook.server.tools.runCatchingExceptCancel
import org.w3c.dom.Element
import org.w3c.dom.NodeList
import java.io.ByteArrayInputStream
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import javax.xml.parsers.DocumentBuilderFactory

/**
 * HTTP请求工具类
 * 提供各种HTTP请求方法的封装
 */
class RequestsUtils {
    companion object {
        private const val DEFAULT_TIMEOUT = 300L
        private const val DEFAULT_MEDIA_TYPE = "application/json; charset=utf-8"

        /**
         * 默认客户端：遵循系统代理设置
         */
        private val defaultClient: OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(DEFAULT_TIMEOUT, TimeUnit.SECONDS)
            .readTimeout(DEFAULT_TIMEOUT, TimeUnit.SECONDS)
            .writeTimeout(DEFAULT_TIMEOUT, TimeUnit.SECONDS)
            .build()

        /**
         * 禁用代理的客户端：用于需要直连本机回环地址等场景
         */
        private val noProxyClient: OkHttpClient = OkHttpClient.Builder()
            .proxy(java.net.Proxy.NO_PROXY)
            .followRedirects(false)
            .connectTimeout(DEFAULT_TIMEOUT, TimeUnit.SECONDS)
            .readTimeout(DEFAULT_TIMEOUT, TimeUnit.SECONDS)
            .writeTimeout(DEFAULT_TIMEOUT, TimeUnit.SECONDS)
            .build()
    }



    // 单例客户端被多个协程并发使用，需线程安全
    private val headers = java.util.concurrent.ConcurrentHashMap<String, String>()

    /**
     * 当前使用的 OkHttpClient 实例。
     * - 默认使用系统代理（defaultClient）
     * - 调用 noProxy() 后切换为禁用代理的实例（noProxyClient）
     */
    private var client: OkHttpClient = defaultClient

    fun addHeader(key: String, value: String) = apply {
        headers[key] = value
    }

    /**
     * 禁用代理：切换到不使用任何代理的 OkHttpClient。
     * 典型场景：访问 127.0.0.1/localhost 回环地址，避免被系统代理劫持。
     */
    fun noProxy() = apply {
        client = noProxyClient
    }

    private fun Request.Builder.addHeaders() = apply {
        headers.forEach { (key, value) ->
            try {
                addHeader(key, value)
            } catch (_: IllegalArgumentException) {
                throw IllegalArgumentException("Invalid HTTP header")
            }
        }

        addHeader("User-Agent", "BillBeacon/${ClientConfig.versionCode}")
    }


    /**
     * 统一执行请求并返回字符串响应体
     * - 成功: 返回 body（空则返回空字符串）
     * - 失败: 抛出只包含 HTTP 状态码的异常
     */
    private suspend fun <T> execute(request: Request, read: (okhttp3.Response) -> T): T {
        val host = request.url.host
        val actualClient = if (host.startsWith("127.") || host == "localhost") noProxyClient else client
        return actualClient.newCall(request).consumeResponse { response ->
            if (!response.isSuccessful) throw HttpException(response.code, "HTTP " + response.code)
            read(response)
        }
    }

    private suspend fun executeAndGetBody(request: Request) =
        execute(request) { it.body?.string().orEmpty() }

    /**
     * HTTP 异常类 - 携带状态码和错误信息
     */
    class HttpException(val code: Int, message: String) : Exception(message)


    suspend fun get(url: String, query: Map<String, String>? = null): Result<String> =
        runCatchingExceptCancel {
            val httpUrl = url.toHttpUrlOrNull()
                ?: error("Invalid HTTP URL")

            val finalUrl = httpUrl.newBuilder().apply {
                query?.forEach { (k, v) -> addQueryParameter(k, v) }
            }.build()

            val request = Request.Builder()
                .url(finalUrl)
                .addHeaders()
                .build()

            executeAndGetBody(request)
        }


    suspend fun form(url: String, body: HashMap<String, String>? = null): Result<String> =
        runCatchingExceptCancel {
            val formBuilder = FormBody.Builder()
            body?.forEach { (key, value) ->
                formBuilder.add(key, value)
            }

            val request = Request.Builder()
                .url(url)
                .addHeaders()
                .post(formBuilder.build())
                .build()

            executeAndGetBody(request)
        }

    suspend fun jsonStr(url: String, payload: String): Result<String> =
        runCatchingExceptCancel {
            val request = Request.Builder()
                .url(url)
                .addHeaders()
                .post(payload.toRequestBody("application/json".toMediaTypeOrNull()))
                .build()

            executeAndGetBody(request)
        }

    suspend fun json(url: String, body: JsonObject): Result<String> =
        runCatchingExceptCancel {
            val request = Request.Builder()
                .url(url)
                .addHeaders()
                .post(body.toString().toRequestBody(DEFAULT_MEDIA_TYPE.toMediaTypeOrNull()))
                .build()

            executeAndGetBody(request)
        }

    suspend fun upload(url: String, file: File): Result<String> =
        runCatchingExceptCancel {
            val requestBody = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart(
                    "file",
                    file.name,
                    file.asRequestBody("application/octet-stream".toMediaTypeOrNull())
                )
                .build()

            val request = Request.Builder()
                .url(url)
                .addHeaders()
                .post(requestBody)
                .build()

            executeAndGetBody(request)
        }

    suspend fun download(url: String, file: File): Result<Unit> = runCatchingExceptCancel<Unit> {
        val request = Request.Builder()
            .url(url)
            .addHeaders()
            .build()

        withContext(Dispatchers.IO) {
            // 同目录写完并关闭后再替换。断网、缺少响应体或取消时旧备份仍然可用。
            val target = file.absoluteFile
            val temp = File.createTempFile(".download-", ".part", target.parentFile)
            try {
                execute(request) { response ->
                    val body = response.body ?: error("Missing download body")
                    body.byteStream().use { input -> temp.outputStream().use { input.copyTo(it) } }
                }
                ensureActive()
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } finally {
                temp.delete()
            }
        }
    }

    // 模仿 get：仅在成功时返回 body，失败抛出错误，不返回状态码
    suspend fun put(url: String, file: File): Result<String> =
        runCatchingExceptCancel {
            val request = Request.Builder()
                .url(url)
                .addHeaders()
                .put(file.asRequestBody("application/octet-stream".toMediaTypeOrNull()))
                .build()

            executeAndGetBody(request)
        }

    // 模仿 get：成功返回 Unit，失败抛出错误，不返回状态码
    suspend fun mkcol(url: String): Result<Unit> = runCatchingExceptCancel {
        val request = Request.Builder()
            .url(url)
            .addHeaders()
            .method("MKCOL", null)
            .build()

        executeAndGetBody(request)
    }

    // 模仿 get：仅在成功时返回 body，失败抛出错误，不返回状态码
    suspend fun delete(url: String): Result<String> = runCatchingExceptCancel {
        val request = Request.Builder()
            .url(url)
            .addHeaders()
            .delete()
            .build()

        executeAndGetBody(request)
    }

    // 模仿 get：仅在成功时返回解析后的列表，失败抛出错误，不返回状态码
    suspend fun dir(url: String): Result<List<String>> =
        runCatchingExceptCancel {
            val request = Request.Builder()
                .url(url)
                .addHeaders()
                .method("PROPFIND", "".toRequestBody())
                .header("Depth", "1")
                .build()

            val body = executeAndGetBody(request)
            parseResponse(body)
        }

    /**
     * 解析 PROPFIND 响应中的文件名。
     * 按命名空间 + 本地名匹配（DAV:response / DAV:href），兼容 `D:`、`d:`、`ns0:`、`lp1:` 以及无前缀默认命名空间等写法。
     */
    internal fun parseResponse(xml: String): List<String> {
        val fileList = mutableListOf<String>()
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val builder = factory.newDocumentBuilder()
        ByteArrayInputStream(xml.toByteArray(StandardCharsets.UTF_8)).use { inputStream ->
            val document = builder.parse(inputStream)
            document.documentElement.normalize()

            val fileNodes: NodeList = document.getElementsByTagNameNS("*", "response")
            for (i in 0 until fileNodes.length) {
                val fileElement = fileNodes.item(i) as Element
                val hrefNode = fileElement.getElementsByTagNameNS("*", "href").item(0) ?: continue
                // 以 / 结尾的是目录本身，文件名为空会被跳过（与原行为一致）
                if (fileElement.getElementsByTagNameNS("*", "collection").length > 0) continue
                val href = hrefNode.textContent.trim().substringBefore('#').substringBefore('?')
                val displayName = java.net.URLDecoder.decode(
                    href.substring(href.lastIndexOf("/") + 1).replace("+", "%2B"),
                    "UTF-8"
                )
                if (displayName.isNotEmpty()) {
                    fileList.add(displayName)
                }
            }
        }
        return fileList.reversed()
    }
}

