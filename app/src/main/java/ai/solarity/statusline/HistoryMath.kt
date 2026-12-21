package ai.solarity.statusline

import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** Pure history screen logic, free of Android types so it is unit-tested. */
internal object HistoryMath {
    const val PAGE_SIZE = 50
    const val BUCKETS = 300 // min and max per bucket, so at most 600 points per chart
    const val KILO = 1000.0

    data class Point(val at: Long, val value: Double)

    /** "45 s", "4 min 30 s", "2 h 5 min", "3 d 4 h". */
    fun duration(ms: Long): String {
        val seconds = max(0L, ms) / 1000
        if (seconds < 1) return "< 1 s"
        val d = seconds / 86_400
        val h = seconds % 86_400 / 3600
        val m = seconds % 3600 / 60
        val s = seconds % 60
        return when {
            d > 0 -> if (h > 0) "$d d $h h" else "$d d"
            h > 0 -> if (m > 0) "$h h $m min" else "$h h"
            m > 0 -> if (s > 0) "$m min $s s" else "$m min"
            else -> "$s s"
        }
    }

    fun pages(total: Int, size: Int = PAGE_SIZE) = max(1, (total + size - 1) / size)

    fun clampPage(page: Int, total: Int, size: Int = PAGE_SIZE) = page.coerceIn(0, pages(total, size) - 1)

    fun pageLabel(page: Int, total: Int, size: Int = PAGE_SIZE) =
        "Page ${clampPage(page, total, size) + 1} of ${pages(total, size)}"

    fun countLine(matching: Int, total: Int, filtered: Boolean): String {
        val noun = if (total == 1) "alert" else "alerts"
        return if (filtered) "$matching of $total $noun match" else "$total $noun"
    }

    /** Axis and value label for a speed in bytes per second, K = 1000, the same as the status bar. */
    fun speed(bytesPerSecond: Double): String {
        val k = bytesPerSecond / KILO
        // Switch on the rounded value, as CounterMath.speed does, so 999.5 K/s never reads "1000 K/s" (#10).
        if (k < KILO - 0.5) return trim(k) + " K/s"
        return trim(k / KILO) + " M/s"
    }

    private fun trim(v: Double): String {
        if (v == 0.0) return "0"
        val rounded = if (v >= 10) v.roundToLong().toDouble() else (v * 10).roundToLong() / 10.0
        return if (rounded == floor(rounded)) rounded.toLong().toString() else String.format(Locale.ROOT, "%.1f", rounded)
    }

    fun percent(value: Double) = "${value.roundToInt()}%"

    /** Y axis for speeds: ticks from 0 to a rounded top on a 1, 2, 5 ladder in K/s or M/s, at least 1 K/s. */
    fun speedTicks(maxBytes: Double, steps: Int = 4): List<Double> {
        val top = if (maxBytes.isFinite()) max(maxBytes, KILO) else KILO
        val unit = if (top / KILO >= KILO) KILO * KILO else KILO
        val step = nice(top / unit / steps) * unit
        val count = max(1, ceil(top / step - 1e-9).toInt())
        return (0..count).map { it * step }
    }

    fun nice(raw: Double): Double {
        if (raw <= 0 || !raw.isFinite()) return 1.0
        val power = 10.0.pow(floor(log10(raw)))
        val fraction = raw / power
        val step = when {
            fraction <= 1.0 + 1e-9 -> 1.0
            fraction <= 2.0 + 1e-9 -> 2.0
            fraction <= 5.0 + 1e-9 -> 5.0
            else -> 10.0
        }
        return step * power
    }

    /** Median spacing between consecutive sample times; null with fewer than 2 samples. */
    class Spacing {
        private var times = LongArray(1024)
        private var size = 0
        private var last = Long.MIN_VALUE

        fun add(at: Long) {
            if (last != Long.MIN_VALUE && at > last) {
                if (size == times.size) times = times.copyOf(size * 2)
                times[size++] = at - last
            }
            last = at
        }

        fun median(): Long? {
            if (size == 0) return null
            val sorted = times.copyOf(size).also { it.sort() }
            return sorted[size / 2]
        }
    }

