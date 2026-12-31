/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.currency

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.SocketPolicy
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.ezbook.server.constant.Setting
import org.ezbook.server.db.model.BillInfoModel
import org.ezbook.server.db.model.CurrencyModel
import org.ezbook.server.testing.CoreTestBase
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.time.LocalDate
import java.util.concurrent.TimeUnit

class CurrencyServiceTest : CoreTestBase() {
    @Test fun cancellingInFlightStopsTheCallAndDoesNotTryOtherSources() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val provider = CurrencyRateProvider(listOf(server.url("/first").toString(), server.url("/fallback").toString()))
            val job = launch(Dispatchers.Default) { provider.load("CNY") { true } }
            assertEquals("/first", server.takeRequest(5, TimeUnit.SECONDS)?.path)
            withTimeout(3_000) { job.cancelAndJoin() }
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun fourthSourceHandlesUppercaseRatesAndOnlyRunsWhenEnabled() = runBlocking<Unit> {
        MockWebServer().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val root = server.url("/").toString()
            val provider = CurrencyRateProvider(listOf(
                root + "1/{base}", root + "2/{base}", root + "3/{base}", root + "v6/latest/{BASE}",
            ))
            assertTrue(provider.load("CNY") { false }.isEmpty())
            assertEquals(0, server.requestCount)
            server.enqueue(MockResponse().setResponseCode(503))
            server.enqueue(MockResponse().setBody("invalid"))
            server.enqueue(MockResponse().setBody("""{"cny":{"usd":0,"jpy":"NaN"}}"""))
            server.enqueue(MockResponse().setBody(
                """{"base_code":"CNY","rates":{"USD":0.125,"CNY":1,"EUR":-1,"JPY":20}}"""
            ))
            val rates = provider.load("CNY") { true }
            assertEquals(setOf("USD", "CNY", "JPY"), rates.keys)
            assertEquals(8.0, rates.getValue("USD").rate, 0.0)
            assertEquals(0.05, rates.getValue("JPY").rate, 0.0)
            assertEquals(1.0, rates.getValue("CNY").rate, 0.0)
            assertEquals(listOf("/1/cny", "/2/cny", "/3/cny", "/v6/latest/CNY"),
                List(4) { server.takeRequest(1, TimeUnit.SECONDS)?.path })

            server.enqueue(MockResponse().setBody("""{"cny":{"usd":0.25}}"""))
            assertEquals(4.0, provider.load("CNY") { true }.getValue("USD").rate, 0.0)
            assertEquals(5, server.requestCount)
        }
    }

    @Test fun restartUsesTodayAndNetworkFailureDoesNotExtendFourteenDayDeadline() = runBlocking<Unit> {
        val day = TimeUnit.DAYS.toMillis(1)
        val start = day * 100
        var now = start
        var requests = 0
        var rate = 7.25
        fun restart() = CurrencyTables(
            today = { (now / day).toString() }, now = { now },
            read = { db.settingDao().query(it)?.value },
            write = { base, json -> db.settingDao().set(base, json) },
        ) { base ->
            requests++
            if (rate == 0.0) throw java.io.IOException()
            mapOf("USD" to CurrencyModel("USD", base, rate))
        }
        assertEquals(7.25, restart().getModel("usd", "CNY").rate, 0.0)
        now += day - 1
        val second = restart()
        assertEquals(start, second.lastUpdatedAt("cny"))
        assertEquals(7.25, second.getModel("USD", "CNY").rate, 0.0)
        assertTrue(second.refresh("CNY", force = false))
        assertEquals(1, requests)
        rate = 0.0
        now++
        assertFalse(second.refresh("CNY", force = false))
        assertEquals(2, requests)
        assertEquals(7.25, restart().getModel("USD", "CNY").rate, 0.0)
        assertTrue(restart().getModels("EUR").isEmpty())
        now = start + 14 * day
        assertEquals(7.25, restart().getModel("USD", "CNY").rate, 0.0)
        now++
        assertEquals(0.0, restart().getModel("USD", "CNY").rate, 0.0)
        assertEquals(start, restart().lastUpdatedAt("CNY"))
        rate = 7.0
        assertTrue(second.refresh("CNY", force = false))
        rate = 7.3
        assertTrue(second.refresh("CNY", force = true))
        assertEquals(7.3, restart().getModel("USD", "CNY").rate, 0.0)
    }

    @Test fun disabledServiceDoesNotEvenUseWarmRatesOrRefreshAndDraftOnlyRepairsItsCopy() = runBlocking<Unit> {
        val snapshot = """{"baseCurrency":"CNY","day":"${LocalDate.now()}","updatedAt":${System.currentTimeMillis()},"rates":{"CAD":5}}"""
        db.settingDao().set("currency_rates_CNY", snapshot)
        val row = BillInfoModel(money = 3.0, currency = CurrencyModel("CAD", "USD", 0.7).toJson())
        row.id = db.billInfoDao().insert(row)
        assertFalse(CurrencyService.ensureRate(row, "CNY"))
        assertFalse(CurrencyService.refresh("CNY", force = true))
        assertTrue(CurrencyService.getModels("CNY").isEmpty())
        assertEquals(0.0, CurrencyService.getModel("CAD", "CNY").rate, 0.0)
        db.settingDao().set(Setting.SETTING_CURRENCY_MANAGER, "true")
        val draft = row.copy()
        assertTrue(CurrencyService.ensureRate(draft, "CNY", persist = false))
        assertEquals(5.0, draft.currencyModel().rate, 0.0)
        assertEquals(row, db.billInfoDao().queryId(row.id))

        val replacement = row.copy(currency = "CNY", remark = "已核对")
        db.billInfoDao().update(replacement)
        assertFalse(CurrencyService.ensureRate(row, "CNY"))
        assertEquals(replacement, db.billInfoDao().queryId(row.id))
    }

    @Test(expected = CancellationException::class)
    fun cancellingRefreshNeverReturnsStaleSuccess() = runBlocking<Unit> {
        val tables = CurrencyTables({ "today" }) { throw CancellationException() }
        tables.refresh("CNY", force = true)
    }
}
