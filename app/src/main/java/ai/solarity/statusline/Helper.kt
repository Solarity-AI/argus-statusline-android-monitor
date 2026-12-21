package ai.solarity.statusline

import android.content.AttributionSource
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import java.io.File
import kotlin.system.exitProcess

/**
 * A shell-level reader for the counters Android hides from ordinary apps. A computer starts it
 * through adb with this APK on the class path, the way Shizuku starts its own server:
 * `CLASSPATH=<apk> app_process /system/bin ai.solarity.statusline.Helper`.
 * It hands 1 Binder to this app only, serves fixed read-only counters and exits after an update.
 */
object Helper {
    internal const val ATTACH = "attach"
    internal const val STATUS = "status"
    internal const val BINDER = "binder"
    internal const val TOKEN = "token"
    internal const val UID = "uid"
    internal const val ACCEPTED = "accepted"
    private const val SHELL_UID = 2000
    private const val SHELL_PACKAGE = "com.android.shell"
    private const val RETRY_MS = 5000L
    private const val PACKAGE = BuildConfig.APPLICATION_ID
    private const val AUTHORITY = "$PACKAGE.helper"

    @Volatile private var owner = -1
    private val apk = System.getenv("CLASSPATH").orEmpty().substringBefore(':')
    private lateinit var handler: Handler

    private val reader = object : ICounterRead.Stub() {
        private fun read(node: Node) = if (Binder.getCallingUid() == owner) node.read() else "denied"
        override fun aggregateCpu() = read(Node.CPU)
        override fun gpuPercentage() = read(Node.PERCENT)
        override fun gpuPair() = read(Node.PAIR)
        override fun version() = BuildConfig.VERSION_CODE
        override fun kills(sinceMs: Long) =
            if (Binder.getCallingUid() == owner) ShellLog.kills(sinceMs) else "denied"
        override fun destroy() {
            if (Binder.getCallingUid() == owner) exitProcess(0)
        }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val uid = Process.myUid()
        if (uid != SHELL_UID && uid != 0) {
            println("Start the helper through adb. Uid $uid cannot read the counters.")
            exitProcess(1)
        }
        if ("--check" in args) exitProcess(check())
        Looper.prepareMainLooper()
        handler = Handler(Looper.getMainLooper())
        handler.post(::connect)
        Looper.loop()
    }

    /** Prints each stage in the foreground and exits. Nothing stays running. */
    private fun check(): Int {
        println("StatusLine helper ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) · uid ${Process.myUid()}")
        Node.entries.forEach { node ->
            val raw = node.read()
            val ok = when (node) {
                Node.CPU -> CounterMath.cpu(raw) != null
                Node.PERCENT -> CounterMath.gpuPercent(raw) != null
                Node.PAIR -> CounterMath.gpuLoad(raw) != null
            }
            // kgsl answers 0 and 0 until a window ends, and newer drivers clear it on read, so that read proves access only.
            val note = if (node == Node.PAIR && ok && CounterMath.gpuInterval(raw) == null) " · 0 and 0, no new driver window since the last read" else ""
            println("${node.name} · ${if (ok) "readable$note" else raw}")
        }
        val app = running()
        println("App process · ${if (app) "running" else "not running. Open StatusLine once."}")
        // Never attach from here: the app keeps 1 reader, and a check must not replace the running helper.
        return if (app) 0 else 2
    }

    private fun connect() {
        // An update moves the APK. This process still runs the old code, so it leaves.
        if (apk.isEmpty() || !File(apk).exists()) exitProcess(0)
        // Never launch the app. Wait until Android or the owner has started it.
        val attached = running() && runCatching { attach(link = true) }.getOrDefault(false)
        if (!attached) handler.postDelayed(::connect, RETRY_MS)
    }

    private fun running(): Boolean = File("/proc").list()?.any { name ->
        name.all(Char::isDigit) && runCatching {
            File("/proc/$name/cmdline").readText().substringBefore('\u0000') == PACKAGE
        }.getOrDefault(false)
    } == true

    /** The same route the platform's own `content` shell command takes to call a provider. */
    private fun attach(link: Boolean): Boolean {
        val manager = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null)
        val service = Class.forName("android.app.IActivityManager")
        val grant = Binder()
        val holder = service.getMethod(
            "getContentProviderExternal", String::class.java, Int::class.javaPrimitiveType,
            IBinder::class.java, String::class.java
        ).invoke(manager, AUTHORITY, 0, grant, "statusline") ?: return false
        try {
            val provider = holder.javaClass.getField("provider").get(holder) ?: return false
            val call = Class.forName("android.content.IContentProvider").methods
                .filter { it.name == "call" }.maxByOrNull { it.parameterCount } ?: return false
            val extras = Bundle().apply { putBinder(BINDER, reader) }
            val texts = call.parameterTypes.count { it == String::class.java }
            // Authority, method and argument come last. Older signatures put the caller first.
            val strings = ArrayDeque(List(texts - 3) { index -> if (index == 0) SHELL_PACKAGE else null } +
                listOf(AUTHORITY, ATTACH, null))
            val arguments = call.parameterTypes.map { type ->
                when (type) {
                    String::class.java -> strings.removeFirst()
                    Bundle::class.java -> extras
                    AttributionSource::class.java ->
                        AttributionSource.Builder(Process.myUid()).setPackageName(SHELL_PACKAGE).build()
                    else -> null
                }
            }
            val reply = call.invoke(provider, *arguments.toTypedArray()) as? Bundle ?: return false
            if (!reply.getBoolean(ACCEPTED)) {
                if (link) exitProcess(3)
                return false
            }
            owner = reply.getInt(UID, -1)
            if (link) {
                val app = reply.getBinder(TOKEN) ?: return false
                app.linkToDeath({ handler.postDelayed(::connect, RETRY_MS) }, 0)
            }
            return true
        } finally {
            runCatching {
                service.getMethod(
                    "removeContentProviderExternalAsUser", String::class.java, IBinder::class.java,
                    Int::class.javaPrimitiveType
                ).invoke(manager, AUTHORITY, grant, 0)
            }
        }
    }
}
