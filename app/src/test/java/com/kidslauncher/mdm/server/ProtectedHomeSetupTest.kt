package com.kidslauncher.mdm.server

import com.kidslauncher.mdm.server.dto.EnforcementControlResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProtectedHomeSetupTest {
    @Test fun taskCloseCannotRegrantAppsAfterPolicyOrMaintenanceChanges() {
        val home = "com.kidslauncher.mdm"
        val original = setOf(home, "game", "reader")
        val active = PolicyAccessDecision(false, false, setOf("game", "reader"))
        assertEquals(true, restoreAfterTaskClose(original, active, home))
        for (changed in listOf(
            active.copy(allowedPackages = setOf("reader")),
            active.copy(allowedPackages = setOf("game")),
            active.copy(protectedSetup = true),
            active.copy(unrestricted = true),
            active.copy(parentMaintenance = true),
        )) assertEquals(false, restoreAfterTaskClose(original, changed, home))
        for (pkg in PARENT_ONLY_PACKAGES) {
            assertEquals(false, restoreAfterTaskClose(original + pkg,
                active.copy(allowedPackages = active.allowedPackages + pkg), home))
        }
    }

    @Test fun restrictedLenovoRecentsIsNotOfferedAndOtherKioskFeaturesArePreserved() {
        val managedApps = setOf("com.kidslauncher.mdm", "com.kidsmdm.browser")
        assertEquals(119, AppEnforcer.featuresForRecentsProvider(127, "com.zui.launcher", managedApps))
        assertEquals(127, AppEnforcer.featuresForRecentsProvider(127, "com.kidslauncher.mdm", managedApps))
        assertEquals(127, AppEnforcer.featuresForRecentsProvider(127, null, managedApps))
    }
    private val access = PolicyAccessDecision(false, false, emptySet())
    private val lenovoRefusals = listOf(
        "com.android.vending", "com.android.settings", "com.google.android.apps.work.clouddpc",
    ).flatMap { pkg ->
        val controls = if (pkg == "com.android.vending") listOf("package_suspension")
            else listOf("package_hidden", "package_suspension")
        controls.map { EnforcementControlResult(it, "$pkg=true", "refused", "false") }
    }

    @Test fun lenovoRefusalsRequireManagedLockAndDenyAllThreePackages() {
        for (mode in listOf("none", "pinned", "unavailable")) {
            assertEquals("managed_kiosk_pending", AppEnforcer.setupControlFailure(lenovoRefusals, access, true, mode) { false })
        }
        assertNull(AppEnforcer.setupControlFailure(lenovoRefusals, access, true, "locked") { false })
        assertEquals("package_suspension:refused",
            AppEnforcer.setupControlFailure(lenovoRefusals, access, true, "locked") { it == "com.android.vending" })
        assertEquals("package_suspension:refused",
            AppEnforcer.setupControlFailure(lenovoRefusals, access, false, "none") { false })
        val otherRefusal = EnforcementControlResult("package_hidden", "com.example.game=true", "refused")
        assertEquals("package_hidden:refused",
            AppEnforcer.setupControlFailure(lenovoRefusals + otherRefusal, access, true, "locked") { false })
    }

    @Test fun networkFailureCategoriesDoNotExposeExceptionMessages() {
        assertEquals("policy_dns_failed", policyFetchFailure(java.net.UnknownHostException()))
        assertEquals("policy_tls_failed", policyFetchFailure(javax.net.ssl.SSLHandshakeException("private")))
        assertEquals("policy_request_timeout", policyFetchFailure(java.net.SocketTimeoutException()))
        assertEquals("policy_connect_failed", policyFetchFailure(java.net.ConnectException()))
    }
}
