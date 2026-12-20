package ai.solarity.statusline

import java.io.File

/**
 * Per-core figures any app may read without shell access: Linux cpuidle residency and cpufreq.
 * On Android 8 and later an app cannot read /proc/stat, but these sysfs files stay world-readable
 * (mode 0444, label sysfs_devices_system_cpu) on the Samsung and Pixel phones tested on Android 16 and 17.
 */
internal data class CoreState(val idleUs: Long, val entries: Long, val freq: Long, val min: Long, val max: Long)

internal class CpuSysfs(private val root: File = File("/sys/devices/system/cpu")) {
    private val limits = HashMap<Int, Pair<Long, Long>>()

    /** Online cores with their idle time, idle entries and clock, or null with the reason. */
    fun read(): Pair<Map<Int, CoreState>?, String> {
        val online = text(File(root, "online"))?.let { CounterMath.cpuList(it) }
            ?: return null to "cpu/online unreadable"
        val cores = HashMap<Int, CoreState>()
        var idleMissing = 0
        for (core in online) {
            val dir = File(root, "cpu$core")
            val states = dir.resolve("cpuidle").listFiles { f -> f.name.matches(STATE) }.orEmpty()
            var idle = 0L
            var entries = 0L
            var ok = states.isNotEmpty()
            for (state in states) {
                val t = number(File(state, "time"))
                val u = number(File(state, "usage"))
                if (t == null || u == null) { ok = false; break }
                idle += t
                entries += u
            }
            val freq = number(dir.resolve("cpufreq/scaling_cur_freq")) ?: -1
            val (min, max) = limits[core] ?: run {
                val lo = number(dir.resolve("cpufreq/cpuinfo_min_freq"))
                val hi = number(dir.resolve("cpufreq/cpuinfo_max_freq"))
                if (lo != null && hi != null && hi > lo) (lo to hi).also { limits[core] = it } else (-1L to -1L)
            }
            if (!ok) idleMissing++
            cores[core] = CoreState(if (ok) idle else -1, if (ok) entries else -1, freq, min, max)
        }
        if (cores.isEmpty()) return null to "no online cores"
        return cores to "${cores.size} online cores" + if (idleMissing > 0) ", cpuidle unreadable on $idleMissing" else ""
    }

    private fun text(file: File): String? = try {
        file.bufferedReader().use { it.readLine() }?.trim()
    } catch (_: Exception) {
        null
    }

    private fun number(file: File): Long? = text(file)?.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }?.toLongOrNull()

    private companion object {
        val STATE = Regex("state[0-9]+")
    }
}

/**
 * Whole-device CPU in use from cpuidle residency: per core, busy = 1 - idle time / awake time.
 * The kernel adds an idle period only when the core wakes, so a core that slept through the whole
 * window shows no new idle time and no new entries. That core counts as idle when its clock sits
 * at the minimum (a busy core raises it), else as busy.
 */
internal class IdleWindow {
    private data class Snapshot(val cores: Map<Int, CoreState>, val elapsedMs: Long, val uptimeMs: Long)
    private var previous: Snapshot? = null
    var reason = "Warming up"
        private set

    fun reset() {
        previous = null
        reason = "Warming up"
    }

    fun sample(cores: Map<Int, CoreState>?, elapsedMs: Long, uptimeMs: Long, intervalMs: Long, acrossSleep: Boolean = false): Double? {
        val last = previous
        val usable = cores?.filterValues { it.idleUs >= 0 && it.entries >= 0 }
        if (usable.isNullOrEmpty()) {
            reset()
            reason = "cpuidle unreadable"
            return null
        }
        previous = Snapshot(usable, elapsedMs, uptimeMs)
        reason = "Warming up"
        if (last == null) return null
        val elapsed = elapsedMs - last.elapsedMs
        val awake = uptimeMs - last.uptimeMs
        if (CpuWindow.stale(elapsed, awake, intervalMs, acrossSleep)) {
            reason = "Stale or asleep. Taking a new baseline"
            return null
        }
        val result = CounterMath.idleBusy(last.cores, usable, awake * 1000)
        reason = if (result == null) "Cores changed or counters reset" else "Estimated from idle time · ${usable.size} cores · ${elapsed} ms"
        return result
    }
}

/** The CPU value, the source in use and why, for the live row, the overlay and diagnostics alike. */
internal data class CpuPick(val value: Double?, val source: String, val reason: String, val shell: Boolean)

/**
 * Fallback order: /proc/stat (the app, then the helper, then Shizuku), then cpuidle residency, then
 * the cpufreq clock estimate. Only an unreadable source moves on; "--" only when all of them fail.
 */
internal class CpuChain {
    private val exact = CpuWindow()
    private val idle = IdleWindow()

    fun reset() {
        exact.reset()
        idle.reset()
    }

    fun pick(
        proc: Counters.Access, sysfs: () -> Pair<Map<Int, CoreState>?, String>?,
        elapsedMs: Long, uptimeMs: Long, intervalMs: Long, acrossSleep: Boolean
    ): CpuPick {
        if (CounterMath.cpu(proc.raw) != null) {
            idle.reset()
            val value = exact.sample(proc.raw, proc.source, elapsedMs, uptimeMs, intervalMs, acrossSleep)
            return CpuPick(value, "/proc/stat · ${proc.source}", "${exact.reason} · ${proc.raw}", proc.shell)
        }
        exact.reset()
        val blocked = "/proc/stat ${proc.source}: ${proc.raw}"
        val (cores, how) = sysfs() ?: (null to "sysfs read timeout")
        if (cores?.values?.any { it.idleUs >= 0 } == true) {
            val value = idle.sample(cores, elapsedMs, uptimeMs, intervalMs, acrossSleep)
            return CpuPick(value, "cpuidle idle time · App", "${idle.reason} · $how · $blocked", false)
        }
        idle.reset()
        CounterMath.clockLoad(cores)?.let {
            return CpuPick(it, "cpufreq clock estimate · App", "Rough: clock between min and max · cpuidle unreadable · $how · $blocked", false)
        }
        return CpuPick(null, "none", "Every CPU source failed · cpuidle and cpufreq: $how · $blocked", false)
    }
}
