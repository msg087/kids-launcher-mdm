package com.kidslauncher.mdm.server

import com.kidslauncher.mdm.server.dto.TrackedAppUpdate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InstallAuthorizationTest {
    @Test
    fun statusAdvertisesMinimalPolicySupportEvenWithDefaultJsonEncoding() {
        val report = com.kidslauncher.mdm.server.dto.StatusReportRequest(
            lockReason = "NONE", kioskEngaged = false, launcherPolicyV2 = true,
        )
        val json = ServerJson.encodeToString(report)
        assertTrue(json.contains("\"launcher_policy_v2\":true"))
        assertFalse(json.contains("\"online_wipe_v1\":true"))
    }
    private fun update(releaseId: String? = "release-1") = TrackedAppUpdate(
        id = 7,
        name = "Example",
        packageName = "org.example",
        releaseTag = "v1",
        releaseId = releaseId,
        downloadUrl = "/ignored",
        isLauncher = false,
    )

    @Test
    fun currentAssignmentRequiresOneExactImmutableRelease() {
        assertTrue(hasCurrentAssignment(listOf(update()), 7, "release-1"))
        assertFalse(hasCurrentAssignment(emptyList(), 7, "release-1")) // assignment withdrawn
        assertFalse(hasCurrentAssignment(listOf(update("replacement")), 7, "release-1"))
        assertFalse(hasCurrentAssignment(listOf(update(), update()), 7, "release-1")) // ambiguous
    }

    @Test
    fun authorityRequiresCurrentCanonicalOriginAndOpaqueGeneration() {
        assertEquals(
            InstallAuthorityIdentity("https://mdm.example", "opaque-v2"),
            installAuthorityIdentity("https://mdm.example" to "opaque-v2", "https://MDM.example/"),
        )
        assertEquals(null, installAuthorityIdentity(null, "https://mdm.example"))
        assertEquals(null, installAuthorityIdentity("https://other.example" to "opaque-v2", "https://mdm.example"))
        assertEquals(null, installAuthorityIdentity("https://mdm.example" to "", "https://mdm.example"))
    }
}
