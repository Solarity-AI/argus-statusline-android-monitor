package ai.solarity.statusline

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

// Regression: C showed "--" on a Samsung S25 Ultra (Android 17) whenever the shell helper and
// Shizuku were not running, because /proc/stat was the only CPU source.
class CpuSourceTest {
    @get:Rule val tmp = TemporaryFolder()

    private val denied = Counters.Access("Start Shizuku with wireless debugging.", "App denied · Shizuku", true)
    private val stat1 = Counters.Access("cpu 100 0 20 800 20 10 10 10 9 0", "App", false)
    private val stat2 = Counters.Access("cpu 110 1 25 850 40 14 16 14 1000 900", "App", false)

    private fun core(idleUs: Long, entries: Long, freq: Long = 1_000_000) = CoreState(idleUs, entries, freq, 500_000, 2_000_000)

    @Test fun parsesLinuxCpuLists() {
        assertEquals((0..7).toSet(), CounterMath.cpuList("0-7\n"))
        assertEquals(setOf(0, 1, 2, 3, 6), CounterMath.cpuList("0-3,6"))
        listOf("", "a", "3-1", "0-", "1-2-3", "-1").forEach { assertNull(it, CounterMath.cpuList(it)) }
    }

    @Test fun idleResidencyGivesBusyShareAcrossCores() {
        val before = mapOf(0 to core(0, 0), 1 to core(0, 0))
        // 1 s awake: core 0 idle 250 ms (75% busy), core 1 idle 750 ms (25% busy).
        val after = mapOf(0 to core(250_000, 10), 1 to core(750_000, 10))
        assertEquals(50.0, CounterMath.idleBusy(before, after, 1_000_000)!!, 1e-9)
        assertNull(CounterMath.idleBusy(after, before, 1_000_000))
        assertNull(CounterMath.idleBusy(before, after, 0))
    }

    @Test fun aCoreAsleepTheWholeWindowIsIdleOnlyAtItsMinimumClock() {
        val before = mapOf(0 to core(1_000, 5))
        assertEquals(0.0, CounterMath.idleBusy(before, mapOf(0 to core(1_000, 5, freq = 500_000)), 1_000_000)!!, 0.0)
        assertEquals(100.0, CounterMath.idleBusy(before, mapOf(0 to core(1_000, 5, freq = 1_800_000)), 1_000_000)!!, 0.0)
    }

    @Test fun clockEstimateUsesEachCoreRange() {
        assertEquals(50.0, CounterMath.clockLoad(mapOf(0 to core(-1, -1, 1_250_000)))!!, 1e-9)
        assertNull(CounterMath.clockLoad(mapOf(0 to CoreState(-1, -1, -1, -1, -1))))
        assertNull(CounterMath.clockLoad(null))
    }

    @Test fun procStatWinsWhenReadable() {
        val chain = CpuChain()
        val sysfs = { error("sysfs must not be read while /proc/stat works") }
        assertNull(chain.pick(stat1, sysfs, 0, 0, 1000, false).value)
        val pick = chain.pick(stat2, sysfs, 1000, 1000, 1000, false)
        assertEquals(30.0, pick.value!!, 0.0)
        assertEquals("/proc/stat · App", pick.source)
    }

    @Test fun blockedProcStatFallsToIdleTime() {
        val chain = CpuChain()
        var t = 0L
        val reads = listOf(mapOf(0 to core(0, 0)), mapOf(0 to core(400_000, 20)))
        val first = chain.pick(denied, { reads[0] to "1 online cores" }, 0, 0, 1000, false)
        assertNull(first.value)
        assertEquals("cpuidle idle time · App", first.source)
        t += 1000
        val second = chain.pick(denied, { reads[1] to "1 online cores" }, t, t, 1000, false)
        assertEquals(60.0, second.value!!, 1e-9)
        assertEquals("cpuidle idle time · App", second.source)
        assertTrue(second.reason, second.reason.contains("/proc/stat App denied · Shizuku"))
        assertFalse(second.shell)
    }

    @Test fun unreadableIdleTimeFallsToClockEstimate() {
        val pick = CpuChain().pick(denied, { mapOf(0 to core(-1, -1, 1_250_000)) to "1 online cores, cpuidle unreadable on 1" }, 0, 0, 1000, false)
        assertEquals(50.0, pick.value!!, 1e-9)
        assertEquals("cpufreq clock estimate · App", pick.source)
    }

    @Test fun everySourceBlockedShowsDashesWithTheReason() {
        for (sysfs in listOf<() -> Pair<Map<Int, CoreState>?, String>?>({ null to "cpu/online unreadable" }, { null })) {
            val pick = CpuChain().pick(denied, sysfs, 0, 0, 1000, false)
            assertNull(pick.value)
            assertEquals("--", CounterMath.display(pick.value))
            assertEquals("none", pick.source)
            assertTrue(pick.reason, pick.reason.startsWith("Every CPU source failed"))
        }
    }

    @Test fun readsSysfsTreeWithLongSumsAndCachedLimits() {
        val root = tmp.newFolder("cpu")
        File(root, "online").writeText("0-1\n")
        for (c in 0..1) {
            val dir = File(root, "cpu$c")
            for (s in 0..1) File(dir, "cpuidle/state$s").apply { mkdirs() }.let {
                File(it, "time").writeText("${3_000_000_000L + s}\n")
                File(it, "usage").writeText("7\n")
            }
            File(dir, "cpufreq").mkdirs()
            File(dir, "cpufreq/scaling_cur_freq").writeText("900000\n")
            File(dir, "cpufreq/cpuinfo_min_freq").writeText("500000\n")
            File(dir, "cpufreq/cpuinfo_max_freq").writeText("2000000\n")
        }
        File(root, "cpu1/cpuidle/state1/time").writeText("nope\n")
        val (cores, how) = CpuSysfs(root).read()
        assertEquals(CoreState(6_000_000_001L, 14, 900_000, 500_000, 2_000_000), cores!![0])
        assertEquals(-1L, cores[1]!!.idleUs)
        assertEquals("2 online cores, cpuidle unreadable on 1", how)
        assertNull(CpuSysfs(File(root, "missing")).read().first)
    }
}
