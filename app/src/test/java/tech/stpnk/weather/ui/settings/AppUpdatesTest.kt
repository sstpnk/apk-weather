package tech.stpnk.weather.ui.settings

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdatesTest {
    @Test fun comparesNumericVersions() {
        assertTrue(isNewerVersion("v0.5.10", "0.5.9"))
        assertTrue(isNewerVersion("v0.6.0", "0.5.99"))
        assertFalse(isNewerVersion("v0.5.0", "0.5"))
        assertFalse(isNewerVersion("v0.4.99", "0.5.0"))
        assertFalse(isNewerVersion("v0.6.0-beta", "0.5.0"))
        assertFalse(isNewerVersion("v999999999999999999999.0", "0.5.0"))
    }
}
