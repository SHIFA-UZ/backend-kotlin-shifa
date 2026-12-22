package com.shifa.payments.domain

import com.shifa.payments.domain.FinancePeriod.Bucket
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset

class FinancePeriodTest {
    private val tashkent = ZoneId.of("Asia/Tashkent")

    private fun resolve(code: String, now: String, zone: ZoneId = tashkent): FinancePeriod =
        requireNotNull(FinancePeriod.resolve(code, zone, Clock.fixed(Instant.parse(now), ZoneOffset.UTC)))

    /** Local midnight of [date] in [zone]. */
    private fun day(date: String, zone: ZoneId = tashkent): Instant = LocalDate.parse(date).atStartOfDay(zone).toInstant()

    @Test
    fun `30d covers today and the 29 days before it`() {
        val p = resolve("30d", "2026-12-22T10:00:00Z")
        assertEquals(LocalDate.parse("2026-11-23"), p.fromDate)
        assertEquals(day("2026-11-23"), p.from)
        assertEquals(day("2026-12-23"), p.to)
        assertEquals(day("2026-10-24"), p.previousFrom)
        assertEquals(day("2026-11-23"), p.previousTo)
        assertEquals(Bucket.WEEK, p.bucket)
    }

    @Test
    fun `mtd starts on the first of the month and its previous window is the same days one month back`() {
        val p = resolve("mtd", "2026-12-22T10:00:00Z")
        assertEquals(day("2026-12-01"), p.from)
        assertEquals(day("2026-12-23"), p.to)
        assertEquals(day("2026-11-01"), p.previousFrom)
        assertEquals(day("2026-11-23"), p.previousTo)
        assertEquals(Bucket.WEEK, p.bucket)
    }

    @Test
    fun `3m starts on the first of the month two months back`() {
        val p = resolve("3m", "2026-12-22T10:00:00Z")
        assertEquals(day("2026-10-01"), p.from)
        assertEquals(day("2026-07-01"), p.previousFrom)
        assertEquals(day("2026-09-23"), p.previousTo)
        assertEquals(Bucket.WEEK, p.bucket)
    }

    @Test
    fun `6m starts five months back and uses month buckets`() {
        val p = resolve("6m", "2026-12-22T10:00:00Z")
        assertEquals(day("2026-07-01"), p.from)
        assertEquals(day("2026-01-01"), p.previousFrom)
        assertEquals(day("2026-06-23"), p.previousTo)
        assertEquals(Bucket.MONTH, p.bucket)
    }

    @Test
    fun `the previous window of 31 March mtd ends on the last day of February`() {
        // The window is [from, to): ending at 1 March means 28 February (2027) or 29 February (2028) is its last day.
        for (year in listOf(2027, 2028)) {
            val p = resolve("mtd", "$year-03-31T10:00:00Z")
            assertEquals(day("$year-02-01"), p.previousFrom)
            assertEquals(day("$year-03-01"), p.previousTo)
        }
    }

    @Test
    fun `a period crossing new year is correct`() {
        val p30 = resolve("30d", "2027-01-10T10:00:00Z")
        assertEquals(day("2026-12-12"), p30.from)
        assertEquals(day("2027-01-11"), p30.to)
        val mtd = resolve("mtd", "2027-01-10T10:00:00Z")
        assertEquals(day("2026-12-01"), mtd.previousFrom)
        assertEquals(day("2026-12-11"), mtd.previousTo)
        assertEquals(day("2026-11-01"), resolve("3m", "2027-01-10T10:00:00Z").from)
    }

    @Test
    fun `bounds follow the clinic time zone, not UTC`() {
        val p = resolve("mtd", "2026-12-31T20:00:00Z")
        assertEquals(LocalDate.parse("2027-01-01"), p.fromDate)
        assertEquals(Instant.parse("2026-12-31T19:00:00Z"), p.from)
        assertEquals(Instant.parse("2027-01-01T19:00:00Z"), p.to)
    }

    @Test
    fun `a zone with daylight saving keeps local midnights`() {
        val berlin = ZoneId.of("Europe/Berlin")
        // 28 March 2027 is the last Sunday of March: clocks go from +01:00 to +02:00.
        val p = resolve("30d", "2027-03-28T12:00:00Z", berlin)
        assertEquals(Instant.parse("2027-02-26T23:00:00Z"), p.from)
        assertEquals(Instant.parse("2027-03-28T22:00:00Z"), p.to)
        listOfNotNull(p.from, p.to, p.previousFrom, p.previousTo).forEach { assertEquals(LocalTime.MIDNIGHT, it.atZone(berlin).toLocalTime()) }
    }

    @Test
    fun `all has no bounds`() {
        val p = resolve("all", "2026-12-22T10:00:00Z")
        assertNull(p.from)
        assertNull(p.to)
        assertNull(p.previousFrom)
        assertNull(p.previousTo)
        assertNull(p.fromDate)
        assertEquals(Bucket.NONE, p.bucket)
    }

    @Test
    fun `an unknown code resolves to nothing`() {
        assertNull(FinancePeriod.resolve("ALL", tashkent, Clock.systemUTC()))
        assertNull(FinancePeriod.resolve("1y", tashkent, Clock.systemUTC()))
    }
}
