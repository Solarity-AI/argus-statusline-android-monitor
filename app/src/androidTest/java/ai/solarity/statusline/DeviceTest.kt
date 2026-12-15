package ai.solarity.statusline

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import kotlin.math.abs

/** Run on an unlocked disposable device, with the debug package's overlay permission granted. */
@RunWith(AndroidJUnit4::class)
class DeviceTest {
    private val instrument = InstrumentationRegistry.getInstrumentation()
    private val app = instrument.targetContext
    private fun onMain(block: () -> Unit) = instrument.runOnMainSync(block)
    private fun eventually(description: String, test: () -> Boolean) {
        repeat(60) {
            var ok = false
            onMain { ok = test() }
            if (ok) return
            SystemClock.sleep(100)
        }
        fail("$description · ${Monitor.placement} · ${Monitor.row}")
    }

    @Before fun prepare() {
        onMain {
            Monitor.stop(app)
            Prefs.boot(app, false)
            Prefs.interval(app, 1)
            Prefs.save(app, Config())
        }
        eventually("Stop previous service") { Monitor.service.get() == null }
    }
    @After fun finish() {
        onMain {
            Trials.stop()
            Monitor.stop(app)
            Prefs.boot(app, false)
            Prefs.interval(app, 1)
            Prefs.save(app, Config())
        }
    }

    @Test fun privateOfflineManifestAndReadOnlyHelper() {
        val pm = app.packageManager
        val perms = pm.getPackageInfo(app.packageName, PackageManager.GET_PERMISSIONS).requestedPermissions!!.toSet()
        assertFalse(perms.contains("android.permission.INTERNET"))
        assertFalse(perms.contains("android.permission.WAKE_LOCK"))
        assertFalse(perms.contains("android.permission.PACKAGE_USAGE_STATS"))
        val helper = CounterService(app)
        assertEquals("denied", helper.aggregateCpu())
        assertEquals("denied", helper.gpuPair())
        assertEquals("denied", helper.gpuPercentage())
    }

    @Test fun ordinaryAppMemoryAndIndependentContemporaneousRead() {
        val counters = Counters(app) {}
        try {
            val actual = counters.sample()
            val info = ActivityManager.MemoryInfo()
            app.getSystemService(ActivityManager::class.java)!!.getMemoryInfo(info)
            val expected = 100.0 * (info.totalMem - info.availMem) / info.totalMem
            val percent = actual.ram.removeSuffix("%").toDouble()
            android.util.Log.i("StatusLineTest", "R $percent · contemporaneous $expected · total ${info.totalMem} available ${info.availMem}")
            assertTrue(abs(expected - percent) < 2.0)
            assertEquals("--", actual.cpu)
            assertEquals("--", actual.gpu)
            assertTrue(actual.detail.contains("gpu_busy_percentage"))
        } finally { counters.close() }
    }

