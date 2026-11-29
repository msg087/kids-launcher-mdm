package com.kidslauncher.mdm.server

import org.junit.Assert.assertEquals
import org.junit.Test

class WifiScanPreflightTest {
    @Test
    fun `location disabled does not become a scan or policy mutation`() {
        val result = QuickControls.wifiScanPreflight(
            wifiEnabled = true,
            locationEnabled = false,
            nearbyGranted = true,
            fineLocationGranted = true,
        )

        assertEquals(WifiScanPreflight.LOCATION_DISABLED, result)
    }

    @Test
    fun `missing scan permission is reported instead of an empty network list`() {
        val result = QuickControls.wifiScanPreflight(
            wifiEnabled = true,
            locationEnabled = true,
            nearbyGranted = true,
            fineLocationGranted = false,
        )

        assertEquals(WifiScanPreflight.PERMISSION_DENIED, result)
    }
}
