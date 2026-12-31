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

package org.ezbook.server.currency

import com.google.gson.Gson
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import net.ankio.auto.http.consumeResponse
import okhttp3.OkHttpClient
import okhttp3.Request
import org.ezbook.server.db.Db
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.CurrencyModel
import org.ezbook.server.settings.SettingUtils
import org.ezbook.server.tools.projectAmount
import org.ezbook.server.tools.runCatchingExceptCancel
import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

object CurrencyService {
    const val MISSING_RATE = "缺少有效汇率：请在「设置 › 记账设置」开启多币种后重试，或点击编辑手动核对"

    // 宿主偏好先于后台设置落库，关闭开关后即使 Room 还未同步也不再发起请求。
    @Volatile private var deviceEnabled: () -> Boolean = { true }
    fun setEnabledProvider(provider: () -> Boolean) { deviceEnabled = provider }
    private suspend fun enabled() = deviceEnabled() && SettingUtils.featureMultiCurrency()

    private val provider = CurrencyRateProvider()
    private val tables = CurrencyTables(
        today = { LocalDate.now().toString() },
        read = { Db.get().settingDao().query("currency_rates_$it")?.value },
        write = { base, json -> Db.get().settingDao().set("currency_rates_$base", json) },
    ) { base -> provider.load(base, ::enabled) }

    suspend fun getModels(baseCurrency: String): Map<String, CurrencyModel> {
        if (!enabled()) return emptyMap()
        val models = tables.getModels(baseCurrency)
        return if (enabled()) models else emptyMap()
    }

    suspend fun getModel(currencyCode: String, baseCurrency: String): CurrencyModel {
        val code = currencyCode.trim().uppercase()
        val base = baseCurrency.trim().uppercase()
        if (code == base) return CurrencyModel(code, base, 1.0, System.currentTimeMillis())
        if (enabled()) {
            val model = tables.getModel(code, base)
            if (enabled()) return model
        }
        return CurrencyModel(code, base, 0.0)
    }

    suspend fun buildCurrencyModel(currencyCode: String, baseCurrency: String) =
        getModel(currencyCode, baseCurrency)

    suspend fun lastUpdatedAt(baseCurrency: String): Long? = tables.lastUpdatedAt(baseCurrency)

    /** 自动更新按 24 小时计；手动更新即使今天已有缓存也访问上游。 */
    suspend fun refresh(baseCurrency: String, force: Boolean = false): Boolean =
        enabled() && tables.refresh(baseCurrency, force)

    /** 仅补齐无效的原币快照。远端已折算的金额不走此接口，编辑中的草稿不提前落库。 */
    suspend fun ensureRate(bill: BillInfoModel, baseCurrency: String, persist: Boolean = true): Boolean {
        val original = bill.currency
        val base = baseCurrency.trim().uppercase()
        if (projectAmount(bill.money, original, base) != null) return true
        val raw = original.trim()
        val code = if (raw.startsWith('{')) {
            runCatching { JsonParser.parseString(raw).asJsonObject["code"].asString }.getOrNull()
                ?: return false
        } else raw
        if (!validCode.matches(code.trim().uppercase())) return false
        val model = getModel(code, base)
        if (!model.valid() || !enabled() || !SettingUtils.baseCurrency().trim().equals(base, true)) return false
        val snapshot = model.toJson()
        if (bill.currency != original || projectAmount(bill.money, snapshot, base) == null) return false
        if (persist && bill.id > 0 &&
            Db.get().billInfoDao().updateCurrency(bill.id, original, snapshot) != 1
        ) return false
        bill.currency = snapshot
        return true
    }
}

private val validCode = Regex("[A-Z0-9]{2,12}")
private fun CurrencyModel.valid() = rate.isFinite() && rate > 0

/** 上游均返回 1 本位币兑换的原币数量；统一转为每单位原币折合的本位币金额。 */
internal class CurrencyRateProvider(
    private val urls: List<String> = listOf(
        "https://cdn.jsdelivr.net/npm/@fawazahmed0/currency-api@latest/v1/currencies/{base}.json",
        "https://latest.currency-api.pages.dev/v1/currencies/{base}.json",
        "https://allratestoday.com/api/compat/currency-api/latest/v1/currencies/{base}.json",
        "https://open.er-api.com/v6/latest/{BASE}",
    ),
) {
    private val client = OkHttpClient.Builder().callTimeout(10, TimeUnit.SECONDS).build()

    suspend fun load(base: String, enabled: suspend () -> Boolean): Map<String, CurrencyModel> =
        withContext(Dispatchers.IO) {
            for (template in urls) {
                currentCoroutineContext().ensureActive()
                if (!enabled()) break
                val url = template.replace("{base}", base.lowercase()).replace("{BASE}", base)
                val models = runCatchingExceptCancel { fetch(url, base) }.getOrNull()
                if (!models.isNullOrEmpty() && enabled()) return@withContext models
            }
            emptyMap()
        }

    private suspend fun fetch(url: String, base: String): Map<String, CurrencyModel> {
        val request = Request.Builder().url(url).build()
        val root = client.newCall(request).consumeResponse { response ->
            if (!response.isSuccessful) return@consumeResponse null
            response.body?.string()?.let { JsonParser.parseString(it).asJsonObject }
        } ?: return emptyMap()
        if (root.has("base_code") && !root["base_code"].asString.equals(base, true)) return emptyMap()
        val rates = (root[base.lowercase()] ?: root["rates"] ?: return emptyMap()).asJsonObject
        val now = System.currentTimeMillis()
        val models = mutableMapOf<String, CurrencyModel>()
        for ((key, value) in rates.entrySet()) {
            val code = key.uppercase()
            if (code == base || !validCode.matches(code) || !value.isJsonPrimitive) continue
            val apiRate = value.asString.toDoubleOrNull() ?: continue
            val model = CurrencyModel(code, base, 1.0 / apiRate, now)
            if (model.valid()) models[code] = model
        }
        if (models.isNotEmpty()) models[base] = CurrencyModel(base, base, 1.0, now)
        return models
    }
}

