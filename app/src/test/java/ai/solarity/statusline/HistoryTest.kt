package ai.solarity.statusline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.StringWriter

class HistoryTest {
    private val min = 60_000L

    @Test fun aShortSpikeRaisesNoAlert() {
        val t = AlertTracker()
        assertNull(t.feed(Alert.CPU, 97.0, 0))
        assertNull(t.feed(Alert.CPU, 40.0, 10_000))
        assertNull(t.feed(Alert.CPU, 97.0, 20_000))
        assertNull(t.feed(Alert.CPU, 50.0, 30_000))
        assertEquals(0, t.level(Alert.CPU))
    }

    @Test fun aHeldValueOpensOneEpisodeThatTurnsCriticalAndCloses() {
        val t = AlertTracker()
        assertNull(t.feed(Alert.RAM, 91.0, 0))
        assertNull(t.feed(Alert.RAM, 92.0, 1 * min))
        assertEquals(AlertTracker.Event.Opened(Alert.RAM, Alert.WARNING, 0, 93.0), t.feed(Alert.RAM, 93.0, 2 * min))
        // No 2nd alert while the episode runs.
        assertNull(t.feed(Alert.RAM, 93.0, 3 * min))
        assertNull(t.feed(Alert.RAM, 96.0, 4 * min))
        assertNull(t.feed(Alert.RAM, 97.0, 5 * min))
        assertEquals(AlertTracker.Event.Raised(Alert.RAM, 4 * min, 96.0), t.feed(Alert.RAM, 96.0, 6 * min))
        assertNull(t.feed(Alert.RAM, 98.0, 7 * min))
        assertEquals(98.0, t.peak(Alert.RAM)!!, 0.0)
        assertEquals(AlertTracker.Event.Closed(Alert.RAM, 8 * min, 98.0), t.feed(Alert.RAM, 80.0, 8 * min))
        assertNull(t.feed(Alert.RAM, 80.0, 9 * min))
        assertNull(t.peak(Alert.RAM))
    }

    // Regression: samples stop while the phone sleeps, so a spike before sleep and 1 after waking
    // counted as minutes at 90%.
    @Test fun sleepBetweenSamplesRestartsTheHoldTime() {
        val t = AlertTracker()
        assertNull(t.feed(Alert.CPU, 95.0, 0))
        assertNull(t.feed(Alert.CPU, 95.0, 10 * min))
        assertNull(t.feed(Alert.CPU, 95.0, 10 * min + 30_000))
        assertNull(t.feed(Alert.CPU, 95.0, 11 * min + 30_000))
        assertTrue(t.feed(Alert.CPU, 95.0, 12 * min) is AlertTracker.Event.Opened)
    }

    @Test fun aValueHeldAboveCriticalOpensCritical() {
        val t = AlertTracker()
        t.feed(Alert.GPU, 99.0, 0)
        t.feed(Alert.GPU, 99.0, 1 * min)
        assertEquals(Alert.CRITICAL, (t.feed(Alert.GPU, 99.0, 2 * min) as AlertTracker.Event.Opened).level)
    }

    @Test fun anUnknownValueNeitherOpensNorClosesAnEpisode() {
        val t = AlertTracker()
        t.feed(Alert.CPU, 95.0, 0)
        assertNull(t.feed(Alert.CPU, null, 1 * min))
        assertTrue(t.feed(Alert.CPU, 95.0, 2 * min) is AlertTracker.Event.Opened)
        assertNull(t.feed(Alert.CPU, Double.NaN, 3 * min))
        assertEquals(Alert.CRITICAL, t.level(Alert.CPU))
    }

    @Test fun killsAreNamedAndCountedOncePerProcess() {
        val log = """
            1765830001.100  1090  1090 I killinfo: [4242,10215,995,850,63856,8,11379720]
            1765830001.105  1000  1100 I am_proc_died: [0,4242,com.example.big,995,19]
            1765830001.120  1090  1099 I lowmemorykiller: Process 4242 was reaped in 5ms
            1765830002.500   890   890 I lowmemorykiller: Kill 'com.example.other' (5151), uid 10200, oom_score_adj 900
            1765830002.600  1090  1090 I killinfo: [5151,10200,900,850,1,2,3]
            1765830003.000  1090  1090 I killinfo: [6161,10300,985,850,1,2,3]
            1765820000.000  1090  1090 I killinfo: [1,10000,900,850,1,2,3]
        """.trimIndent()
        val kills = Kills.parse(log, 1765829000_000)
        assertEquals(listOf(
            Kills.Kill(1765830001_100, 4242, "com.example.big", 995),
            Kills.Kill(1765830002_500, 5151, "com.example.other", 900),
            Kills.Kill(1765830003_000, 6161, null, 985)
        ), kills)
    }

