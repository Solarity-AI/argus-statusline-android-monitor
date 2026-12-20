package ai.solarity.statusline

import android.app.ActivityManager
import android.app.AppOpsManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.TrafficStats
import android.os.BatteryManager
import android.os.Environment
import android.os.PowerManager
import android.os.Process
import android.os.StatFs
import java.io.File

/**
 * Lists which values the app itself can read on this phone, without shell access. Each line is
 * `name<TAB>yes|no<TAB>how`. It reads only system counters and the app's own records.
 */
internal object Probe {
    private fun file(path: String): Boolean =
        runCatching { File(path).bufferedReader().use { it.readLine() } != null }.getOrDefault(false)

    private fun line(name: String, ok: Boolean, how: String) = "$name\t${if (ok) "yes" else "no"}\t$how"

    fun report(context: Context): String {
        val power = context.getSystemService(PowerManager::class.java)
        val battery = context.getSystemService(BatteryManager::class.java)
        val sticky = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val ops = context.getSystemService(AppOpsManager::class.java)
        val usage = ops?.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
        val cores = File("/sys/devices/system/cpu").listFiles { f -> f.name.matches(Regex("cpu\\d+")) }?.size ?: 0
        val zones = File("/sys/class/thermal").listFiles { f -> f.name.startsWith("thermal_zone") }.orEmpty()
        val readableZones = zones.count { file("${it.path}/temp") }
        val exits = runCatching {
            context.getSystemService(ActivityManager::class.java)!!
                .getHistoricalProcessExitReasons(context.packageName, 0, 1)
            true
        }.getOrDefault(false)
        return listOf(
            line("CPU total", file("/proc/stat"), "/proc/stat"),
            line("CPU per core", file("/proc/stat"), "/proc/stat cpuN lines, $cores cores"),
            line("CPU frequency", file("/sys/devices/system/cpu/cpu0/cpufreq/scaling_cur_freq"), "cpufreq scaling_cur_freq"),
            line("CPU idle time", file("/sys/devices/system/cpu/cpu0/cpuidle/state0/time"), "cpuidle residency, used when /proc/stat is blocked"),
            line("GPU busy pair", file("/sys/class/kgsl/kgsl-3d0/gpubusy"), "kgsl gpubusy"),
            line("GPU percent", file("/sys/class/kgsl/kgsl-3d0/gpu_busy_percentage"), "kgsl gpu_busy_percentage"),
            line("RAM", file("/proc/meminfo"), "/proc/meminfo MemAvailable"),
            line("Swap", Recorder.swap() != null, "/proc/meminfo SwapTotal and SwapFree"),
            line("Network speed", TrafficStats.getTotalRxBytes() >= 0, "TrafficStats totals"),
            line("Temperatures", readableZones > 0, "$readableZones of ${zones.size} thermal zones"),
            line("Thermal status", power != null, "PowerManager status ${power?.currentThermalStatus}"),
            line("Thermal headroom", power?.getThermalHeadroom(10)?.isFinite() == true, "PowerManager headroom"),
            line("Battery level and temperature", sticky != null, "battery broadcast"),
            line("Battery current", battery?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
                ?.let { it != Int.MIN_VALUE && it != 0 } == true, "BatteryManager current"),
            line("Storage free", runCatching { StatFs(Environment.getDataDirectory().path).availableBytes > 0 }
                .getOrDefault(false), "StatFs /data"),
            line("Screen on", power != null, "PowerManager interactive"),
            line("App in front", usage == AppOpsManager.MODE_ALLOWED, "usage access, package name only"),
            line("Low-memory kills", false, "logcat needs the shell helper"),
            line("Own exit reasons", exits, "ActivityManager exit reasons, this app only"),
            line("Other app memory", file("/proc/1/status"), "/proc/<pid>/status of another process"),
        ).joinToString("\n")
    }
}
