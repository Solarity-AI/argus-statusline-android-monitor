package ai.solarity.statusline

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class CounterTest {
    private val first = "cpu 100 0 20 800 20 10 10 10 9 0"
    private val next = "cpu 110 1 25 850 40 14 16 14 1000 900"
    private val later = "cpu 120 2 30 900 60 18 22 18 1200 1200"

    @Test fun aggregateExcludesGuestAndIncludesSteal() {
        val start = CounterMath.cpu(first)!!
        val end = CounterMath.cpu(next)!!
        assertEquals(8, start.size)
        assertEquals(30.0, CounterMath.busy(start, end)!!, 0.0)
        assertArrayEquals(start, CounterMath.cpu(" cpu  100\t0 20 800 20 10 10 10\n"))
    }

    @Test fun malformedOrPerCoreLinesAreRejected() {
        listOf(
            "", "cpu0 1 2 3 4 5 6 7 8", "cpu 1 2 3 4 5 6 7",
            "cpu -1 2 3 4 5 6 7 8", "cpu 1 2 3 4 5 6 7 8 9 0 1",
            "cpu 1 2 3 4 5 6 7 9223372036854775808", "cpu 1 2 3 4 5 6 7 8 nope"
        ).forEach { assertNull(it, CounterMath.cpu(it)) }
    }

    @Test fun handles64BitCountersAndRejectsOverflow() {
        val a = LongArray(8) { Long.MAX_VALUE - 8 }
        val b = LongArray(8) { Long.MAX_VALUE }
        assertEquals(75.0, CounterMath.busy(a, b)!!, 0.0)
        assertNull(CounterMath.busy(LongArray(8), b))
        assertNull(CounterMath.busy(LongArray(7), a))
    }

    @Test fun regressedIoWaitOrZeroElapsedTimeInvalidatesMeasurement() {
        val start = CounterMath.cpu(first)!!
        val end = CounterMath.cpu(next)!!
        end[4] = 19
        assertNull(CounterMath.busy(start, end))
        assertNull(CounterMath.busy(start, start))
    }

    @Test fun readsZeroOnlyWhenIdleWasMeasured() {
        val end = LongArray(8)
        end[3] = 4
        end[4] = 1
        assertEquals(0.0, CounterMath.busy(LongArray(8), end)!!, 0.0)
        assertEquals("0%", CounterMath.display(0.0))
        assertEquals("--", CounterMath.display(null))
    }

    @Test fun sourceChangesAlwaysWarmUp() {
        val window = CpuWindow()
        assertNull(window.sample(first, "App", 1000, 1000, 1000))
        assertNull(window.sample(next, "Shizuku", 2000, 2000, 1000))
        assertEquals(30.0, window.sample(later, "Shizuku", 3000, 3000, 1000)!!, 0.0)
        window.reset()
        assertNull(window.sample(later, "Shizuku", 4000, 4000, 1000))
    }

    @Test fun staleGapsSleepAndBackwardsClockStartNewIntervals() {
        val window = CpuWindow()
        window.sample(first, "App", 1000, 1000, 1000)
        assertNull(window.sample(next, "App", 2900, 2900, 1000))
        assertNull(window.sample(later, "App", 3900, 3100, 1000))
        assertNull(window.sample(first, "App", 3000, 3000, 1000))
        assertEquals(30.0, window.sample(next, "App", 4000, 4000, 1000)!!, 0.0)
    }

    @Test fun resetInvalidatesDeltaButNextMeasurementRecovers() {
        val window = CpuWindow()
        window.sample(next, "App", 1000, 1000, 1000)
        assertNull(window.sample(first, "App", 2000, 2000, 1000))
        assertEquals(30.0, window.sample(next, "App", 3000, 3000, 1000)!!, 0.0)
        assertNull(window.sample("denied", "App", 4000, 4000, 1000))
        assertNull(window.sample(later, "App", 5000, 5000, 1000))
    }

    @Test fun normalizesEverySupportedRefreshInterval() {
        for (ms in listOf(1000L, 2000L, 3000L, 5000L)) {
            val window = CpuWindow()
            window.sample(first, "App", 0, 0, ms)
            assertEquals(30.0, window.sample(next, "App", ms, ms, ms)!!, 0.0)
        }
    }

    @Test fun gpuPercentageFormatIsDistinctFromAPair() {
        assertEquals(24.5, CounterMath.gpuPercent(" 24.5 %\n")!!, 0.0)
        assertEquals(100.0, CounterMath.gpuPercent("100")!!, 0.0)
        listOf("100.01%", "-", "NaN", "1 2", "1% 2%", "0/0", "42 Hz", "1e2")
            .forEach { assertNull(it, CounterMath.gpuPercent(it)) }
    }

    @Test fun gpuPairRejectsPowerOffInvalidUnitsAndOutOfBounds() {
        assertEquals(40.0, CounterMath.gpuInterval("  10 \t25\n")!!, 0.0)
        assertEquals(0.0, CounterMath.gpuInterval("0 25")!!, 0.0)
        listOf("0 0", "2 1", "24%", "-4 1", "1 2 3", "7 20ms", "1 9223372036854775808")
            .forEach { assertNull(it, CounterMath.gpuInterval(it)) }
    }

    @Test fun usesOnlyPhysicalMemoryAndAvailableRam() {
        assertEquals(62.5, CounterMath.ram(8L shl 30, 3L shl 30)!!, 0.0)
        assertNull(CounterMath.ram(0, 0))
        assertNull(CounterMath.ram(20, -1))
        assertNull(CounterMath.ram(20, 21))
    }

    @Test fun rejectsBadValuesBeforeRounding() {
        assertEquals("25%", CounterMath.display(24.5))
        assertEquals("24%", CounterMath.display(24.49))
        assertEquals("100%", CounterMath.display(99.5))
        listOf(-0.1, 100.01, Double.NaN, Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY)
            .forEach { assertEquals("--", CounterMath.display(it)) }
    }

    @Test fun deniedPermissionYieldsNoReadTicket() {
        val grant = Grant { fail("No live value to revoke") }
        assertNull(grant.check(false))
        assertFalse(grant.current(grant.version))
    }

    @Test fun permissionRevocationClearsOnceAndRejectsInflightReads() {
        var events = 0
        val grant = Grant { events++ }
        val ticket = grant.check(true)!!
        assertTrue(grant.current(ticket))
        repeat(2) { assertNull(grant.check(false)) }
        assertFalse(grant.current(ticket))
        assertEquals(1, events)
    }

    @Test fun shizukuBinderDeathCannotLeakPreviousResultAfterReconnect() {
        var events = 0
        val grant = Grant { events++ }
        val old = grant.check(true)!!
        grant.disconnect()
        assertEquals(1, events)
        val fresh = grant.check(true)!!
        assertFalse(grant.current(old))
        assertTrue(grant.current(fresh))
    }

    @Test fun aNewServiceDiscardsDeniedProbeSnapshots() {
        val grant = Grant { fail("Binding does not revoke access") }
        val old = grant.check(true)!!
        grant.connected()
        assertFalse(grant.current(old))
        assertTrue(grant.current(grant.check(true)!!))
    }

    @Test fun timeoutDropsResultRatherThanReturningAStaleValue() {
        val deadline = Deadline("Test timeout", 100)
        val blocked = CountDownLatch(1)
        try {
            assertNull(deadline.run { blocked.await(3, TimeUnit.SECONDS) })
        } finally {
            blocked.countDown()
            deadline.close()
        }
    }

    @Test fun aClosedDeadlineReturnsNullInsteadOfRunning() {
        val deadline = Deadline("Test closed", 100)
        deadline.close()
        var ran = false
        assertNull(deadline.run { ran = true; 1 })
        assertFalse(ran)
    }

    // Regression: G was fixed to "--" even when the shell could read the driver's busy time.
    @Test fun gpuLoadReadsThePairAndTreatsAPoweredDownWindowAsIdle() {
        assertEquals(40.0, CounterMath.gpuLoad("  10 \t25\n")!!, 0.0)
        assertEquals(0.0, CounterMath.gpuLoad("      0       0\n")!!, 0.0)
        assertEquals(100.0, CounterMath.gpuLoad("999 999")!!, 0.0)
        assertEquals("40%", CounterMath.display(CounterMath.gpuLoad("10 25")))
    }

    @Test fun gpuLoadIsUnavailableNeverZeroWhenTheReadFails() {
        listOf("", "denied", "missing", "read timeout", "30 20", "0", "0 0 0", "-1 5",
            "Start Shizuku with wireless debugging. Restart it after reboot.")
            .forEach {
                assertNull(it, CounterMath.gpuLoad(it))
                assertEquals("--", CounterMath.display(CounterMath.gpuLoad(it)))
            }
    }


    /**
     * kgsl's busy window as kgsl_pwrctrl.c keeps it. A read of either node clears it: the older rule
     * only while the GPU is powered off, the newer one (gfx-kernel.lnx.16.0) whenever no work is in flight.
     */
    private class FakeKgsl(private val clearsBetweenFrames: Boolean) {
        private var busy = 0L
        private var total = 0L
        var powered = true
        val inFlight = false // a 1 s read loop almost never lands inside a frame

        fun publish(busy: Long, total: Long) {
            this.busy = busy
            this.total = total
        }

        private fun clear() {
            if (if (clearsBetweenFrames) !inFlight else !powered) { busy = 0; total = 0 }
        }

        fun pair() = "%7d %7d\n".format(busy, total).also { clear() }
        fun percent() = "${if (total != 0L) busy * 100 / total else 0} %\n".also { clear() }
    }

    private val bothRules = listOf(false, true)

    // Regression (#7): an Adreno driver that keeps returning "0 0" showed G 0% while the GPU drew.
    @Test fun aZeroZeroPairIsNotShownAsIdleBeforeTheDriverReportedAWindow() {
        val gpu = GpuReading(GpuDriver())
        val dead = gpu.sample("      0       0\n", 0) { "missing" }
        assertNull(dead.load)
        assertEquals("--", CounterMath.display(dead.load))
        assertNull(gpu.sample("0 0", 1000) { "0 %\n" }.load)
    }

    @Test fun aZeroZeroPairFallsBackToTheDriverPercentage() {
        val pick = GpuReading(GpuDriver()).sample("0 0", 0) { "37 %\n" }
        assertEquals(37.0, pick.load!!, 0.0)
        assertTrue(pick.fromPercent)
    }

    // Regression (#41): the gen8 driver line clears the window on any read between frames, so under
    // load every 2nd read (and the history recorder's read right after the live row's) got "0 0"
    // and G dropped to 0% while the GPU was 60% busy.
    @Test fun underLoadGFollowsTheDriverWindowWhicheverRuleClearsIt() {
        bothRules.forEach { clears ->
            val node = FakeKgsl(clears)
            val driver = GpuDriver()
            val live = GpuReading(driver)
            val recorder = GpuReading(driver)
            var nextWindow = 0L
            for (at in 50L..10_050L step 1000) {
                // kgsl closes a window after 1 s of GPU time plus devfreq's polling lag.
                while (nextWindow <= at) { node.publish(600_000, 1_000_000); nextWindow += 1100 }
                val shown = live.sample(node.pair(), at) { node.percent() }
                assertEquals("clears=$clears live at $at ms", 60.0, shown.load!!, 0.0)
                val stored = recorder.sample(node.pair(), at + 10) { node.percent() }
                assertEquals("clears=$clears recorder at $at ms", 60.0, stored.load!!, 0.0)
            }
        }
    }

    // The history recorder runs on its own thread and stamps its clock before its slow CPU read, so
    // the live row can take a newer window between that stamp and the recorder's G read.
    @Test fun aReaderWhoseClockIsOlderThanAnotherReadersWindowStillGetsIt() {
        val node = FakeKgsl(clearsBetweenFrames = true)
        val driver = GpuDriver()
        node.publish(600_000, 1_000_000)
        assertEquals(60.0, GpuReading(driver).sample(node.pair(), 5_005) { node.percent() }.load!!, 0.0)
        assertEquals(60.0, GpuReading(driver).sample(node.pair(), 5_000) { node.percent() }.load!!, 0.0)
    }

    @Test fun aPercentageOnlyReaderKeepsTheWindowTheDriverCleared() {
        val node = FakeKgsl(clearsBetweenFrames = true)
        val gpu = GpuReading(GpuDriver())
        node.publish(250_000, 1_000_000)
        assertEquals(25.0, gpu.sample("denied", 0) { node.percent() }.load!!, 0.0)
        val held = gpu.sample("denied", 1000) { node.percent() }
        assertEquals(25.0, held.load!!, 0.0)
        assertTrue(held.fromPercent)
        assertEquals(0.0, gpu.sample("denied", 3001) { node.percent() }.load!!, 0.0)
    }

    @Test fun afterTheLoadStopsGShowsIdleOnceTheLastWindowIsOlderThanTheHold() {
        bothRules.forEach { clears ->
            val node = FakeKgsl(clears)
            val gpu = GpuReading(GpuDriver())
            node.publish(400_000, 1_000_000)
            assertEquals(40.0, gpu.sample(node.pair(), 0) { node.percent() }.load!!, 0.0)
            node.powered = false
            assertEquals("clears=$clears", 40.0, gpu.sample(node.pair(), 1000) { node.percent() }.load!!, 0.0)
            assertEquals("clears=$clears", 40.0, gpu.sample(node.pair(), 2500) { node.percent() }.load!!, 0.0)
            assertEquals("clears=$clears", 0.0, gpu.sample(node.pair(), 4001) { node.percent() }.load!!, 0.0)
        }
    }

    /**
     * kgsl under light, bursty load (scrolling a list): the GPU is powered only for [burstMs] of each
     * second and kgsl closes a window after 1 s of GPU on-time (`kgsl_pwrctrl_busy_time`), not wall
     * time, so at 20% on-time a window comes every 5 s. Reads land between bursts, so both clear rules
     * take the window. Set [burstMs] to 1000 for a fling: the GPU stays on and windows come every 1 s.
     */
    private class BurstyKgsl(private val clearsBetweenFrames: Boolean, var burstMs: Long) {
        private var onUs = 0L
        private var busyUs = 0L
        private var busy = 0L
        private var total = 0L
        private var nowMs = 0L
        var running = true

        private fun powered(at: Long) = running && at % 1000 < burstMs

        private fun advance(toMs: Long) {
            while (nowMs < toMs) {
                if (powered(nowMs)) {
                    onUs += 1000
                    busyUs += 500 // the GPU is busy half of its on-time
                    if (onUs >= 1_000_000) { busy = busyUs; total = onUs; onUs = 0; busyUs = 0 }
                }
                nowMs++
            }
        }

        private fun clear() {
            if (clearsBetweenFrames || !powered(nowMs)) { busy = 0; total = 0 }
        }

        fun pair(at: Long) = run { advance(at); "%7d %7d\n".format(busy, total) }.also { clear() }
        fun percent() = "${if (total != 0L) busy * 100 / total else 0} %\n".also { clear() }

        /** The load stops at [at]: the GPU finishes what it drew until then and never powers on again. */
        fun stop(at: Long) { advance(at); running = false }
    }

    // Regression (#42): under light, bursty load the driver's windows came 5 s apart, longer than the
    // fixed 3 s hold, so G flickered between 50% and 0% while the GPU kept working.
    @Test fun underLightBurstyLoadGHoldsUntilTheNextWindowAndReachesIdleAfterTheLoadStops() {
        bothRules.forEach { clears ->
            val node = BurstyKgsl(clears, burstMs = 200)
            val driver = GpuDriver()
            val live = GpuReading(driver)
            val recorder = GpuReading(driver)
            var windows = 0
            var lastWindow = 0L
            for (at in 500L..60_500L step 1000) {
                val raw = node.pair(at)
                if (CounterMath.gpuInterval(raw) != null) { windows++; lastWindow = at }
                val shown = live.sample(raw, at) { node.percent() }
                val stored = recorder.sample(node.pair(at + 10), at + 10) { node.percent() }
                // The 1st gap is unknown until the 2nd window measures it; from then on G must hold.
                if (windows >= 2) {
                    assertEquals("clears=$clears live at $at ms", 50.0, shown.load!!, 0.0)
                    assertEquals("clears=$clears recorder at $at ms", 50.0, stored.load!!, 0.0)
                }
            }
            assertTrue("clears=$clears windows=$windows", windows >= 10)
            node.running = false
            var idleAt: Long? = null
            for (at in 61_500L..80_500L step 1000) {
                val shown = live.sample(node.pair(at), at) { node.percent() }.load!!
                if (shown == 0.0 && idleAt == null) idleAt = at
                if (idleAt != null) assertEquals("clears=$clears stays idle at $at ms", 0.0, shown, 0.0)
            }
            assertTrue("clears=$clears idle at $idleAt", idleAt!! - lastWindow <= GpuDriver.MAX_HOLD_MS + 1000)
        }
    }

    // Reads 3 s apart (icons on) under heavy load see a new window every time: that gap is the read
    // interval, not the driver's spacing, so the hold must stay 3 s and G must reach 0% as before.
    @Test fun readsThatEachSeeAWindowKeepTheShortHold() {
        bothRules.forEach { clears ->
            val node = FakeKgsl(clears)
            val driver = GpuDriver()
            val gpu = GpuReading(driver)
            var nextWindow = 0L
            for (at in 50L..30_050L step 3000) {
                while (nextWindow <= at) { node.publish(600_000, 1_000_000); nextWindow += 1100 }
                assertEquals("clears=$clears at $at ms", 60.0, gpu.sample(node.pair(), at) { node.percent() }.load!!, 0.0)
            }
            assertEquals("clears=$clears", GpuDriver.HOLD_MS, driver.holdMs)
            node.powered = false
            // The old rule keeps the last window until a read while powered off clears it.
            gpu.sample(node.pair(), 31_000) { node.percent() }
            assertEquals("clears=$clears", 0.0, gpu.sample(node.pair(), 34_001) { node.percent() }.load!!, 0.0)
        }
    }

    // With a 5 s refresh under heavy load on the newer rule, the history recorder reading just after
    // the live row gets "0 0" because the live row took the window. That says nothing about the
    // driver's spacing, so the hold must stay 3 s and G must reach 0% on the 1st read after it.
    @Test fun aClearedReadRightAfterAWindowDoesNotLengthenTheHold() {
        val node = FakeKgsl(clearsBetweenFrames = true)
        val driver = GpuDriver()
        val live = GpuReading(driver)
        val recorder = GpuReading(driver)
        var nextWindow = 0L
        for (at in 50L..30_050L step 5000) {
            while (nextWindow <= at) { node.publish(600_000, 1_000_000); nextWindow += 1100 }
            assertEquals("live at $at ms", 60.0, live.sample(node.pair(), at) { node.percent() }.load!!, 0.0)
            assertEquals("recorder at $at ms", 60.0, recorder.sample(node.pair(), at + 10) { node.percent() }.load!!, 0.0)
        }
        assertEquals(GpuDriver.HOLD_MS, driver.holdMs)
        assertEquals(0.0, live.sample(node.pair(), 35_050) { node.percent() }.load!!, 0.0)
    }

    /**
     * #44's heavy-load check at a 1 s refresh: windows every 1.1 s, the live row and the history
     * recorder read, the load stops at [stopAt] and the GPU never draws again. [steal] lists the times
     * another reader (the owner's `adb shell cat gpu_busy_percentage`) reads the node. Returns the 1st
     * time G shows 0% after the stop, after checking G showed the load on every read before it.
     */
    private fun heavyLoadIdleAt(clears: Boolean, stopAt: Long, steal: Set<Long> = emptySet()): Long {
        val node = FakeKgsl(clears)
        val driver = GpuDriver()
        val live = GpuReading(driver)
        val recorder = GpuReading(driver)
        var nextWindow = 0L
        fun advance(to: Long) {
            while (nextWindow <= to && nextWindow < stopAt) { node.publish(600_000, 1_000_000); nextWindow += 1100 }
            if (to >= stopAt) node.powered = false
        }
        var idleAt: Long? = null
        for (at in 50L..stopAt + 15_050L step 1000) {
            steal.filter { it in at - 1000 until at }.forEach { advance(it); node.percent() }
            advance(at)
            val shown = live.sample(node.pair(), at) { node.percent() }.load!!
            recorder.sample(node.pair(), at + 10) { node.percent() }
            if (at < stopAt) assertEquals("clears=$clears stop=$stopAt live at $at ms", 60.0, shown, 5.0)
            if (at > stopAt && shown == 0.0 && idleAt == null) idleAt = at
            if (idleAt != null) assertEquals("clears=$clears stop=$stopAt stays idle at $at ms", 0.0, shown, 0.0)
        }
        return idleAt!!
    }

    // Regression (#44): the hold ran 3 s from the read that saw the last window, and that read can
    // come up to 1 s after the load stopped, so G reached 0% up to 5 s after the stop, not within 4 s.
    @Test fun underHeavyLoadGShowsIdleWithin4SecondsOfTheStopWheneverItStops() {
        bothRules.forEach { clears ->
            for (stopAt in 20_000L..21_100L step 100) {
                val idleAt = heavyLoadIdleAt(clears, stopAt)
                assertTrue("clears=$clears stop=$stopAt idle at $idleAt", idleAt - stopAt <= 4000)
            }
        }
    }

    // Regression (#44): 2 of the owner's adb reads in #44's steps took 2 windows in a row, which
    // measured a 3 s "spacing" that stayed for the rest of the heavy load and held G 5 s after it
    // stopped. Only the newer rule lets another reader take a window while the GPU draws.
    @Test fun windowsAnotherReaderTookDoNotSlowIdleForTheRestOfTheLoad() {
        val idleAt = heavyLoadIdleAt(clears = true, stopAt = 30_000, steal = setOf(5_950L, 6_950L))
        assertTrue("idle at $idleAt", idleAt - 30_000 <= 4000)
    }

    // #44's step 2 as written: a few adb reads 2 s apart over 5-10 s, each taking a window. G must
    // show the load on every read (checked inside) and still reach 0% within 4 s of the stop.
    @Test fun adbReadsTwoSecondsApartNeverDropGDuringTheLoad() {
        for (first in listOf(5_550L, 5_950L, 6_250L)) {
            val steal = (0L..4L).map { first + it * 2000 }.toSet()
            val idleAt = heavyLoadIdleAt(clears = true, stopAt = 30_000, steal = steal)
            assertTrue("1st read at $first idle at $idleAt", idleAt - 30_000 <= 4000)
        }
    }

    // #44's light-load check: slow scrolling at 20-30% GPU on-time never shows 0% after the first
    // 10 s, and G reaches 0% within 11 s of the stop, wherever the stop falls between windows.
    @Test fun underLightScrollingGNeverDropsAfter10SecondsAndShowsIdleWithin11SecondsOfTheStop() {
        bothRules.forEach { clears ->
            listOf(200L, 250L, 300L).forEach { burstMs ->
                for (stopAt in 40_000L..45_000L step 250) {
                    val node = BurstyKgsl(clears, burstMs)
                    val live = GpuReading(GpuDriver())
                    var idleAt: Long? = null
                    for (at in 500L..stopAt + 20_500L step 1000) {
                        if (at > stopAt && node.running) node.stop(stopAt)
                        val shown = live.sample(node.pair(at), at) { node.percent() }.load
                        val what = "clears=$clears burst=$burstMs stop=$stopAt at $at ms"
                        if (at in 10_000L until stopAt) assertTrue(what, shown != null && shown > 0)
                        if (at > stopAt && shown == 0.0 && idleAt == null) idleAt = at
                        if (idleAt != null) assertEquals("$what stays idle", 0.0, shown!!, 0.0)
                    }
                    assertTrue("clears=$clears burst=$burstMs stop=$stopAt idle at $idleAt", idleAt!! - stopAt <= 11_000)
                }
            }
        }
    }

    // Regression (#46): a fast fling (about 3 s of heavy GPU work) in the middle of a slow scroll
    // measured 3 short gaps that pushed out the scroll's 5 s spacing, so the hold fell to 2.5 s and G
    // showed 0% before the scroll's next window. G must stay above 0% through the fling and after it,
    // and still reach 0% within 11 s of the scroll's stop.
    @Test fun aShortFlingDuringASlowScrollDoesNotDropGToIdle() {
        bothRules.forEach { clears ->
            listOf(200L, 300L).forEach { slowMs ->
                for (flingAt in 20_000L..25_000L step 250) {
                    for (flingMs in listOf(2_000L, 3_000L, 4_000L)) {
                        val node = BurstyKgsl(clears, slowMs)
                        val live = GpuReading(GpuDriver())
                        val stopAt = 50_000L
                        var idleAt: Long? = null
                        for (at in 500L..stopAt + 20_500L step 1000) {
                            if (at > stopAt && node.running) node.stop(stopAt)
                            node.burstMs = if (at in flingAt until flingAt + flingMs) 1000 else slowMs
                            val shown = live.sample(node.pair(at), at) { node.percent() }.load
                            val what = "clears=$clears slow=$slowMs fling=$flingAt+$flingMs at $at ms"
                            if (at in 10_000L until stopAt) assertTrue("$what shows $shown", shown != null && shown > 0)
                            if (at > stopAt && shown == 0.0 && idleAt == null) idleAt = at
                        }
                        assertTrue("clears=$clears slow=$slowMs fling=$flingAt+$flingMs idle at $idleAt", idleAt!! - stopAt <= 11_000)
                    }
                }
            }
        }
    }

    // A long idle stretch between 2 loads is not driver spacing: a short burst after it must reach 0%
    // within 4 s again, not keep the long hold the earlier light load needed.
    @Test fun anIdleStretchResetsTheHoldToTheShortOne() {
        val driver = GpuDriver()
        val gpu = GpuReading(driver)
        for (window in 0L..20_000L step 5000) {
            assertEquals(50.0, gpu.sample("50 100", window) { error("pair is enough") }.load!!, 0.0)
            for (at in window + 1000 until window + 5000 step 1000) gpu.sample("0 0", at) { "0 %" }
        }
        assertEquals(7_500L, driver.holdMs)
        assertEquals(0.0, gpu.sample("0 0", 40_000) { "0 %" }.load!!, 0.0)
        assertEquals(30.0, gpu.sample("30 100", 60_000) { error("pair is enough") }.load!!, 0.0)
        assertEquals(GpuDriver.HOLD_MS, driver.holdMs)
        assertEquals(0.0, gpu.sample("0 0", 63_001) { "0 %" }.load!!, 0.0)
    }

    @Test fun theHoldNeverPassesTheLongestOne() {
        val driver = GpuDriver()
        val gpu = GpuReading(driver)
        listOf(0L, 9_000L, 18_000L).forEach { window ->
            gpu.sample("50 100", window) { error("pair is enough") }
            gpu.sample("0 0", window + 2000) { "0 %" }
        }
        assertEquals(GpuDriver.MAX_HOLD_MS, driver.holdMs)
        assertEquals(50.0, gpu.sample("0 0", 18_000 + GpuDriver.MAX_HOLD_MS) { "0 %" }.load!!, 0.0)
        assertEquals(0.0, gpu.sample("0 0", 18_001 + GpuDriver.MAX_HOLD_MS) { "0 %" }.load!!, 0.0)
    }

    @Test fun aZeroZeroPairIsIdleOnceTheDriverHasReportedAWindow() {
        val driver = GpuDriver()
        val gpu = GpuReading(driver)
        assertEquals(40.0, gpu.sample("10 25", 0) { error("pair is enough") }.load!!, 0.0)
        // Within the hold "0 0" means "no new window since the last read", not idle.
        assertEquals(40.0, gpu.sample("0 0", 1000) { "0 %" }.load!!, 0.0)
        assertEquals(0.0, gpu.sample("0 0", 3001) { "0 %" }.load!!, 0.0)
        assertEquals(0.0, gpu.sample("0 0", 4000) { "missing" }.load!!, 0.0)
        // A paused monitor, a reconnect or the history recorder's own reader still knows this driver.
        assertEquals(0.0, GpuReading(driver).sample("0 0", 4000) { "missing" }.load!!, 0.0)
        assertNull(GpuReading(GpuDriver()).sample("0 0", 4000) { "missing" }.load)
    }

    @Test fun anIdleButLiveWindowCountsAsAReportedWindow() {
        val gpu = GpuReading(GpuDriver())
        assertEquals(0.0, gpu.sample("0 1000000", 0) { error("pair is enough") }.load!!, 0.0)
        assertEquals(0.0, gpu.sample("0 0", 1000) { "missing" }.load!!, 0.0)
        assertEquals(0.0, gpu.sample("0 0", 5000) { "missing" }.load!!, 0.0)
    }

    @Test fun withoutAPairThePercentageIsUsedAsBefore() {
        val gpu = GpuReading(GpuDriver())
        assertEquals(0.0, gpu.sample("missing", 0) { "0 %" }.load!!, 0.0)
        assertEquals(12.5, gpu.sample("denied", 1000) { "12.5" }.load!!, 0.0)
        assertNull(gpu.sample("denied", 2000) { "denied" }.load)
    }

    // Regression: C stayed "--" because a denied /proc/stat read could only fall back to Shizuku.
    @Test fun deniedCpuReadUsesTheHelperBeforeShizuku() {
        val line = "cpu 110 1 25 850 40 14 16 14 1000 900"
        val viaHelper = Counters.choose("denied", { line }, { error("Shizuku must not be asked") })
        assertEquals(line, viaHelper.raw)
        assertTrue(viaHelper.shell)
        assertNotNull(CounterMath.cpu(viaHelper.raw))
        assertFalse(Counters.choose(first, { error("no helper") }, { error("no Shizuku") }).shell)
    }

    @Test fun cpuIsUnavailableNeverZeroWithoutAnyShellAccess() {
        val none = Counters.choose("denied", { null }, { "Start Shizuku with wireless debugging. Restart it after reboot." })
        assertNull(CounterMath.cpu(none.raw))
        val window = CpuWindow()
        assertNull(window.sample(none.raw, none.source, 0, 0, 1000))
        assertNull(window.sample(none.raw, none.source, 1000, 1000, 1000))
        assertEquals("--", CounterMath.display(window.sample(none.raw, none.source, 2000, 2000, 1000)))
    }
}
