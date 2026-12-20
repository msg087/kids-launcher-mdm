package com.kidslauncher.mdm.server

import com.kidslauncher.mdm.server.dto.PolicyResponse
import org.junit.Assert.assertEquals
import org.junit.Test

class MediaVolumeTest {
    @Test fun capsRoundDownAndNeverRaiseVolumeOnRouteChanges() {
        assertEquals(7, mediaTarget(15, 12, 50, null))
        assertEquals(7, mediaTarget(15, 7, 100, null))
        assertEquals(3, mediaTarget(15, 3, 50, null))
        assertEquals(0, mediaTarget(15, 10, 0, null))
        assertEquals(7, mediaTarget(15, 0, 50, 90))
        assertEquals(8, mediaTarget(15, 0, 100, 50))
    }

    @Test fun oldPolicyIsUnrestrictedAndLimitsDecodeIndependently() {
        val old = ServerJson.decodeFromString<PolicyResponse>("{}")
        assertEquals(listOf(100, 100, 100), listOf(old.speakerMax, old.wiredMax, old.bluetoothMax))
        val policy = ServerJson.decodeFromString<PolicyResponse>("""{"speaker_max":70,"wired_max":20,"bluetooth_max":0}""")
        assertEquals(listOf(70, 20, 0), listOf(policy.speakerMax, policy.wiredMax, policy.bluetoothMax))
    }
}
