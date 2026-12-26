package ai.solarity.statusline

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.time.ZoneId
import java.util.Locale
import kotlin.math.roundToInt

/** The settings UI consumes the monitor's latest reading. Only the service samples continuously. */
@SuppressLint("SetTextI18n")
class MainActivity : Activity() {
    private object Palette {
        val canvas = Color.rgb(16, 26, 35)
        val panel = Color.rgb(23, 44, 53)
        val raised = Color.rgb(33, 54, 64)
        val ink = Color.rgb(243, 246, 242)
        val quiet = Color.rgb(182, 201, 202)
        val mint = Color.rgb(131, 226, 202)
        val warning = Color.rgb(255, 213, 152)
        val line = Color.rgb(61, 86, 93)
    }

    private enum class Page { HOME, GUIDE, CALIBRATE, DIAGNOSTICS, BEHAVIOR }
    private val home = Page.HOME
    private var page = home
    private val local by lazy { getSharedPreferences("inspection", MODE_PRIVATE) }
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var scroller: ScrollView
    private lateinit var content: LinearLayout
    private var firstColumn: LinearLayout? = null
    private var secondColumn: LinearLayout? = null
    private fun continueInRightColumn() { secondColumn?.let { content = it } }
    private val live = mutableListOf<() -> Unit>()
    private var pendingEnable = false
    private var syncingSwitch = false
    private var backHandler: android.window.OnBackInvokedCallback? = null
    private val tick = object : Runnable {
        override fun run() {
            live.forEach { it() }
            handler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WirelessDebugging.start(this, "launch")
        page = Page.entries.firstOrNull { it.name == savedInstanceState?.getString("page") } ?: home
        pendingEnable = savedInstanceState?.getBoolean("pendingEnable") ?: false
        render()
    }

    override fun onResume() {
        super.onResume()
        if (pendingEnable) {
            pendingEnable = false
            if (Settings.canDrawOverlays(this)) enableMonitor()
        }
        live.forEach { it() }
        handler.removeCallbacks(tick)
        handler.postDelayed(tick, 1000)
    }

    override fun onPause() {
        handler.removeCallbacks(tick)
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("page", page.name)
        outState.putBoolean("pendingEnable", pendingEnable)
        super.onSaveInstanceState(outState)
    }

    @SuppressLint("GestureBackNavigation") // Legacy key events. render() registers OnBackInvokedCallback on API 33+.
    @Deprecated("Legacy key event fallback")
    override fun onBackPressed() {
        if (page == home) {
            super.onBackPressed()
        } else {
            open(home)
        }
    }

    private fun open(next: Page) {
        if (page == Page.DIAGNOSTICS && next != page) Trials.stop()
        page = next
        render()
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

    private fun text(value: String, size: Int, color: Int = Palette.ink, weight: Int = 400) =
        TextView(this).apply {
            text = value
            textSize = size.toFloat()
            setTextColor(color)
            typeface = Typeface.create(Typeface.create("sans-serif", Typeface.NORMAL), weight, false)
            includeFontPadding = false
            setLineSpacing(dp(2).toFloat(), 1f)
            gravity = Gravity.CENTER_VERTICAL
        }

    private fun LinearLayout.append(view: View, top: Int = 0, height: Int = -2) {
        addView(view, LinearLayout.LayoutParams(-1, if (height < 0) height else dp(height)).apply {
            topMargin = dp(top)
        })
    }

    private fun LinearLayout.pad(horizontal: Int, vertical: Int = horizontal) {
        setPadding(dp(horizontal), dp(vertical), dp(horizontal), dp(vertical))
    }

    private fun TextView.change(value: String) {
        if (text.toString() != value) text = value
    }

    private fun tag(value: String) = text(value.uppercase(Locale.ROOT), 12, Palette.mint, 650).apply {
        letterSpacing = 0.12f
    }

    private fun note(value: String, color: Int = Palette.quiet) = text(value, 15, color)

    private fun render() {
        if (Build.VERSION.SDK_INT >= 33) {
            backHandler?.let { onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it) }
            backHandler = null
            if (page != home) {
                val callback = android.window.OnBackInvokedCallback { open(home) }
                onBackInvokedDispatcher.registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback)
                backHandler = callback
            }
        }
        live.clear()
        scroller = ScrollView(this).apply {
            setBackgroundColor(Palette.canvas)
            isFillViewport = true
            clipToPadding = true
            setOnApplyWindowInsetsListener { view, insets ->
                val edges = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                view.setPadding(edges.left, edges.top, edges.right, edges.bottom)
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
            setPadding(dp(if (wide) 32 else 20), dp(if (wide) 48 else 24), dp(if (wide) 32 else 20), dp(40))
        }
        content = column()
        body.addView(content, LinearLayout.LayoutParams(0, -2, 1f))
        firstColumn = if (wide) content else null
        secondColumn = if (wide) column().also {
            body.addView(it, LinearLayout.LayoutParams(0, -2, 1f).apply {
                leftMargin = dp(32)
                topMargin = dp(if (page == home) 56 else 120)
            })
        } else null
        frame.addView(body, FrameLayout.LayoutParams(-1, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        frame.addOnLayoutChangeListener { view, left, _, right, _, _, _, _, _ ->
            val maxWidth = when {
                !wide -> 560
                page == Page.BEHAVIOR -> 1008
                else -> 1184
            }
            val width = minOf(right - left, dp(maxWidth))
            if (width > 0 && body.layoutParams.width != width && view.parent != null) {
                body.layoutParams = (body.layoutParams as FrameLayout.LayoutParams).apply { this.width = width }
            }
        }
        scroller.addView(frame)
        setContentView(scroller)
        if (page != home) action(content, "‹   StatusLine", false) { open(home) }
        when (page) {
            Page.HOME -> renderHome()
            Page.GUIDE -> renderGuide()
            Page.CALIBRATE -> renderCalibration()
            Page.DIAGNOSTICS -> renderDiagnostics()
            Page.BEHAVIOR -> renderBehavior()
        }
        live.forEach { it() }
        scroller.requestApplyInsets()
    }

    private fun heading(title: String, caption: String) {
        content.append(text(title, 32, Palette.ink, 700), if (page == home) 0 else 18)
        content.append(note(caption), 6)
    }

    private fun panel(parent: LinearLayout, top: Int = 20) = column().also {
        it.background = surface(Palette.panel, 18, true)
        it.pad(16)
        parent.append(it, top)
    }

    private fun action(parent: LinearLayout, label: String, primary: Boolean = false, run: () -> Unit): TextView {
        val button = text(label, 16, if (primary) Palette.canvas else Palette.ink, 600).apply {
            minHeight = dp(48)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            gravity = Gravity.CENTER
            background = interactive(if (primary) Palette.mint else Palette.raised, 10)
            isFocusable = true
            setOnClickListener { run() }
        }
        parent.append(button, 8)
        return button
    }

    private fun entry(parent: LinearLayout, title: String, subtitle: String, run: () -> Unit) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(68)
            pad(14, 10)
            background = interactive(Palette.raised, 10)
            isFocusable = true
            setOnClickListener { run() }
        }
        val labels = column().apply {
            append(text(title, 17, Palette.ink, 600))
            append(text(subtitle, 14, Palette.quiet), 4)
        }
        row.addView(labels, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(text("›", 24, Palette.mint).apply { setPadding(dp(12), 0, 0, 0) })
        parent.append(row, 8)
    }

    private fun installedLabel(): String {
        val info = runCatching { packageManager.getPackageInfo(packageName, 0) }.getOrNull()
        return InstalledVersion.label(info?.versionName, info?.lastUpdateTime ?: 0L, ZoneId.systemDefault())
    }

    private fun renderHome() {
        val title = text("StatusLine", 32, Palette.ink, 700)
        val installed = text(installedLabel(), 13, Palette.quiet)
        // Side by side while both fit; with large text or a narrow screen the version goes under the title.
        val wide = resources.configuration.screenWidthDp >= 340 && resources.configuration.fontScale <= 1.15f
        content.append(LinearLayout(this).apply {
            orientation = if (wide) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            if (wide) {
                installed.gravity = Gravity.END
                addView(title, LinearLayout.LayoutParams(-2, -2))
                addView(installed, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(12) })
            } else {
                append(title)
                append(installed, 4)
            }
        })
        content.append(note("Phone utilization in the status bar"), 6)
        val preview = panel(content)
        preview.append(tag("In-app readings"))
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val network = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val values = listOf("C · CPU", "G · GPU", "R · RAM", "↓ Download /s", "↑ Upload /s").mapIndexed { index, label ->
            val cell = column()
            cell.append(text(label, 13, Palette.quiet, 500))
            val value = text("--", 29, Palette.mint, 600).apply {
                typeface = Typeface.MONOSPACE
                fontFeatureSettings = "tnum"
                setSingleLine()
                setAutoSizeTextTypeUniformWithConfiguration(12, 29, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
            }
            cell.append(value, 4, 46)
            (if (index < 3) row else network).addView(cell, LinearLayout.LayoutParams(0, -2, 1f))
            value
        }
        preview.append(row, 18)
        preview.append(network, 12)
        val master = Switch(this).apply {
            text = "Status bar monitor"
            setTextColor(Palette.ink)
            textSize = 18f
            minHeight = dp(52)
            switchPadding = dp(12)
            isChecked = Prefs.enabled(this@MainActivity)
            setOnCheckedChangeListener { _, checked ->
                if (!syncingSwitch) {
                    if (checked) requestMonitor() else Monitor.stop(this@MainActivity)
                    syncSwitch(this)
                }
            }
        }
        preview.append(master, 10)
        val explanation = note("")
        preview.append(explanation, 4)
        live += {
            val result = ROW.matchEntire(Monitor.row.trim())
            values.forEachIndexed { index, view ->
                view.change(result?.groupValues?.get(index + 1)?.takeIf { it.isNotEmpty() } ?: "--")
            }
            syncSwitch(master)
            explanation.change(if (BuildConfig.DEBUG && Monitor.placement.startsWith("TEST")) Monitor.placement
                else if (master.isChecked) Monitor.placement.ifBlank { "Checking status bar placement…" }
                else "Off · Start the monitor to check placement.")
        }
        action(content, "Check this phone", true) { open(Page.GUIDE) }
        continueInRightColumn()
        content.append(tag("Settings"), 26)
        entry(content, "Calibration", "Text, spacing and camera clearance") { open(Page.CALIBRATE) }
        entry(content, "Counter diagnostics", "Data sources, access and local report") { open(Page.DIAGNOSTICS) }
        entry(content, "Monitor behavior", "Refresh, notifications and restart") { open(Page.BEHAVIOR) }
        entry(content, "History", "Alerts and charts of the last 30 days") { startActivity(Intent(this, HistoryActivity::class.java)) }
    }

    private fun syncSwitch(view: Switch, enabled: Boolean = Prefs.enabled(this)) {
        if (view.isChecked != enabled) {
            syncingSwitch = true
            view.isChecked = enabled
            syncingSwitch = false
        }
    }

    private fun overlaySettings(enableAfter: Boolean) {
        pendingEnable = enableAfter
        val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
        runCatching { startActivity(intent) }.onFailure {
            pendingEnable = false
            message("Open Android Settings, then allow StatusLine to appear on top.")
        }
    }

    private fun requestMonitor() {
        if (Settings.canDrawOverlays(this)) enableMonitor() else overlaySettings(true)
    }

    private fun enableMonitor() {
        runCatching { Monitor.start(this) }.onFailure { message("Could not start the monitor. Check overlay access.") }
    }

    private fun message(value: String) = Toast.makeText(this, value, Toast.LENGTH_LONG).show()

    private fun notificationsGranted(): Boolean =
        Build.VERSION.SDK_INT < 33 || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private fun notificationSettings() {
        if (Build.VERSION.SDK_INT >= 33 && !notificationsGranted() &&
            (!local.getBoolean("noticeRequested", false) || shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS))) {
            local.edit().putBoolean("noticeRequested", true).apply()
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 21)
        } else {
            runCatching {
                startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
            }.onFailure { message("Open notification settings for StatusLine.") }
        }
    }

