package com.kidslauncher.mdm.server

import com.kidslauncher.mdm.server.dto.PolicyResponse
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PolicyAccessDecisionTest {
    @Test fun `factory image alone does not make an app installed for this user`() {
        val factory = android.content.pm.ApplicationInfo.FLAG_SYSTEM
        val installed = android.content.pm.ApplicationInfo.FLAG_INSTALLED
        assertFalse(installedForCurrentUser(factory))
        assertTrue(installedForCurrentUser(factory or installed))
        assertTrue(installedForCurrentUser(installed))
    }

    @Test fun `only verified kiosk can cover protected UI refusals`() {
        val holder = "com.google.android.apps.work.clouddpc"
        assertTrue(containedSystemException(SETTINGS_PACKAGE, true, true, null, true, false))
        assertTrue(containedSystemException(holder, true, false, holder, true, false))
        assertFalse(containedSystemException(holder, true, false, null, true, false))
        assertFalse(containedSystemException("other.app", true, true, holder, true, false))
        assertFalse(containedSystemException(SETTINGS_PACKAGE, true, true, null, false, false))
        assertFalse(containedSystemException(SETTINGS_PACKAGE, true, true, null, true, true))
        assertFalse(containedSystemException(holder, false, true, holder, true, false))
    }

    @Test fun `permission overflow preserves real failures and does not invent one for successes`() {
        val ok = com.kidslauncher.mdm.server.dto.PermissionResult("app", "camera", "denied", "applied", "")
        val failed = ok.copy(outcome = "refused", detail = "granted=true")
        val bounded = PermissionPolicyEnforcer.boundResults(List(280) { ok } + failed)
        assertTrue(bounded.size == 200)
        assertTrue(bounded.filter { permissionOutcomeBlocksCompliance(it.outcome) } == listOf(failed))
        val overflow = PermissionPolicyEnforcer.boundResults(List(210) { failed })
        assertTrue(overflow.last().outcome == "truncated" && overflow.last().detail.startsWith("11 "))
    }

    @Test fun `Play background services require compatibility and verified containment and stop on exit`() {
        assertTrue(playBackgroundAllowed(true, true))
        assertFalse(playBackgroundAllowed(false, true))
        assertFalse(playBackgroundAllowed(true, false))
        assertFalse(playBackgroundAllowed(true, true, true))
        assertTrue(preservePlayInstallation("com.android.vending"))
        assertFalse(preservePlayInstallation(null))
        assertFalse(preservePlayInstallation("com.kidslauncher.mdm"))
    }
    @Test fun `approved hidden LEGO recovers visibility before suspension is queried`() {
        val pkg = "com.lego.supermario"
        val policy = PolicyResponse(policyState = "active", appAccessMode = POLICY_ACCESS_ALLOWLIST,
            allowlist = listOf(pkg), policyRevision = 42)
        assertTrue(PolicyAccessDecision.from(policy).allows(pkg))
        var hidden = true
        var suspended = true
        restorePackageVisibility(false, { hidden }, { hidden = false })
        // Models PackageManager throwing while a package remains hidden.
        val observed = runCatching {
            check(!hidden) { "NameNotFoundException" }
            suspended
        }.getOrNull()
        assertTrue(observed == true)
        suspended = suspendForChildAccess(pkg, true, false, false)
        assertTrue(packageStatesMatch(false, false, hidden, suspended))
        assertTrue(suspendForChildAccess(pkg, true, false, true))
        assertFalse(packageStatesMatch(false, false, false, null))
        assertFalse(packageStatesMatch(false, false, true, true))
    }
    @Test fun `visibility restoration does not expose unapproved packages`() {
        var changed = false
        restorePackageVisibility(true, { true }, { changed = true })
        assertFalse(changed)
    }
    @Test fun `protected dependencies exclude broad defaults but retain explicit denials`() {
        assertFalse(broadPermissionApplies("com.android.settings",false))
        assertFalse(broadPermissionApplies("com.android.vending",false))
        assertTrue(broadPermissionApplies("com.android.settings",true))
        assertTrue(broadPermissionApplies("com.android.vending",true))
        assertTrue(broadPermissionApplies("school.app",false))
    }
    @Test fun `unmanaged and restored permissions are not failed denials`() {
        for(outcome in listOf("applied","unchanged","not_applicable","unmanaged","restored"))
            assertFalse(permissionOutcomeBlocksCompliance(outcome))
        for(outcome in listOf("refused","failed","unsupported","pending"))
            assertTrue(permissionOutcomeBlocksCompliance(outcome))
    }
    @Test fun `play compatibility requires every containment observation`() {
        assertTrue(googleContainmentVerified(true,true,false,true))
        assertFalse(googleContainmentVerified(false,true,false,true))
        assertFalse(googleContainmentVerified(true,false,false,true))
        assertFalse(googleContainmentVerified(true,true,true,true))
        assertFalse(googleContainmentVerified(true,true,false,false))
    }
    @Test fun `narrow google maintenance does not lift uninstall protection`() {
        assertTrue(uninstallProtectionRequired(wideRecovery=false,pendingRemoval=false))
        assertFalse(uninstallProtectionRequired(wideRecovery=false,pendingRemoval=true))
        assertFalse(uninstallProtectionRequired(wideRecovery=true,pendingRemoval=false))
    }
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
