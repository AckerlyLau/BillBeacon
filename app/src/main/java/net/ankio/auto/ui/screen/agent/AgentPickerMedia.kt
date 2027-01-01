/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package net.ankio.auto.ui.screen.agent

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.provider.OpenableColumns
import java.io.ByteArrayOutputStream
import java.io.InputStream

/** 只在系统选择器返回后读取本次授权的内容，草稿不保存路径或 URI。 */
internal object AgentPickerMedia {
    private const val MAX_TEXT_BYTES = 256 * 1024
    private const val MAX_JPEG_BYTES = 512 * 1024
    private const val LONG_EDGE = 1280
    private val extensions = setOf("txt", "log", "csv", "tsv", "json", "jsonl", "md", "xml", "yaml", "yml")
    val mimeTypes = arrayOf(
        "text/*", "application/json", "application/xml", "application/octet-stream", "application/vnd.ms-excel"
    )

    fun document(resolver: ContentResolver, uri: Uri, fallback: String): ContextRef {
        require(uri.scheme == ContentResolver.SCHEME_CONTENT)
        val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }.orEmpty().substringAfterLast('/').ifBlank { fallback }
        val type = resolver.getType(uri).orEmpty()
        require(type.startsWith("text/") || type == "application/json" || type == "application/xml" ||
            name.substringAfterLast('.', "").lowercase() in extensions)
        return requireNotNull(resolver.openInputStream(uri)).use { readText(it, name) }
    }

    fun readText(input: InputStream, name: String): ContextRef {
        val bytes = input.readNBytes(MAX_TEXT_BYTES + 1)
        require(bytes.size <= MAX_TEXT_BYTES)
        val text = bytes.decodeToString(throwOnInvalidSequence = true).removePrefix("\uFEFF")
        require(text.isNotBlank() && text.none { it.isISOControl() && it !in "\n\r\t" })
        return ContextRef.text(RefKind.FILE, name, text)
    }

    fun image(resolver: ContentResolver, uri: Uri, title: String): ContextRef {
        require(uri.scheme == ContentResolver.SCHEME_CONTENT)
        return ContextRef.image(title, jpeg(ImageDecoder.createSource(resolver, uri)))
    }

    // 解码前即限制尺寸；只重编码像素，不复制定位、设备等 EXIF 信息。
    fun jpeg(source: ImageDecoder.Source): ByteArray {
        val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val max = maxOf(info.size.width, info.size.height)
            if (max > LONG_EDGE) {
                fun scaled(size: Int) = (size.toLong() * LONG_EDGE / max).toInt().coerceAtLeast(1)
                decoder.setTargetSize(scaled(info.size.width), scaled(info.size.height))
            }
        }
        try {
            val output = ByteArrayOutputStream()
            for (quality in intArrayOf(88, 74, 56, 36)) {
                output.reset()
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, quality, output))
                if (output.size() <= MAX_JPEG_BYTES) return output.toByteArray()
            }
            // 极细密纹理降质后仍超限，缩小尺寸保留整幅图。
            val smaller = Bitmap.createScaledBitmap(
                bitmap, (bitmap.width / 2).coerceAtLeast(1), (bitmap.height / 2).coerceAtLeast(1), true
            )
            try {
                output.reset()
                check(smaller.compress(Bitmap.CompressFormat.JPEG, 76, output) && output.size() <= MAX_JPEG_BYTES)
                return output.toByteArray()
            } finally {
                smaller.recycle()
            }
        } finally {
            bitmap.recycle()
        }
    }
}
