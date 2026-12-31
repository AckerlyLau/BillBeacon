package org.ezbook.server.tools

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import org.junit.Assert.assertThrows
import java.util.Calendar
import java.util.TimeZone

class DateUtilsTest {
    private lateinit var saved: TimeZone

    @Before fun setUp() {
        saved = TimeZone.getDefault(); TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"))
    }

    @After fun tearDown() = TimeZone.setDefault(saved)

    private fun at(y: Int, m: Int, d: Int, h: Int = 0, mi: Int = 0, s: Int = 0): Long =
        Calendar.getInstance().apply { clear(); set(y, m - 1, d, h, mi, s) }.timeInMillis

    private val year get() = Calendar.getInstance().get(Calendar.YEAR)

    @Test fun epochNumbers() {
        assertEquals(1792061335655L, DateUtils.toEpochMillis("1792061335655"))
        assertEquals(1792061335000L, DateUtils.toEpochMillis("1792061335"))
        assertEquals(1792061335L, DateUtils.toEpochSeconds("1792061335655"))
    }

    @Test(expected = IllegalArgumentException::class) fun emptyThrows() { DateUtils.toEpochMillis("  ") }
    @Test(expected = IllegalArgumentException::class) fun shortNumberThrows() { DateUtils.toEpochMillis("12345") }
    @Test(expected = IllegalArgumentException::class) fun invalidDateThrows() { DateUtils.toEpochMillis("2025-02-30 10:00") }

    @Test fun isoAndCommon() {
        assertEquals(at(2026, 10, 15, 18, 50, 30), DateUtils.toEpochMillis("2026-10-15 18:50:30"))
        assertEquals(at(2026, 10, 15, 18, 50, 30), DateUtils.toEpochMillis("2026-10-15T18:50:30+08:00"))
        assertEquals(at(2026, 10, 15, 18, 50), DateUtils.toEpochMillis("2026/10/15 18:50"))
        assertEquals(at(2026, 10, 15, 18, 50, 30), DateUtils.toEpochMillis("20261015 185030"))
        assertEquals(at(2024, 2, 29), DateUtils.toEpochMillis("2024-02-29"))
        assertEquals(at(2026, 10, 15), DateUtils.toEpochMillis("2026-10-15"))
    }

    @Test fun chineseFormats() {
        assertEquals(at(2026, 10, 15, 18, 50), DateUtils.toEpochMillis("2026年10月15日 18:50"))
        assertEquals(at(2026, 10, 15, 18, 50), DateUtils.toEpochMillis("2026年10月15日18时50分"))
        assertEquals(at(year, 10, 15, 18, 50), DateUtils.toEpochMillis("10月15日18:50"))
        assertEquals(at(2026, 10, 15, 9, 5, 7), DateUtils.toEpochMillis("2026年10月15日 09时05分07秒"))
    }

    @Test fun fractionalSecondsAndZone() {
        assertEquals(at(2026, 10, 15, 18, 50, 30), DateUtils.toEpochMillis("2026-10-15 18:50:30.123"))
        assertEquals(at(2026, 10, 16, 2, 50, 30), DateUtils.toEpochMillis("2026-10-15T18:50:30.5Z"))
        assertEquals(at(2026, 10, 16, 9, 50), DateUtils.toEpochMillis("2026-10-15 18:50-0700"))
    }

    @Test fun dayMonthOrder() {
        assertEquals(at(2026, 10, 25), DateUtils.toEpochMillis("25-10-2026"))
        assertEquals(at(2026, 10, 25), DateUtils.toEpochMillis("10-25-2026"))
        assertEquals(at(2026, 3, 4), DateUtils.toEpochMillis("03-04-26"))
    }

    @Test fun missingYearUsesLocalCalendarEvenBeforeMarch() {
        val newYear = Instant.parse("2026-12-31T16:00:00Z")
        val zone = ZoneId.of("Asia/Shanghai")
        assertEquals(2026, DateUtils.currentYear(Clock.fixed(newYear, ZoneOffset.UTC)))
        val local = Clock.fixed(newYear, zone)
        assertEquals(2027, DateUtils.currentYear(local))
        assertEquals(at(2027, 1, 1), DateUtils.toEpochMillis("01月01日", local))
        assertEquals(at(2027, 1, 1), DateUtils.toEpochMillis("0101 0000", local))
        for (date in listOf("2027-02-28", "2027-03-01", "2028-02-29", "2028-03-01")) {
            val instant = Instant.parse(date + "T00:00:00Z")
            val fixed = Clock.fixed(instant, zone)
            assertEquals(instant.toEpochMilli(), DateUtils.toEpochMillis(date.takeLast(5) + " 08:00", fixed))
        }
        assertThrows(IllegalArgumentException::class.java) { DateUtils.toEpochMillis("02-29", local) }
    }

    @Test fun explicitOffsetsHonorMidnightAndInvalidTimesNeverRollOver() {
        for (suffix in listOf("Z", "z", "+00:00")) {
            assertEquals(at(2027, 1, 1, 1), DateUtils.toEpochMillis("2026-12-31T17:00:00$suffix"))
        }
        assertEquals(at(2026, 12, 31, 23), DateUtils.toEpochMillis("2027-01-01T00:00:00+09:00"))
        assertEquals(at(2027, 1, 1, 8), DateUtils.toEpochMillis("2026-12-31T23:00-01:00"))
        for (time in listOf("25:99:99", "24:00", "23:60", "23:59:60", "2500", "235960", "11:00+27:00")) {
            assertThrows(IllegalArgumentException::class.java) { DateUtils.toEpochMillis("2027-01-01 $time") }
        }
    }
}
