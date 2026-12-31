/*
 * Copyright (C) 2025 ankio(ankio@ankio.net)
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

package org.ezbook.server.tools

import java.time.Clock
import java.time.DateTimeException
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.Year
import java.time.ZoneOffset

/**
 * 日期时间工具
 *
 * 目标：将常见的日期时间字符串转换为 Unix 时间戳（毫秒/秒）。
 *
 * 解析策略（按优先级）：
 * 1) 纯数字：13位视为毫秒；10-12位视为秒
 * 2) ISO8601：按显式时区偏移换算，缺省时使用本地时区
 * 3) 常见格式：遍历一组常见的日期格式进行解析
 *
 * - 解析失败时抛出 IllegalArgumentException
 */
object DateUtils {

    /**
     * 将任意常见日期时间字符串解析为毫秒时间戳
     * @param input 输入字符串
     * @throws IllegalArgumentException 当输入不受支持时
     */
    fun toEpochMillis(input: String): Long = toEpochMillis(input, Clock.systemDefaultZone())

    internal fun toEpochMillis(input: String, clock: Clock): Long {
        val text = input.trim()
        if (text.isEmpty()) throw IllegalArgumentException("Empty datetime string")

        // 1) 纯数字：长度>=13 视为毫秒；10-12 视为秒
        if (text.matches(Regex("^-?\\d+"))) {
            return when {
                text.length >= 13 -> text.toLong()
                text.length in 10..12 -> text.toLong() * 1000
                else -> throw IllegalArgumentException("Unsupported numeric epoch length: ${text.length}")
            }
        }

        // 2) 启发式自动识别（非纯数字）
        return parseHeuristically(text, clock)
    }

    /**
     * 将常见日期时间字符串解析为秒时间戳（向下取整）
     */
    fun toEpochSeconds(input: String): Long = toEpochMillis(input) / 1000


    // 仅在时间后识别数字偏移，避免把纯日期末尾的日误作负时区。
    private val zoneSuffix = Regex("""[Zz]$|[+-]\d{2}(?::?\d{2})?$""")

    private fun parseHeuristically(input: String, clock: Clock): Long {
        val normalized = normalizeInput(input)
        val zone = zoneSuffix.find(normalized)?.takeIf {
            normalized.indexOf(' ') in 0 until it.range.first || it.value.equals("Z", ignoreCase = true)
        }
        val parts = normalized.take(zone?.range?.first ?: normalized.length).trimEnd().split(" ", limit = 2)
        val (y, m, d) = parseDatePart(parts.first(), clock)
            ?: throw IllegalArgumentException("Unsupported datetime format: $input")
        try {
            val time = parts.getOrNull(1)?.let(::parseTimePart) ?: LocalTime.MIDNIGHT
            val dateTime = LocalDateTime.of(y, m, d, time.hour, time.minute, time.second)
            val offset = zone?.let { ZoneOffset.of(it.value.uppercase()) }
            return dateTime.atZone(offset ?: clock.zone).toInstant().toEpochMilli()
        } catch (e: DateTimeException) {
            throw IllegalArgumentException("Invalid time or offset", e)
        }
    }

    /**
     * 将自然语言/中日韩单位与常见分隔替换为标准形式：
     * - 日期分隔统一为 '-'，日期与时间用单个空格分隔
     * - 时间分隔统一为 ':'，毫秒以 '.'
     * - 'T' 视为空格
     */
    private fun normalizeInput(input: String): String {
        val lower = input.trim()
            // 去掉小数秒（18:50:30.123），否则下方 '.' -> '-' 会破坏时间部分
            .replace(Regex("(\\d{1,2}:\\d{2}:\\d{2})[.,]\\d+"), "$1")
            .replace("T", " ", ignoreCase = true)
            .replace("年", "-")
            .replace("月", "-")
            .replace("日", " ")
            .replace("号", " ")
            .replace("时", ":")
            .replace("点", ":")
            .replace("分", ":")
            .replace("秒", "")
            .replace("/", "-")
            .replace(".", "-")
        // 「18时50分」规范化后形如「18:50:」，去掉末尾多余的冒号
        return lower.replace("\\s+".toRegex(), " ").trim().trimEnd(':').trim()
    }

