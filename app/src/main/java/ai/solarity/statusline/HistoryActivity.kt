package ai.solarity.statusline

import android.annotation.SuppressLint
import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.time.ZoneId
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/** Alert history and charts from the local Store. Every database call runs on [worker]. */
@SuppressLint("SetTextI18n")
class HistoryActivity : Activity() {
    private object Palette {
        val canvas = Color.rgb(16, 26, 35)
        val panel = Color.rgb(23, 44, 53)
        val raised = Color.rgb(33, 54, 64)
        val ink = Color.rgb(243, 246, 242)
        val quiet = Color.rgb(182, 201, 202)
        val mint = Color.rgb(131, 226, 202)
        val warning = Color.rgb(255, 213, 152)
        val critical = Color.rgb(255, 122, 69)
        val line = Color.rgb(61, 86, 93)
    }

    /** 1 chart per value; colors stay distinct on the night-blue canvas. */
    private enum class Series(val title: String, val percent: Boolean, val color: Int, val read: (Sample) -> Double?) {
        CPU("CPU", true, Color.rgb(64, 224, 196), { it.cpu }),
        GPU("GPU", true, Color.rgb(255, 193, 37), { it.gpu }),
        RAM("RAM", true, Color.rgb(84, 182, 255), { it.ram }),
        DOWN("Download", false, Color.rgb(132, 222, 74), { it.down }),
        UP("Upload", false, Color.rgb(255, 150, 50), { it.up })
    }

    private class ChartResult(val from: Long, val to: Long, val any: Boolean,
                              val lines: List<List<List<HistoryMath.Point>>>, val peaks: List<Double?>)

    private class AlertPage(val total: Int, val matching: Int, val filtered: Boolean, val page: Int, val rows: List<Alert>)

    private val worker: ExecutorService = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val store by lazy { Store.get(this) }

    private var query = ""
    private var metric: String? = null
    private var level: Int? = null
    private var sort = AlertSort.NEWEST
    private var page = 0
    private var week = false
    private var alertRequest = 0
    @Volatile private var chartRequest = 0

    private lateinit var scroller: ScrollView
    private lateinit var box: EditText
    private lateinit var countLine: TextView
    private lateinit var list: LinearLayout
    private lateinit var pageLabel: TextView
    private lateinit var previous: TextView
    private lateinit var next: TextView
    private lateinit var chartNote: TextView
    private val charts = mutableListOf<HistoryChart>()
    private val peaks = mutableListOf<TextView>()
    private val search = Runnable { page = 0; loadAlerts() }

