/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.tools

import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** 账单展示、协议和日志共用不可变格式器。每次格式化获取时区，支持进程内切换。 */
enum class LedgerTime(pattern: String) {
    DATE("yyyy-MM-dd"),
    MINUTE("yyyy-MM-dd HH:mm"),
    SECOND("yyyy-MM-dd HH:mm:ss"),
    SHORT("MM-dd HH:mm"),
    CLOCK("HH:mm"),
    FILE("yyyy-MM-dd_HH-mm-ss");

    private val formatter = DateTimeFormatter.ofPattern(pattern, Locale.ROOT)

    fun format(epochMillis: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault()): String =
        formatter.format(Instant.ofEpochMilli(epochMillis).atZone(zone))
}

internal fun minute(time: Long): String = LedgerTime.MINUTE.format(time)

internal fun localDate(millis: Long): LocalDate =
    Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()).toLocalDate()

internal fun LocalDate.startMillis(zone: ZoneId = ZoneId.systemDefault()): Long =
    atStartOfDay(zone).toInstant().toEpochMilli()

internal fun parseTime(value: String): Long? {
    value.toLongOrNull()?.let { return if (it in 1_000_000_000..9_999_999_999) it * 1000 else it }
    val text = value.trim().replace(' ', 'T')
    val zone = ZoneId.systemDefault()
    return runCatching {
        if ('T' in text) LocalDateTime.parse(text).atZone(zone).toInstant().toEpochMilli()
        else LocalDate.parse(text).atStartOfDay(zone).toInstant().toEpochMilli()
    }.getOrNull()
}
