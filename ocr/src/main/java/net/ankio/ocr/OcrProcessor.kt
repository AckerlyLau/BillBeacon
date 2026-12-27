/*
 * Copyright (C) 2025 ankio(ankio@ankio.net)
 * Licensed under the Apache License, Version 3.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *         http://www.apache.org/licenses/LICENSE-3.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 *   limitations under the License.
 */

package net.ankio.ocr

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.equationl.ncnnandroidppocr.OCR
import com.equationl.ncnnandroidppocr.bean.Device
import com.equationl.ncnnandroidppocr.bean.DrawModel
import com.equationl.ncnnandroidppocr.bean.ImageSize
import com.equationl.ncnnandroidppocr.bean.ModelType
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream

/**
 * 对 [paddleocr4android](https://jitpack.io/#equationl/paddleocr4android)（Ncnn PP-OCRv5）的轻量封装。
 *
 * - 在 [attach] 中从 assets 加载模型，文件名须与上游文档一致（det/rec 的 `.param` 与 `.ncnn.bin`）。
 * - 默认使用 GPU（[Device.GPU]）推理；GPU 初始化失败时自动回退 CPU。
 * - 传入的 [Bitmap] 由调用方负责回收，本类不调用 [Bitmap.recycle]。
 */
open class OcrProcessor : Closeable {

    private val engine = NativeEngine<OCR> { it.release() }
    private lateinit var appCtx: Context

    @androidx.annotation.VisibleForTesting
    internal val debugEnabled get() = debugProvider()

    private var debugProvider: () -> Boolean = { false }

    /**
     * 可选日志出口：`(message, androidLogLevel)`。
     * 应短小、尽量避免抛异常；通常与 OCR 调用在同一线程顺序执行。
     */
    @androidx.annotation.VisibleForTesting
    internal var logSink: ((message: String, androidLogLevel: Int) -> Unit)? = null

    /**
     * 绑定上下文并从 assets 加载 Mobile 端 PP-OCRv5 模型（短边缩放 [ImageSize.Size720]）。
     * 在 [Dispatchers.IO] 上执行加载（约 10MB assets + native 初始化），
     * 避免阻塞调用方线程；GPU 初始化失败时回退 CPU。
     * 在 [release] 之前至多成功初始化一次；可重复调用。
     *
     * @param context 任意 [Context]；内部使用 [Context.getApplicationContext]。
     */
    suspend fun attach(context: Context) = apply {
        val requested = engine.currentGeneration
        withContext(Dispatchers.IO) {
            appCtx = context.applicationContext
            loadEngine(requested)
        }
    }

    private fun loadEngine(requested: Long) = engine.load(requested) { createEngine() }

    private fun createEngine(): OCR? {
        val gpuEngine = OCR()
        val gpuOk = runCatching {
            gpuEngine.initModelFromAssert(
                appCtx.assets,
                ModelType.Mobile,
                ImageSize.Size720,
                Device.GPU
            )
        }.getOrElse {
            emit("OCR GPU init failed: ${it.javaClass.simpleName}", Log.WARN)
            false
        }
        if (gpuOk) {
            emit("OCR engine ready on GPU", Log.DEBUG)
            return gpuEngine
        }
        runCatching { gpuEngine.release() }.onFailure {
            emit("OCR GPU release failed: ${it.javaClass.simpleName}", Log.WARN)
        }
        emit("OCR GPU init failed; retrying on CPU", Log.WARN)
        val engine = OCR()
        val cpuOk = runCatching {
            engine.initModelFromAssert(
                appCtx.assets,
                ModelType.Mobile,
                ImageSize.Size720,
                Device.CPU
            )
        }.getOrElse {
            emit("OCR CPU init failed: ${it.javaClass.simpleName}", Log.ERROR)
            false
        }
        if (cpuOk) {
            emit("OCR engine ready on CPU", Log.DEBUG)
            return engine
        } else {
            engine.release()
            emit(
                "OCR model init failed; verify det/rec .param and .ncnn.bin in assets",
                Log.ERROR
            )
            return null
        }
    }

    /** 释放 native OCR 资源并清空引擎引用；可重复调用，无副作用。 */
    fun release() {
        engine.release()
    }

    /**
     * 开启或关闭调试：在 [startProcess] 中使用 [DrawModel.Box] 绘制检测框。
     *
     * @param enabled 为 `true` 时将带框图保存为 PNG 至应用缓存目录。
     */
    fun debug(enabled: Boolean) = apply {
        debugProvider = { enabled }
    }

