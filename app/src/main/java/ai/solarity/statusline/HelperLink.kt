package ai.solarity.statusline

import android.content.ContentProvider
import android.content.ContentValues
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import java.io.File
import java.io.FileNotFoundException

/** The app's end of the shell helper. Holds at most 1 live reader and never a stale value. */
internal object HelperLink {
    private val token = Binder()
    private val calls = Deadline("Helper counters")
    private val logs = Deadline("Helper kills", 4000)
    @Volatile private var reader: ICounterRead? = null

    val connected get() = reader?.asBinder()?.isBinderAlive == true

    fun attach(binder: IBinder?): Bundle {
        val reply = Bundle().apply {
            putInt(Helper.UID, Process.myUid())
            putBoolean(Helper.ACCEPTED, false)
        }
        val next = ICounterRead.Stub.asInterface(binder ?: return reply)
        // A helper from another build leaves, and the computer starts the current one.
        if (runCatching { next.version() }.getOrNull() != BuildConfig.VERSION_CODE) return reply
        val previous = reader
        binder.linkToDeath({ if (reader?.asBinder() === binder) reader = null }, 0)
        reader = next
        if (previous != null && previous.asBinder() !== binder) runCatching { previous.destroy() }
        reply.putBinder(Helper.TOKEN, token)
        reply.putBoolean(Helper.ACCEPTED, true)
        return reply
    }

    /** Null when no helper answers in time. The caller then shows the value as unavailable. */
    fun read(node: Node): String? {
        val remote = reader ?: return null
        return calls.run {
            when (node) {
                Node.CPU -> remote.aggregateCpu()
                Node.PERCENT -> remote.gpuPercentage()
                Node.PAIR -> remote.gpuPair()
            }
        }
    }

    /** Low-memory kill log lines since [sinceMs], or null without a helper. */
    fun kills(sinceMs: Long): String? {
        val remote = reader ?: return null
        return logs.run { remote.kills(sinceMs) }
    }

    fun status() = Bundle().apply {
        putBoolean("connected", connected)
        putInt("version", BuildConfig.VERSION_CODE)
        putString("row", Monitor.row)
    }

    fun describe() = if (connected) "Connected · started through adb" else
        "Not running · start it from a computer, or use Shizuku"
}

/** Reachable only from the adb shell. Carries the helper's Binder into this process. */
class HelperProvider : ContentProvider() {
    override fun onCreate() = true

    companion object {
        /** The only files the shell may read: the latest export. */
        val EXPORTS = listOf("statusline-export.json", "samples.csv", "alerts.csv")
        const val OLYMPUS_TOKEN = "olympus-token"
    }

    private fun shellOnly() {
        val caller = Binder.getCallingUid()
        if (caller != 2000 && caller != 0) throw SecurityException("Only the adb shell may call this")
    }

    private fun exports() = File(context!!.cacheDir, "export")

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        shellOnly()
        val app = context!!
        return when (method) {
            "wireless_debugging" -> {
                // shellOnly() authenticated the caller. Use the app's own grant for all work.
                val identity = Binder.clearCallingIdentity()
                try {
                    when (arg) {
                        "on" -> WirelessDebugging.setEnabled(app, true)
                        "off" -> WirelessDebugging.setEnabled(app, false)
                        "status" -> Unit
                        else -> throw IllegalArgumentException("Use on, off or status")
                    }
                    Bundle().apply {
                        putBoolean("enabled", WirelessDebugging.enabled(app))
                        putBoolean("permission", WirelessDebugging.hasPermission(app))
                    }
                } finally {
                    Binder.restoreCallingIdentity(identity)
                }
            }
            Helper.ATTACH -> HelperLink.attach(extras?.getBinder(Helper.BINDER))
            Helper.STATUS -> HelperLink.status().apply {
                val store = Store.get(app)
                putInt("alerts", store.count())
                putInt("samples", store.sampleCount())
            }
            "export" -> Bundle().apply {
                val files = Store.get(app).export(exports())
                putString("files", files.joinToString(" ") { "${it.name}:${it.length()}" })
            }
            "test_alert" -> Bundle().apply {
                Recorder.test(app)
                putInt("alerts", Store.get(app).count())
                app.getSystemService(android.app.NotificationManager::class.java)?.let { n ->
                    putBoolean("notifications_on", n.areNotificationsEnabled())
                    putBoolean("alerts_channel_on", n.getNotificationChannel("alerts")?.importance?.let { it > 0 } == true)
                    putInt("alerts_shown", n.activeNotifications.count { it.notification.channelId == "alerts" })
                }
            }
            "probe" -> Bundle().apply { putString("report", Probe.report(app)) }
            // Olympus: address, collector id and name here; the token only through `content write`.
            "olympus" -> {
                Olympus.configure(app, extras?.getString("url"), extras?.getString("collector"), extras?.getString("name"),
                    extras?.takeIf { it.containsKey("on") }?.getBoolean("on"))
                state(Olympus.state(app))
            }
            // Send first, then read the state, so last_status and last_at describe this send.
            "olympus_send" -> Olympus.send(app, Recorder.fresh(app)).let { state(Olympus.state(app) + ("status" to it)) }
            "olympus_forget" -> { Olympus.forget(app); state(Olympus.state(app)) }
            else -> null
        }
    }

    private fun state(values: Map<String, Any?>) = Bundle().apply {
        values.forEach { (k, v) ->
            when (v) {
                is Boolean -> putBoolean(k, v)
                is Int -> putInt(k, v)
                is Long -> putLong(k, v)
                else -> putString(k, v?.toString())
            }
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        shellOnly()
        val name = uri.lastPathSegment
        if (name == OLYMPUS_TOKEN && mode.startsWith("w")) {
            // The token arrives on a pipe, so it never shows in a command line or a log.
            val (read, write) = ParcelFileDescriptor.createPipe()
            val app = context!!.applicationContext
            Thread {
                // An uncaught error on this thread would end the app process. Log the type only, never the token.
                runCatching {
                    ParcelFileDescriptor.AutoCloseInputStream(read).use { Olympus.storeToken(app, it) }
                }.onFailure { android.util.Log.w("StatusLineOlympus", "Token not stored: ${it.javaClass.simpleName}") }
            }.start()
            return write
        }
        if (mode != "r" || name !in EXPORTS) throw FileNotFoundException("Not an export file")
        val file = File(exports(), name!!)
        if (!file.isFile) throw FileNotFoundException("Run the export call first")
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, order: String?) = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = 0
}
