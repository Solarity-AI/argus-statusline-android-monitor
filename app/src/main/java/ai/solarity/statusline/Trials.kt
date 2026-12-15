package ai.solarity.statusline

import android.app.Activity
import android.graphics.*
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import kotlin.math.sin
import java.lang.ref.WeakReference

/** An explicit foreground diagnostic. No work continues after the activity leaves the screen. */
object Trials {
    private val handler = Handler(Looper.getMainLooper())
    private val phases = listOf("Idle", "Processor load", "Graphics load", "Recovery")
    private val snapshots = mutableListOf<String>()
    private var screen = WeakReference<Activity>(null)
    private var graphics = WeakReference<View>(null)
    private var phase = -1
    private var began = 0L
    private var description = "Ready · 24 seconds. No data leaves this phone."
    private var cpuWorkers = emptyList<Thread>()
    @Volatile private var sink = 0.0

    fun status() = if (screen.get() == null) description else
        "${phases[phase]} · ${((24000L - (SystemClock.elapsedRealtime() - began)).coerceAtLeast(0) + 999) / 1000} s left\n${Monitor.row}"

    fun report() = snapshots.joinToString("\n")

    fun record(r: Reading) {
        if (screen.get() != null) snapshots.add(
            "${phases[phase]} +${SystemClock.elapsedRealtime() - began} ms · C ${r.cpu} G ${r.gpu} R ${r.ram}\n${r.detail}"
        )
    }

    fun start(activity: Activity) {
        stop()
        if (!activity.unlocked()) {
            description = "Unlock this phone first."
            return
        }
        snapshots.clear()
        began = SystemClock.elapsedRealtime()
        screen = WeakReference(activity)
        Sampler.testing = true
        advance()
        Sampler.reconcile(activity, true)
    }

    private fun advance() {
        val a = screen.get() ?: return
        removeLoad()
        if (!a.unlocked() || a.isFinishing || a.isDestroyed) return stop()
        phase++
        when (phase) {
            1 -> cpuWorkers = List(minOf(4, Runtime.getRuntime().availableProcessors())) {
                Thread({
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                    val until = SystemClock.elapsedRealtime() + 5800
                    var value = 0.01
                    while (!Thread.currentThread().isInterrupted && SystemClock.elapsedRealtime() < until) {
                        repeat(10000) { value = sin(value + it) }
                    }
                    sink = value
                }, "Bounded CPU test").apply { start() }
            }
            2 -> {
                val until = SystemClock.elapsedRealtime() + 5800
                val v = object : View(a) {
                    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(12, 35, 196, 169) }
                    override fun onDraw(canvas: Canvas) {
                        val now = SystemClock.elapsedRealtime()
                        if (now >= until) return
                        repeat(160) { n ->
                            val x = ((n * 67 + now / 3) % width).toFloat()
                            val y = ((n * 73 + now / 5) % height).toFloat()
                            canvas.drawCircle(x, y, width / 7f, paint)
                        }
                        postInvalidateOnAnimation()
                    }
                }
                // Only inside this activity. The surrounding controls stay tappable.
                val root = a.findViewById<FrameLayout>(android.R.id.content)
                root.addView(v, FrameLayout.LayoutParams(-1, (128 * a.resources.displayMetrics.density).toInt(), Gravity.BOTTOM))
                graphics = WeakReference(v)
            }
            phases.size -> {
                val count = snapshots.size
                stop()
                description = "Complete · $count samples. Copy the report for all 4 phases."
                return
            }
        }
        handler.postDelayed(::advance, 6000L)
    }

    private fun removeLoad() {
        cpuWorkers.forEach { it.interrupt() }
        cpuWorkers = emptyList()
        graphics.get()?.let { (it.parent as? ViewGroup)?.removeView(it) }
        graphics.clear()
    }

    fun stop() {
        val a = screen.get() ?: return
        screen.clear()
        phase = -1
        handler.removeCallbacksAndMessages(null)
        removeLoad()
        description = "Stopped · ${snapshots.size} samples. Keep this screen open for 24 seconds to finish."
        Sampler.testing = false
        Sampler.reconcile(a, true)
    }
}