    /**
     * Streams 1 value series into a fixed grid over [from, to]. Each bucket keeps its minimum and maximum.
     * A null breaks the line; so does a time gap between valid values larger than the limit passed to [lines].
     */
    class Buckets(private val from: Long, private val to: Long, private val count: Int = BUCKETS) {
        private val n = IntArray(count)
        private val min = DoubleArray(count)
        private val minAt = LongArray(count)
        private val maxV = DoubleArray(count)
        private val maxAt = LongArray(count)
        private val breakBefore = BooleanArray(count)
        private val gapBefore = LongArray(count)
        private var lastValid = Long.MIN_VALUE
        private var pendingBreak = false

        fun add(at: Long, value: Double?) {
            if (at < from || at > to) return
            if (value == null || !value.isFinite()) {
                pendingBreak = true
                return
            }
            val span = max(1L, to - from)
            val b = ((at - from).toDouble() / span * count).toInt().coerceIn(0, count - 1)
            if (n[b] == 0) {
                min[b] = value; minAt[b] = at; maxV[b] = value; maxAt[b] = at
                breakBefore[b] = pendingBreak
                gapBefore[b] = if (lastValid == Long.MIN_VALUE) Long.MAX_VALUE else at - lastValid
            } else {
                if (value < min[b]) { min[b] = value; minAt[b] = at }
                if (value > maxV[b]) { maxV[b] = value; maxAt[b] = at }
            }
            n[b]++
            lastValid = at
            pendingBreak = false
        }

        fun peak(): Double? = (0 until count).filter { n[it] > 0 }.maxOfOrNull { maxV[it] }

        /** Line segments to draw; a segment with 1 point is drawn as a dot. */
        fun lines(maxGap: Long?): List<List<Point>> {
            val out = mutableListOf<List<Point>>()
            var current = mutableListOf<Point>()
            for (b in 0 until count) {
                if (n[b] == 0) continue
                val gap = gapBefore[b] == Long.MAX_VALUE || (maxGap != null && gapBefore[b] > maxGap)
                if (current.isNotEmpty() && (breakBefore[b] || gap)) {
                    out += current
                    current = mutableListOf()
                }
                val a = Point(minAt[b], min[b])
                val z = Point(maxAt[b], maxV[b])
                when {
                    a.at == z.at -> current += a
                    a.at < z.at -> { current += a; current += z }
                    else -> { current += z; current += a }
                }
            }
            if (current.isNotEmpty()) out += current
            return out
        }
    }

    /** Gap limit: 3 times the median sample spacing. */
    fun gapLimit(spacing: Long?): Long? = spacing?.let { it * 3 }

    /** Local tick times: every 4 hours for a 24-hour range, every midnight for longer ranges. */
    fun timeTicks(from: Long, to: Long, zone: ZoneId): List<Long> {
        val days = to - from > 36L * 3600 * 1000
        var t = ZonedDateTime.ofInstant(Instant.ofEpochMilli(from), zone).truncatedTo(ChronoUnit.HOURS)
        if (days) t = t.truncatedTo(ChronoUnit.DAYS)
        val out = mutableListOf<Long>()
        while (t.toInstant().toEpochMilli() <= to) {
            val ms = t.toInstant().toEpochMilli()
            val keep = if (days) true else t.hour % 4 == 0
            if (ms >= from && keep) out += ms
            t = if (days) t.plusDays(1) else t.plusHours(1)
        }
        return out
    }

    fun tickLabel(at: Long, days: Boolean, zone: ZoneId, locale: Locale): String =
        DateTimeFormatter.ofPattern(if (days) "EEE" else "HH:mm", locale).format(Instant.ofEpochMilli(at).atZone(zone))

    /** 24-hour time, with the date when it is not today and the year when it is not this year. */
    fun alertTime(at: Long, now: Long, zone: ZoneId, locale: Locale): String {
        val time = Instant.ofEpochMilli(at).atZone(zone)
        val today = Instant.ofEpochMilli(now).atZone(zone)
        val pattern = when {
            time.toLocalDate() == today.toLocalDate() -> "HH:mm"
            time.year == today.year -> "d MMM, HH:mm"
            else -> "d MMM yyyy, HH:mm"
        }
        return DateTimeFormatter.ofPattern(pattern, locale).format(time)
    }

    fun metricName(metric: String) = when (metric) {
        Alert.CPU -> "CPU"
        Alert.GPU -> "GPU"
        Alert.RAM -> "RAM"
        Alert.KILL -> "App killed for low memory"
        else -> metric.uppercase(Locale.ROOT)
    }

    fun levelName(level: Int) = when (level) {
        Alert.CRITICAL -> "Critical"
        Alert.WARNING -> "Warning"
        else -> "Info"
    }
}
