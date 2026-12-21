package ai.solarity.statusline

import android.content.Context
import android.os.Binder
import android.os.Process
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import kotlin.system.exitProcess

private const val GPU = "/sys/class/kgsl/kgsl-3d0/"
internal enum class Node(private val path: String) {
    CPU("/proc/stat"),
    PERCENT(GPU + "gpu_busy_percentage"),
    PAIR(GPU + "gpubusy");

    // A single bounded read. Never return any other /proc/stat line or arbitrary exception text.
    fun read(): String = try {
        val fd = Os.open(path, OsConstants.O_RDONLY or OsConstants.O_NONBLOCK or OsConstants.O_CLOEXEC, 0)
        try {
            val bytes = ByteArray(384)
            val n = Os.read(fd, bytes, 0, bytes.size)
            when {
                n <= 0 -> "empty"
                n == bytes.size && '\n'.code.toByte() !in bytes -> "truncated"
                else -> {
                    val line = String(bytes, 0, n, Charsets.US_ASCII).substringBefore('\n').trim()
                    when {
                        this == CPU && CounterMath.cpu(line) != null -> line
                        this != CPU && line.isNotEmpty() && line.length <= 64 &&
                            line.all { it in "0123456789% .\t" } -> line
                        else -> "invalid format"
                    }
                }
            }
        } finally {
            Os.close(fd)
        }
    } catch (e: ErrnoException) {
        when (e.errno) {
            OsConstants.ENOENT, OsConstants.ENODEV -> "missing"
            OsConstants.EACCES, OsConstants.EPERM -> "denied"
            else -> "read error ${e.errno}"
        }
    } catch (_: SecurityException) {
        "denied"
    }
}

/** Shizuku 13+ passes this package's context. No exported Android service or process launcher. */
class CounterService(context: Context) : ICounterRead.Stub() {
    private val owner = context.applicationInfo.uid

    private fun read(node: Node): String {
        if (Process.myUid() != 2000 || Binder.getCallingUid() != owner) return "denied"
        return node.read()
    }

    override fun aggregateCpu() = read(Node.CPU)
    override fun gpuPercentage() = read(Node.PERCENT)
    override fun gpuPair() = read(Node.PAIR)
    override fun version() = BuildConfig.VERSION_CODE
    override fun kills(sinceMs: Long) =
        if (Process.myUid() != 2000 || Binder.getCallingUid() != owner) "denied" else ShellLog.kills(sinceMs)

    override fun destroy() {
        if (Process.myUid() == 2000 && Binder.getCallingUid() == 2000) exitProcess(0)
    }
}

/** Low-memory kill lines only: lmkd's own lines and the process deaths that name them. */
internal object ShellLog {
    private const val LIMIT = 256 * 1024

    fun kills(sinceMs: Long): String {
        if (sinceMs <= 0) return "invalid"
        val since = "%d.%03d".format(java.util.Locale.ROOT, sinceMs / 1000, sinceMs % 1000)
        val process = try {
            ProcessBuilder(
                "/system/bin/logcat", "-b", "main", "-b", "events", "-d", "-v", "epoch", "-T", since,
                "-s", "lowmemorykiller:I", "killinfo:I", "am_proc_died:I"
            ).redirectErrorStream(true).start()
        } catch (_: Exception) {
            return "read error"
        }
        return try {
            val out = StringBuilder()
            process.inputStream.bufferedReader().use { reader ->
                val buffer = CharArray(8192)
                while (out.length < LIMIT) {
                    val n = reader.read(buffer)
                    if (n < 0) break
                    out.append(buffer, 0, minOf(n, LIMIT - out.length))
                }
            }
            process.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)
            out.toString()
        } catch (_: Exception) {
            "read error"
        } finally {
            // Also on a read error: a logcat child left running holds its pipe and a process slot.
            process.destroy()
        }
    }
}
