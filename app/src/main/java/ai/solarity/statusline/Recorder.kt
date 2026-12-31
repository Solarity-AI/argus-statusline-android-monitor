package ai.solarity.statusline

import android.annotation.SuppressLint
import android.app.AppOpsManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.Process
import android.os.StatFs
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Takes 1 sample of every readable value every [PERIOD_MS] while the monitor service runs, stores
 * it for 30 days and raises alerts. It never holds a wake lock: while the phone sleeps no sample
 * is taken, so it adds no wake-ups.
 */
internal object Recorder {
    /** 30 s: 1 sample costs a few file reads and 1 row; alerts need several samples per hold time. */
    const val PERIOD_MS = 30_000L
    private const val CHANNEL = "alerts"
    private const val KILL_ID = 20

    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    // Holds the application context only, which lives as long as the process.
    @SuppressLint("StaticFieldLeak")
    private var counters: Counters? = null
    private val tracker = AlertTracker(maxGapMs = 3 * PERIOD_MS)
    private val open = HashMap<String, Long>()
    private val levels = HashMap<String, Int>()
    private var frontCache: String? = null
    private var frontChecked = 0L
    private var lastKillCheck = 0L
    private var lastPrune = 0L
    private var lastKillNotice = 0L
    @Volatile var last: Sample? = null
        private set

    @Synchronized
    fun start(context: Context) {
        if (thread != null) return
        val app = context.applicationContext
        val t = HandlerThread("Recorder", Process.THREAD_PRIORITY_BACKGROUND).apply { start() }
        thread = t
        handler = Handler(t.looper).also { h ->
            h.post {
                Store.get(app).closeOpen(System.currentTimeMillis())
                lastKillCheck = System.currentTimeMillis()
            }
            h.post(object : Runnable {
                override fun run() {
                    runCatching { tick(app) }.onFailure { android.util.Log.w("StatusLineRecorder", "Sample not stored", it) }
                    h.postDelayed(this, PERIOD_MS)
                }
            })
        }
    }

    @Synchronized
    fun stop() {
        val t = thread ?: return
        handler?.removeCallbacksAndMessages(null)
        handler?.post {
            counters?.close()
            counters = null
            t.quitSafely()
        }
        thread = null
        handler = null
    }

    private fun tick(app: Context) {
        val now = System.currentTimeMillis()
        val reader = counters ?: Counters(app, PERIOD_MS) {}.also { counters = it }
        val reading = reader.sample()
        val sample = extras(app, now, reading)
        last = sample
        val store = Store.get(app)
        store.add(sample)
        listOf(Alert.CPU to sample.cpu, Alert.GPU to sample.gpu, Alert.RAM to sample.ram).forEach { (metric, value) ->
            tracker.feed(metric, value, now)?.let { handle(app, store, it, sample.front) }
            // Keep the stored peak current while an episode runs.
            open[metric]?.let { id -> tracker.peak(metric)?.let { store.update(id, tracker.level(metric), it, null) } }
        }
        kills(app, store, now)
        Olympus.maybeSend(app, sample, now)
        if (now - lastPrune > 60 * 60 * 1000L) {
            store.prune(now)
            lastPrune = now
        }
    }

    /** A sample stays usable for 2 periods. An older one would be sent with its old time after monitoring stopped. */
    fun recent(at: Long, now: Long) = now - at in 0..2 * PERIOD_MS

    /**
     * The newest sample, or while monitoring is off 2 readings 1 s apart (the CPU value needs 2). Nothing is
     * stored and no alert is raised. Null when nothing could be read. Blocks: never call it on the main thread.
     */
    fun fresh(context: Context): Sample? {
        last?.takeIf { recent(it.at, System.currentTimeMillis()) }?.let { return it }
        val app = context.applicationContext
        return runCatching {
            val reader = Counters(app) {}
            try {
                reader.sample()
                Thread.sleep(1000)
                extras(app, System.currentTimeMillis(), reader.sample())
            } finally {
                reader.close()
            }
        }.getOrNull()
    }

    private fun handle(app: Context, store: Store, event: AlertTracker.Event, front: String?) {
        when (event) {
            is AlertTracker.Event.Opened -> {
                levels[event.metric] = event.level
                open[event.metric] = store.open(event.metric, event.level, event.since, event.value, front, null)
                notify(app, event.metric, event.level, event.value, System.currentTimeMillis() - event.since)
            }
            is AlertTracker.Event.Raised -> {
                levels[event.metric] = Alert.CRITICAL
                open[event.metric]?.let { store.update(it, Alert.CRITICAL, event.value, null) }
                notify(app, event.metric, Alert.CRITICAL, event.value, System.currentTimeMillis() - event.since)
            }
            is AlertTracker.Event.Closed -> {
                val level = levels.remove(event.metric) ?: Alert.WARNING
                open.remove(event.metric)?.let { store.update(it, level, event.peak, event.at) }
                app.getSystemService(NotificationManager::class.java)?.cancel(id(event.metric))
            }
        }
    }

