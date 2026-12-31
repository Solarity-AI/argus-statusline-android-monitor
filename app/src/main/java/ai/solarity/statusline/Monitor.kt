package ai.solarity.statusline

import android.annotation.SuppressLint
import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.os.*
import android.provider.Settings
import android.view.Display
import java.lang.ref.WeakReference

internal fun Context.unlocked(): Boolean =
    getSystemService(PowerManager::class.java)!!.isInteractive &&
        getSystemService(DisplayManager::class.java)!!.getDisplay(Display.DEFAULT_DISPLAY)?.state == Display.STATE_ON &&
        !getSystemService(KeyguardManager::class.java)!!.isKeyguardLocked

object Monitor {
    const val EMPTY = "C --    G --    R --    D --    U --"
    var row = EMPTY
    var detail = "No sample yet. Start the monitor or run the counter check."
    var placement = "Off"
    internal var service = WeakReference<MonitorService>(null)

    /** [restore]: after a restart or an update a refused start keeps the switch, so only a Stop turns it off. */
    fun start(c: Context, restore: Boolean = false) {
        if (!Icons.enabled(c) && !Settings.canDrawOverlays(c)) {
            placement = "Display over other apps is off. Allow access and turn on monitoring."
            if (!restore) Prefs.enabled(c, false)
            return
        }
        Prefs.enabled(c, true)
        try {
            c.startForegroundService(Intent(c, MonitorService::class.java))
        } catch (_: RuntimeException) {
            if (!restore) stop(c)
            placement = "Android prevented startup. Open StatusLine and turn monitoring on."
        }
    }

    fun stop(c: Context) {
        Prefs.enabled(c, false)
        Icons.disable(c)
        c.stopService(Intent(c, MonitorService::class.java))
        row = EMPTY
        placement = "Off"
    }

    fun refresh(c: Context) {
        if (Prefs.enabled(c)) service.get()?.reevaluate()
    }

    fun report(c: Context) = buildString {
        appendLine("StatusLine ${BuildConfig.VERSION_NAME} · Android API ${Build.VERSION.SDK_INT}")
        val m = c.resources.displayMetrics
        appendLine("${m.widthPixels} × ${m.heightPixels} px · ${m.densityDpi} dpi · ${Prefs.interval(c)} s")
        appendLine("Overlay ${Settings.canDrawOverlays(c)} · notifications ${c.getSystemService(NotificationManager::class.java)!!.areNotificationsEnabled()}")
        appendLine(placement)
        appendLine(Prefs.config(c))
        appendLine(row)
        appendLine(detail)
        appendLine(Sampler.stats())
        appendLine(Trials.report())
    }
}

/** Exactly 1 counter owner, including during a diagnostic run. Main thread owns all state except reader. */
@SuppressLint("StaticFieldLeak") // Only the process Application is retained. The reader is released on pause.
internal object Sampler {
    private val main = Handler(Looper.getMainLooper())
    private val worker by lazy {
        Handler(HandlerThread("StatusLine", Process.THREAD_PRIORITY_BACKGROUND).apply { start() }.looper)
    }
    private var reader: Counters? = null
    private var generation = 0L
    private var running = false
    private var period = 1000L
    private var delivered = 0L
    private var missed = 0L
    private var first = 0L
    private var last = 0L
    private var next = 0L
    private var context: Application? = null
    var visible = false
    var testing = false
    private val expiry = Runnable { clear("Sample expired. Waiting for a fresh reading.") }
    private val tick = Runnable { context?.let { read(it, generation) } }

    fun stats() = "Samples $delivered · missed $missed · mean " +
        (if (delivered < 2) "--" else ((last - first) / (delivered - 1)).toString()) + " ms"

    private fun clear(reason: String) {
        Monitor.row = Monitor.EMPTY
        Monitor.detail = reason
        Monitor.service.get()?.draw("--", "--", "--", "--", "--")
    }