/** 同一本位币串行更新。跨币种换算在释放加载锁后进行，不在数据库事务内联网。 */
internal class CurrencyTables(
    private val today: () -> String,
    private val now: () -> Long = System::currentTimeMillis,
    private val read: (suspend (String) -> String?)? = null,
    private val write: (suspend (String, String) -> Unit)? = null,
    private val load: suspend (String) -> Map<String, CurrencyModel>,
) {
    private data class Table(
        val baseCurrency: String, val day: String, val updatedAt: Long, val rates: Map<String, Double>,
    ) {
        fun models() = rates.mapValues { (code, rate) -> CurrencyModel(code, baseCurrency, rate, updatedAt) }
    }

    private val gson = Gson()
    private val cache = ConcurrentHashMap<String, Table>()
    private val locks = ConcurrentHashMap<String, Mutex>()
    private val dayMillis = TimeUnit.DAYS.toMillis(1)

    private suspend fun stored(base: String): Table? {
        if (read == null) return cache[base]
        // 换库或恢复备份后以当前库为准；损坏、币种不符的快照不参与折算。
        return runCatchingExceptCancel {
            val table = gson.fromJson(read.invoke(base), Table::class.java)
            table?.takeIf {
                it.baseCurrency == base && it.updatedAt in 1..now() && it.day.isNotBlank() &&
                    it.rates.isNotEmpty() && it.rates.values.all { rate -> rate.isFinite() && rate > 0 }
            }
        }.getOrNull()
    }

    suspend fun lastUpdatedAt(base: String) = stored(base.trim().uppercase())?.updatedAt

    private suspend fun update(base: String): Table? {
        val rates = runCatchingExceptCancel { load(base) }.getOrNull()
            ?.filterValues { it.valid() && it.baseCurrency == base }?.mapValues { it.value.rate }
        if (rates.isNullOrEmpty()) return null
        val table = Table(base, today(), now(), rates)
        if (write == null) cache[base] = table
        else runCatchingExceptCancel { write.invoke(base, gson.toJson(table)) }.getOrElse { return null }
        return table
    }

    suspend fun refresh(baseCurrency: String, force: Boolean): Boolean {
        val base = baseCurrency.trim().uppercase()
        if (!validCode.matches(base)) return false
        return locks.computeIfAbsent(base) { Mutex() }.withLock {
            val last = lastUpdatedAt(base)
            if (!force && last != null && now() - last in 0 until dayMillis) return@withLock true
            update(base) != null
        }
    }

    suspend fun getModels(baseCurrency: String): Map<String, CurrencyModel> {
        val base = baseCurrency.trim().uppercase()
        if (!validCode.matches(base)) return emptyMap()
        return locks.computeIfAbsent(base) { Mutex() }.withLock {
            val prior = stored(base)
            val table = prior?.takeIf { it.day == today() && now() - it.updatedAt in 0 until dayMillis }
                ?: update(base)
                ?: prior?.takeIf { now() - it.updatedAt in 0..14 * dayMillis }
            table?.models().orEmpty()
        }
    }

    suspend fun getModel(currencyCode: String, baseCurrency: String): CurrencyModel {
        val code = currencyCode.trim().uppercase()
        val base = baseCurrency.trim().uppercase()
        fun model(rate: Double) = CurrencyModel(code, base, rate, now())
        if (code == base) return model(1.0)
        getModels(base)[code]?.let { return it }
        if (base == "CNY") return model(0.0)
        val cny = getModels("CNY")
        val numerator = cny[code] ?: return model(0.0)
        val denominator = cny[base] ?: return model(0.0)
        val rate = numerator.rate / denominator.rate
        return CurrencyModel(code, base, if (rate.isFinite()) rate else 0.0, numerator.timestamp)
    }
}
