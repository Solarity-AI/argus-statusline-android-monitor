package ai.solarity.statusline

/**
 * Turns regular samples into alert episodes. A value must stay at or above the warning level for
 * [holdMs] before the episode opens, and at or above the critical level for [holdMs] before it
 * becomes critical. Each value has at most 1 episode at a time; it closes when the value falls
 * below the warning level. A missing value changes nothing: unknown is never treated as normal.
 * A gap longer than [maxGapMs] between samples (the phone slept) restarts the hold time, so a spike
 * before sleep and 1 after waking never count as minutes at that level.
 */
internal class AlertTracker(
    private val holdMs: Long = HOLD_MS,
    private val warning: Double = 90.0,
    private val critical: Double = 95.0,
    private val maxGapMs: Long = 90_000
) {
    companion object {
        /** Measured spikes at or above 90% lasted 1 sample of 10 s. 2 minutes ignores them. */
        const val HOLD_MS = 2 * 60 * 1000L
    }

    sealed class Event {
        abstract val metric: String
        data class Opened(override val metric: String, val level: Int, val since: Long, val value: Double) : Event()
        data class Raised(override val metric: String, val since: Long, val value: Double) : Event()
        data class Closed(override val metric: String, val at: Long, val peak: Double) : Event()
    }

    private class State {
        var high: Long? = null
        var top: Long? = null
        var level = 0
        var peak = 0.0
        var seen: Long? = null
    }

    private val states = HashMap<String, State>()

    fun level(metric: String) = states[metric]?.level ?: 0
    fun peak(metric: String) = states[metric]?.takeIf { it.level > 0 }?.peak

    fun feed(metric: String, value: Double?, at: Long): Event? {
        val s = states.getOrPut(metric, ::State)
        // Any sample, even an unknown value, shows the phone was awake.
        val gap = s.seen?.let { at - it > maxGapMs } ?: false
        s.seen = at
        if (gap) {
            s.high = null
            s.top = null
        }
        if (value == null || !value.isFinite()) return null
        if (value < warning) {
            val was = s.level
            val peak = s.peak
            s.high = null; s.top = null; s.level = 0; s.peak = 0.0
            return if (was > 0) Event.Closed(metric, at, peak) else null
        }
        val high = s.high ?: at.also { s.high = it }
        val top = if (value >= critical) s.top ?: at.also { s.top = it } else null.also { s.top = null }
        s.peak = maxOf(s.peak, value)
        return when {
            s.level == 0 && at - high >= holdMs -> {
                s.level = if (top != null && at - top >= holdMs) Alert.CRITICAL else Alert.WARNING
                Event.Opened(metric, s.level, high, value)
            }
            s.level == Alert.WARNING && top != null && at - top >= holdMs -> {
                s.level = Alert.CRITICAL
                Event.Raised(metric, top, value)
            }
            else -> null
        }
    }
}

/**
 * Low-memory kills from the helper's log lines. Only lmkd's own kill records count: `killinfo` in the
 * events buffer (Android 11 and newer; pid, uid and scores, no name) and `Kill '<name>' (<pid>)` in
 * the main buffer. The process name comes from the system's `am_proc_died` line for the same pid.
 * lmkd's "Process <pid> was reaped" lines also follow ordinary kills by the system (an update, an
 * unneeded isolated process), so they are not low-memory kills.
 */
internal object Kills {
    /** [score] is the process's oom_score_adj: 900 and above is a cached app Android may close at any time. */
    data class Kill(val at: Long, val pid: Int, val name: String?, val score: Int? = null)

    /** Cached apps are closed routinely; a notification is worth it only for a process in use. */
    const val NOTIFY_BELOW = 900

    fun notable(kill: Kill) = kill.score == null || kill.score < NOTIFY_BELOW

    private val killed = Regex("""^\s*(\d+)\.(\d{3})\s+\d+\s+\d+\s+\w\s+lowmemorykiller:\s+Kill\s+'([^']+)'\s+\((\d+)\)(?:.*?oom_score_adj\s+(-?\d+))?""")
    private val info = Regex("""^\s*(\d+)\.(\d{3})\s+\d+\s+\d+\s+\w\s+killinfo:\s+\[(\d+),\d+,(-?\d+),""")
    private val died = Regex("""^\s*\d+\.\d{3}\s+\d+\s+\d+\s+\w\s+am_proc_died:\s+\[\d+,(\d+),([^,\]]+)""")

    /** The History text of 1 kill: the closed process, never the app that was in front. */
    fun detail(kill: Kill) = "Closed by Android for low memory: " + (kill.name ?: "process ${kill.pid}") +
        (kill.score?.let { " (score $it${if (it >= NOTIFY_BELOW) ", cached" else ""})" } ?: "")

    /** `logcat -v epoch` lines from the main and events buffers. Each pid counts once. */
    fun parse(lines: String, after: Long): List<Kill> {
        val names = HashMap<Int, String>()
        val found = LinkedHashMap<Int, Kill>()
        for (line in lines.lineSequence()) {
            died.find(line)?.let { names[it.groupValues[1].toInt()] = it.groupValues[2].trim() }
            killed.find(line)?.let { names[it.groupValues[4].toInt()] = it.groupValues[3] }
            val record = info.find(line)
            val lmk = if (record == null) killed.find(line) ?: continue else null
            val match = record ?: lmk!!
            val at = match.groupValues[1].toLong() * 1000 + match.groupValues[2].toLong()
            val pid = (record?.groupValues?.get(3) ?: lmk!!.groupValues[4]).toInt()
            val score = (record?.groupValues?.get(4) ?: lmk!!.groupValues[5]).toIntOrNull()
            if (at > after) found.putIfAbsent(pid, Kill(at, pid, null, score))
        }
        return found.values.map { it.copy(name = names[it.pid]) }
    }
}
