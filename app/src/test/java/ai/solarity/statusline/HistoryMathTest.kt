package ai.solarity.statusline

import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Locale

class HistoryMathTest {
    private val zone = ZoneId.of("Europe/Istanbul")
    private fun at(text: String) = LocalDateTime.parse(text).atZone(zone).toInstant().toEpochMilli()

    @Test fun durationIsShortAndUsesDigits() {
        assertEquals("< 1 s", HistoryMath.duration(400))
        assertEquals("45 s", HistoryMath.duration(45_000))
        assertEquals("4 min 30 s", HistoryMath.duration(270_000))
        assertEquals("4 min", HistoryMath.duration(240_000))
        assertEquals("2 h 5 min", HistoryMath.duration((2 * 3600 + 5 * 60 + 9) * 1000L))
        assertEquals("3 d 4 h", HistoryMath.duration((3 * 86_400 + 4 * 3600) * 1000L))
        assertEquals("< 1 s", HistoryMath.duration(-5))
    }

    @Test fun pagingAlwaysHasAtLeast1Page() {
        assertEquals(1, HistoryMath.pages(0))
        assertEquals(1, HistoryMath.pages(50))
        assertEquals(3, HistoryMath.pages(128))
        assertEquals("Page 2 of 3", HistoryMath.pageLabel(1, 128))
        assertEquals("Page 1 of 1", HistoryMath.pageLabel(4, 0))
        assertEquals(2, HistoryMath.clampPage(9, 128))
        assertEquals(0, HistoryMath.clampPage(-1, 128))
    }

    @Test fun countLineNamesFilteredMatches() {
        assertEquals("128 alerts", HistoryMath.countLine(128, 128, false))
        assertEquals("1 alert", HistoryMath.countLine(1, 1, false))
        assertEquals("3 of 128 alerts match", HistoryMath.countLine(3, 128, true))
        assertEquals("0 alerts", HistoryMath.countLine(0, 0, false))
    }

    @Test fun speedUsesKAndM() {
        assertEquals("0 K/s", HistoryMath.speed(0.0))
        assertEquals("0.5 K/s", HistoryMath.speed(512.0))
        assertEquals("1.5 K/s", HistoryMath.speed(1500.0))
        assertEquals("250 K/s", HistoryMath.speed(250 * 1000.0))
        assertEquals("2 M/s", HistoryMath.speed(2 * 1000 * 1000.0))
        assertEquals("1.5 M/s", HistoryMath.speed(1.5 * 1000 * 1000))
    }

    @Test fun speedSwitchesToMWhereKWouldRoundTo1000() {
        // Issue #10: 999,500 to 999,999 B/s read "1000 K/s".
        assertEquals("999 K/s", HistoryMath.speed(999_499.0))
        assertEquals("1 M/s", HistoryMath.speed(999_500.0))
        assertEquals("1 M/s", HistoryMath.speed(999_999.0))
    }

    @Test fun speedTicksCoverTheMaximumOnARoundLadder() {
        val ticks = HistoryMath.speedTicks(3.3 * 1000 * 1000)
        assertEquals(0.0, ticks.first(), 0.0)
        assertTrue(ticks.last() >= 3.3 * 1000 * 1000)
        assertEquals(listOf("0 K/s", "1 M/s", "2 M/s", "3 M/s", "4 M/s"), ticks.map(HistoryMath::speed))
        val idle = HistoryMath.speedTicks(0.0)
        assertTrue(idle.size >= 2)
        assertTrue(idle.last() > 0)
        val tiny = HistoryMath.speedTicks(200.0).map(HistoryMath::speed)
        assertEquals(tiny.size, tiny.toSet().size)
        assertEquals(listOf("0 K/s", "0.5 K/s", "1 K/s"), tiny)
        assertEquals(listOf("0 K/s", "50 K/s", "100 K/s", "150 K/s"), HistoryMath.speedTicks(120 * 1000.0).map(HistoryMath::speed))
    }

