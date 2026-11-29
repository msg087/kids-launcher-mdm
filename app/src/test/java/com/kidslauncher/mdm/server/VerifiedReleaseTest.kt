package com.kidslauncher.mdm.server

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VerifiedReleaseTest {
    private val digest = "a".repeat(64)

    @Test
    fun completeReleaseRequiresImmutableIdentityAndEveryFileDigest() {
        val release = VerifiedRelease(
            releaseId = "release-1",
            packageName = "org.example.app",
            versionCode = 42,
            signerSha256 = digest,
            minSdk = 34,
            supportedAbis = emptySet(),
            files = listOf(VerifiedReleaseFile("base", "base.apk", 12, digest)),
        )

        assertTrue(release.isComplete())
        assertFalse(release.copy(files = listOf(VerifiedReleaseFile("base", "base.apk", 12, "bad"))).isComplete())
        assertFalse(release.copy(packageName = "").isComplete())
    }

    @Test
    fun releaseRejectsUnboundedFileCountAndByteTotals() {
        val file = VerifiedReleaseFile("base", "base.apk", MAX_RELEASE_BYTES + 1, digest)
        val release = VerifiedRelease("id", "org.example", 1, digest, 34, emptySet(), listOf(file))

        assertFalse(release.isComplete())
        assertFalse("not-a-digest".isSha256())
    }
}
