package ai.solarity.statusline

import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.hardware.display.DisplayManager
import android.hardware.input.InputManager
import android.os.PowerManager
import android.provider.Settings
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowInsets
import android.view.WindowManager
import android.view.WindowManager.LayoutParams
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * 1 transparent, non-interactive underlay below SystemUI. A valid frame proves where Android
 * placed the window, never whether SystemUI is opaque or which individual icons are present.
 * All calls, including the callback, run on the main thread.
 */
class Strip(context: Context, private val state: (Boolean, String) -> Unit) {
    private val displays = context.getSystemService(DisplayManager::class.java)!!
    private val screen = displays.getDisplay(Display.DEFAULT_DISPLAY)
    private val ui = context.createWindowContext(screen, LayoutParams.TYPE_APPLICATION_OVERLAY, null)
    private val wm = ui.getSystemService(WindowManager::class.java)!!
    private val lock = ui.getSystemService(KeyguardManager::class.java)!!
    private val power = ui.getSystemService(PowerManager::class.java)!!
    private val bars = WindowInsets.Type.statusBars()
    private val location = IntArray(2)
    private val values = arrayOf("--", "--", "--", "--", "--")
    private var attached = false
    private var validated = false
    private var message = ""
    /** Each form tried at the last placement, with its size and whether it fitted, for dumpsys. */
    var tried = ""
        private set
    private var ink: Ink? = null
    private val styles = mutableListOf<Ink>()
    private var expected: Frame? = null
    private val checkLater = Runnable { if (attached) refresh() }

    private data class Frame(
        val plan: StripPlan, val displayWidth: Int, val displayHeight: Int, val rotation: Int,
        val bar: Int, val config: Config, val density: Float, val obstacles: List<Span>
    )

