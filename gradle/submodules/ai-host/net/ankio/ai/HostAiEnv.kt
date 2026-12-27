@file:JvmName("AiEnvKt")

package net.ankio.ai

import java.io.IOException
import okhttp3.OkHttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.asContextElement

/** 宿主注入 User-Agent 版本号及 AI 请求的同源跳转策略。 */
object AiEnv {
    var versionCode: Int = 0

    class CrossOriginRedirect : IOException()

    fun httpBuilder() = OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(false)
        .addNetworkInterceptor { chain ->
            // OkHttp 会移除跨域 Authorization，但可能携带 x-goog-api-key 或重放 POST 正文。
            val request = chain.request()
            val response = chain.proceed(request)
            if (!response.isRedirect) return@addNetworkInterceptor response
            val origin = request.url
            val target = response.header("Location")?.let(origin::resolve)
            if (target == null || origin.scheme != target.scheme || origin.host != target.host ||
                origin.port != target.port || target.username.isNotEmpty() || target.password.isNotEmpty()) {
                response.close()
                throw CrossOriginRedirect()
            }
            // 部分网关用 301/302 补路径。保留原 POST，避免 OkHttp 改发不带模型参数的 GET。
            if (request.method == "POST" && (response.code == 301 || response.code == 302)) {
                response.newBuilder().code(307).build()
            } else response
        }
}

/** 上游部分提供商仅在 AiLog 中提供 HTTP 状态，随后抛出的异常只有原始服务端文案。
 * 使用协程上下文隔离并行请求，禁止转发日志正文。 */
object AiLog {
    private val errors = ThreadLocal<((Int?, Throwable?) -> Unit)?>()
    private val status = Regex("""^(?:AI Provider: (?:响应失败 code=|Stream 请求失败: )|BigModel: (?:流式)?请求失败 code=)([45]\d{2})\b""")

    fun capture(listener: (Int?, Throwable?) -> Unit) = errors.asContextElement(listener)

    @Suppress("UNUSED_PARAMETER")
    fun d(message: String): Int = 0

    fun e(message: String, throwable: Throwable? = null): Int {
        val http = status.find(message)?.groupValues?.get(1)?.toInt()
        errors.get()?.invoke(http, throwable)
        return 0
    }
}

inline fun <T> aiRunCatching(block: () -> T): Result<T> = try {
    Result.success(block())
} catch (e: CancellationException) {
    throw e
} catch (e: Throwable) {
    Result.failure(e)
}
