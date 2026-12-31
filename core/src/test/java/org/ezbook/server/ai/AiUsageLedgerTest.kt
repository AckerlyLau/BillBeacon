/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.ai

import java.time.LocalDate
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.ezbook.server.runtime.CoreRuntime
import org.ezbook.server.testing.CoreTestBase
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class AiUsageLedgerTest : CoreTestBase() {
    private val monthly = AiBudgetConfig(
        inputPricePerMillion = 0.1, limitAmount = 1.0, period = AiBudgetPeriod.MONTHLY,
        pauseBackgroundOnLimit = true,
    )
    private val profile = AiModelProfile(
        "fixture", "test-profile", AiProtocol.OPENAI_CHAT, "https://example.invalid", "test-model", monthly,
    )
    private val unit = TokenUsage(uncachedInput = 1_000_000)

    @After fun clearHandler() {
        CoreRuntime.setAiNoticeHandler(null)
    }

    @Test fun countsCompletedCallsAndAppliesEachRequestsPricesWithoutRetroactiveRepricing() {
        val store = AiUsageStore()
        val prices = monthly.copy(inputPricePerMillion = 2.0, cachedInputPricePerMillion = 0.5, outputPricePerMillion = 4.0)
        val priced = profile.copy(budget = prices)
        store.record(priced, TokenUsage(250_000, 1_000_000, 50_000))
        assertEquals(1.2, store.snapshot(priced).cost, 0.0)
        store.record(priced, null)
        assertEquals(AiUsageSnapshot(2, TokenUsage(250_000, 1_000_000, 50_000), 1.2), store.snapshot(priced))
        // 未填缓存价按输入单价，未填输出价按零。显式免费缓存不能按输入价计费。
        store.record(profile, TokenUsage(cachedInput = 500_000, output = 10))
        store.record(profile.copy(budget = monthly.copy(cachedInputPricePerMillion = 0.0)), TokenUsage(cachedInput = 75))
        assertEquals(AiUsageSnapshot(4, TokenUsage(250_000, 1_500_075, 50_010), 1.25), store.snapshot(profile))
    }

    @Test fun raisingTheLimitRearmsOnlyThresholdsAboveCurrentSpending() {
        val store = AiUsageStore()
        val notices = listOf("budget_warning", "budget_limit")
        assertEquals(notices, store.record(profile, TokenUsage(10_000_000)))
        val raised = profile.copy(budget = monthly.copy(limitAmount = 2.0))
        assertFalse(store.backgroundPaused(raised))
        assertEquals(listOf("budget_warning"), store.record(raised, TokenUsage(6_000_000)))
        assertTrue(store.record(raised, unit).isEmpty())
        assertEquals(listOf("budget_limit"), store.record(raised, TokenUsage(3_000_000)))
        assertTrue(store.backgroundPaused(raised))
        val slightlyHigher = raised.copy(budget = monthly.copy(limitAmount = 2.1))
        assertEquals(listOf("budget_limit"), store.record(slightlyHigher, unit))
    }

    @Test fun exactLimitAndNoticeFlagsSurviveReloadAndCallbackFailure() {
        val notices = mutableListOf<Pair<String, String>>()
        CoreRuntime.setAiNoticeHandler { id, code ->
            notices.add(id to code)
            error("notification unavailable")
        }
        repeat(7) { AiUsageLedger.record(profile, unit) }
        assertTrue(notices.isEmpty())
        AiUsageLedger.record(profile, unit)
        assertEquals(listOf(profile.id to "budget_warning"), notices)
        AiUsageLedger.attach(app.noBackupFilesDir)
        AiUsageLedger.record(profile, unit)
        AiUsageLedger.checkBudget(profile)
        AiUsageLedger.record(profile, unit)
        assertEquals(1.0, AiUsageLedger.snapshot(profile).cost, 0.0)
        assertEquals("budget_exceeded", assertThrows(AiFailure::class.java) {
            AiUsageLedger.checkBudget(profile)
        }.code)
        AiUsageLedger.attach(app.noBackupFilesDir)
        AiUsageLedger.checkBudget(profile.copy(budget = monthly.copy(pauseBackgroundOnLimit = false)))
        AiUsageLedger.record(profile, unit)
        assertEquals(11L, AiUsageLedger.snapshot(profile).requests)
        assertEquals(listOf(profile.id to "budget_warning", profile.id to "budget_limit"), notices)
        val stored = app.noBackupFilesDir.resolve("ai-usage.json").readText()
        assertFalse(listOf(profile.name, profile.baseUrl, profile.model).any { it in stored })
        AiUsageLedger.reset(profile)
        AiUsageLedger.attach(app.noBackupFilesDir)
        AiUsageLedger.checkBudget(profile)
        assertEquals(AiUsageSnapshot(), AiUsageLedger.snapshot(profile))
        AiUsageLedger.record(profile, TokenUsage(8_000_000))
        assertEquals("budget_warning", notices.last().second)
    }

    @Test fun rollsAtLocalMondayMonthQuarterAndYearAndRearmsNotices() {
        fun boundary(period: AiBudgetPeriod, same: String, last: String, next: String) {
            var day = LocalDate.parse(same)
            val store = AiUsageStore { day }
            val target = profile.copy(budget = monthly.copy(period = period))
            assertEquals(listOf("budget_warning", "budget_limit"), store.record(target, TokenUsage(10_000_000)))
            day = LocalDate.parse(last)
            assertEquals(1L, store.snapshot(target).requests)
            assertThrows(AiFailure::class.java) { store.checkBudget(target) }
            day = LocalDate.parse(next)
            assertEquals(AiUsageSnapshot(), store.snapshot(target))
            store.checkBudget(target)
            assertEquals(listOf("budget_warning"), store.record(target, TokenUsage(8_000_000)))
        }
        boundary(AiBudgetPeriod.WEEKLY, "2025-12-29", "2026-01-04", "2026-01-05")
        boundary(AiBudgetPeriod.MONTHLY, "2024-02-01", "2024-02-29", "2024-03-01")
        boundary(AiBudgetPeriod.QUARTERLY, "2026-01-01", "2026-03-31", "2026-04-01")
        boundary(AiBudgetPeriod.QUARTERLY, "2026-04-01", "2026-06-30", "2026-07-01")
        boundary(AiBudgetPeriod.QUARTERLY, "2026-07-01", "2026-09-30", "2026-10-01")
        boundary(AiBudgetPeriod.QUARTERLY, "2026-10-01", "2026-12-31", "2027-01-01")
        boundary(AiBudgetPeriod.YEARLY, "2026-01-01", "2026-12-31", "2027-01-01")
    }

    @Test fun disabledWarningStillAllowsLimitAndRemovingPricesDoesNotErasePriorSpending() {
        val store = AiUsageStore()
        val quiet = profile.copy(budget = monthly.copy(warningPercent = 0))
        assertTrue(store.record(quiet, TokenUsage(9_000_000)).isEmpty())
        assertEquals(listOf("budget_limit"), store.record(quiet, unit))
        assertThrows(AiFailure::class.java) { store.checkBudget(quiet) }
        val unpriced = profile.copy(budget = monthly.copy(inputPricePerMillion = null))
        assertThrows(AiFailure::class.java) { store.checkBudget(unpriced) }
        store.reset(unpriced)
        assertTrue(store.record(unpriced, unit).isEmpty())
        store.checkBudget(unpriced)
        val none = profile.copy(budget = monthly.copy(period = AiBudgetPeriod.NONE))
        assertTrue(store.record(none, TokenUsage(20_000_000)).isEmpty())
        store.checkBudget(none)
        val plain = profile.copy(id = "plain", budget = null)
        store.record(plain, unit)
        assertEquals(AiUsageSnapshot(1, unit, 0.0), store.snapshot(plain))
        val draft = profile.copy(id = "")
        store.record(draft, unit)
        assertEquals(AiUsageSnapshot(), store.snapshot(draft))
    }

    @Test fun resetOnlyAffectsCurrentCurrencyAndPeriodAndDeleteOnlyAffectsOneProfile() {
        val usd = profile.copy(budget = monthly.copy(currency = "USD"))
        val weekly = profile.copy(budget = monthly.copy(period = AiBudgetPeriod.WEEKLY))
        val other = profile.copy(id = "other")
        val rows = listOf(profile, usd, weekly, other)
        rows.forEach { AiUsageLedger.record(it, unit) }
        AiUsageLedger.reset(profile)
        assertEquals(AiUsageSnapshot(), AiUsageLedger.snapshot(profile))
        for (target in listOf(usd, weekly, other)) {
            assertEquals(AiUsageSnapshot(1, unit, 0.1), AiUsageLedger.snapshot(target))
        }
        AiUsageLedger.remove(profile.id)
        AiUsageLedger.attach(app.noBackupFilesDir)
        for (target in listOf(profile, usd, weekly)) assertEquals(AiUsageSnapshot(), AiUsageLedger.snapshot(target))
        assertEquals(1L, AiUsageLedger.snapshot(other).requests)
    }

    @Test fun concurrentCallsCountOnceAndOnlyOneCallerClaimsEachThreshold() = runBlocking {
        val store = AiUsageStore()
        val notices = ConcurrentLinkedQueue<String>()
        List(8) {
            launch(Dispatchers.Default) {
                repeat(10) { store.record(profile, unit).forEach { notices += it } }
            }
        }.joinAll()
        assertEquals(AiUsageSnapshot(80, TokenUsage(80_000_000), 8.0), store.snapshot(profile))
        assertEquals(listOf("budget_limit", "budget_warning"), notices.sorted())
    }
}