    private fun renderBehavior() {
        heading("Monitor behavior", "Choose when StatusLine collects readings.")
        val rate = panel(content)
        rate.append(tag("Refresh interval"))
        rate.append(note("Applies while the row is visible."), 8)
        options(rate, listOf("1 s", "2 s", "3 s", "5 s"), listOf(1, 2, 3, 5).indexOf(Prefs.interval(this))) { index ->
            Prefs.interval(this, listOf(1, 2, 3, 5)[index])
            Monitor.refresh(this)
        }
        val readings = content
        secondColumn?.let { right ->
            // Align the 2 groups even if the heading wraps at a larger font size.
            rate.addOnLayoutChangeListener { _, _, top, _, _, _, _, _, _ ->
                val params = right.layoutParams as LinearLayout.LayoutParams
                val offset = top - (rate.layoutParams as LinearLayout.LayoutParams).topMargin
                if (params.topMargin != offset) {
                    params.topMargin = offset
                    right.layoutParams = params
                }
            }
        }
        continueInRightColumn()
        val boot = panel(content)
        boot.append(Switch(this).apply {
            text = "Start after reboot"
            setTextColor(Palette.ink)
            textSize = 17f
            minHeight = dp(52)
            isChecked = Prefs.boot(this@MainActivity)
            setOnCheckedChangeListener { _, on -> Prefs.boot(this@MainActivity, on) }
        })
        boot.append(note("Restores an enabled monitor when Android permits. If it stays off, open StatusLine. Restart Shizuku after reboot to use its counters."), 6)
        val wireless = panel(content, 24)
        val keepDebugging = Switch(this).apply {
            text = "Keep Wireless debugging on"
            setTextColor(Palette.ink)
            textSize = 17f
            minHeight = dp(52)
            switchPadding = dp(12)
            setOnCheckedChangeListener { _, checked ->
                if (!syncingSwitch) WirelessDebugging.setEnabled(this@MainActivity, checked)
            }
        }
        wireless.append(keepDebugging)
        val debuggingNote = note("")
        wireless.append(debuggingNote, 8)
        live += {
            syncSwitch(keepDebugging, WirelessDebugging.enabled(this))
            debuggingNote.change(if (WirelessDebugging.hasPermission(this)) {
                "Restores debugging on Wi-Fi after a restart. Android may ask you to approve the network."
            } else {
                "Grant secure settings access from a paired computer with Android Debug Bridge (adb). Android may ask for Wi-Fi approval."
            })
        }
        val record = panel(readings, 24)
        record.append(Switch(this).apply {
            text = "Record the app in front"
            setTextColor(Palette.ink)
            textSize = 17f
            minHeight = dp(52)
            isChecked = Prefs.front(this@MainActivity)
            setOnCheckedChangeListener { _, on -> Prefs.front(this@MainActivity, on) }
        })
        record.append(note("History stores the package name of the app in front with each sample, so an alert shows what was running. Needs usage access; nothing else about the app is read."), 6)
        content.append(tag("Access"), 24)
        val overlayLabel = action(content, "Overlay access") { overlaySettings(false) }
        val noticeLabel = action(content, "Notifications") { notificationSettings() }
        live += {
            overlayLabel.change("Display over other apps · " + if (Settings.canDrawOverlays(this)) "Allowed" else "Off")
            noticeLabel.change("Notifications · " + if (notificationsGranted()) "Allowed" else "Off")
        }
        content.append(note("The ongoing notification includes Stop. No battery exemption is needed for setup."), 10)
    }

