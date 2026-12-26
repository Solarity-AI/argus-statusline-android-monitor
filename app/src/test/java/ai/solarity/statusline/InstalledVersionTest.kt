package ai.solarity.statusline

import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Test

class InstalledVersionTest {
    private val dallas = ZoneId.of("America/Chicago")

    @Test fun showsVersionAndInstallTimeInThePhonesZone() {
        assertEquals("v1.2.3 · 2026-12-26 14:40", InstalledVersion.label("1.2.3", 1798317600000L, dallas))
        assertEquals("v1.2.3 · 2026-12-26 21:40", InstalledVersion.label("1.2.3", 1798317600000L, ZoneId.of("Europe/Berlin")))
    }

    @Test fun showsDashesForAnUnreadableValue() {
        assertEquals("-- · 2026-12-26 14:40", InstalledVersion.label(null, 1798317600000L, dallas))
        assertEquals("v1.2.3 · --", InstalledVersion.label("1.2.3", 0L, dallas))
        assertEquals("-- · --", InstalledVersion.label(" ", 0L, dallas))
    }
}