    private val displayChanges = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY) detach()
        }
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY && attached) refresh()
        }
    }

    private inner class TextStrip : View(ui), ViewTreeObserver.OnPreDrawListener {
        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            viewTreeObserver.addOnPreDrawListener(this)
        }

        override fun onDetachedFromWindow() {
            viewTreeObserver.removeOnPreDrawListener(this)
            super.onDetachedFromWindow()
        }

        override fun onPreDraw(): Boolean {
            // A surface can move while local view bounds stay unchanged. Clear cached ink
            // before the next traversal even when no counter or layout value has changed.
            if (validated && expected?.let(::matches) != true) scheduleCheck()
            return true
        }

        override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
            scheduleCheck()
            return insets
        }

        override fun onConfigurationChanged(newConfig: Configuration) {
            super.onConfigurationChanged(newConfig)
            scheduleCheck()
        }

        override fun onVisibilityAggregated(isVisible: Boolean) {
            super.onVisibilityAggregated(isVisible)
            scheduleCheck()
        }

        override fun onDraw(canvas: Canvas) {
            val frame = expected ?: return
            val style = ink ?: return
            if (!validated || !matches(frame)) {
                if (validated) scheduleCheck()
                return
            }
            // Clip the ink to each approved slot. Nothing is drawn into the camera gap.
            for ((index, slot) in frame.plan.slots.withIndex()) {
                val x = slot.start - frame.plan.left
                canvas.save()
                canvas.clipRect(x, 0, x + slot.width, height)
                style.draw(canvas, x, index, values, frame.config.contrast)
                canvas.restore()
            }
        }
    }

    private val view = TextStrip().apply {
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> scheduleCheck() }
    }

    @SuppressLint("RtlHardcoded") // All rectangles use physical screen coordinates.
    private val params = LayoutParams(
        1, 1, LayoutParams.TYPE_APPLICATION_OVERLAY,
        LayoutParams.FLAG_NOT_FOCUSABLE or LayoutParams.FLAG_NOT_TOUCHABLE or
            LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.TOP or Gravity.LEFT
        layoutInDisplayCutoutMode = LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        setFitInsetsTypes(0)
        val limit = ui.getSystemService(InputManager::class.java)!!.maximumObscuringOpacityForTouch
        alpha = minOf(0.78f, limit * 0.98f)
        title = "StatusLine"
    }

    fun attach() {
        if (attached) return refresh()
        if (!Settings.canDrawOverlays(ui)) return hide("Allow Display over other apps.")
        if (params.alpha <= 0f) return hide("Touch opacity limit prevents safe placement.")
        try {
            attached = true
            displays.registerDisplayListener(displayChanges, null)
            wm.addView(view, params)
            refresh()
        } catch (_: RuntimeException) {
            detach()
            hide("Android refused the window. Check Display over other apps.")
        }
    }

    fun detach() {
        if (attached) {
            attached = false
            view.removeCallbacks(checkLater)
            displays.unregisterDisplayListener(displayChanges)
            runCatching { wm.removeViewImmediate(view) }
        }
        expected = null
        hide("Row detached.")
    }

    fun update(cpu: String, gpu: String, ram: String, down: String = "--", up: String = "--") {
        if (!attached || !validated) return
        refresh()
        val next = arrayOf(cpu, gpu, ram, down, up)
        if (!validated || next.contentEquals(values)) return
        next.copyInto(values)
        view.invalidate()
    }

    private fun scheduleCheck() {
        if (!attached) return
        view.removeCallbacks(checkLater)
        view.post(checkLater)
        // Do not carry old ink into a relayout while awaiting the new screen coordinates.
        if (validated) {
            validated = false
            view.invalidate()
        }
    }

    private fun hide(reason: String) {
        val changed = validated || message != reason
        validated = false
        values.fill("--")
        view.invalidate()
        if (changed) {
            message = reason
            state(false, reason)
        }
    }

    private fun unlocked() = screen.isValid && screen.state == Display.STATE_ON &&
        power.isInteractive && !lock.isKeyguardLocked && !lock.isDeviceLocked

    private fun matches(frame: Frame): Boolean {
        if (!view.isAttachedToWindow || !view.isShown || view.windowVisibility != View.VISIBLE ||
            view.rootWindowInsets?.isVisible(bars) != true || !unlocked() ||
            screen.rotation != frame.rotation) return false
        view.getLocationOnScreen(location)
        return frame.plan.matches(location[0], location[1], view.width, view.height, frame.bar)
    }

    fun refresh() {
        if (!attached) return
        try {
            checkFrame()
        } catch (_: RuntimeException) {
            hide("Cannot verify screen coordinates. Turn monitoring off and on.")
        }
    }

    private fun checkFrame() {
        if (!Settings.canDrawOverlays(ui)) return hide("Display over other apps was revoked.")
        if (!unlocked()) return hide("Screen off or locked.")
        val metrics = wm.currentWindowMetrics
        val b = metrics.bounds
        val w = b.width()
        val h = b.height()
        val wi = metrics.windowInsets
        val bar = wi.getInsets(bars).top
        val density = ui.resources.displayMetrics.density
        fun px(dp: Float) = (dp * density).roundToInt()
        if (!wi.isVisible(bars) || bar == 0) return hide("Status bar hidden.")
        if (b.left != 0 || b.top != 0 || bar !in 1..minOf(h, px(72f)) ||
            wi.getInsetsIgnoringVisibility(bars).top != bar) {
            return hide("Unstable bar or unsupported display. Bar $bar px.")
        }

        val cfg = Prefs.config(ui)
        val cutout = wi.displayCutout
        val obstacles = buildList {
            fun reserve(rect: Rect, gap: Int) {
                if (!rect.isEmpty && rect.top < bar && rect.bottom > 0) {
                    add(Span(rect.left - gap, rect.right + gap))
                }
            }
            cutout?.boundingRects?.forEach { reserve(it, px(cfg.camera.coerceAtLeast(2f))) }
            wi.privacyIndicatorBounds?.let { reserve(it, px(2f)) }
        }
        val left = maxOf(px(cfg.left.coerceAtLeast(48f)), cutout?.safeInsetLeft ?: 0)
        val right = maxOf(px(cfg.right.coerceAtLeast(56f)), cutout?.safeInsetRight ?: 0)
        // 1 line where the bar has room for it, else the letter above its number. Treat the
        // default type size as a ceiling and keep explicit calibration exact.
        val requested = cfg.size.coerceIn(8f, 22f)
        if (styles.firstOrNull()?.let { it.size != requested * density || it.density != density } != false) {
            styles.clear()
            // All 5 readings first. Without room for them, C, G and R alone, never split.
            styles += Ink(requested * density, density, Form.BLOCK)
            if (requested == Config().size) {
                styles += Ink(9.5f * density, density, Form.BLOCK)
                styles += Ink(9f * density, density, Form.BLOCK)
                styles += Ink(8.5f * density, density, Form.BLOCK)
            }
            styles += Ink(requested * density, density, Form.LINE)
            styles += Ink(requested * density, density, Form.STACKED)
            if (requested == Config().size) {
                styles += Ink(9.5f * density, density, Form.STACKED)
                styles += Ink(9f * density, density, Form.STACKED)
            }
        }
        var chosen: StripPlan? = null
        val attempts = StringBuilder()
        for (style in styles) {
            chosen = StripLayout.plan(w, bar, left, right, obstacles, style.width,
                maxOf(1, px(cfg.gap)), style.height, px(cfg.baseline), style.count)
            attempts.append("${style.form.name.lowercase()} ${style.size / density} dp ${style.width}×${style.height} px " +
                (if (chosen == null) "no" else "fits") + "; ")
            if (chosen == null) continue
            ink = style
            break
        }
        tried = attempts.toString().trimEnd(' ', ';')
        val p = chosen ?: return hide("No safe fit. ${w}×$h px, bar $bar px, minimum slot " +
            "${styles.last().width}×${styles.last().height} px, reserves $left/$right px, " +
            "exclusions $obstacles. Reduce size or reset calibration.")
        val frame = Frame(p, w, h, screen.rotation, bar, cfg, density, obstacles)
        if (expected != frame) {
            expected = frame
            hide("Checking placement.")
            params.x = p.left
            params.y = p.top
            params.width = p.width
            params.height = p.height
            wm.updateViewLayout(view, params)
            // A config change can leave bounds unchanged, so no layout callback is guaranteed.
            scheduleCheck()
            return
        }

        if (!matches(frame)) {
            if (view.isAttachedToWindow) view.getLocationOnScreen(location)
            return hide("Hidden. Actual ${location[0]},${location[1]} ${view.width}×${view.height} px, " +
                "required ${p.left},${p.top} ${p.width}×${p.height} px, bar $bar px. " +
                "Check screen visibility and Android window placement.")
        }
        if (!validated) {
            validated = true
            message = "Frame fits. ${w}×$h px, density $density, rotation ${frame.rotation * 90}°, " +
                "type ${ink!!.size / density} dp ${ink!!.form.name.lowercase()}, bar 0–$bar px, ink y ${p.top}–${p.top + p.height} px, x " +
                p.slots.joinToString { "${it.start}–${it.end}" } + " px, exclusions $obstacles. " +
                "Check visibility and icons by eye."
            view.invalidate()
            state(true, message)
        }
    }

    /**
     * Preflight every possible width once per text size. Reserve outline and rasterization bleed.
     * [Form.BLOCK] draws C, G and R on 1 line and download and upload below them, as 1 group.
     * [Form.STACKED] puts the letter above its number, so 3 readings fit beside a centered camera.
     */
    internal enum class Form { LINE, STACKED, BLOCK }

    private class Ink(val size: Float, val density: Float, val form: Form) {
        val stacked get() = form == Form.STACKED
        val count get() = if (form == Form.BLOCK) 1 else 3
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            // The 2-line block is slightly narrower so all 5 readings fit the default right reserve.
            textScaleX = if (form == Form.BLOCK) 0.78f else 0.84f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            fontFeatureSettings = "'tnum'"
            strokeWidth = maxOf(1f, density * 0.95f)
            strokeJoin = Paint.Join.ROUND
        }
        private val labels = listOf("C", "G", "R", "↓", "↑")
        private val pad = ceil(paint.strokeWidth / 2f).toInt() + 1
        private val numberSize = if (form == Form.STACKED) size * 1.1f else size
        private val labelSize = if (form == Form.LINE) size else size * 0.8f
        private var labelBaseline = 0
        private var baseline = 0
        private var secondBaseline = 0
        private var labelWidth = 0f
        private var percentWidth = 0f
        private var speedWidth = 0f
        private var space = 0f
        val height: Int
        val width: Int

        init {
            val ink = Rect()
            val bounds = Rect()
            fun measure(s: String, textSize: Float): Float {
                paint.textSize = textSize
                paint.getTextBounds(s, 0, s.length, bounds)
                ink.union(bounds)
                return maxOf(paint.measureText(s), bounds.right.toFloat()) - minOf(0, bounds.left)
            }
            val speeds = listOf("--", "999K", "9.9M", "999M", "9.9G", "0K")
            when (form) {
                Form.BLOCK -> {
                    labelWidth = labels.maxOf { measure(it, labelSize) }
                    percentWidth = maxOf(measure("--", numberSize), (0..100).maxOf { measure("$it", numberSize) })
                    speedWidth = speeds.maxOf { measure(it, numberSize) }
                    paint.textSize = numberSize
                    space = paint.measureText(" ") * 0.9f
                    val gap = size * 0.3f
                    val first = 3 * (labelWidth + space + percentWidth) + 2 * gap
                    val second = 2 * (labelWidth + space + speedWidth) + gap
                    width = ceil(maxOf(first, second)).toInt() + pad * 2
                    val between = maxOf(1, (density * 1.5f).roundToInt())
                    height = ink.height() * 2 + between + pad * 2
                    baseline = pad - ink.top
                    labelBaseline = baseline
                    secondBaseline = baseline + ink.height() + between
                }
                Form.STACKED -> {
                    val prefix = labels.take(3).maxOf { measure(it, labelSize) }
                    val letters = Rect(ink)
                    ink.setEmpty()
                    val number = maxOf(measure("--", numberSize), (0..100).maxOf { measure("$it", numberSize) })
                    val between = maxOf(1, (density * 1.5f).roundToInt())
                    width = ceil(maxOf(prefix, number)).toInt() + pad * 2
                    height = letters.height() + between + ink.height() + pad * 2
                    labelBaseline = pad - letters.top
                    baseline = pad + letters.height() + between - ink.top
                }
                Form.LINE -> {
                    val prefix = labels.take(3).maxOf { measure(it, size) }
                    val number = maxOf(measure("--", size), (0..100).maxOf { measure("$it%", size) })
                    paint.textSize = size
                    width = ceil(prefix + paint.measureText(" ") + number).toInt() + pad * 2
                    height = ink.height() + pad * 2
                    labelBaseline = pad - ink.top
                    baseline = labelBaseline
                }
            }
        }

        fun draw(canvas: Canvas, x: Int, i: Int, values: Array<String>, contrast: Int) {
            fun cell(left: Float, label: String, value: String, y: Float) {
                paint.textAlign = Paint.Align.LEFT
                paint.textSize = labelSize
                canvas.drawText(label, left, y, paint)
                // Each number starts right after its own letter, so the spare width falls before
                // the next letter and never reads as part of it.
                paint.textSize = numberSize
                canvas.drawText(value, left + labelWidth + space, y, paint)
            }
            fun text() {
                when (form) {
                    Form.BLOCK -> {
                        val start = (x + pad).toFloat()
                        val step = (width - pad * 2 - 3 * (labelWidth + space + percentWidth)) / 2f
                        for (k in 0..2) {
                            cell(start + k * (labelWidth + space + percentWidth + step), labels[k],
                                values[k].removeSuffix("%"), baseline.toFloat())
                        }
                        val right = (x + width - pad).toFloat() - (labelWidth + space + speedWidth)
                        cell(start, labels[3], values[3], secondBaseline.toFloat())
                        cell(right, labels[4], values[4], secondBaseline.toFloat())
                    }
                    Form.STACKED -> {
                        val center = x + width / 2f
                        paint.textAlign = Paint.Align.CENTER
                        paint.textSize = labelSize
                        canvas.drawText(labels[i], center, labelBaseline.toFloat(), paint)
                        paint.textSize = numberSize
                        canvas.drawText(values[i].removeSuffix("%"), center, baseline.toFloat(), paint)
                    }
                    Form.LINE -> {
                        paint.textSize = size
                        paint.textAlign = Paint.Align.LEFT
                        canvas.drawText(labels[i], (x + pad).toFloat(), baseline.toFloat(), paint)
                        paint.textAlign = Paint.Align.RIGHT
                        canvas.drawText(values[i], (x + width - pad).toFloat(), baseline.toFloat(), paint)
                    }
                }
            }
            if (contrast == 0) {
                paint.style = Paint.Style.STROKE
                paint.color = Color.BLACK
                text()
            }
            paint.style = Paint.Style.FILL
            paint.color = if (contrast == 2) Color.BLACK else Color.WHITE
            text()
        }
    }
}
