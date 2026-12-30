/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */

package net.ankio.auto.http

import android.graphics.BitmapFactory
import coil3.ImageLoader
import coil3.Uri
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.disk.DiskCache
import coil3.fetch.Fetcher
import coil3.fetch.SourceFetchResult
import coil3.request.Options
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.Buffer
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Coil 先将 String 映射为 Uri。这里只接管 HTTP(S)，本地资源和 data URI 仍由内置组件处理。 */
internal object HttpImageFetcher : Fetcher.Factory<Uri> {
    private const val MAX_BYTES = 2L * 1024 * 1024
    private val client by lazy { OkHttpClient.Builder().callTimeout(10, TimeUnit.SECONDS).build() }

    override fun create(data: Uri, options: Options, imageLoader: ImageLoader): Fetcher? {
        if (!data.scheme.equals("http", true) && !data.scheme.equals("https", true)) return null
        val url = data.toString().toHttpUrlOrNull() ?: return null
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) return null
        return Fetcher {
            val cache = imageLoader.diskCache
            val key = options.diskCacheKey ?: url.toString()
            if (cache != null && options.diskCachePolicy.readEnabled) {
                cache.openSnapshot(key)?.let { snapshot ->
                    val source = ImageSource(snapshot.data, cache.fileSystem, key, snapshot)
                    return@Fetcher SourceFetchResult(source, null, DataSource.DISK)
                }
            }
            if (!options.networkCachePolicy.readEnabled) throw IOException("Network disabled")
            val image = download(url)
            if (cache != null && options.diskCachePolicy.writeEnabled && !image.noStore) {
                cache.store(key, image.bytes)
            }
            val source = ImageSource(Buffer().write(image.bytes), options.fileSystem)
            SourceFetchResult(source, image.mimeType, DataSource.NETWORK)
        }
    }

    private data class Download(val bytes: ByteArray, val mimeType: String?, val noStore: Boolean)

    private suspend fun download(url: HttpUrl): Download = suspendCancellableCoroutine { result ->
        val call = client.newCall(Request.Builder().url(url).build())
        result.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = result.resumeWithException(e)

            override fun onResponse(call: Call, response: Response) {
                try {
                    val image = response.use {
                        val body = it.body ?: throw IOException("Missing image")
                        if (!it.isSuccessful) throw IOException("HTTP ${it.code}")
                        // 对分块传输和透明解压后的正文同样限长。
                        if (body.contentLength() > MAX_BYTES || body.source().request(MAX_BYTES + 1)) {
                            throw IOException("Image too large")
                        }
                        Download(body.source().readByteArray(), body.contentType()?.toString(), it.cacheControl.noStore)
                    }
                    result.resume(image)
                } catch (e: IOException) {
                    result.resumeWithException(e)
                }
            }
        })
    }

    private fun DiskCache.store(key: String, bytes: ByteArray) {
        // 不缓存登录页、限流提示等 HTTP 200 伪图片。只读尺寸，不解码像素。
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return
        val editor = openEditor(key) ?: return
        try {
            fileSystem.write(editor.data) { write(bytes) }
            editor.commit()
        } catch (_: IOException) {
            // 缓存空间不足仍可展示已下载的图片。
            editor.abort()
        }
    }
}
