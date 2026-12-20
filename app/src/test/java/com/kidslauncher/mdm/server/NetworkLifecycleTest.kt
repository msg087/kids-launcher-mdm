package com.kidslauncher.mdm.server

import org.junit.Assert.*
import org.junit.Test

class NetworkLifecycleTest {
    @Test fun replacementGuardRequiresNewProcessAndCurrentTunnel() {
        assertFalse(replacementGuardCanRelease(41,41,true))
        assertFalse(replacementGuardCanRelease(41,42,false))
        assertFalse(replacementGuardCanRelease(0,42,true))
        assertTrue(replacementGuardCanRelease(41,42,true))
        assertTrue(replacementGuardCanRelease(41,41,true,newBoot=true))
    }
    @Test fun dnsAuthorityNeedsEnrollmentButNotInstallationReadiness() {
        val enrolled=BootState.Credentials("https://mdm.example","test-token","generation")
        assertTrue(dnsPolicyIsCurrent(enrolled,enrolled,"list-v2","list-v2"))
        assertFalse(dnsPolicyIsCurrent(null,enrolled,"list-v2","list-v2"))
        assertFalse(dnsPolicyIsCurrent(enrolled,enrolled.copy(enrollmentGeneration="new"),"list-v2","list-v2"))
        assertFalse(dnsPolicyIsCurrent(enrolled,enrolled,"list-v1","list-v2"))
        assertFalse(dnsPolicyIsCurrent(enrolled,enrolled,null,null))
    }
    @Test fun expiryRevokesAtDeadlineWithoutDisablingBaseEnforcement() {
        val windows=mutableMapOf("org.example.app" to 60_000L)
        val rules=mapOf("org.example.app" to 1)
        expireNetworkWindows(windows,59_999L)
        assertTrue(windows.containsKey("org.example.app"))
        expireNetworkWindows(windows,60_000L)
        assertFalse(windows.containsKey("org.example.app"))
        assertTrue(requiresNetworkEnforcement(rules))
    }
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
