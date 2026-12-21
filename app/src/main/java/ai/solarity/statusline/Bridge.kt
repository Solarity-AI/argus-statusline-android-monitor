package ai.solarity.statusline

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.SystemClock
import android.widget.Toast
import moe.shizuku.server.IShizukuService
import rikka.shizuku.Shizuku
import java.util.concurrent.atomic.AtomicBoolean

private const val REQUEST = 803
private const val SHELL_UID = 2000
private const val START = "Start Shizuku with wireless debugging. Restart it after reboot."

private fun manager(): IShizukuService? =
    Shizuku.getBinder()?.takeIf { it.isBinderAlive }?.let { IShizukuService.Stub.asInterface(it) }

object Bridge {
    private val busy = AtomicBoolean()
    private val requests = Deadline("Permission request", 1500)

    fun request(activity: Activity): String {
        if (manager() == null) return START
        if (!busy.compareAndSet(false, true)) return "Checking Shizuku access"
        Thread {
            // Reset in finally: a throw here must not leave every later request "Checking Shizuku access".
            val result = try {
                requests.run {
                    val service = manager() ?: return@run START
                    when {
                        Shizuku.getUid() != SHELL_UID -> "Only wireless debugging mode is supported"
                        Shizuku.getVersion() < 13 -> "Update Shizuku to version 13 or newer"
                        service.checkSelfPermission() -> "Shizuku access granted"
                        service.shouldShowRequestPermissionRationale() ->
                            "Allow StatusLine under Authorized applications in Shizuku"
                        else -> {
                            Shizuku.requestPermission(REQUEST)
                            "Allow access in Shizuku to test restricted counters"
                        }
                    }
                } ?: "Shizuku did not respond. Restart it and retry."
            } finally {
                busy.set(false)
            }
            activity.runOnUiThread {
                if (!activity.isDestroyed && !activity.isFinishing) {
                    Toast.makeText(activity, result, Toast.LENGTH_LONG).show()
                }
            }
        }.start()
        return "Checking Shizuku access"
    }
}

/** Calls are serialized on a deadline worker. The service is started only after an explicit grant. */
internal class ShellLink(context: Context, invalidate: () -> Unit) : ServiceConnection {
    private val grant = Grant(invalidate)
    val version get() = grant.version
    private val args = Shizuku.UserServiceArgs(ComponentName(context, CounterService::class.java))
        .daemon(false).processNameSuffix("counters").version(BuildConfig.VERSION_CODE)
    private val calls = Deadline("Restricted counters")
    @Volatile private var reader: ICounterRead? = null
    @Volatile private var lastBind: Long? = null
    @Volatile private var closed = false
    private val death = Shizuku.OnBinderDeadListener { disconnect() }
    private val connected = Shizuku.OnBinderReceivedListener { disconnect() }
    private val permission = Shizuku.OnRequestPermissionResultListener { code, result ->
        if (code == REQUEST) {
            if (result == PackageManager.PERMISSION_GRANTED) grant.disconnect() else disconnect()
        }
    }

    init {
        Shizuku.addBinderDeadListener(death)
        Shizuku.addBinderReceivedListener(connected)
        Shizuku.addRequestPermissionResultListener(permission)
    }

    override fun onServiceConnected(name: ComponentName, binder: IBinder) {
        if (closed || lastBind == null) return
        reader = ICounterRead.Stub.asInterface(binder)
        grant.connected()
    }

    override fun onServiceDisconnected(name: ComponentName) = disconnect()

    private fun disconnect() {
        reader = null
        lastBind = null
        grant.disconnect()
    }

    fun read(node: Node): String {
        if (closed || manager() == null) return START
        return calls.run {
            val service = manager() ?: return@run START
            if (Shizuku.getUid() != SHELL_UID || Shizuku.getVersion() < 13) {
                grant.check(false)
                return@run "Use Shizuku 13+ with wireless debugging"
            }
            // Shizuku.checkSelfPermission() caches positive results in API 13.1.5.
            // Ask its server directly so a revoked authorization fences the very next read.
            val ticket = grant.check(service.checkSelfPermission())
                ?: return@run "Access denied. Allow StatusLine in Shizuku."
            val remote = reader
            if (remote == null || !remote.asBinder().isBinderAlive) {
                val now = SystemClock.elapsedRealtime()
                val last = lastBind
                if (last == null || now - last >= 5000) {
                    lastBind = now
                    Shizuku.bindUserService(args, this)
                }
                return@run "Connecting to Shizuku"
            }
            val raw = when (node) {
                Node.CPU -> remote.aggregateCpu()
                Node.PERCENT -> remote.gpuPercentage()
                Node.PAIR -> remote.gpuPair()
            }
            if (!closed && grant.current(ticket) && reader === remote) raw else "Disconnected"
        } ?: "Shizuku read timed out or failed"
    }

    fun close() {
        closed = true
        Shizuku.removeBinderDeadListener(death)
        Shizuku.removeBinderReceivedListener(connected)
        Shizuku.removeRequestPermissionResultListener(permission)
        if (lastBind != null) calls.run { Shizuku.unbindUserService(args, this, true) }
        reader = null
        calls.close()
    }
}
