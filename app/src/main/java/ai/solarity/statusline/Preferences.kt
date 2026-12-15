package ai.solarity.statusline

import android.content.Context
import android.hardware.display.DisplayManager
import android.view.Display
import android.util.DisplayMetrics

object Prefs {
    internal fun store(c: Context) = c.getSharedPreferences("monitor", Context.MODE_PRIVATE)
    @Suppress("DEPRECATION") // Full display dimensions from both visual and service contexts.
    private fun key(c: Context): String {
        val d = c.getSystemService(DisplayManager::class.java)!!.getDisplay(Display.DEFAULT_DISPLAY)
        val metrics = DisplayMetrics()
        d.getRealMetrics(metrics)
        return "geometry.${metrics.widthPixels}.${metrics.heightPixels}.${metrics.densityDpi}.${d.rotation}."
    }

    fun config(c: Context): Config {
        val p = store(c)
        val k = key(c)
        val defaults = Config()
        return Config(
            p.getFloat(k + "size", defaults.size),
            p.getFloat(k + "gap", defaults.gap),
            p.getFloat(k + "baseline", defaults.baseline),
            p.getFloat(k + "left", defaults.left),
            p.getFloat(k + "right", defaults.right),
            p.getFloat(k + "camera", defaults.camera),
            p.getInt(k + "contrast", defaults.contrast)
        )
    }

    fun save(c: Context, config: Config) {
        val k = key(c)
        store(c).edit().putFloat(k + "size", config.size).putFloat(k + "gap", config.gap)
            .putFloat(k + "baseline", config.baseline).putFloat(k + "left", config.left)
            .putFloat(k + "right", config.right).putFloat(k + "camera", config.camera)
            .putInt(k + "contrast", config.contrast).apply()
    }

    fun interval(c: Context) = store(c).getInt("seconds", 1).takeIf { it in setOf(1, 2, 3, 5) } ?: 1
    fun interval(c: Context, seconds: Int) {
        require(seconds in setOf(1, 2, 3, 5))
        store(c).edit().putInt("seconds", seconds).apply()
    }
    fun enabled(c: Context) = store(c).getBoolean("enabled", false)
    internal fun enabled(c: Context, on: Boolean) = store(c).edit().putBoolean("enabled", on).apply()
    fun boot(c: Context) = store(c).getBoolean("boot", false)
    fun boot(c: Context, on: Boolean) = store(c).edit().putBoolean("boot", on).apply()
    /** Store the package name of the app in front with each sample. Needs usage access. */
    fun front(c: Context) = store(c).getBoolean("front", true)
    fun front(c: Context, on: Boolean) = store(c).edit().putBoolean("front", on).apply()
}
