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

    /** Linux cpu lists such as "0-7" or "0-3,6". Null for anything else. */
    fun cpuList(raw: String): Set<Int>? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        val out = sortedSetOf<Int>()
        for (part in text.split(',')) {
            val ends = part.split('-')
            val lo = ends[0].takeIf { digits.matches(it) }?.toIntOrNull() ?: return null
            val hi = if (ends.size == 2) ends[1].takeIf { digits.matches(it) }?.toIntOrNull() ?: return null
                else if (ends.size == 1) lo else return null
            if (hi < lo || hi > 1023) return null
            out.addAll(lo..hi)
        }
        return out
    }

    /**
     * Busy share of all cores online in both snapshots, from idle residency in microseconds over
     * [awakeUs]. Null when no core matches or a counter went backwards.
     */
    fun idleBusy(previous: Map<Int, CoreState>, current: Map<Int, CoreState>, awakeUs: Long): Double? {
        if (awakeUs <= 0) return null
        var sum = 0.0
        var n = 0
        for ((core, now) in current) {
            val before = previous[core] ?: continue
            val idle = now.idleUs - before.idleUs
            val entries = now.entries - before.entries
            if (idle < 0 || entries < 0) return null
            val busy = if (idle == 0L && entries == 0L) {
                if (now.min > 0 && now.freq in 0..now.min) 0.0 else 1.0
            } else (1.0 - idle.toDouble() / awakeUs).coerceIn(0.0, 1.0)
            sum += busy
            n++
        }
        return if (n > 0) sum * 100.0 / n else null
    }

    /** Last resort: each online core's clock between its minimum and maximum. A rough load estimate. */
    fun clockLoad(cores: Map<Int, CoreState>?): Double? {
        val usable = cores?.values?.filter { it.freq >= 0 && it.max > it.min && it.min >= 0 }.orEmpty()
        if (usable.isEmpty()) return null
        return usable.sumOf { ((it.freq - it.min).toDouble() / (it.max - it.min)).coerceIn(0.0, 1.0) } * 100.0 / usable.size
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
     * The driver publishes busy and total time of its last complete window. 0 and 0 parses as 0:
     * no complete window since the last read. Only [GpuReading] decides whether that is idle.
     */
    fun gpuLoad(raw: String): Double? {
        val fields = raw.trim().split(whitespace)
        if (fields.size == 2 && fields.all { unsigned(it) == 0L }) return 0.0
        return gpuInterval(raw)
    }
}

/** What G shows, whether it came from gpu_busy_percentage, and why. */
internal data class GpuPick(val load: Double?, val fromPercent: Boolean, val reason: String)

/**
 * What this phone's kgsl driver has shown: whether it publishes windows at all, and its newest
 * window. Both are facts about the phone and every read can clear the driver's copy, so 1 instance
 * is shared by every reader in the process (live row, history recorder, pauses and reconnects).
 */
internal class GpuDriver {
    private data class Window(val load: Double, val atMs: Long)

    private val lock = Any()
    private var published = false
    private var last: Window? = null
    private var clearedAt: Long? = null
    private data class Gap(val ms: Long, val measuredAt: Long)
    private val gaps = ArrayDeque<Gap>()

    val live: Boolean get() = synchronized(lock) { published }

    /**
     * How long a cleared read keeps showing the newest window. kgsl closes a window after 1 s of GPU
     * on-time, not wall time: under heavy load that is about every 1 s, so [HOLD_MS] covers 2 late
     * windows. Under light, bursty load the GPU sleeps between bursts and windows come further apart
     * (5 s at 20% on-time), so the hold grows to [SPACING_FACTOR] times the longest gap measured in
     * the last [GAP_MEMORY_MS], up to [MAX_HOLD_MS]. Gaps leave by age, not by count: a fast fling
     * (3 s of heavy work) in a slow scroll measures several short gaps, and those must not push out the
     * scroll's spacing before its next window comes.
     *
     * The hold runs from the read that saw the window, which can come up to 1 refresh (1 s) after the
     * load stopped, so both ends sit halfway between 1 s reads: 0% shows 1 read after the hold, within
     * 4 s (heavy) and 11 s (light) of the stop, and a read 0.5 s late still counts as held.
     */
    val holdMs: Long get() = synchronized(lock) { holdLocked() }

    private fun holdLocked(): Long =
        ((gaps.maxOfOrNull { it.ms } ?: 0L) * SPACING_FACTOR).toLong().coerceIn(HOLD_MS, MAX_HOLD_MS)

    fun window(load: Double, atMs: Long) = synchronized(lock) {
        published = true
        val previous = last
        // Only a gap with a late cleared read inside it measures the driver's spacing. When every read
        // sees a window (old rule under load, or reads 3 s or 5 s apart), the gap is the read interval,
        // not the spacing, and must not slow the return to 0% after the load stops. A cleared read
        // right after a window (the history recorder reading just after the live row) says only that
        // another reader took it; under heavy load a new window is ready about 1.1 s later.
        // A gap short enough for the shortest hold counts too, late clear or not. It never raises the
        // hold; a long gap left by windows another reader took (the owner's adb reads) leaves after
        // [GAP_MEMORY_MS] of the heavy load, so it does not delay 0% after a long load stops.
        if (previous != null) {
            val gap = atMs - previous.atMs
            val late = clearedAt?.let { it - previous.atMs >= LATE_CLEAR_MS } == true
            when {
                gap > MAX_HOLD_MS -> gaps.clear() // an idle stretch or a pause, not spacing: a new load starts
                gap > 0 && (late || gap <= SHORT_GAP_MS) -> gaps.addLast(Gap(gap, atMs))
            }
            while (gaps.isNotEmpty() && atMs - gaps.first().measuredAt > GAP_MEMORY_MS) gaps.removeFirst()
        }
        clearedAt = null
        // A reader on another thread can stamp an older clock; keep the newest stamp.
        last = Window(load, maxOf(atMs, previous?.atMs ?: atMs))
    }