    @Test fun liveServiceClearsAndRecoversFromUnsafeCoordinates() {
        assertTrue(Settings.canDrawOverlays(app))
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { Monitor.start(it) }
            eventually("No RAM sample") { Sampler.visible && !Monitor.row.endsWith("--") }
            scenario.onActivity { Prefs.save(it, Config(baseline = 90f)); Monitor.refresh(it) }
            eventually("Must hide all metrics") { !Sampler.visible && Monitor.row == Monitor.EMPTY }
            scenario.onActivity { Prefs.save(it, Config()); Monitor.refresh(it) }
            eventually("Restore after safe calibration") { Sampler.visible && !Monitor.row.endsWith("--") }
            scenario.onActivity { Monitor.stop(it) }
            eventually("Stop must clear all metrics") {
                !Prefs.enabled(app) && !Sampler.visible && Monitor.row == Monitor.EMPTY
            }
        }
    }

    @Test fun choicesSurviveActivityRecreationAndInvalidIntervalIsRejected() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val custom = Config(size = 10f, left = 79f, gap = 3f)
            scenario.onActivity {
                Prefs.boot(it, true)
                Prefs.save(it, custom)
                for (seconds in listOf(1, 2, 3, 5)) {
                    Prefs.interval(it, seconds)
                    assertEquals(seconds, Prefs.interval(it))
                }
                assertTrue(runCatching { Prefs.interval(it, 4) }.isFailure)
            }
            scenario.recreate()
            scenario.onActivity {
                assertEquals(custom, Prefs.config(it))
                assertEquals(5, Prefs.interval(it))
                assertTrue(Prefs.boot(it))
            }
        }
    }

    @Test fun bootRequiresBothChoicesAndUpdateRespectsStop() {
        val restore = Restore()
        onMain {
            Prefs.enabled(app, true)
            Prefs.boot(app, false)
            restore.onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
            assertFalse(Prefs.enabled(app))
            Prefs.boot(app, true)
            restore.onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
            restore.onReceive(app, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
            assertNull(Monitor.service.get())
            assertFalse(Prefs.enabled(app))
        }
    }

    private fun find(v: View, label: String): View? {
        if (v is TextView && v.text.toString() == label) return v
        if (v is ViewGroup) for (i in 0 until v.childCount) {
            find(v.getChildAt(i), label)?.let { return it }
        }
        return null
    }
    @Test fun backGestureReturnsToSettingsWithoutLeavingApp() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { assertTrue(find(it.window.decorView, "Check this phone")!!.performClick()) }
            instrument.waitForIdleSync()
            instrument.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            instrument.waitForIdleSync()
            scenario.onActivity { assertNotNull(find(it.window.decorView, "Status bar monitor")) }
        }
    }

    @Test fun testStopsSamplingOnLeavingActivity() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { Trials.start(it) }
            eventually("Explicit diagnostic did not sample") { Sampler.testing && !Monitor.row.endsWith("--") }
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.DESTROYED)
            eventually("Diagnostic outlived its visible activity") { !Sampler.testing && Monitor.row == Monitor.EMPTY }
        }
    }

    @Test fun monochromeIconInkFitsThreeDigitsAndPercent() {
        for (label in "CGR") {
            val bitmap = Icons.bitmap(label.toString(), "100%")
            var ink = 0
            for (x in 0 until bitmap.width) for (y in 0 until bitmap.height) {
                val pixel = bitmap.getPixel(x, y)
                if (android.graphics.Color.alpha(pixel) == 0) continue
                assertTrue(x > 0 && x < bitmap.width - 1)
                assertTrue(y > 0 && y < bitmap.height - 1)
                assertEquals(android.graphics.Color.red(pixel), android.graphics.Color.blue(pixel))
                assertEquals(android.graphics.Color.green(pixel), android.graphics.Color.blue(pixel))
                ink++
            }
            assertTrue(ink > 100)
        }
    }

    @Test fun iconsOnlyRunAfterExplicitChoiceAndStopTogether() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity {
                assertFalse(Icons.enabled(it))
                assertTrue(Icons.permitted(it))
                Icons.toggle(it)
            }
            val nm = app.getSystemService(android.app.NotificationManager::class.java)!!
            eventually("3 distinct icons expected") {
                nm.activeNotifications.filter { it.id in 10..12 }.map { it.id }.sorted() == listOf(10, 11, 12)
            }
            // Android may render or group icons differently in the shade. Verify only
            // the app-controlled identifiers, sort keys and throttling here.
            val before = nm.activeNotifications.filter { it.id in 10..12 }.associateBy { it.id }
            assertEquals(listOf("0", "1", "2"), (10..12).map { before.getValue(it).notification.sortKey })
            onMain { Icons.update(app, "100%", "100%", "100%") }
            val rapid = nm.activeNotifications.filter { it.id in 10..12 }.associateBy { it.id }
            assertTrue(before.keys.all { before.getValue(it).postTime == rapid.getValue(it).postTime })
            scenario.onActivity { Icons.toggle(it) }
            eventually("All experimental icons must be removed") {
                !Icons.enabled(app) && nm.activeNotifications.none { it.id in 10..12 }
            }
        }
    }
}
