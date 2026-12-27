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

package org.ezbook.server.engine

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.QuickJsInterruptedException
import com.dokar.quickjs.binding.function
import com.dokar.quickjs.quickJs
import com.google.gson.Gson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.ezbook.server.log.ServerLog
import org.ezbook.server.platform.CoreProcess
import org.ezbook.server.tools.runCatchingExceptCancel
import java.io.Closeable

/** 每次运行、预检或试跑独占一个 QuickJS 实例，退出时立即关闭。 */
open class JsExecutor : Closeable {
    private companion object {
        val gson = Gson()
        const val OUTPUT_LIMIT = 1024 * 1024
        // 在 JS 端转换参数，避免 undefined 与 null 跨 JNI 后无法区分，也不必复制整个对象图。
        const val PRINT = "globalThis.print = (...args) => { __writeLine(args.map(String).join(' ')); }; void 0;"
    }

    private suspend fun <T> limited(block: suspend QuickJs.() -> T): T = withContext(Dispatchers.Default) {
        CoreProcess.ensureJsLoaded()
        currentCoroutineContext().ensureActive()
        quickJs(Dispatchers.Default) {
            memoryLimit = 32L * 1024 * 1024
            maxStackSize = 512L * 1024
            // quickjs-kt 会将 evaluate 所在 Job 的取消直接转为原生中断。
            evaluationTimeoutMillis = 3_000L
            block()
        }
    }

    open suspend fun run(code: String, data: String = ""): String = execute(code, data, debug = false)

    /** 调试返回安全的错误类型和行号。识别路径仍用空结果触发下一条规则。 */
    internal suspend fun debug(code: String) = execute(code, "", debug = true)

    private suspend fun execute(code: String, data: String, debug: Boolean): String =
        runCatchingExceptCancel {
            ServerLog.d("执行JS")
            limited {
                val output = StringBuilder()
                var remaining = OUTPUT_LIMIT
                function<String, Unit>("__writeLine") { text ->
                    check(text.length <= remaining) { "JS output limit" }
                    remaining -= text.toByteArray().size
                    check(remaining >= 0) { "JS output limit" }
                    output.append(text)
                }
                // 单独初始化，不占用用户脚本行号。数据始终作为 JSON 字符串字面量传入。
                evaluate<Any?>(PRINT, "init.js")
                if (data.isNotEmpty()) injectData(data)
                val result = evaluate<Any?>(code, "bill.js")
                output.toString().ifEmpty { result as? String ?: "" }
            }
        }.getOrElse {
            currentCoroutineContext().ensureActive()
            val reason = jsDiagnostic(it)
            ServerLog.e(reason)
            if (debug) reason else ""
        }

    private suspend fun QuickJs.injectData(data: String) {
        evaluate<Any?>("globalThis.data = ${gson.toJson(data)}; void 0;", "data.js")
    }

    /** 云规则预检只生成字节码，不执行脚本、不注入数据或注册宿主函数。 */
    internal suspend fun compileOnly(code: String) {
        limited { check(compile(code, "bill.js").isNotEmpty()) }
    }

    /** 试跑只注入数据，不注册宿主函数，返回值必须是字符串。 */
    internal suspend fun evaluateIsolated(code: String, data: String): String = limited {
        injectData(data)
        evaluate<String>(code, "preview.js")
    }

    override fun close() {}
}

/** QuickJS 异常可带脚本原文和账单，只取固定类别与源位置。 */
internal fun jsDiagnostic(error: Throwable): String {
    val message = error.message.orEmpty()
    val detail = when {
        error is LinkageError -> "QuickJS 加载失败"
        "JS output limit" in message -> "输出超过 1 MiB"
        error is QuickJsInterruptedException || "interrupted" in message -> "执行超过 3 秒"
        "out of memory" in message.lowercase() -> "脚本内存不足"
        else -> Regex("""\b(Syntax|Reference|Type|Range|Internal|URI|Eval)Error\b""")
            .find(message)?.value ?: "执行异常"
    }
    val location = Regex("""bill\.js:\d+(?::\d+)?""").find(message)?.value
    return listOfNotNull("JS 执行失败", detail, location).joinToString(" · ")
}
