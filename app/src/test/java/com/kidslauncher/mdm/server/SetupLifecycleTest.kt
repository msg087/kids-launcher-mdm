package com.kidslauncher.mdm.server

import org.junit.Assert.*
import org.junit.Test
import java.security.SecureRandom

class SetupLifecycleTest {
    @Test fun `temporary setup outages stay protected and are distinct from parent actions`() {
        val operation = SetupLifecycle.bootstrap("https://mdm.example.test", "abcdefgh", "", 1)!!
        for (code in listOf("policy_dns_failed", "policy_request_timeout", "policy_http_503")) {
            val readiness = SetupLifecycle.failed(operation, "initial_policy_unavailable", code).readiness()
            assertTrue(readiness.waitingForServer)
            assertTrue(readiness.retryable)
            assertFalse(readiness.childUsePermitted)
        }
        for (code in listOf("policy_http_401", "policy_authority_rejected", "policy_tls_failed")) {
            assertFalse(SetupLifecycle.failed(operation, "initial_policy_unavailable", code).readiness().waitingForServer)
        }
        assertFalse(SetupLifecycle.failed(operation, "bootstrap_expired").readiness().waitingForServer)
    }
    @Test fun `invalid bootstrap cannot become a setup operation`() {
        assertNull(SetupLifecycle.bootstrap("http://example.test", "short", "", 0))
        assertNull(SetupLifecycle.bootstrap("https://example.test/path", "abcdefgh", "", 0))
    }

    @Test fun `recovery proof is stable 32 byte lowercase hex`() {
        val proof = SetupLifecycle.newRecoveryProof(SecureRandom())
        assertTrue(proof.matches(Regex("^[0-9a-f]{64}$")))
    }

    @Test fun `accepted enrollment remains protected until mandatory controls finish`() {
        val operation = SetupLifecycle.bootstrap("https://MDM.example.test", "abcdefgh", "", 1)!!
        val enrolled = SetupLifecycle.enrollmentAccepted(operation, 7, "token", "opaque-generation-A")
        assertEquals("https://mdm.example.test", enrolled.serverUrl)
        assertFalse(enrolled.readiness().childUsePermitted)
        assertEquals(SetupAction.RETRY_NETWORK, enrolled.readiness().nextAction)
        val ready = SetupLifecycle.readyAfterMandatoryControls(enrolled, 9)
        assertFalse(SetupLifecycle.expired(enrolled, 31 * 60_000L))
        assertFalse(SetupLifecycle.expired(ready, 31 * 60_000L))
        assertTrue(ready.readiness().childUsePermitted)
        assertEquals("", ready.enrollmentCode)
        assertEquals("", ready.recoveryProof)
        assertNull(ready.deviceToken)
        assertEquals("opaque-generation-A", ready.enrollmentGeneration)
    }

    @Test fun `expired and rejected handoffs require a new qr`() {
        val operation = SetupLifecycle.bootstrap("https://mdm.example.test", "abcdefgh", "", 1)!!
        assertTrue(SetupLifecycle.expired(operation, 30 * 60_000L + 2))
        val rejected = SetupLifecycle.failed(operation, "enrollment_rejected")
        assertEquals(SetupAction.SCAN_NEW_QR, rejected.readiness().nextAction)
        assertFalse(rejected.readiness().retryable)
    }

    @Test fun `opaque generation and token binding are retained without numeric coercion`() {
        val operation = SetupLifecycle.bootstrap("https://mdm.example.test", "abcdefgh", "", 1)!!
        val enrolled = SetupLifecycle.enrollmentAccepted(
            operation, 7, "bearer-A", "server-generation:01/not-a-number",
        )
        assertEquals("server-generation:01/not-a-number", enrolled.enrollmentGeneration)
        assertEquals(
            SetupLifecycle.tokenFingerprint("bearer-A"),
            enrolled.deviceTokenFingerprint,
        )
        assertNotEquals(enrolled.deviceTokenFingerprint, SetupLifecycle.tokenFingerprint("bearer-B"))
    }

    @Test fun `verified ready requires owner credential origin and generation bindings`() {
        val operation = SetupLifecycle.bootstrap("https://mdm.example.test", "abcdefgh", "", 1)!!
        val ready = SetupLifecycle.readyAfterMandatoryControls(
            SetupLifecycle.enrollmentAccepted(operation, 7, "bearer-A", "generation-A"), 9,
        )
        assertTrue(SetupLifecycle.hasVerifiedReadyAuthority(
            ready, true, "https://mdm.example.test", "bearer-A", "generation-A",
        ))
        assertFalse(SetupLifecycle.hasVerifiedReadyAuthority(
            ready, false, "https://mdm.example.test", "bearer-A", "generation-A",
        ))
        assertFalse(SetupLifecycle.hasVerifiedReadyAuthority(
            ready, true, "https://other.example.test", "bearer-A", "generation-A",
        ))
        assertFalse(SetupLifecycle.hasVerifiedReadyAuthority(
            ready, true, "https://mdm.example.test", "bearer-B", "generation-A",
        ))
        assertFalse(SetupLifecycle.hasVerifiedReadyAuthority(
            ready, true, "https://mdm.example.test", "bearer-A", "generation-B",
        ))
    }

    @Test fun `partial authority is not a durable handoff`() {
        val operation = SetupLifecycle.bootstrap("https://mdm.example.test", "abcdefgh", "", 1)!!
        assertFalse(SetupLifecycle.hasDurableHandoff(operation.copy(deviceId = 7)))
        assertFalse(SetupLifecycle.hasDurableHandoff(operation.copy(serverUrl = "https://mdm.example.test/")))
        val ready = SetupLifecycle.readyAfterMandatoryControls(
            SetupLifecycle.enrollmentAccepted(operation, 7, "bearer-A", "generation-A"), 9,
        )
        assertFalse(SetupLifecycle.hasDurableHandoff(ready.copy(deviceTokenFingerprint = "corrupt")))
    }
}