    private fun parseDatePart(date: String, clock: Clock): Triple<Int, Int, Int>? {
        if (date.isEmpty()) return null
        // 纯数字日期（可能是 yyyyMMdd 或 MMdd）
        if (date.matches(Regex("^\\d{8}$"))) {
            val y = date.substring(0, 4).toInt()
            val m = date.substring(4, 6).toInt()
            val d = date.substring(6, 8).toInt()
            return if (isValidDate(y, m, d)) Triple(y, m, d) else null
        }
        if (date.matches(Regex("^\\d{4}$"))) {
            // MMdd 格式，补充当前年份
            val y = currentYear(clock)
            val m = date.substring(0, 2).toInt()
            val d = date.substring(2, 4).toInt()
            return if (isValidDate(y, m, d)) Triple(y, m, d) else null
        }

        val tokens = date.split("-").filter { it.isNotBlank() }

        // 只有月日（如 "01-05"），补充当前年份
        if (tokens.size == 2) {
            val a = tokens[0].toIntOrNull() ?: return null
            val b = tokens[1].toIntOrNull() ?: return null
            val (m, d) = resolveMonthDay(a, b)
            val y = currentYear(clock)
            return if (isValidDate(y, m, d)) Triple(y, m, d) else null
        }
        
        if (tokens.size < 3) return null

        // 找出 4 位年份位置
        val yearIdx = tokens.indexOfFirst { it.length == 4 && it.all { c -> c.isDigit() } }
        val (y, m, d) = if (yearIdx >= 0) {
            val year = tokens[yearIdx].toInt()
            val rest = tokens.filterIndexed { idx, _ -> idx != yearIdx }
            val a = rest.getOrNull(0)?.toIntOrNull() ?: return null
            val b = rest.getOrNull(1)?.toIntOrNull() ?: return null
            // 年在前（YYYY-..-..）时固定按 年-月-日 解释，避免受 Locale 影响导致月日互换
            val (month, day) = if (yearIdx == 0) a to b else resolveMonthDay(a, b)
            Triple(year, month, day)
        } else {
            // 无 4 位年份：尝试三段推断（如 dd-MM-yy 或 dd-MM-yyyy 已在上分支）
            val a = tokens.getOrNull(0)?.toIntOrNull() ?: return null
            val b = tokens.getOrNull(1)?.toIntOrNull() ?: return null
            val c = tokens.getOrNull(2)?.toIntOrNull() ?: return null
            // 若第三段是 4 位，则为年；否则使用 2000-2099 假定（避免歧义引入异常）
            val year = when {
                tokens[2].length == 4 -> c
                tokens[0].length == 4 -> a
                else -> (if (c < 100) 2000 + c else c)
            }
            val firstTwo =
                if (tokens[0].length == 4) listOf(tokens[1].toInt(), tokens[2].toInt()) else listOf(
                    a,
                    b
                )
            val (month, day) = resolveMonthDay(firstTwo[0], firstTwo[1])
            Triple(year, month, day)
        }

        return if (isValidDate(y, m, d)) Triple(y, m, d) else null
    }

    /**
     * 校验给定年月日是否构成有效日期。
     */
    private fun isValidDate(year: Int, month: Int, day: Int): Boolean {
        if (month !in 1..12) return false
        val maxDay = maxDayOfMonth(year, month)
        return day in 1..maxDay
    }

    /**
     * 返回指定年月的最大天数，闰年 2 月为 29 天。
     */
    private fun maxDayOfMonth(year: Int, month: Int): Int {
        return when (month) {
            1, 3, 5, 7, 8, 10, 12 -> 31
            4, 6, 9, 11 -> 30
            2 -> if (isLeapYear(year)) 29 else 28
            else -> 0
        }
    }

    /**
     * 闰年判定：公历规则。
     */
    private fun isLeapYear(year: Int): Boolean {
        return (year % 4 == 0 && year % 100 != 0) || (year % 400 == 0)
    }

    internal fun currentYear(clock: Clock = Clock.systemDefaultZone()): Int = Year.now(clock).value

    /**
     * 解析月日顺序：
     * - 若一方 > 12，则该值为日（另一方为月）。
     * - 否则默认使用 MDY（“月在前、日在后”）。
     */
    private fun resolveMonthDay(x: Int, y: Int): Pair<Int, Int> {
        return when {
            x > 12 && y in 1..12 -> y to x // x 是日
            y > 12 && x in 1..12 -> x to y // y 是日
            else -> x to y // 默认 MDY
        }
    }

    private fun parseTimePart(timeRaw: String): LocalTime {
        val parts = when {
            timeRaw.matches(Regex("""\d{1,2}(?::\d{1,2}){0,2}""")) -> timeRaw.split(':')
            timeRaw.matches(Regex("""\d{4}(?:\d{2})?""")) -> timeRaw.chunked(2)
            else -> throw IllegalArgumentException("Unsupported time format: $timeRaw")
        }
        return LocalTime.of(parts[0].toInt(), parts.getOrNull(1)?.toInt() ?: 0, parts.getOrNull(2)?.toInt() ?: 0)
    }
}