    private fun options(parent: LinearLayout, names: List<String>, current: Int, select: (Int) -> Unit) {
        val group = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
        names.forEachIndexed { index, name ->
            val button = RadioButton(this).apply {
                id = View.generateViewId()
                text = name
                textSize = 16f
                minHeight = dp(48)
                setTextColor(Palette.ink)
                buttonTintList = ColorStateList.valueOf(Palette.mint)
            }
            group.addView(button)
            if (index == current) group.check(button.id)
        }
        group.setOnCheckedChangeListener { g, id ->
            val selected = g.indexOfChild(g.findViewById<RadioButton>(id))
            if (selected in names.indices) select(selected)
        }
        parent.append(group, 8)
    }

    private fun renderCalibration() {
        heading("Calibration", "Values apply to this display size and orientation.")
        val preview = panel(content)
        preview.append(tag("Live preview"))
        val sample = text(Monitor.row, 17, Palette.ink).apply {
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
        }
        val placement = note("")
        preview.append(sample, 12)
        preview.append(placement, 10)
        live += {
            sample.change(Monitor.row)
            placement.change(Monitor.placement.ifBlank { "Turn on the monitor to inspect its coordinates." })
        }
        content.append(note("Adjust the real row with the monitor on. If the readings cannot fit safely, the row stays hidden."), 12)
        continueInRightColumn()
        val measurements = panel(content)
        measurements.append(tag("Text and clearance"))
        slider(measurements, "Type size", 8, 18, { it.size }, { settings, value -> settings.copy(size = value) })
        slider(measurements, "Reading gap", 0, 16, { it.gap }, { settings, value -> settings.copy(gap = value) })
        slider(measurements, "Baseline shift", -6, 6, { it.baseline }, { settings, value -> settings.copy(baseline = value) })
        slider(measurements, "Clock clearance", 48, 152, { it.left }, { settings, value -> settings.copy(left = value) })
        slider(measurements, "System icon clearance", 56, 176, { it.right }, { settings, value -> settings.copy(right = value) })
        slider(measurements, "Camera gap", 2, 24, { it.camera }, { settings, value -> settings.copy(camera = value) })
        firstColumn?.let { content = it }
        val contrast = panel(content)
        contrast.append(tag("Text contrast"))
        options(contrast, listOf("Automatic outline", "White", "Black"), Prefs.config(this).contrast) { index ->
            saveConfig(Prefs.config(this).copy(contrast = index))
        }
        action(content, "Reset calibration") {
            saveConfig(Config())
            render()
            message("Restored defaults for this display.")
        }
        if (BuildConfig.DEBUG) action(content, "Open test pattern · debug") {
            runCatching {
                startActivity(Intent().setClassName(this, "ai.solarity.statusline.PatternActivity"))
            }.onFailure { message("The debug pattern is unavailable in this build.") }
        }
    }

