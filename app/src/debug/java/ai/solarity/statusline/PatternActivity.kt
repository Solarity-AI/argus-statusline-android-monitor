package ai.solarity.statusline

import android.app.Activity
import android.content.*
import android.graphics.Color
import android.os.*
import android.view.*
import android.widget.*

/** Debug only. Stop the sampler first, identify every test value and discard after 60 s. */
@android.annotation.SuppressLint("SetTextI18n")
class PatternActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var strip: Strip
    private lateinit var output: TextView
    private val values = listOf("100%", "0%", "9%", "10%", "99%", "100%")
    private var i = 0
    private var active = false
    private var description = ""
    private val cycle = object : Runnable {
        override fun run() {
            val value = values[i++ % values.size]
            if (active) strip.update(value, value, value)
            output.text = "TEST VALUES ONLY\nC $value    G $value    R $value\n\n$description\n\nEnds after 60 seconds."
            handler.postDelayed(this, 2000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Monitor.stop(this)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(48, 120, 48, 120)
        }
        output = TextView(this).apply { textSize = 18f }
        layout.addView(output)
        fun button(label: String, click: () -> Unit) {
            layout.addView(Button(this).apply {
                text = label
                setOnClickListener { click() }
            })
        }
        var light = false
        button("Switch light and dark") {
            light = !light
            layout.setBackgroundColor(if (light) Color.WHITE else Color.BLACK)
            output.setTextColor(if (light) Color.BLACK else Color.WHITE)
            val flag = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
            window.insetsController?.setSystemBarsAppearance(if (light) flag else 0, flag)
        }
        button("Hide system bars for 4 seconds") {
            window.insetsController?.hide(WindowInsets.Type.systemBars())
            handler.postDelayed({ window.insetsController?.show(WindowInsets.Type.systemBars()) }, 4000)
        }
        button("End pattern") { finish() }
        setContentView(layout)
        strip = Strip(this) { shown, explanation ->
            active = shown
            description = explanation
            Monitor.placement = "TEST · $explanation"
            if (shown) {
                val value = values[(i - 1).coerceAtLeast(0) % values.size]
                strip.update(value, value, value)
            }
        }
        handler.postDelayed({ strip.attach() }, 250)
        handler.post(cycle)
        handler.postDelayed({ finish() }, 60000)
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        strip.detach()
        Monitor.placement = "Off"
        super.onDestroy()
    }
}

/** A shell-only, read-only test endpoint. Never merged into the private release. */
class TestReport : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        resultData = Monitor.report(context)
    }
}
