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