    private fun slider(parent: LinearLayout, title: String, start: Int, end: Int, read: (Config) -> Float,
                       write: (Config, Float) -> Config) {
        val current = read(Prefs.config(this)).roundToInt().coerceIn(start, end)
        val titleLabel = text("$title · $current dp", 16, Palette.ink, 500)
        parent.append(titleLabel, 14)
        val seekBar = SeekBar(this).apply {
            contentDescription = title
            max = end - start
            progress = current - start
            progressTintList = ColorStateList.valueOf(Palette.mint)
            thumbTintList = ColorStateList.valueOf(Palette.mint)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onStartTrackingTouch(seekBar: SeekBar) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar) = Unit
                override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    val value = start + progress
                    titleLabel.change("$title · $value dp")
                    saveConfig(write(Prefs.config(this@MainActivity), value.toFloat()))
                }
            })
        }
        parent.append(seekBar, 0, 48)
    }

    private fun saveConfig(config: Config) {
        Prefs.save(this, config)
        Monitor.refresh(this)
    }

    private fun renderDiagnostics() {
        heading("Counter diagnostics", "Inspect sources and permissions on this phone.")
        val readings = panel(content)
        readings.append(tag("Current sources"))
        val snapshot = text("", 14, Palette.ink)
        snapshot.setTextIsSelectable(true)
        readings.append(snapshot, 12)
        live += {
            snapshot.change(Monitor.detail.ifBlank {
                "Start a local counter test to probe CPU, GPU and physical RAM."
            })
        }
        continueInRightColumn()
        val test = panel(content)
        test.append(tag("Local counter test"))
        test.append(note("Keep this screen open through idle, processor load, graphics load and recovery."), 8)
        val trial = text("", 14, Palette.ink)
        trial.setTextIsSelectable(true)
        test.append(trial, 10)
        live += { trial.change(Trials.status()) }
        action(test, "Run counter test", true) {
            runCatching { Trials.start(this) }.onFailure { message("Could not start the counter test.") }
        }
        val endTest = action(test, "Stop test") { Trials.stop() }
        live += { endTest.visibility = if (Sampler.testing) View.VISIBLE else View.GONE }

        val shizuku = panel(content)
        shizuku.append(tag("Optional Shizuku access"))
        shizuku.append(note("If Android restricts device counters, start Shizuku on this phone. It can authorize fixed read-only operations. RAM uses Android directly."), 8)
        val access = note("")
        action(shizuku, "Request counter access") {
            access.change(runCatching { Bridge.request(this) }.getOrElse { "Counter permission is unavailable." })
            Monitor.refresh(this)
        }
        shizuku.append(access, 6)

        firstColumn?.let { content = it }
        val export = panel(content)
        export.append(tag("Local report"))
        export.append(note("Includes readings, access failures, geometry and the observations you recorded. Copy it to your clipboard when you want to share it."), 8)
        action(export, "Copy sanitized report") { copyReport() }
        if (placementFailed()) {
            val fallback = panel(content)
            fallback.append(tag("Experimental notification icons"))
            fallback.append(note("Android controls the order, grouping and visibility of these 3 icons. Use the toggle to try them after a failed placement check."), 8)
            val feedback = note("")
            action(fallback, "Toggle experimental icons") {
                feedback.change(runCatching { Icons.toggle(this) }.getOrElse { "Could not change the experimental icons." })
            }
            fallback.append(feedback, 6)
        }
    }

    private data class Step(val title: String, val instruction: String, val question: String)
    private val steps = listOf(
        Step("Check the home screen",
            "Look at the clock, camera and system icons with monitoring off. Turn monitoring on, visit Home, then return to StatusLine through Recents.",
            "Did the complete row stay inside the bar with the clock and icons clear?"),
        Step("Check ordinary apps",
            "Open Settings, then an ordinary app that draws to the screen edges. Check both light and dark surfaces. Return through Recents.",
            "Were all 3 labels legible with 0 pixels of app content covered?"),
        Step("Check both swipes",
            "Swipe down from the left for notifications. Dismiss the shade, then swipe from the right for Quick Settings. On a combined shade, swipe down twice.",
            "Did both gestures work normally while the row was enabled?")
    )

    private fun guideIndex() = local.getInt("guideStep", 0).coerceIn(0, steps.size)
    private fun observation(index: Int) = local.getString("observation$index", "Untested") ?: "Untested"
    private fun placementFailed() = (0..1).any { observation(it) == "Failed" } ||
        local.getBoolean("placementFailedPreviously", false)

    private fun resetGuide() {
        val edit = local.edit().putInt("guideStep", 0)
        steps.indices.forEach { edit.remove("observation$it") }
        edit.apply()
        render()
    }

    private fun record(index: Int, verdict: String) {
        val edit = local.edit().putString("observation$index", verdict).putInt("guideStep", index + 1)
        if (verdict == "Failed") {
            Monitor.stop(this)
            if (index <= 1) edit.putBoolean("placementFailedPreviously", true)
            for (remaining in index + 1 until steps.size) edit.putString("observation$remaining", "Untested")
            edit.putInt("guideStep", steps.size)
        }
        edit.apply()
        render()
    }

    private fun renderGuide() {
        val index = guideIndex()
        heading("Check this phone", if (index < steps.size) "3 visual checks · about 2 minutes" else "Your observations on this phone")
        if (index >= steps.size) {
            val card = panel(content)
            card.append(tag("Recorded observations"))
            steps.forEachIndexed { number, step ->
                card.append(text(step.title + " · " + observation(number), 16), 12)
            }
            val failed = steps.indices.any { observation(it) == "Failed" }
            card.append(note(if (failed) "The monitor was turned off after a failed check."
                else "Counter accuracy and overhead are measured separately in diagnostics."), 14)
            continueInRightColumn()
            action(content, "Open counter diagnostics", true) { open(Page.DIAGNOSTICS) }
            action(content, "Copy sanitized report") { copyReport() }
            action(content, "Repeat visual checks") { resetGuide() }
            return
        }
        val step = steps[index]
        val card = panel(content)
        card.append(tag("Check ${index + 1} of ${steps.size}"))
        card.append(text(step.title, 24, Palette.ink, 650), 12)
        card.append(note(step.instruction), 10)
        val state = note("")
        card.append(state, 12)
        live += {
            state.change(if (Prefs.enabled(this)) "Placement · " + Monitor.placement.ifBlank { "Checking placement" }
                else "Monitoring is off. Turn it on to check the row and record a pass.")
        }
        val power = action(card, "Turn monitoring on", !Prefs.enabled(this)) {
            if (Prefs.enabled(this)) Monitor.stop(this) else requestMonitor()
        }
        live += { power.change(if (Prefs.enabled(this)) "Turn monitoring off" else "Turn monitoring on") }
        if (index == 0) action(card, "Go to Home") {
            runCatching { startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)) }
                .onFailure { message("Use your phone’s Home gesture.") }
        }
        if (index == 1) action(card, "Open Android Settings") {
            runCatching { startActivity(Intent(Settings.ACTION_SETTINGS)) }
                .onFailure { message("Open Settings from your phone.") }
        }
        continueInRightColumn()
        content.append(text(step.question, 19, Palette.ink, 600), 24)
        val pass = action(content, "Yes · record pass", true) { record(index, "Passed") }
        live += {
            pass.isEnabled = Prefs.enabled(this)
            pass.visibility = if (pass.isEnabled) View.VISIBLE else View.GONE
        }
        action(content, "No · stop monitor") { record(index, "Failed") }
        action(content, "Skip · leave untested") { record(index, "Untested") }
        content.append(note("Only record a pass for something you saw. Compare with monitoring off if any reading overlaps a system control."), 12)
    }

    private fun copyReport() {
        val report = buildString {
            append(Monitor.report(this@MainActivity))
            appendLine()
            appendLine("Manual observations reported by the phone owner")
            steps.forEachIndexed { index, step -> appendLine(step.title + " · " + observation(index)) }
        }
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("StatusLine diagnostics", report))
        if (Build.VERSION.SDK_INT < 33) message("Report copied.")
    }

    override fun onStop() {
        Trials.stop()
        super.onStop()
    }

    companion object {
        private val ROW = Regex("""C\s+(\d{1,3}%|--)\s+G\s+(\d{1,3}%|--)\s+R\s+(\d{1,3}%|--)(?:\s+D\s+(\S+)\s+U\s+(\S+))?""")
    }
}
