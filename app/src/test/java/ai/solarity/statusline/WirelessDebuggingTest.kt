package ai.solarity.statusline

import org.junit.Assert.assertEquals
import org.junit.Test

class WirelessDebuggingTest {
    private fun unexpected(): Nothing = error("Unexpected access")

    @Test fun disabledNeverTouchesPermissionNetworkOrSetting() {
        assertEquals("disabled", checkDebugging(false, ::unexpected, ::unexpected, ::unexpected, ::unexpected))
    }

    @Test fun missingGrantDoesNotTouchNetworkOrSetting() {
        assertEquals("permission missing", checkDebugging(true, { false }, ::unexpected, ::unexpected, ::unexpected))
    }

    @Test fun offlineNeverReadsOrWritesTheSetting() {
        assertEquals("offline", checkDebugging(true, { true }, { false }, ::unexpected, ::unexpected))
    }

    @Test fun enabledSettingIsLeftAlone() {
        assertEquals("already on", checkDebugging(true, { true }, { true }, { 1 }, ::unexpected))
    }

    @Test fun recoversOnceAfterWifiReturns() {
        var setting = 0
        var requests = 0
        fun run(connected: Boolean) = checkDebugging(true, { true }, { connected }, { setting }) {
            requests++
            setting = 1
            true
        }
        assertEquals("offline", run(false))
        assertEquals(0, setting)
        assertEquals("requested", run(true))
        assertEquals(1, setting)
        assertEquals("already on", run(true))
        assertEquals(1, requests)
    }

    @Test fun policyRejectionIsNotReportedAsSuccess() {
        assertEquals("denied", checkDebugging(true, { true }, { true }, { 0 }, { false }))
        assertEquals("denied", checkDebugging(true, { true }, { true }, { 0 }) { throw SecurityException() })
    }

    @Test fun permissionLossDuringCheckDoesNotCrash() {
        assertEquals("denied", checkDebugging(true, { true }, { true }, { throw SecurityException() }, ::unexpected))
    }
}
