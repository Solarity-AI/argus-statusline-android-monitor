package ai.solarity.statusline

import android.app.ActivityManager
import android.content.Context
import android.net.TrafficStats
import android.os.SystemClock
import java.util.EnumMap

data class Reading(
    val cpu: String, val gpu: String, val ram: String, val detail: String,
    val down: String = "--", val up: String = "--",
    val cpuValue: Double? = null, val gpuValue: Double? = null, val ramValue: Double? = null,
    val downBps: Double? = null, val upBps: Double? = null
)

/** Single owner on the monitor's serial sampler. No shell processes or background timer. */
class Counters(context: Context, private val periodMs: Long? = null, onInvalidated: () -> Unit) {
    companion object {
        /** True only during a user-initiated, bounded diagnostic run. */
        @Volatile var probing = false
        @Volatile var samplePeriod = 1000L

        /**
         * The app's own read first, then StatusLine's helper started through adb, then Shizuku.
         * Only a blocked read moves on, so a working direct read never depends on shell access.
         */
        internal fun choose(direct: String, helper: () -> String?, shizuku: () -> String): Access {
            if (direct != "denied" && direct != "missing") return Access(direct, "App", false)
            helper()?.let { return Access(it, "App $direct · Helper", true) }
            return Access(shizuku(), "App $direct · Shizuku", true)
        }
    }

    private val app = context.applicationContext
    private val am = app.getSystemService(ActivityManager::class.java)
    private val cpu = CpuChain()
    private val sysfs = CpuSysfs()
    private val local = Deadline("Local counters")
    private val memory = Deadline("Memory info")
    private val link = ShellLink(app, onInvalidated)
    private val blocked = EnumMap<Node, String>(Node::class.java)
    private val network = NetWindow()
    private val graphics = GpuReading()
    private var generation = link.version

    internal data class Access(val raw: String, val source: String, val shell: Boolean)

    private fun read(node: Node): Access {
        val direct = blocked[node] ?: local.run { node.read() } ?: "read timeout"
        // Don't trigger a denied system call every second. A fresh session retries locally.
        if (direct == "denied" || direct == "missing") blocked[node] = direct
        return choose(direct, { HelperLink.read(node) }, { link.read(node) })
    }

    /** Busy and total time first. The percentage file is the fallback; [GpuReading] decides. */
    private fun gpu(): Triple<GpuPick, String, Boolean> {
        val pair = read(Node.PAIR)
        var percent: Access? = null
        val pick = graphics.sample(pair.raw) { read(Node.PERCENT).also { percent = it }.raw }
        val used = percent
        return if (pick.fromPercent && used != null) Triple(
            pick, "gpu_busy_percentage · ${used.source} · ${used.raw} · gpubusy ${pair.raw}", used.shell
        ) else Triple(pick, "gpubusy · ${pair.source} · ${pair.raw}", pair.shell || used?.shell == true)
    }

    fun sample(): Reading {
        if (generation != link.version) reset()
        val source = read(Node.CPU)
        val at = SystemClock.elapsedRealtime()
        val pick = cpu.pick(
            source, { local.run { sysfs.read() } }, at, SystemClock.uptimeMillis(), periodMs ?: samplePeriod,
            acrossSleep = periodMs != null
        )
        val percent = pick.value
        val (gpuPick, graphicsSource, graphicsShell) = gpu()
        val load = gpuPick.load
        val (down, up) = network.sample(TrafficStats.getTotalRxBytes(), TrafficStats.getTotalTxBytes(), at)
        val info = memory.run { ActivityManager.MemoryInfo().also { am?.getMemoryInfo(it) } }
        val used = info?.let { CounterMath.ram(it.totalMem, it.availMem) }
        val ram = CounterMath.display(used)
        val lost = generation != link.version
        if (lost) reset()
        val processor = if (lost && pick.shell) "--" else CounterMath.display(percent)
        val graphics = if (lost && graphicsShell) "--" else CounterMath.display(load)
        val details = buildString {
            appendLine("C $processor · ${pick.source}")
            if (lost && pick.shell) appendLine("Connection changed. Taking a new baseline.")
            else appendLine(pick.reason)
            appendLine("G $graphics · $graphicsSource")
            appendLine(gpuPick.reason)
            append("R $ram · MemoryInfo · ")
            if (info != null && used != null) {
                append("${info.totalMem} total · ${info.availMem} available bytes")
                append("\nRAM unavailable to apps after reclaimable memory. Excludes swap and RAM Plus.")
            } else append("Missing or invalid memory data. Retrying.")
            append("\nD ${CounterMath.speed(down)} · U ${CounterMath.speed(up)} · TrafficStats, bytes per second, all networks")
        }
        return Reading(
            processor, graphics, ram, details, CounterMath.speed(down), CounterMath.speed(up),
            percent.takeIf { processor != "--" }, load.takeIf { graphics != "--" }, used, down, up
        )
    }

    fun reset() {
        cpu.reset()
        network.reset()
        graphics.reset()
        blocked.clear()
        generation = link.version
    }

    fun close() {
        link.close()
        local.close()
        memory.close()
        reset()
    }
}
