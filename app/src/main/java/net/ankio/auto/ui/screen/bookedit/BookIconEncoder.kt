/*
 * Copyright (C) 2026 ankio(ankio@ankio.net)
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

package net.ankio.auto.ui.screen.bookedit

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

/** 账本图标编码：缩放到 [maxSize] 内并转为 JPEG data URI */
object BookIconEncoder {
    const val MAX_SIZE = 512

    /** 按比例缩放后的尺寸；不放大 */
    fun scaledSize(w: Int, h: Int, maxSize: Int = MAX_SIZE): Pair<Int, Int> {
        require(w > 0 && h > 0 && maxSize > 0)
        val longest = maxOf(w, h)
        if (longest <= maxSize) return w to h
        fun scale(side: Int) = (side.toLong() * maxSize / longest).toInt().coerceAtLeast(1)
        return scale(w) to scale(h)
    }

    /** ImageDecoder 在解码阶段应用 EXIF 方向和目标尺寸，避免先分配整张原图。 */
    suspend fun encode(context: Context, uri: Uri): String? = withContext(Dispatchers.IO) {
        encode(ImageDecoder.createSource(context.contentResolver, uri))
    }

    internal fun encode(source: ImageDecoder.Source): String? {
        val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            val (w, h) = scaledSize(info.size.width, info.size.height)
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setTargetSize(w, h)
        }
        val out = ByteArrayOutputStream()
        if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 80, out)) return null
        return "data:image/jpeg;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }
}