    // Regression: lmkd closes cached apps (score 900 and above) many times an hour, so a notification
    // for each batch came every 15 minutes. They are stored; only a process in use is announced.
    @Test fun onlyAKillOfAProcessInUseIsAnnounced() {
        val log = """
            1765830001.100  1090  1090 I killinfo: [4242,10215,995,850,63856,8,11379720]
            1765830002.100  1090  1090 I killinfo: [4343,10216,200,200,63856,8,11379720]
        """.trimIndent()
        val kills = Kills.parse(log, 0)
        assertEquals(listOf(false, true), kills.map(Kills::notable))
        assertEquals("Closed by Android for low memory: process 4242 (score 995, cached)", Kills.detail(kills[0]))
        assertEquals("Closed by Android for low memory: process 4343 (score 200)", Kills.detail(kills[1]))
    }

    // Regression: lmkd's "was reaped" line also follows ordinary kills (an app update, an isolated
    // process no longer needed), which were counted as low-memory kills.
    @Test fun aReapedLineAloneIsNotALowMemoryKill() {
        val log = """
            1765830001.000 30440 30503 I am_kill : [0,4422,com.example.app,200,stop com.example.app due to killDueToPackageUpdate,108796]
            1765830001.120  1090  1099 I lowmemorykiller: Process 4422 was reaped in 5ms
        """.trimIndent()
        assertEquals(emptyList<Kills.Kill>(), Kills.parse(log, 0))
    }

    // Regression: the closed process was stored in the "app in front" column.
    @Test fun aKillNamesTheClosedProcessInTheDetail() {
        assertEquals("Closed by Android for low memory: com.example.big", Kills.detail(Kills.Kill(1, 4242, "com.example.big")))
        assertEquals("Closed by Android for low memory: process 7", Kills.detail(Kills.Kill(1, 7, null)))
    }

    // Regression: the recorder stored no CPU value while the screen was off, because its 30 s
    // windows span deep sleep and the live row's sleep check refused them.
    @Test fun recorderCpuWindowMaySpanDeepSleep() {
        val a = "cpu 100 0 100 800 0 0 0 0 0 0"
        val b = "cpu 150 0 150 900 0 0 0 0 0 0"
        val live = CpuWindow()
        live.sample(a, "Helper", 0, 0, 30_000)
        assertNull(live.sample(b, "Helper", 300_000, 30_000, 30_000))
        val recorder = CpuWindow()
        recorder.sample(a, "Helper", 0, 0, 30_000, acrossSleep = true)
        assertEquals(50.0, recorder.sample(b, "Helper", 300_000, 30_000, 30_000, acrossSleep = true)!!, 0.001)
        // A clock that runs backwards is still refused.
        assertNull(recorder.sample(a, "Helper", 300_100, 60_000, 30_000, acrossSleep = true))
    }

    @Test fun speedsFitIn4Characters() {
        assertEquals("--", CounterMath.speed(null))
        assertEquals("--", CounterMath.speed(-1.0))
        assertEquals("0K", CounterMath.speed(0.0))
        assertEquals("12K", CounterMath.speed(12_345.0))
        assertEquals("1.0M", CounterMath.speed(999_600.0))
        assertEquals("9.9M", CounterMath.speed(9_900_000.0))
        assertEquals("10M", CounterMath.speed(9_960_000.0))
        assertEquals("1.2G", CounterMath.speed(1_200_000_000.0))
        listOf(0.0, 999.0, 999_499.0, 9_949_999.0, 999_499_999.0, 9_900_000_000.0)
            .forEach { assertTrue(CounterMath.speed(it).length <= 4) }
    }

