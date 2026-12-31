/*
 * Copyright (C) 2027 BillBeacon Contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package org.ezbook.server.tools

import java.time.Instant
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