    fun reconcile(c: Context, force: Boolean = false) {
        val app = c.applicationContext as Application
        val wanted = (visible || testing) && app.unlocked()
        val ms = when {
            testing -> 1000L
            Icons.enabled(c) -> maxOf(3000L, Prefs.interval(app) * 1000L)
            else -> Prefs.interval(app) * 1000L
        }
        if (!force && running == wanted && period == ms) return
        context = app
        generation++
        main.removeCallbacks(tick)
        main.removeCallbacks(expiry)
        running = wanted
        period = ms
        clear(if (wanted) "Taking a new baseline" else "Paused. Unlock and show the bar or run the counter check.")
        val probe = testing
        worker.post {
            Counters.probing = probe
            Counters.samplePeriod = ms
            reader?.reset()
            if (!wanted) {
                reader?.close()
                reader = null
            }
        }
        if (!wanted) return
        delivered = 0
        missed = 0
        next = SystemClock.uptimeMillis()
        main.post(tick)
    }

    private fun read(app: Context, epoch: Long) {
        if (!running || epoch != generation) return
        if (!app.unlocked()) {
            Monitor.service.get()?.reevaluate()
            reconcile(app)
            return
        }
        val started = SystemClock.elapsedRealtime()
        worker.post {
            val reading = runCatching {
                val counters = reader ?: Counters(app) {
                    main.post {
                        if (running) {
                            clear("Counter access changed. Checking permissions.")
                            reconcile(app, true)
                        }
                    }
                }.also { reader = it }
                counters.sample()
            }.getOrElse { Reading("--", "--", "--", "Counter read failed. Check access and retry.") }
            main.post publish@{
                if (epoch != generation || !running) return@publish
                if (!app.unlocked()) {
                    reconcile(app)
                    return@publish
                }
                val now = SystemClock.uptimeMillis()
                val age = SystemClock.elapsedRealtime() - started
                if (age >= period) {
                    missed++
                    clear("Slow counter. Retry or increase the refresh interval.")
                } else {
                    if (delivered == 0L) first = now
                    last = now
                    delivered++
                    Monitor.row = "C ${reading.cpu}    G ${reading.gpu}    R ${reading.ram}    D ${reading.down}    U ${reading.up}"
                    Monitor.detail = reading.detail
                    Monitor.service.get()?.draw(reading.cpu, reading.gpu, reading.ram, reading.down, reading.up)
                    if (testing) Trials.record(reading)
                    main.removeCallbacks(expiry)
                    main.postDelayed(expiry, period * 3 / 2 - age)
                }
                next += period
                if (next < now) {
                    val skipped = (now - next) / period + 1
                    missed += skipped
                    next += skipped * period
                }
                main.postAtTime(tick, next)
            }
        }
    }
}

class Restore : BroadcastReceiver() {
    override fun onReceive(c: Context, intent: Intent) {
        val allowed = when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED -> returns(Prefs.boot(c), Olympus.on(c))
            Intent.ACTION_MY_PACKAGE_REPLACED -> true
            else -> return
        }
        if (!allowed) {
            Prefs.enabled(c, false)
            Icons.disable(c)
        } else if (Prefs.enabled(c)) Monitor.start(c, restore = true)
    }

    companion object {
        /** A phone that reports to a dashboard must keep reporting after a restart, also without "Start after reboot". */
        fun returns(boot: Boolean, heartbeat: Boolean) = boot || heartbeat
    }
}

