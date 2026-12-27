package org.ezbook.server.testing

import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** 显式测试钩子使用 Node 交叉检查脚本语法。默认安装路径直接用 QuickJS 预检。 */
internal fun checkRuleScript(script: String) {
    val process = ProcessBuilder("node", "--check")
        .redirectErrorStream(true)
        .redirectOutput(java.io.File(if (java.io.File.separatorChar == '/') "/dev/null" else "NUL"))
        .start()
    try {
        val input = CompletableFuture.runAsync {
            process.outputStream.bufferedWriter().use { it.write(script) }
        }
        check(process.waitFor(10, TimeUnit.SECONDS))
        input.get(1, TimeUnit.SECONDS)
        check(process.exitValue() == 0)
    } finally {
        if (process.isAlive) process.destroyForcibly()
    }
}