    /** A read at [atMs] returned 0 and 0 (or 0 %): no new window since the last read. */
    fun cleared(atMs: Long) = synchronized(lock) { clearedAt = maxOf(atMs, clearedAt ?: atMs) }

    /**
     * The newest window and its age in ms, while it is at most [holdMs] old. Readers on other threads
     * stamp their own clock, so a window newer than [atMs] is the freshest there is: age 0.
     */
    fun recent(atMs: Long): Pair<Double, Long>? = synchronized(lock) {
        val seen = last ?: return null
        val age = atMs - seen.atMs
        if (age <= holdLocked()) seen.load to maxOf(age, 0L) else null
    }

    companion object {
        /** The shortest hold: 2 missed 1 s reads under heavy load; G shows 0% within 4 s of the stop. */
        const val HOLD_MS = 2_500L
        /** The longest hold: covers windows down to about 16% GPU on-time; 0% within 11 s of the stop. */
        const val MAX_HOLD_MS = 9_500L
        const val SPACING_FACTOR = 1.5
        /** A gap whose spacing needs no more than the shortest hold. */
        val SHORT_GAP_MS = (HOLD_MS / SPACING_FACTOR).toLong()
        /**
         * How long a measured gap counts: 2 windows at the slowest spacing [MAX_HOLD_MS] covers (about
         * 6.3 s), so a fling of up to about 6 s in a slow scroll keeps the scroll's hold, and a gap the
         * owner's adb reads made leaves within 13 s of heavy load.
         */
        val GAP_MEMORY_MS = (2 * MAX_HOLD_MS / SPACING_FACTOR).toLong()
        /** Later than a heavy-load window (1 s of GPU time plus devfreq's polling lag) after the last one. */
        const val LATE_CLEAR_MS = 1_500L
        val phone = GpuDriver()
    }
}

/**
 * G from the kgsl driver: busy and total time first, then the percentage file.
 *
 * kgsl publishes a window only after 1 s of GPU on-time (`kgsl_pwrctrl_busy_time`), and a read of
 * either node may clear it to 0 and 0 (`gpubusy_show` and `_gpu_busy_show` in kgsl_pwrctrl.c).
 * Older drivers clear it only while the GPU is powered off. Newer ones (gfx-kernel.lnx.16.0, the
 * gen8 line) clear it whenever no GPU work is in flight, which happens between frames under load,
 * so any read can take the window and the next read within the same second gets 0 and 0.
 * 0 and 0 (or 0 % from the percentage file) therefore means "no new window since the last read":
 * G keeps the newest window for [GpuDriver.holdMs] (2.5 s, longer when the driver's windows come further
 * apart under light, bursty load), then shows 0% once this driver has shown it
 * publishes windows, and `--` before that, never a 0 from a dead source.
 */
internal class GpuReading(private val driver: GpuDriver = GpuDriver.phone) {
    fun sample(pair: String, atMs: Long, percent: () -> String): GpuPick {
        CounterMath.gpuInterval(pair)?.let {
            driver.window(it, atMs)
            return GpuPick(it, false, "Last complete driver window.")
        }
        val noWindow = CounterMath.gpuLoad(pair) == 0.0
        val share = CounterMath.gpuPercent(percent())
        if (share != null && share > 0) {
            driver.window(share, atMs)
            val why = if (noWindow) "No window in the pair (0 and 0)." else "No busy and total pair."
            return GpuPick(share, true, "$why Driver percentage.")
        }
        if (noWindow || share == 0.0) {
            driver.cleared(atMs)
            driver.recent(atMs)?.let { (load, age) ->
                return GpuPick(load, !noWindow, "No new driver window since the last read. Last window, $age ms old.")
            }
        }
        if (!noWindow) return GpuPick(share, true, "No busy and total pair. Driver percentage.")
        return if (driver.live) GpuPick(0.0, share != null, "0 and 0 for over ${(driver.holdMs + 999) / 1000} s: no GPU work in that time.")
        else GpuPick(null, share != null, "0 and 0 with no window reported yet. Waiting for the first driver window.")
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

    companion object {
        fun stale(elapsed: Long, awake: Long, intervalMs: Long, acrossSleep: Boolean): Boolean {
            if (elapsed <= 0 || awake <= 0) return true
            return if (acrossSleep) awake > intervalMs * 3 || elapsed < awake - 10
                else elapsed > intervalMs * 3 / 2 || elapsed - awake !in -10L..100L
        }
    }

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
        if (stale(elapsed, awake, intervalMs, acrossSleep)) {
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