    /**
     * 将内部诊断信息转发到你的日志实现；等级请使用 [android.util.Log] 常量（如 [Log.DEBUG]）。
     */
    fun debug(provider: () -> Boolean) = apply { debugProvider = provider }

    fun log(sink: (message: String, androidLogLevel: Int) -> Unit) = apply {
        this.logSink = sink
    }

    /** 若已设置 [logSink] 则转发，否则忽略。 */
    private fun emit(message: String, androidLogLevel: Int) {
        logSink?.invoke(message, androidLogLevel)
    }

    /** 将 [bitmap] 以 PNG 写入应用缓存目录下的 `images_ocr/`，并调用 [cleanupOldImages] 清理旧文件。 */
    private fun saveDebugImage(bitmap: Bitmap) {
        val dir = File(appCtx.cacheDir, "images_ocr")
        dir.mkdirs()
        val file = File(dir, "ocr_${System.currentTimeMillis()}.png")
        FileOutputStream(file).use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        if (!debugEnabled) file.delete()
        cleanupOldImages(dir, maxCount = 100)
    }

    /** 当 [dir] 内文件数超过 [maxCount] 时，按修改时间删除最旧的若干文件。 */
    private fun cleanupOldImages(dir: File, maxCount: Int) {
        val files = dir.listFiles() ?: return
        if (files.size <= maxCount) return
        files.sortBy { it.lastModified() }
        files.take(files.size - maxCount).forEach { file ->
            if (file.delete()) {
                emit("Deleted old debug image: ${file.name}", Log.DEBUG)
            }
        }
    }

    /**
     * 对整张图像执行 OCR。
     *
     * 若 [attach] 仍在后台加载模型，本挂起函数会先等待其完成。
     * native 推理在 [Dispatchers.Default] 上执行，不阻塞调用方线程。
     *
     * @return 合并后的纯文本；native 无结果时返回空字符串。
     */
    suspend fun startProcess(bitmap: Bitmap): String {
        emit("OCR start, input size: ${bitmap.width}x${bitmap.height}", Log.DEBUG)

        val drawMode = if (debugEnabled) DrawModel.Box else DrawModel.None
        return try {
            withContext(Dispatchers.Default) {
                val result = engine.use { it.detectBitmap(bitmap, drawMode) } ?: return@withContext ""
                val overlay = result.drawBitmap
                try {
                    if (drawMode == DrawModel.Box && debugEnabled) withContext(Dispatchers.IO) {
                        runCatching { saveDebugImage(overlay ?: bitmap) }
                            .onFailure { emit("OCR debug image unavailable: ${it.javaClass.simpleName}", Log.WARN) }
                    }
                    result.text
                } finally {
                    if (overlay != null && overlay !== bitmap) overlay.recycle()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            emit("OCR inference failed: ${e.javaClass.simpleName}", Log.ERROR)
            throw IllegalStateException("OCR inference failed")
        }
    }

    /** 便于 `use { }`，行为与 [release] 一致。 */
    override fun close() {
        release()
    }
}

/** 加载和推理互斥。主线程销毁时若引擎被占用，最后一个使用者负责释放。 */
internal class NativeEngine<T : Any>(private val dispose: (T) -> Unit) {
    private val lock = ReentrantLock()
    private var handle: T? = null
    // release 不等待推理完成。排在旧一轮的 load 不得重开，后续显式 load 则可复用。
    private val generation = java.util.concurrent.atomic.AtomicLong()
    @Volatile private var loadedAt = 0L

    val currentGeneration get() = generation.get()

    fun load(requested: Long = currentGeneration, create: () -> T?) {
        locked {
            if (requested != generation.get()) return@locked
            disposeStale()
            if (handle == null) {
                loadedAt = requested
                handle = create()
            }
        }
    }

    fun <R> use(block: (T) -> R): R = locked {
        check(loadedAt == generation.get()) { "OCR closed" }
        block(checkNotNull(handle) { "OCR not initialized" })
    }

    private fun <R> locked(block: () -> R): R = try {
        lock.withLock(block)
    } finally {
        if (loadedAt != generation.get()) tryDispose()
    }

    fun release() {
        generation.incrementAndGet()
        tryDispose()
    }

    private fun tryDispose() {
        if (lock.isHeldByCurrentThread) return
        do {
            val requested = generation.get()
            if (!lock.tryLock()) return
            try {
                disposeStale()
            } finally {
                lock.unlock()
            }
        } while (requested != generation.get())
    }

    private fun disposeStale() {
        if (loadedAt == generation.get()) return
        val previous = handle ?: return
        handle = null
        dispose(previous)
    }
}
