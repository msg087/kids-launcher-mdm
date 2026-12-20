package com.kidslauncher.mdm.server

import com.kidslauncher.mdm.server.dto.PolicyResponse
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PolicyAccessDecisionTest {
    @Test fun `google parent lease is not recovered from a durable restore marker`() {
        assertFalse(parentGoogleLeaseValid(0,1))
        assertTrue(parentGoogleLeaseValid(300_000,299_999))
        assertFalse(parentGoogleLeaseValid(300_000,300_000))
        assertFalse(parentGoogleLeaseValid(300_000,300_001))
    }
    @Test fun `play background compatibility never approves its child UI or unblocks other apps`() {
        assertTrue(suspendForChildAccess("com.android.vending",false,false,false))
        assertFalse(suspendForChildAccess("com.android.vending",false,true,false))
        assertTrue(suspendForChildAccess("com.android.vending",false,true,true))
        assertTrue(suspendForChildAccess("unapproved.browser",false,true,false))
        assertFalse(PolicyAccessDecision.from(PolicyResponse(googlePlayCompatibility=true,
            appAccessMode=POLICY_ACCESS_ALLOWLIST)).allows("com.android.vending"))
    }
    @Test fun `storefront stays parent only even when legacy approvals contain it`() {
        for (mode in listOf(null, POLICY_ACCESS_ALLOWLIST, POLICY_ACCESS_UNRESTRICTED)) {
            val access=PolicyAccessDecision.from(PolicyResponse(appAccessMode=mode,allowlist=listOf("com.android.vending","school.example")))
            assertFalse(access.allows("com.android.vending"))
            assertFalse("com.android.vending" in access.allowedPackages)
            assertTrue(access.allows("school.example"))
        }
        assertFalse(hideUnapprovedPackage("com.android.vending"))
        assertTrue(hideUnapprovedPackage("unapproved.store"))
        assertTrue(PolicyAccessDecision(false,true,emptySet(),parentMaintenance=true).allows("com.android.vending"))
        val services=PolicyAccessDecision.from(PolicyResponse(appAccessMode=POLICY_ACCESS_ALLOWLIST,
            allowlist=listOf("com.google.android.gms","com.google.android.gsf")))
        assertFalse(services.allows("com.google.android.gms"))
        assertFalse(services.allows("com.google.android.gsf"))
    }
    @Test fun `system settings is never a child app even in a legacy saved allowlist`() {
        for (mode in listOf(null, POLICY_ACCESS_ALLOWLIST, POLICY_ACCESS_UNRESTRICTED)) {
            val access = PolicyAccessDecision.from(PolicyResponse(appAccessMode = mode, allowlist = listOf(SETTINGS_PACKAGE)))
            assertFalse(access.allows(SETTINGS_PACKAGE))
            assertFalse(SETTINGS_PACKAGE in access.allowedPackages)
        }
        assertTrue(PolicyAccessDecision(false, true, emptySet(), parentMaintenance = true).allows(SETTINGS_PACKAGE))
    }
    @Test fun `empty active policy still requires managed Home while protected setup and legacy unrestricted do not`() {
        val minimal = PolicyResponse(policyState = "active", appAccessMode = POLICY_ACCESS_ALLOWLIST, allowlist = emptyList())
        val access = PolicyAccessDecision.from(minimal)
        assertTrue(access.requiresManagedHome(true))
        assertFalse(access.requiresManagedHome(false))
        assertFalse(access.allows("com.android.settings"))
        assertFalse(PolicyAccessDecision.from(minimal.copy(policyState = "setup_required")).requiresManagedHome(true))
        assertFalse(PolicyAccessDecision.from(PolicyResponse()).requiresManagedHome(true))
    }
    @Test fun `missing accepted policy is protected setup`() {
        assertFalse(PolicyAccessDecision.from(null).allows("game.example"))
    }

    @Test fun `setup-required policy cannot authorize optional apps`() {
        assertFalse(
            PolicyAccessDecision.from(
                PolicyResponse(
                    policyState = "setup_required",
                    appAccessMode = POLICY_ACCESS_UNRESTRICTED,
                )
            ).allows("game.example")
        )
    }

    @Test fun `legacy empty allowlist preserves deployed unrestricted behavior`() {
        assertTrue(PolicyAccessDecision.from(PolicyResponse(allowlist = emptyList())).allows("game.example"))
    }

    @Test fun `new allowlist mode treats empty list as deny optional apps`() {
        assertFalse(
            PolicyAccessDecision.from(
                PolicyResponse(appAccessMode = POLICY_ACCESS_ALLOWLIST, allowlist = emptyList())
            ).allows("game.example")
        )
    }

    @Test fun `unrestricted must be explicit for new-capability policies`() {
        assertTrue(
            PolicyAccessDecision.from(
                PolicyResponse(appAccessMode = POLICY_ACCESS_UNRESTRICTED, allowlist = emptyList())
            ).allows("game.example")
        )
    }

    @Test fun `new allowlist only authorizes its selected packages`() {
        val decision = PolicyAccessDecision.from(
            PolicyResponse(appAccessMode = POLICY_ACCESS_ALLOWLIST, allowlist = listOf("school.example"))
        )
        assertTrue(decision.allows("school.example"))
        assertFalse(decision.allows("game.example"))
    }
}