    @Test fun networkSpeedNeedsTwoReadingsAndNeverGoesNegative() {
        val w = NetWindow()
        assertEquals(null to null, w.sample(1000, 500, 0))
        assertEquals(2000.0 to 1000.0, w.sample(3000, 1500, 1000))
        // A counter reset (smaller total) gives no value, not a negative speed.
        assertEquals(null to 0.0, w.sample(100, 1500, 2000))
        assertEquals(null to null, w.sample(-1, -1, 3000))
    }

    @Test fun swapIsReadFromMeminfo() {
        assertEquals(25.0, Recorder.swap("MemTotal: 8 kB\nSwapTotal:     4000 kB\nSwapFree:     3000 kB\n")!!, 0.001)
        assertNull(Recorder.swap("SwapTotal: 0 kB\nSwapFree: 0 kB\n"))
        assertNull(Recorder.swap("MemTotal: 8 kB\n"))
    }

    @Test fun exportsKeepUnknownValuesEmptyNotZero() {
        val s = Sample(1000, 12.5, null, 70.0, 20.0, 1500.0, null, 80, true, -300, 31.2, 0, 5_000_000L, true, "com.example, app")
        val a = Alert(1, Alert.CPU, Alert.WARNING, 1000, null, 93.0, null, "say \"hi\"")
        val csv = StringWriter().also { Export.samplesCsv(listOf(s), it) }.toString().lines()
        assertEquals("1000,12.50,,70.00,20.00,1500.00,,80,1,-300,31.20,0,5000000,1,\"com.example, app\"", csv[1])
        val alerts = StringWriter().also { Export.alertsCsv(listOf(a), it) }.toString().lines()
        assertEquals("1,cpu,1,1000,,93.00,,\"say \"\"hi\"\"\"", alerts[1])
        val json = StringWriter().also { Export.json(listOf(s), listOf(a), "1.1.0", it) }.toString()
        assertTrue(json.startsWith("{\"app\":\"StatusLine\",\"version\":\"1.1.0\",\"samples\":[{\"at_ms\":1000,\"cpu_pct\":12.50,\"gpu_pct\":null"))
        assertTrue(json.contains("\"detail\":\"say \\\"hi\\\"\""))
    }

    /** SQLite's case-insensitive LIKE with ESCAPE '\', the way the History query runs it. */
    private fun like(value: String, pattern: String): Boolean {
        val re = StringBuilder()
        var i = 0
        while (i < pattern.length) {
            val ch = pattern[i]
            when {
                ch == '\\' && i + 1 < pattern.length -> { re.append(Regex.escape(pattern[i + 1].toString())); i++ }
                ch == '%' -> re.append(".*")
                ch == '_' -> re.append(".")
                else -> re.append(Regex.escape(ch.toString()))
            }
            i++
        }
        return Regex(re.toString(), setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)).matches(value)
    }

    private fun searchFinds(query: String, detail: String): Boolean {
        val (where, args) = AlertQuery.where(query, null, null)
        assertTrue(where.contains("LIKE ? ESCAPE '\\'"))
        return like(detail, args[2])
    }

    @Test fun historySearchFindsWildcardCharactersAsTyped() {
        // Issue #12: "_" and "%" were LIKE wildcards, so they matched every alert.
        assertFalse(searchFinds("_", "Closed by Android for low memory: com.example"))
        assertTrue(searchFinds("_", "process com_example"))
        assertFalse(searchFinds("com_example", "comXexample"))
        assertFalse(searchFinds("100%", "1000 K/s"))
        assertTrue(searchFinds("100%", "peak 100% for 2 min"))
        assertTrue(searchFinds("a\\b", "path a\\b"))
        assertTrue(searchFinds(" Example ", "com.example"))
        assertEquals("" to 0, AlertQuery.where("  ", null, null).let { it.first to it.second.size })
    }

    @Test fun csvQuotesACarriageReturnSoItStaysInItsRow() {
        // Issue #10: a field with a bare \r was written unquoted and split the row in spreadsheets.
        val a = Alert(2, Alert.KILL, Alert.WARNING, 1000, 2000, null, null, "line 1\rline 2")
        val csv = StringWriter().also { Export.alertsCsv(listOf(a), it) }.toString()
        assertTrue(csv.endsWith(",\"line 1\rline 2\"\n"))
    }
}
