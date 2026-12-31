/*
 * Copyright (C) 2026 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.ai

import android.util.AtomicFile
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.math.BigDecimal
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.TemporalAdjusters

/** 只统计已保存档案。宿主初始化前可在内存中使用，初始化后只写本机不参与备份的目录。 */
object AiUsageLedger {
    @Volatile private var store = AiUsageStore()
    private var savedIds: Set<String>? = null

    /** 宿主只同步现存档案 ID。切换用途保留原档案的在途用量，删除则先撤销入账资格。 */
    @Synchronized
    fun setProfiles(profiles: List<AiModelProfile>?) {
        savedIds = profiles?.mapTo(mutableSetOf()) { it.id }
    }

    internal fun attach(directory: File) {
        store = AiUsageStore(AtomicFile(File(directory, "ai-usage.json")))
    }

    fun snapshot(profile: AiModelProfile): AiUsageSnapshot = store.snapshot(profile)
    fun reset(profile: AiModelProfile) = store.reset(profile)
    fun remove(profileId: String) = store.remove(profileId)
    fun checkBudget(profile: AiModelProfile) = store.checkBudget(profile)
    fun backgroundPaused(profile: AiModelProfile) = store.backgroundPaused(profile)

    fun record(profile: AiModelProfile, usage: TokenUsage?) {
        val notices = synchronized(this) {
            if (savedIds?.contains(profile.id) == false) return
            store.record(profile, usage)
        }
        // 释放锁之后再调用宿主，避免与正在删除档案的偏好写入相互等待。
        notices.forEach { AiRuntime.notify(profile.id, it) }
    }
}

private fun AiBudgetPeriod.start(day: LocalDate): String = when (this) {
    AiBudgetPeriod.NONE -> ""
    AiBudgetPeriod.WEEKLY -> day.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).toString()
    AiBudgetPeriod.MONTHLY -> day.withDayOfMonth(1).toString()
    AiBudgetPeriod.QUARTERLY -> day.withDayOfMonth(1).minusMonths((day.monthValue - 1) % 3L).toString()
    AiBudgetPeriod.YEARLY -> day.withDayOfYear(1).toString()
}

/** 每个档案按币种、周期分别保留一份当期合计。变更单价只影响后续请求。 */
internal class AiUsageStore(
    private val file: AtomicFile? = null,
    private val today: () -> LocalDate = { LocalDate.now() },
) {
    private val data by lazy {
        runCatching { file?.readFully()?.let { JsonParser.parseString(it.decodeToString()).asJsonObject } }
            .getOrNull() ?: JsonObject()
    }

    private fun persist() {
        val target = file ?: return
        var stream: FileOutputStream? = null
        try {
            stream = target.startWrite()
            stream.write(data.toString().encodeToByteArray())
            target.finishWrite(stream)
        } catch (_: IOException) {
            // 保留内存计数。下次写入会携带累计值，不因本地存储失败重发模型请求。
            stream?.let(target::failWrite)
        }
    }

    private val AiModelProfile.config get() = budget?.normalized() ?: AiBudgetConfig()
    private val AiBudgetConfig.key get() = "${period.id}-$currency"

    private fun bucket(id: String, config: AiBudgetConfig): JsonObject {
        val start = config.period.start(today())
        val current = data.getAsJsonObject(id)?.getAsJsonObject(config.key)
        return current?.takeIf { it["start"]?.asString == start } ?: JsonObject().apply { addProperty("start", start) }
    }

    @Synchronized
    fun reset(profile: AiModelProfile) {
        if (data.getAsJsonObject(profile.id)?.remove(profile.config.key) != null) persist()
    }

    @Synchronized
    fun remove(profileId: String) {
        if (data.remove(profileId) != null) persist()
    }

    private fun JsonObject.count(key: String) = get(key)?.asLong ?: 0L
    private val JsonObject.cost: BigDecimal get() = get("cost")?.asBigDecimal ?: BigDecimal.ZERO

    @Synchronized
    fun snapshot(profile: AiModelProfile): AiUsageSnapshot {
        val row = bucket(profile.id, profile.config)
        return AiUsageSnapshot(
            row.count("requests"), TokenUsage(row.count("input"), row.count("cached"), row.count("output")),
            row.cost.toDouble(),
        )
    }

    @Synchronized
    fun backgroundPaused(profile: AiModelProfile): Boolean {
        val config = profile.config
        if (!config.pauseBackgroundOnLimit) return false
        val limit = config.activeLimit ?: return false
        return bucket(profile.id, config).cost >= limit.toBigDecimal()
    }

    fun checkBudget(profile: AiModelProfile) {
        if (backgroundPaused(profile)) throw AiFailure("budget_exceeded")
    }

    @Synchronized
    fun record(profile: AiModelProfile, usage: TokenUsage?): List<String> {
        if (profile.id.isBlank()) return emptyList()
        val config = profile.config
        val row = bucket(profile.id, config)
        row.addProperty("requests", row.count("requests") + 1)
        val notice = usage?.let { row.addUsage(config, it) }
        val account = data.getAsJsonObject(profile.id) ?: JsonObject().also { data.add(profile.id, it) }
        account.add(config.key, row)
        persist()
        return notice.orEmpty()
    }

    private fun JsonObject.addUsage(config: AiBudgetConfig, usage: TokenUsage): List<String> {
        fun charge(key: String, tokens: Long, price: Double?): BigDecimal {
            val added = tokens.coerceAtLeast(0)
            addProperty(key, count(key) + added)
            return added.toBigDecimal() * (price ?: 0.0).toBigDecimal()
        }
        val units = charge("input", usage.uncachedInput, config.inputPricePerMillion) +
            charge("cached", usage.cachedInput, config.cachedInputPricePerMillion ?: config.inputPricePerMillion) +
            charge("output", usage.output, config.outputPricePerMillion)
        val previous = cost
        val total = previous + units.movePointLeft(6)
        addProperty("cost", total)

        val limit = config.activeLimit?.toBigDecimal() ?: return emptyList()
        val warning = (limit * config.warningPercent.toBigDecimal()).movePointLeft(2)
        // 调高限额后按本次请求之前的费用重新启用尚未达到的提醒，不能漏掉本次跨线。
        if (previous < limit) remove("limited")
        if (previous < warning) remove("warned")
        if (get("limited")?.asBoolean == true) return emptyList()
        // 单次请求也可能同时跨过两条线。两个标记与累计费用一起提交，锁外再通知。
        val notices = mutableListOf<String>()
        if (config.warningPercent > 0 && get("warned")?.asBoolean != true && total >= warning) {
            addProperty("warned", true)
            notices += "budget_warning"
        }
        if (total >= limit) {
            addProperty("limited", true)
            notices += "budget_limit"
        }
        return notices
    }
}
