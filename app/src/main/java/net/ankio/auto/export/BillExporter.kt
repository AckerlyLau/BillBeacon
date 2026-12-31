package net.ankio.auto.export

import android.content.Context
import com.google.gson.Gson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import net.ankio.auto.R
import net.ankio.auto.http.api.BillAPI
import net.ankio.auto.storage.Logger
import net.ankio.auto.storage.backup.configuredHttpUrl
import net.ankio.auto.utils.PrefManager
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.ezbook.server.constant.BillState
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.tools.runCatchingExceptCancel
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.TimeUnit

data class BillExportResult(val stateCounts: Map<String, Int>, val posted: Int) {
    val pulled: Int get() = stateCounts.values.sum()
}

class BillExportFailure(
    val kind: String,
    val stateCounts: Map<String, Int>,
    val posted: Int,
) : Exception(kind) {
    fun description(context: Context): String {
        if (kind.startsWith("nas_http_")) return "HTTP ${kind.removePrefix("nas_http_")}"
        return context.getString(when (kind) {
            "destination_changed", "disabled" -> R.string.export_settings_changed
            "invalid_endpoint" -> R.string.backup_invalid_url
            "rebind_required" -> R.string.export_rebind_required
            "token_missing" -> R.string.backup_export_token_missing
            "tls_error" -> R.string.backup_tls_failed
            "dns_error" -> R.string.backup_dns_failed
            "connect_error", "network_io" -> R.string.backup_export_connect
            "network_timeout" -> R.string.backup_timeout
            "database_error" -> R.string.backup_export_database
            else -> R.string.backup_export_failed
        })
    }
}

object BillExporter {
    private val zone = ZoneId.of("Asia/Shanghai")
    private val gson = Gson()
    private val client = OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(false)
        .addNetworkInterceptor { chain ->
            val response = chain.proceed(chain.request())
            if (!response.isRedirect) return@addNetworkInterceptor response
            val from = response.request.url
            val to = response.header("Location")?.let(from::resolve)
            when {
                // Keep both the Authorization header and the bill body on the configured origin.
                to == null || to.scheme != from.scheme || to.host != from.host || to.port != from.port ->
                    response.newBuilder().removeHeader("Location").build()
                // OkHttp changes a 301/302 POST to GET. A successful GET is not a delivered bill.
                response.code == 301 || response.code == 302 -> response.newBuilder().code(307).build()
                response.code == 307 || response.code == 308 -> response
                else -> response.newBuilder().removeHeader("Location").build()
            }
        }
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .build()
    private val states = listOf(BillState.Synced, BillState.Edited, BillState.Wait2Edit)

    private fun destination() = synchronized(PrefManager) {
        check(PrefManager.billExportEnabled) { "disabled" }
        check(!PrefManager.requiresRebind(Setting.BILL_EXPORT_TOKEN)) { "rebind_required" }
        PrefManager.billExportUrl.trim() to PrefManager.billExportToken.trim()
    }

    suspend fun exportDay(day: LocalDate): Result<BillExportResult> = withContext(Dispatchers.IO) {
        val counts = linkedMapOf<String, Int>()
        var posted = 0
        runCatchingExceptCancel {
            val target = destination()
            val (endpoint, token) = target
            val url = checkNotNull(configuredHttpUrl(endpoint)) { "invalid_endpoint" }
            check(token.isNotEmpty()) { "token_missing" }

            val start = day.atStartOfDay(zone).toInstant().toEpochMilli()
            val end = day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()

            // Pull all three states before posting anything. An empty successful list is valid;
            // any failed local call aborts the entire run and leaves NAS files untouched.
            val bills = BillAPI.exportDaySnapshot(start, end).getOrElse { error("database_error") }
            states.forEach { state -> counts[state.name] = bills.count { it.state == state } }
            for (bill in bills) {
                currentCoroutineContext().ensureActive()
                check(destination() == target) { "destination_changed" }
                val json = payload(bill)
                val request = Request.Builder()
                    .url(url)
                    .header("Authorization", "Bearer $token")
                    .header("Content-Type", "application/json; charset=utf-8")
                    .header("Idempotency-Key", idempotencyKey(day, bill.id, json))
                    .post(json.toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .build()
                client.newCall(request).execute().use { response ->
                    check(response.isSuccessful) { "nas_http_${response.code}" }
                }
                posted++
            }
            BillExportResult(counts.toMap(), posted)
        }.recoverCatching { error ->
            val kind = shortError(error)
            Logger.w("NAS export failed kind=$kind type=${error.javaClass.simpleName}")
            throw BillExportFailure(kind, counts.toMap(), posted)
        }
    }

    internal fun idempotencyKey(day: LocalDate, id: Long, payload: String): String {
        val version = java.security.MessageDigest.getInstance("SHA-256").digest(payload.toByteArray())
        return "auto-$day-$id-" + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(version)
    }

    /** Explicit NAS contract. Keep recognition metadata, raw accounts and refund links private. */
    internal fun payload(row: BillInfoModel): String = with(row) {
        gson.toJson(mapOf(
            "id" to id, "time" to time, "state" to state.name, "type" to type.name,
            "money" to money, "currency" to currency, "fee" to fee, "flag" to flag,
            "bookName" to bookName, "cateName" to cateName, "tags" to tags,
            "shopName" to shopName, "shopItem" to shopItem, "remark" to remark,
            "accountNameFrom" to accountNameFrom, "accountNameTo" to accountNameTo,
        ))
    }

    private fun shortError(error: Throwable): String = when {
        error.message in setOf("disabled", "destination_changed", "invalid_endpoint", "token_missing", "rebind_required", "database_error") -> error.message!!
        error.message?.matches(Regex("nas_http_[0-9]{3}")) == true -> error.message!!
        error is android.database.sqlite.SQLiteException -> "database_error"
        error is javax.net.ssl.SSLException -> "tls_error"
        error is java.net.UnknownHostException -> "dns_error"
        error is java.net.SocketTimeoutException -> "network_timeout"
        error is java.net.ConnectException -> "connect_error"
        error is java.io.IOException -> "network_io"
        else -> "export_error"
    }
}
