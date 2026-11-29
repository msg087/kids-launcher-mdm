package com.kidslauncher.mdm.server

import com.kidslauncher.mdm.server.dto.PolicyResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PolicyAuthorityRulesTest {
    private val accepted = PolicyResponse(
        policyEpoch = "enrollment-a",
        policyRevision = 10,
        appAccessMode = POLICY_ACCESS_ALLOWLIST,
        allowlist = listOf("school.example"),
    )

    @Test fun `current identity rejects a stale revision`() {
        assertEquals(
            "stale revision",
            PolicyAuthorityRules.rejection(accepted, accepted.copy(policyRevision = 9), sameAuthority = true),
        )
    }

    @Test fun `current identity rejects an epoch change`() {
        assertEquals(
            "policy epoch changed for current identity",
            PolicyAuthorityRules.rejection(accepted, accepted.copy(policyEpoch = "enrollment-b"), sameAuthority = true),
        )
    }

    @Test fun `new enrollment identity can accept its own epoch`() {
        assertNull(
            PolicyAuthorityRules.rejection(
                accepted, accepted.copy(policyEpoch = "enrollment-b", policyRevision = 1), sameAuthority = false,
            )
        )
    }
}
