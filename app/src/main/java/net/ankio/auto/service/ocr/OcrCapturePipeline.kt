/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */

package net.ankio.auto.service.ocr

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import androidx.core.graphics.scale
import com.google.android.accessibility.selecttospeak.SelectToSpeakService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.ankio.auto.R
import net.ankio.auto.storage.Logger
import net.ankio.auto.ui.utils.DisplayUtils
import net.ankio.ocr.OcrProcessor
import org.ezbook.server.tools.runCatchingExceptCancel
import java.io.File

private const val OCR_MAX_SHORT_EDGE = 720

/** 在同一个 IO 任务内校验自动预约的窗口、截屏并生成识别输入，退出时释放位图和临时文件。 */
internal class OcrCapturePipeline(
    private val ctx: Context,
    processor: Lazy<OcrProcessor>,
    private val ocrView: OcrViews,
) {
    private val ocrProcessor by processor

    suspend fun capture(
        useVision: Boolean, manual: Boolean, packageName: String, reservation: Long,
    ): String? {
        val file = File.createTempFile("ocr-", ".png", ctx.externalCacheDir ?: ctx.cacheDir)
        var current: Bitmap? = null
        fun own(bitmap: Bitmap): Bitmap {
            if (current !== bitmap) current?.recycle()
            current = bitmap
            return bitmap
        }
        var error = R.string.ocr_screenshot_failed
        try {
            return runCatchingExceptCancel {
                val before = if (manual) null else SelectToSpeakService.instance?.captureWindow(packageName, reservation)
                    ?: return@runCatchingExceptCancel null
                check(OcrTools.takeScreenshot(file))
                if (!manual && before != SelectToSpeakService.instance?.captureWindow(packageName, reservation)) {
                    return@runCatchingExceptCancel null
                }
                error = R.string.ocr_error_capture_failed
                withContext(Dispatchers.Main) {
                    ocrView.show(ctx, ctx.getString(R.string.ocr_status_processing_screenshot))
                }
                val decoded = own(checkNotNull(BitmapFactory.decodeFile(file.absolutePath)))
                val cropped = own(cropScreenshotTop(decoded))
                val scaledBitmap = own(scaleDownForOcr(cropped))
                if (useVision) return@runCatchingExceptCancel "data:image/jpeg;base64,${bitmapToBase64(scaledBitmap)}"
                error = R.string.ocr_error_ocr_failed
                withContext(Dispatchers.Main) { ocrView.show(ctx, ctx.getString(R.string.ocr_status_recognizing)) }
                ocrProcessor.attach(ctx)
                val text = ocrProcessor.startProcess(scaledBitmap)
                error = R.string.ocr_error_empty_result
                check(text.isNotBlank())
                text
            }.onFailure {
                Logger.w("OCR capture/recognition failed: ${it.javaClass.simpleName}")
                withContext(Dispatchers.Main) { ocrView.showError(ctx, ctx.getString(error), manual) }
            }.getOrNull()
        } finally {
            current?.recycle()
            file.delete()
        }
    }

    private fun scaleDownForOcr(source: Bitmap): Bitmap {
        val shortSide = minOf(source.width, source.height)
        if (shortSide <= OCR_MAX_SHORT_EDGE) return source

        val scale = OCR_MAX_SHORT_EDGE.toFloat() / shortSide
        val newW = (source.width * scale).toInt()
        val newH = (source.height * scale).toInt()
        return source.scale(newW, newH)
    }

    private fun bitmapToBase64(bitmap: Bitmap): String {
        val stream = java.io.ByteArrayOutputStream()
        check(bitmap.compress(Bitmap.CompressFormat.JPEG, 60, stream))
        return Base64.encodeToString(stream.toByteArray(), Base64.NO_WRAP)
    }

    private fun cropScreenshotTop(source: Bitmap): Bitmap {
        val cropHeight = DisplayUtils.getStatusBarHeight(ctx)
        if (cropHeight !in 1 until source.height) return source
        return Bitmap.createBitmap(source, 0, cropHeight, source.width, source.height - cropHeight)
    }
}
