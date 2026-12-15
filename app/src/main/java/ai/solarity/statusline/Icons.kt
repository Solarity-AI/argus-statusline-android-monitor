package ai.solarity.statusline

import android.annotation.SuppressLint
import android.app.*
import android.content.Context
import android.graphics.*
import android.graphics.drawable.Icon
import android.os.SystemClock

/** A separate, user-selected experiment. Android decides grouping, visibility and order. */
object Icons {
    private val last = Array(3) { "" }
    private var posted = 0L
    private const val CHANNEL = "experimental"
    fun enabled(c: Context) = Prefs.store(c).getBoolean("icons", false)
    fun permitted(c: Context): Boolean {
        val nm = c.getSystemService(NotificationManager::class.java)!!
        return nm.areNotificationsEnabled() && nm.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
    }
    fun toggle(c: Context): String {
        if (enabled(c)) {
            Monitor.stop(c)
            return "Experimental icons off."
        }
        if (!permitted(c)) return "Allow notifications to try the 3 icons."
        c.getSystemService(NotificationManager::class.java)!!.createNotificationChannel(
            NotificationChannel(CHANNEL, "Experimental readings", NotificationManager.IMPORTANCE_LOW).apply {
                setShowBadge(false)
                setSound(null, null)
            }
        )
        Prefs.store(c).edit().putBoolean("icons", true).apply()
        Monitor.start(c)
        return if (Prefs.enabled(c)) "Icons on · updates at most every 3 seconds. Check the shade and status bar."
            else "Android did not allow the experiment."
    }

    fun disable(c: Context) {
        Prefs.store(c).edit().putBoolean("icons", false).apply()
        clear(c)
    }

    fun clear(c: Context) {
        val nm = c.getSystemService(NotificationManager::class.java)!!
        last.indices.forEach { nm.cancel(10 + it) }
        last.fill("")
        posted = 0L
    }

    internal fun bitmap(label: String, value: String): Bitmap {
        val b = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(b)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
            color = Color.WHITE
            textSize = 35f
        }
        canvas.drawText(label, 48f, 32f, paint)
        paint.textSize = 53f
        paint.textSize *= minOf(1f, 92f / paint.measureText(value))
        canvas.drawText(value, 48f, 82f, paint)
        return b
    }

    @SuppressLint("MissingPermission") // The permission and the dedicated channel are checked on each post.
    fun update(c: Context, cpu: String, gpu: String, ram: String) {
        if (!permitted(c)) return Monitor.stop(c)
        val readings = listOf(cpu, gpu, ram)
        val now = SystemClock.elapsedRealtime()
        if (posted != 0L && now - posted < 3000L &&
            readings.indices.none { readings[it] == "--" && last[it] != "--" }) return
        val nm = c.getSystemService(NotificationManager::class.java)!!
        val open = PendingIntent.getActivity(c, 0, android.content.Intent(c, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        readings.forEachIndexed { i, value ->
            if (last[i] == value) return@forEachIndexed
            val label = "CGR"[i].toString()
            val notice = Notification.Builder(c, CHANNEL)
                .setSmallIcon(Icon.createWithBitmap(bitmap(label, value)))
                .setContentTitle("$label $value").setOnlyAlertOnce(true).setOngoing(true)
                .setShowWhen(false).setSortKey(i.toString()).setContentIntent(open).build()
            try {
                nm.notify(10 + i, notice)
                last[i] = value
            } catch (_: SecurityException) {
                return Monitor.stop(c)
            }
        }
        posted = now
    }
}