    @Test fun spacingIsTheMedianDelta() {
        val spacing = HistoryMath.Spacing()
        assertNull(spacing.median())
        listOf(0L, 1000, 2000, 3000, 60_000, 61_000).forEach(spacing::add)
        assertEquals(1000L, spacing.median())
    }

    @Test fun nullsAndLongGapsBreakTheLineAndNeverBecomeZero() {
        val buckets = HistoryMath.Buckets(0, 100_000, 100)
        buckets.add(0, 10.0)
        buckets.add(1000, 20.0)
        buckets.add(2000, null)
        buckets.add(3000, 30.0)
        buckets.add(4000, 40.0)
        buckets.add(50_000, 50.0)
        val lines = buckets.lines(HistoryMath.gapLimit(1000))
        assertEquals(3, lines.size)
        assertEquals(listOf(10.0, 20.0), lines[0].map { it.value })
        assertEquals(listOf(30.0, 40.0), lines[1].map { it.value })
        assertEquals(listOf(50.0), lines[2].map { it.value })
        assertTrue(lines.flatten().none { it.value == 0.0 })
        assertEquals(50.0, buckets.peak()!!, 0.0)
    }

    @Test fun sparseSamplesStayJoinedAcrossEmptyBuckets() {
        val buckets = HistoryMath.Buckets(0, 3_600_000, 300)
        for (i in 0..59) buckets.add(i * 60_000L, i.toDouble())
        assertEquals(1, buckets.lines(HistoryMath.gapLimit(60_000)).size)
    }

    @Test fun downsamplingKeepsAtMost600PointsWithExtremes() {
        val from = 0L
        val to = 7L * 86_400_000
        val buckets = HistoryMath.Buckets(from, to)
        var peakAt = 0L
        for (i in 0 until 604_800) {
            val t = i * 1000L
            val v = if (i == 333_333) 99.0 else (i % 50).toDouble()
            if (v == 99.0) peakAt = t
            buckets.add(t, v)
        }
        val lines = buckets.lines(HistoryMath.gapLimit(1000))
        val points = lines.flatten()
        assertTrue(points.size <= 600)
        assertEquals(1, lines.size)
        assertTrue(points.any { it.at == peakAt && it.value == 99.0 })
        assertTrue(points.zipWithNext().all { (a, b) -> a.at < b.at })
    }

    @Test fun ticksFollowLocalHoursOrMidnights() {
        val to = at("2026-12-15T13:30:00")
        val day = HistoryMath.timeTicks(to - 86_400_000, to, zone)
        assertEquals(listOf("16:00", "20:00", "00:00", "04:00", "08:00", "12:00"),
            day.map { HistoryMath.tickLabel(it, false, zone, Locale.UK) })
        val week = HistoryMath.timeTicks(to - 7 * 86_400_000L, to, zone)
        assertEquals(7, week.size)
        assertEquals("Wed", HistoryMath.tickLabel(week.first(), true, zone, Locale.UK))
    }

    @Test fun alertTimeShowsDateOnlyWhenNotToday() {
        val now = at("2026-12-15T13:30:00")
        assertEquals("09:05", HistoryMath.alertTime(at("2026-12-15T09:05:00"), now, zone, Locale.UK))
        assertEquals("14 Dec, 21:40", HistoryMath.alertTime(at("2026-12-14T21:40:00"), now, zone, Locale.UK))
        assertEquals("31 Dec 2025, 23:59", HistoryMath.alertTime(at("2025-12-31T23:59:00"), now, zone, Locale.UK))
    }

    @Test fun namesAreReadable() {
        assertEquals("App killed for low memory", HistoryMath.metricName(Alert.KILL))
        assertEquals("GPU", HistoryMath.metricName(Alert.GPU))
        assertEquals("Critical", HistoryMath.levelName(Alert.CRITICAL))
        assertEquals("97%", HistoryMath.percent(96.6))
    }
}
