package com.kidslauncher.mdm.server

import org.junit.Assert.*
import org.junit.Test

class NetworkLifecycleTest {
    @Test fun networkRestrictionsActivateWithoutAnIndependentToggle() {
        assertFalse(requiresNetworkEnforcement(emptyMap()))
        assertFalse(requiresNetworkEnforcement(mapOf("*" to -1,"org.example.app" to -1)))
        assertTrue(requiresNetworkEnforcement(mapOf("*" to 0)))
        assertTrue(requiresNetworkEnforcement(mapOf("org.example.app" to 10)))
    }
    @Test fun malformedPoliciesCannotReplaceCachedNetworkAuthority() {
        assertTrue(validNetworkRules(mapOf("*" to 0,"org.example.game" to -1)))
        assertFalse(validNetworkRules(mapOf("bad package" to 0)))
        assertFalse(validNetworkRules(mapOf("org.example.game" to 1441)))
        assertFalse(validNetworkRules(mapOf("*" to -2)))
    }
    @Test fun restoredWindowsUseMonotonicTimeWithinTheSameBoot() {
        assertEquals(40_000L,restoredNetworkWindow(3,3,100_000,1,10_000,30_000,70_000,1))
        assertNull(restoredNetworkWindow(3,3,100_000,100_000,10_000,80_000,70_000,1))
    }
    @Test fun rebootAccountsForTimeElapsedAndClockRollbackFailsClosed() {
        assertEquals(30_000L,restoredNetworkWindow(3,4,100_000,130_000,10_000,500,70_000,1))
        assertNull(restoredNetworkWindow(3,4,100_000,90_000,10_000,500,70_000,1))
        assertNull(restoredNetworkWindow(3,4,100_000,180_000,10_000,500,70_000,1))
    }
    @Test fun enabledFirewallCannotBeAppliedWithoutConfigurationAndTunnelEvidence() {
        assertEquals("failed",networkControlOutcome(true,false,true,false,false))
        assertEquals("pending",networkControlOutcome(true,true,false,true,false))
        assertEquals("failed",networkControlOutcome(true,true,true,true,true))
        assertEquals("applied",networkControlOutcome(true,true,true,true,false))
        assertEquals("failed",networkControlOutcome(false,false,false,true,false))
    }
}
