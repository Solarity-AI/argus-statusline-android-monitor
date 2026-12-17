package ai.solarity.statusline

import android.Manifest
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.provider.Settings
import android.util.Log
import java.util.concurrent.TimeUnit

/** Keep the checks lazy. In particular, never read the setting while opted out or offline. */
internal fun checkDebugging(
    enabled: Boolean,
    permitted: () -> Boolean,
    connected: () -> Boolean,
    current: () -> Int,
    request: () -> Boolean
): String = try {
    when {
        !enabled -> "disabled"
        !permitted() -> "permission missing"
        !connected() -> "offline"
        current() == 1 -> "already on"
        request() -> "requested"
        else -> "denied"
    }
} catch (_: SecurityException) {
    "denied"
}

internal object WirelessDebugging {
    private const val SETTING = "adb_wifi_enabled"
    private const val JOB = 1501
    private const val TAG = "StatusLineWifi"
    const val WIFI_AVAILABLE = "ai.solarity.statusline.WIFI_AVAILABLE"

    private val wifi = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
    private var listener: ConnectivityManager.NetworkCallback? = null

    // Only this opt-in bit needs to be readable before the first unlock.
    private fun store(c: Context) =
        c.createDeviceProtectedStorageContext().getSharedPreferences("wireless", Context.MODE_PRIVATE)

    fun enabled(c: Context) = store(c).getBoolean("enabled", false)
    fun hasPermission(c: Context) =
        c.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED

    private fun callback(c: Context) = PendingIntent.getBroadcast(
        c, 0, Intent(c, WirelessReceiver::class.java).setAction(WIFI_AVAILABLE), PendingIntent.FLAG_IMMUTABLE
    )

    @Synchronized
    fun setEnabled(c: Context, on: Boolean) {
        store(c).edit().putBoolean("enabled", on).apply()
        if (on) {
            start(c, "opt-in")
        } else {
            c.getSystemService(JobScheduler::class.java)?.cancel(JOB)
            val manager = c.getSystemService(ConnectivityManager::class.java)
            val previous = listener
            listener = null
            if (previous != null) runCatching { manager?.unregisterNetworkCallback(previous) }
            runCatching { manager?.unregisterNetworkCallback(callback(c)) }
        }
    }

    @Synchronized
    fun start(c: Context, trigger: String) {
        if (!enabled(c)) return
        val scheduler = c.getSystemService(JobScheduler::class.java)
        if (scheduler != null && scheduler.getPendingJob(JOB) == null) {
            val job = JobInfo.Builder(JOB, ComponentName(c, WirelessJob::class.java))
                .setPersisted(true)
                .setPeriodic(TimeUnit.MINUTES.toMillis(15))
                .build()
            if (scheduler.schedule(job) != JobScheduler.RESULT_SUCCESS) Log.w(TAG, "Job unavailable")
        }
        observe(c.applicationContext)
        check(c, trigger)
    }

    // Android releases a pending network request after its first delivery. Listen continuously
    // while the process lives, and arm a wake-up while disconnected in case the process dies.
    private fun observe(app: Context) {
        val manager = app.getSystemService(ConnectivityManager::class.java) ?: return
        try {
            if (listener == null) {
                val events = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) = check(app, "wifi")
                    override fun onLost(network: Network) = awaitWifi(app)
                }
                manager.registerNetworkCallback(wifi, events)
                listener = events
            }
            if (!onWifi(app)) awaitWifi(app)
        } catch (_: RuntimeException) {
            Log.w(TAG, "Wi-Fi listener unavailable")
        }
    }

    @Synchronized
    private fun awaitWifi(app: Context) {
        if (!enabled(app)) return
        try {
            app.getSystemService(ConnectivityManager::class.java)?.registerNetworkCallback(wifi, callback(app))
        } catch (_: RuntimeException) {
            Log.w(TAG, "Wi-Fi wake-up unavailable")
        }
    }

    @Suppress("DEPRECATION") // Check connected Wi-Fi even when cellular or a VPN is the default.
    private fun onWifi(c: Context): Boolean {
        val manager = c.getSystemService(ConnectivityManager::class.java) ?: return false
        return manager.allNetworks.any { network ->
            val capabilities = manager.getNetworkCapabilities(network) ?: return@any false
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        }
    }

    @Synchronized
    fun check(c: Context, trigger: String) {
        val result = checkDebugging(
            enabled(c), { hasPermission(c) }, { onWifi(c) },
            { Settings.Global.getInt(c.contentResolver, SETTING, 0) },
            { Settings.Global.putInt(c.contentResolver, SETTING, 1) }
        )
        // Android retains control of network trust. A successful request is not a connection.
        Log.i(TAG, "$trigger check: $result")
    }
}

class WirelessReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_LOCKED_BOOT_COMPLETED -> WirelessDebugging.start(context, "locked boot")
            Intent.ACTION_BOOT_COMPLETED -> WirelessDebugging.start(context, "boot")
            Intent.ACTION_MY_PACKAGE_REPLACED -> WirelessDebugging.start(context, "update")
            WirelessDebugging.WIFI_AVAILABLE -> WirelessDebugging.start(context, "wifi")
        }
    }
}

class WirelessJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        WirelessDebugging.start(this, "periodic")
        return false
    }

    override fun onStopJob(params: JobParameters) = false
}