    private fun kills(app: Context, store: Store, now: Long) {
        val raw = HelperLink.kills(lastKillCheck) ?: return
        if (raw == "denied" || raw == "invalid" || raw == "read error") return
        // The system names a process just after lmkd's record, so the newest 5 s wait for the next sample.
        val until = now - 5000
        val found = Kills.parse(raw, lastKillCheck).filter { it.at <= until }
        lastKillCheck = maxOf(lastKillCheck, until)
        if (found.isEmpty()) return
        val front = last?.front
        found.forEach { kill ->
            val id = store.open(Alert.KILL, Alert.INFO, kill.at, null, front, Kills.detail(kill))
            store.update(id, Alert.INFO, null, kill.at)
        }
        // Every kill is stored. A notification only for a process in use, at most once per 15 minutes.
        val notable = found.filter(Kills::notable)
        if (notable.isEmpty() || now - lastKillNotice < 15 * 60 * 1000L) return
        lastKillNotice = now
        val names = notable.mapNotNull { it.name }.distinct()
        val text = if (names.isEmpty()) "${found.size} processes" else names.take(4).joinToString() +
            if (names.size > 4) " and ${names.size - 4} more" else ""
        post(app, KILL_ID, "Low memory closed ${found.size} ${if (found.size == 1) "app" else "apps"}", text)
    }

    /** A real alert path for checks through adb: stored, shown and listed like any other. */
    fun test(context: Context) {
        val app = context.applicationContext
        val now = System.currentTimeMillis()
        val store = Store.get(app)
        val id = store.open(Alert.CPU, Alert.WARNING, now, last?.cpu, last?.front, "Test alert sent through adb")
        store.update(id, Alert.WARNING, last?.cpu, now)
        post(app, id(Alert.CPU), "Test alert · CPU ${last?.cpu?.roundToInt()?.let { "$it%" } ?: "--"}",
            "Alerts reach this phone. Real alerts need 2 minutes at 90% or more.")
    }

    private fun id(metric: String) = when (metric) { Alert.CPU -> 11; Alert.GPU -> 12; else -> 13 }

    private fun label(metric: String) = when (metric) { Alert.CPU -> "CPU"; Alert.GPU -> "GPU"; else -> "RAM" }

    private fun notify(app: Context, metric: String, level: Int, value: Double, held: Long) {
        val minutes = (held / 60000.0).roundToInt().coerceAtLeast(1)
        val title = "${label(metric)} at ${value.roundToInt()}% · ${if (level == Alert.CRITICAL) "critical" else "warning"}"
        val text = "${if (level == Alert.CRITICAL) "95" else "90"}% or more for $minutes min. Open History for details."
        post(app, id(metric), title, text)
    }

    private fun post(app: Context, id: Int, title: String, text: String) {
        val manager = app.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Alerts", NotificationManager.IMPORTANCE_DEFAULT))
        val open = PendingIntent.getActivity(
            app, id, Intent().setClassName(app.packageName, "ai.solarity.statusline.HistoryActivity"),
            PendingIntent.FLAG_IMMUTABLE
        )
        manager.notify(id, Notification.Builder(app, CHANNEL)
            .setSmallIcon(R.drawable.notice).setContentTitle(title).setContentText(text)
            .setContentIntent(open).setAutoCancel(true).setShowWhen(true).build())
    }

    private fun extras(app: Context, now: Long, r: Reading): Sample {
        val power = app.getSystemService(PowerManager::class.java)
        val battery = app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = battery?.let {
            val l = it.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val s = it.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            if (l >= 0 && s > 0) l * 100 / s else null
        }
        val status = battery?.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val charging = status?.takeIf { it > 0 }?.let {
            it == BatteryManager.BATTERY_STATUS_CHARGING || it == BatteryManager.BATTERY_STATUS_FULL
        }
        val temp = battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
            ?.takeIf { it != Int.MIN_VALUE }?.let { it / 10.0 }
        val current = app.getSystemService(BatteryManager::class.java)
            ?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
            ?.takeIf { it != Int.MIN_VALUE && it != 0 }
            // Most phones report microamperes; some report milliamperes.
            ?.let { if (abs(it) > 20_000) it / 1000 else it }
        val free = runCatching { StatFs(Environment.getDataDirectory().path).availableBytes }.getOrNull()
        return Sample(
            now, r.cpuValue, r.gpuValue, r.ramValue, swap(), r.downBps, r.upBps, level, charging, current,
            temp, power?.currentThermalStatus, free, power?.isInteractive, front(app, now)
        )
    }

    internal fun swap(meminfo: String? = runCatching { File("/proc/meminfo").readText() }.getOrNull()): Double? {
        val text = meminfo ?: return null
        fun kb(key: String) = Regex("^$key:\\s+(\\d+) kB", RegexOption.MULTILINE).find(text)?.groupValues?.get(1)?.toLongOrNull()
        val total = kb("SwapTotal") ?: return null
        val free = kb("SwapFree") ?: return null
        return if (total > 0 && free in 0..total) (total - free) * 100.0 / total else null
    }

    /** Package name only, and only with usage access granted and the switch on. */
    private fun front(app: Context, now: Long): String? {
        if (!Prefs.front(app)) return null
        val ops = app.getSystemService(AppOpsManager::class.java) ?: return null
        val mode = ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), app.packageName)
        if (mode != AppOpsManager.MODE_ALLOWED) return null
        val usage = app.getSystemService(UsageStatsManager::class.java) ?: return null
        // The first query looks back 1 hour; later ones only since the previous sample.
        val events = usage.queryEvents(if (frontChecked == 0L) now - 60 * 60 * 1000L else frontChecked, now)
        frontChecked = now
        val e = UsageEvents.Event()
        while (events.hasNextEvent()) {
            events.getNextEvent(e)
            if (e.eventType == UsageEvents.Event.ACTIVITY_RESUMED) frontCache = e.packageName
        }
        return frontCache
    }
}
