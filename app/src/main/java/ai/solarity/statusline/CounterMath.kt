package ai.solarity.statusline

import kotlin.math.roundToInt

internal object CounterMath {
    private val whitespace = Regex("\\s+")
    private val digits = Regex("[0-9]+")
    private val percent = Regex("""([0-9]{1,3}(?:\.[0-9]{1,6})?)\s*%?""")

    fun display(value: Double?): String =
        if (value != null && value in 0.0..100.0) "${value.roundToInt()}%" else "--"

    /** Bytes per second in at most 4 characters: 0K to 999K, 1.0M to 9.9M, 10M to 999M, then G. */
    fun speed(bps: Double?): String {
        if (bps == null || !bps.isFinite() || bps < 0) return "--"
        return when {
            bps < 999_500.0 -> "${(bps / 1000).roundToInt()}K"
            bps < 9_950_000.0 -> "%.1fM".format(java.util.Locale.ROOT, bps / 1_000_000)
            bps < 999_500_000.0 -> "${(bps / 1_000_000).roundToInt()}M"
            else -> "%.1fG".format(java.util.Locale.ROOT, bps / 1_000_000_000)
        }
    }

    fun ram(total: Long, available: Long): Double? =
        if (total > 0 && available in 0..total) (total - available) * 100.0 / total else null

    private fun unsigned(value: String) = if (digits.matches(value)) value.toLongOrNull() else null

    fun cpu(raw: String): LongArray? {
        val fields = raw.trim().split(whitespace)
        if (fields.size !in 9..11 || fields[0] != "cpu") return null
        // Linux already includes guest and guest_nice in user and nice.
        if (fields.drop(9).any { unsigned(it) == null }) return null
        return LongArray(8) { unsigned(fields[it + 1]) ?: return null }
    }

    fun busy(previous: LongArray, current: LongArray): Double? {
        if (previous.size != 8 || current.size != 8) return null
        var total = 0L
        var idle = 0L
        for (i in current.indices) {
            if (previous[i] < 0 || current[i] < previous[i]) return null
            val delta = current[i] - previous[i]
            if (Long.MAX_VALUE - total < delta) return null
            total += delta
            if (i == 3 || i == 4) idle += delta
        }
        return if (total > 0) (total - idle) * 100.0 / total else null
    }

    // Parsing validates syntax and range only. It cannot certify the driver or freshness.
    fun gpuPercent(raw: String): Double? =
        percent.matchEntire(raw.trim())?.groupValues?.get(1)?.toDoubleOrNull()?.takeIf { it in 0.0..100.0 }

    fun gpuInterval(raw: String): Double? {
        val fields = raw.trim().split(whitespace)
        if (fields.size != 2) return null
        val busy = unsigned(fields[0]) ?: return null
        val total = unsigned(fields[1]) ?: return null
        return if (total > 0 && busy <= total) busy * 100.0 / total else null
    }

    /**
     * The driver publishes busy and total time of its last complete window. A successful read of
     * 0 and 0 means the GPU was powered down for that window, which is idle, never missing data.
     */
    fun gpuLoad(raw: String): Double? {
        val fields = raw.trim().split(whitespace)
        if (fields.size == 2 && fields.all { unsigned(it) == 0L }) return 0.0
        return gpuInterval(raw)
    }
}

/** Never derive a delta across a source switch, a lost sample, a stall or device sleep. */
internal class CpuWindow {
    private data class Snapshot(
        val counters: LongArray, val source: String, val elapsedMs: Long, val uptimeMs: Long
    )
    private var previous: Snapshot? = null
    var reason = "Warming up"
        private set

    fun reset() {
        previous = null
        reason = "Warming up"
    }

    /**
     * With [acrossSleep] a window may span deep sleep: the counters stop while the phone sleeps, so the
     * result is the busy share of the time it was awake. The live row never uses that.
     */
    fun sample(raw: String, source: String, elapsedMs: Long, uptimeMs: Long, intervalMs: Long, acrossSleep: Boolean = false): Double? {
        val last = previous
        val counters = CounterMath.cpu(raw)
        if (counters == null) {
            reset()
            reason = "Missing or invalid aggregate"
            return null
        }
        previous = Snapshot(counters, source, elapsedMs, uptimeMs)
        reason = "Warming up"
        if (last == null || source != last.source) return null
        val elapsed = elapsedMs - last.elapsedMs
        val awake = uptimeMs - last.uptimeMs
        val stale = if (acrossSleep) awake > intervalMs * 3 || elapsed < awake - 10
            else elapsed > intervalMs * 3 / 2 || elapsed - awake !in -10L..100L
        if (elapsed <= 0 || awake <= 0 || stale) {
            reason = "Stale or asleep. Taking a new baseline"
            return null
        }
        val result = CounterMath.busy(last.counters, counters)
        reason = if (result == null) "Counters reset or stopped" else "Across all cores · ${elapsed} ms"
        return result
    }
}

/** Download and upload speed from the device's total byte counters. Unsupported counters stay null. */
internal class NetWindow {
    private var last: Triple<Long, Long, Long>? = null

    fun reset() { last = null }

    fun sample(rx: Long, tx: Long, elapsedMs: Long): Pair<Double?, Double?> {
        val previous = last
        if (rx < 0 || tx < 0) {
            last = null
            return null to null
        }
        last = Triple(rx, tx, elapsedMs)
        if (previous == null) return null to null
        val ms = elapsedMs - previous.third
        if (ms <= 0) return null to null
        val down = (rx - previous.first).takeIf { it >= 0 }?.let { it * 1000.0 / ms }
        val up = (tx - previous.second).takeIf { it >= 0 }?.let { it * 1000.0 / ms }
        return down to up
    }
}