    private val metrics = listOf(null, Alert.CPU, Alert.GPU, Alert.RAM, Alert.KILL)
    private val levels = listOf(null, Alert.WARNING, Alert.CRITICAL)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        savedInstanceState?.let { state ->
            query = state.getString("query", "")
            metric = state.getString("metric")
            level = state.getInt("level", -1).takeIf { it >= 0 }
            sort = AlertSort.entries.firstOrNull { it.name == state.getString("sort") } ?: AlertSort.NEWEST
            page = state.getInt("page", 0)
            week = state.getBoolean("week", false)
        }
        build()
    }

    override fun onResume() {
        super.onResume()
        loadAlerts()
        loadCharts()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("query", query)
        outState.putString("metric", metric)
        outState.putInt("level", level ?: -1)
        outState.putString("sort", sort.name)
        outState.putInt("page", page)
        outState.putBoolean("week", week)
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        worker.shutdownNow()
        super.onDestroy()
    }

    private fun dp(value: Int) = (resources.displayMetrics.density * value).roundToInt()

    private fun surface(color: Int, radius: Int, outline: Boolean = false) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
        if (outline) setStroke(dp(1), Palette.line)
    }

    private fun interactive(color: Int, radius: Int, outline: Boolean = false) =
        RippleDrawable(ColorStateList.valueOf(0x309FE8D8), surface(color, radius, outline), null)

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun row() = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }

    private fun text(value: String, size: Int, color: Int = Palette.ink, weight: Int = 400) = TextView(this).apply {
        text = value
        textSize = size.toFloat()
        setTextColor(color)
        typeface = Typeface.create(Typeface.create("sans-serif", Typeface.NORMAL), weight, false)
        includeFontPadding = false
        setLineSpacing(dp(2).toFloat(), 1f)
        gravity = Gravity.CENTER_VERTICAL
    }

    private fun LinearLayout.append(view: View, top: Int = 0, height: Int = -2) {
        addView(view, LinearLayout.LayoutParams(-1, if (height < 0) height else dp(height)).apply { topMargin = dp(top) })
    }

    private fun tag(value: String) = text(value.uppercase(Locale.ROOT), 13, Palette.mint, 650).apply { letterSpacing = 0.1f }

    private fun note(value: String, color: Int = Palette.quiet) = text(value, 14, color)

    private fun panel(parent: LinearLayout, top: Int = 12) = column().also {
        it.background = surface(Palette.panel, 16, true)
        it.setPadding(dp(14), dp(14), dp(14), dp(14))
        parent.append(it, top)
    }

    private fun button(label: String, run: () -> Unit) = text(label, 15, Palette.ink, 600).apply {
        minHeight = dp(48)
        setPadding(dp(14), dp(6), dp(14), dp(6))
        gravity = Gravity.CENTER
        background = interactive(Palette.raised, 10)
        isFocusable = true
        setOnClickListener { run() }
    }

    /** A row of selectable chips; scrolls sideways on narrow screens. */
    private fun choices(parent: LinearLayout, names: List<String>, current: Int, select: (Int) -> Unit) {
        val chips = row()
        val views = mutableListOf<TextView>()
        fun paint(selected: Int) = views.forEachIndexed { i, v ->
            val on = i == selected
            v.setTextColor(if (on) Palette.canvas else Palette.ink)
            v.background = interactive(if (on) Palette.mint else Palette.raised, 10, !on)
            v.isSelected = on
        }
        names.forEachIndexed { index, name ->
            val chip = text(name, 14, Palette.ink, 600).apply {
                minHeight = dp(48)
                setPadding(dp(14), 0, dp(14), 0)
                gravity = Gravity.CENTER
                isFocusable = true
                setOnClickListener {
                    // A search box that kept focus would pull the page back to itself on redraw.
                    if (::box.isInitialized) box.clearFocus()
                    paint(index); select(index)
                }
            }
            views += chip
            chips.addView(chip, LinearLayout.LayoutParams(-2, dp(48)).apply { if (index > 0) leftMargin = dp(8) })
        }
        paint(current)
        val scroller = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(chips)
        }
        parent.append(scroller, 8)
    }

    private fun build() {
        scroller = ScrollView(this).apply {
            setBackgroundColor(Palette.canvas)
            isFillViewport = true
            clipToPadding = true
            setOnApplyWindowInsetsListener { view, insets ->
                val edges = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or
                    WindowInsets.Type.ime())
                view.setPadding(edges.left, edges.top, edges.right, edges.bottom)
                // Edge-to-edge windows are not resized for the keyboard: keep the count, search and results in view.
                if (insets.isVisible(WindowInsets.Type.ime()) && ::box.isInitialized && box.hasFocus()) view.post { showSearch() }
                insets
            }
        }
        if (Build.VERSION.SDK_INT < 35) window.setDecorFitsSystemWindows(false)
        window.decorView.windowInsetsController?.setSystemBarsAppearance(0,
            android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS)
        window.setBackgroundDrawableResource(android.R.color.transparent)
        val frame = FrameLayout(this)
        val wide = resources.configuration.screenWidthDp >= 960
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(if (wide) 32 else 16), dp(if (wide) 32 else 16), dp(if (wide) 32 else 16), dp(40))
        }
        val left = column()
        body.addView(left, LinearLayout.LayoutParams(0, -2, 1f))
        val right = if (wide) column().also {
            body.addView(it, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(32) })
        } else left
        frame.addView(body, FrameLayout.LayoutParams(-1, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        frame.addOnLayoutChangeListener { view, l, _, r, _, _, _, _, _ ->
            val width = minOf(r - l, dp(if (wide) 1184 else 600))
            if (width > 0 && body.layoutParams.width != width && view.parent != null) {
                body.layoutParams = (body.layoutParams as FrameLayout.LayoutParams).apply { this.width = width }
            }
        }
        scroller.addView(frame)
        setContentView(scroller)

        left.append(button("‹   StatusLine") { finish() }.apply { gravity = Gravity.CENTER_VERTICAL or Gravity.START })
        left.append(text("History", 30, Palette.ink, 700), 16)
        left.append(note("Alerts and readings stored on this phone for 30 days."), 6)
        buildCharts(left)
        buildAlerts(right, if (wide) 0 else 24)
        scroller.requestApplyInsets()
    }

    private fun buildCharts(parent: LinearLayout) {
        parent.append(tag("Charts"), 24)
        choices(parent, listOf("24 hours", "7 days"), if (week) 1 else 0) { index ->
            week = index == 1
            chartNote.text = "Loading readings…"
            loadCharts()
        }
        chartNote = note("Loading readings…")
        parent.append(chartNote, 8)
        val colors = HistoryColors(Palette.line, Palette.quiet, Palette.warning, Palette.critical)
        Series.entries.forEach { series ->
            val card = panel(parent)
            val header = row()
            header.addView(text(series.title + if (series.percent) " · %" else " · speed", 15, series.color, 650),
                LinearLayout.LayoutParams(0, -2, 1f))
            val peak = text("Peak --", 14, Palette.quiet).apply { fontFeatureSettings = "tnum" }
            header.addView(peak)
            card.append(header)
            val chart = HistoryChart(this, colors, series.color, series.percent)
            card.append(chart, 8, 168)
            charts += chart
            peaks += peak
        }
        parent.append(note("Dashed lines mark 90% (warning) and 95% (critical). Breaks are gaps without readings."), 10)
    }

    private fun buildAlerts(parent: LinearLayout, top: Int) {
        parent.append(tag("Alerts"), top)
        countLine = text("Loading alerts…", 18, Palette.ink, 600)
        parent.append(countLine, 8)
        box = EditText(this).apply {
            setText(query)
            hint = "Search value, app or detail"
            textSize = 16f
            setTextColor(Palette.ink)
            setHintTextColor(Palette.quiet)
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            setOnEditorActionListener { _, action, _ ->
                if (action == EditorInfo.IME_ACTION_SEARCH) {
                    main.removeCallbacks(search)
                    search.run()
                    window.insetsController?.hide(WindowInsets.Type.ime())
                    true
                } else false
            }
            minHeight = dp(48)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = surface(Palette.raised, 10, true)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    query = s?.toString().orEmpty()
                    main.removeCallbacks(search)
                    main.postDelayed(search, 300)
                }
            })
        }
        parent.append(box, 10)
        choices(parent, listOf("All values", "CPU", "GPU", "RAM", "Low-memory kills"), metrics.indexOf(metric)) {
            metric = metrics[it]; page = 0; loadAlerts()
        }
        choices(parent, listOf("All levels", "Warning", "Critical"), levels.indexOf(level)) {
            level = levels[it]; page = 0; loadAlerts()
        }
        choices(parent, listOf("Newest", "Oldest", "Highest", "Longest"), sort.ordinal) {
            sort = AlertSort.entries[it]; page = 0; loadAlerts()
        }
        list = column()
        parent.append(list, 4)
        val pager = row()
        previous = button("‹ Previous") { page--; loadAlerts() }
        next = button("Next ›") { page++; loadAlerts() }
        pageLabel = text("Page 1 of 1", 14, Palette.quiet).apply { gravity = Gravity.CENTER; fontFeatureSettings = "tnum" }
        pager.addView(previous, LinearLayout.LayoutParams(-2, dp(48)))
        pager.addView(pageLabel, LinearLayout.LayoutParams(0, -2, 1f))
        pager.addView(next, LinearLayout.LayoutParams(-2, dp(48)))
        parent.append(pager, 12)
    }

    private fun showSearch() {
        val spot = android.graphics.Rect()
        countLine.getDrawingRect(spot)
        scroller.offsetDescendantRectToMyCoords(countLine, spot)
        scroller.smoothScrollTo(0, spot.top - dp(8))
    }

    private fun loadAlerts() {
        val id = ++alertRequest
        val q = query.trim().ifEmpty { null }
        val m = metric
        val l = level
        val s = sort
        val p = page
        worker.execute {
            val result = runCatching {
                val total = store.count()
                val filtered = q != null || m != null || l != null
                val matching = if (filtered) store.count(q, m, l) else total
                val shown = HistoryMath.clampPage(p, matching)
                AlertPage(total, matching, filtered, shown,
                    store.alerts(q, m, l, s, shown * HistoryMath.PAGE_SIZE, HistoryMath.PAGE_SIZE))
            }
            main.post { if (id == alertRequest && !isDestroyed) showAlerts(result) }
        }
    }

    private fun showAlerts(result: Result<AlertPage>) {
        list.removeAllViews()
        val data = result.getOrElse {
            android.util.Log.w("StatusLineHistory", "Alerts not read", it)
            countLine.text = "History unavailable"
            list.append(note("Could not read the local history. Close and reopen this screen."), 12)
            return
        }
        page = data.page
        countLine.text = HistoryMath.countLine(data.matching, data.total, data.filtered)
        when {
            data.total == 0 -> list.append(note("No alerts yet. An alert is saved when CPU, GPU or RAM reaches 90% " +
                "or when Android closes an app for low memory."), 12)
            data.rows.isEmpty() -> list.append(note("No alerts match. Clear the search or choose All."), 12)
        }
        val now = System.currentTimeMillis()
        val zone = ZoneId.systemDefault()
        val locale = Locale.getDefault()
        data.rows.forEach { list.append(alertRow(it, now, zone, locale), 8) }
        val pages = HistoryMath.pages(data.matching)
        pageLabel.text = HistoryMath.pageLabel(data.page, data.matching)
        listOf(previous to (data.page > 0), next to (data.page < pages - 1)).forEach { (view, on) ->
            view.isEnabled = on
            view.alpha = if (on) 1f else 0.4f
        }
    }

    private fun alertRow(alert: Alert, now: Long, zone: ZoneId, locale: Locale): View {
        val card = column().apply {
            background = surface(Palette.panel, 12, true)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        val color = when (alert.metric) {
            Alert.CPU -> Series.CPU.color
            Alert.GPU -> Series.GPU.color
            Alert.RAM, Alert.KILL -> Series.RAM.color
            else -> Palette.ink
        }
        val levelColor = when (alert.level) {
            Alert.CRITICAL -> Palette.critical
            Alert.WARNING -> Palette.warning
            else -> Palette.quiet
        }
        val top = row()
        val name = text(HistoryMath.metricName(alert.metric), 16, color, 650)
        top.addView(name, LinearLayout.LayoutParams(0, -2, 1f))
        top.addView(text(HistoryMath.alertTime(alert.start, now, zone, locale), 14, Palette.quiet).apply {
            fontFeatureSettings = "tnum"
            setPadding(dp(12), 0, 0, 0)
        })
        card.append(top)
        val facts = mutableListOf(HistoryMath.levelName(alert.level))
        if (alert.metric != Alert.KILL) {
            facts += "Peak " + (alert.peak?.let(HistoryMath::percent) ?: "--")
            facts += alert.end?.let { HistoryMath.duration(it - alert.start) } ?: "ongoing"
        }
        card.append(text(facts.joinToString(" · "), 14, Palette.ink).apply {
            fontFeatureSettings = "tnum"
            text = android.text.SpannableString(text).apply {
                setSpan(android.text.style.ForegroundColorSpan(levelColor), 0, facts[0].length, 0)
            }
        }, 6)
        alert.front?.takeIf { it.isNotBlank() }?.let { card.append(text("In front · $it", 14, Palette.quiet), 6) }
        alert.detail?.takeIf { it.isNotBlank() }?.let { card.append(text(it, 14, Palette.quiet), 6) }
        return card
    }

    private fun loadCharts() {
        val id = ++chartRequest
        val to = System.currentTimeMillis()
        val from = to - (if (week) 7L else 1L) * 86_400_000
        worker.execute {
            val result = runCatching {
                val spacing = HistoryMath.Spacing()
                val buckets = Series.entries.map { HistoryMath.Buckets(from, to) }
                var any = false
                var start = from
                // Time slices keep 7 days of frequent samples out of memory at once.
                while (start <= to && id == chartRequest) {
                    val end = minOf(to, start + SLICE_MS - 1)
                    for (sample in store.samples(start, end)) {
                        any = true
                        spacing.add(sample.at)
                        Series.entries.forEachIndexed { i, series -> buckets[i].add(sample.at, series.read(sample)) }
                    }
                    start = end + 1
                }
                val limit = HistoryMath.gapLimit(spacing.median())
                ChartResult(from, to, any, buckets.map { it.lines(limit) }, buckets.map { it.peak() })
            }
            main.post { if (id == chartRequest && !isDestroyed) showCharts(result) }
        }
    }

    private fun showCharts(result: Result<ChartResult>) {
        val data = result.getOrElse {
            android.util.Log.w("StatusLineHistory", "Readings not read", it)
            chartNote.text = "Could not read the local readings. Close and reopen this screen."
            return
        }
        val range = if (week) "7 days" else "24 hours"
        chartNote.text = if (data.any) "Last $range · device local time"
            else "No readings in the last $range yet. Readings are saved while the status bar monitor is on."
        chartNote.visibility = View.VISIBLE
        Series.entries.forEachIndexed { i, series ->
            val peak = data.peaks[i]
            peaks[i].text = "Peak " + (peak?.let { if (series.percent) HistoryMath.percent(it) else HistoryMath.speed(it) } ?: "--")
            charts[i].show(data.lines[i], peak, data.from, data.to, "No readings")
            charts[i].contentDescription = "${series.title}, last $range, ${peaks[i].text}"
        }
    }

    companion object {
        private const val SLICE_MS = 6L * 60 * 60 * 1000
    }
}