class MonitorService : Service(), DisplayManager.DisplayListener {
    private var strip: Strip? = null
    private val screens = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) = reevaluate()
    }
    private val operations = AppOpsManager.OnOpChangedListener { _, pkg ->
        if (packageName == pkg) mainExecutor.execute { if (Monitor.service.get() === this) reevaluate() }
    }

    override fun onCreate() {
        super.onCreate()
        Monitor.service = WeakReference(this)
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(screens, filter, RECEIVER_NOT_EXPORTED)
        else registerReceiver(screens, filter)
        getSystemService(DisplayManager::class.java)!!.registerDisplayListener(this, null)
        getSystemService(AppOpsManager::class.java)!!.startWatchingMode(
            AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW, packageName, operations
        )
        Recorder.start(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, id: Int): Int {
        if (intent?.action == STOP || !Prefs.enabled(this)) {
            Monitor.stop(this)
            return START_NOT_STICKY
        }
        try {
            val notice = notice()
            if (Build.VERSION.SDK_INT >= 34) startForeground(1, notice, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            else startForeground(1, notice)
            reevaluate()
        } catch (_: RuntimeException) {
            Monitor.stop(this)
            Monitor.placement = "Android refused the monitor. Check permissions and turn it on again."
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    private fun notice(): Notification {
        getSystemService(NotificationManager::class.java)!!.createNotificationChannel(
            NotificationChannel("monitor", "Monitoring", NotificationManager.IMPORTANCE_MIN).apply {
                setShowBadge(false)
                setSound(null, null)
            }
        )
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, MonitorService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, "monitor")
            .setSmallIcon(R.drawable.notice).setContentTitle("StatusLine")
            .setContentText("Monitoring while visible. Tap for checks and settings.")
            .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true).setShowWhen(false)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build()).build()
    }

    internal fun reevaluate() {
        if (!Prefs.enabled(this)) return
        val icons = Icons.enabled(this)
        if (if (icons) !Icons.permitted(this) else !Settings.canDrawOverlays(this)) {
            Monitor.stop(this)
            Monitor.placement = "Access revoked. Restore permission and enable monitoring."
            return
        }
        if (icons || !unlocked()) {
            strip?.detach()
            strip = null
            val showing = icons && unlocked()
            if (!showing) Icons.clear(this)
            state(showing, if (showing) "Experimental icons · Android controls order and grouping." else "Paused while locked or asleep")
            return
        }
        val current = strip
        if (current == null) {
            strip = Strip(this, ::state).also { it.attach() }
        } else current.refresh()
        Sampler.reconcile(this)
    }

    private fun state(active: Boolean, explanation: String) {
        Monitor.placement = explanation
        Sampler.visible = active && Prefs.enabled(this)
        Sampler.reconcile(this)
    }

    internal fun draw(cpu: String, gpu: String, ram: String, down: String, up: String) {
        if (!Sampler.visible) return
        if (Icons.enabled(this)) Icons.update(this, cpu, gpu, ram)
        else strip?.update(cpu, gpu, ram, down, up)
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        reevaluate()
    }
    override fun onDisplayAdded(id: Int) = Unit
    override fun onDisplayRemoved(id: Int) = Unit
    override fun onDisplayChanged(id: Int) { if (id == Display.DEFAULT_DISPLAY) reevaluate() }
    override fun onBind(intent: Intent?) = null

    /** `dumpsys activity service` output: the live row and 2 fresh samples through the same readers. */
    override fun dump(fd: java.io.FileDescriptor, out: java.io.PrintWriter, args: Array<String>?) {
        out.println("StatusLine ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
        out.println("Row · ${Monitor.row}")
        out.println("Placement · ${Monitor.placement}")
        strip?.tried?.takeIf { it.isNotEmpty() }?.let { out.println("Forms · $it") }
        out.println("Helper · ${HelperLink.describe()}")
        out.println(Sampler.stats())
        val counters = Counters(applicationContext) {}
        try {
            val first = counters.sample()
            Thread.sleep(1000)
            val second = counters.sample()
            out.println("Fresh · C ${second.cpu}    G ${second.gpu}    R ${second.ram}    D ${second.down}    U ${second.up}")
            out.println("Before · ${first.detail.lineSequence().drop(1).firstOrNull()}")
            out.println(second.detail)
        } catch (_: InterruptedException) {
            out.println("Fresh · interrupted")
        } finally {
            counters.close()
        }
    }
    override fun onDestroy() {
        Recorder.stop()
        Monitor.service.clear()
        unregisterReceiver(screens)
        getSystemService(DisplayManager::class.java)!!.unregisterDisplayListener(this)
        getSystemService(AppOpsManager::class.java)!!.stopWatchingMode(operations)
        strip?.detach()
        strip = null
        Sampler.visible = false
        Sampler.reconcile(this)
        Icons.clear(this)
        stopForeground(STOP_FOREGROUND_REMOVE)
        if (!Prefs.enabled(this)) Monitor.placement = "Off"
        super.onDestroy()
    }
    companion object { const val STOP = "ai.solarity.statusline.STOP" }
}
