package com.kidslauncher.mdm.server

import com.kidslauncher.mdm.server.dto.TrackedAppUpdate
import com.kidslauncher.mdm.server.dto.VerifiedReleaseManifest
import android.content.Context
import java.net.URI

/** Canonical authority identity supplied by provisioning. Never synthesize a generation locally. */
data class InstallAuthorityIdentity(
    val canonicalServer: String,
    val enrollmentGeneration: String,
)

sealed interface InstallAuthorizationResult {
    data class Authorized(val identity: InstallAuthorityIdentity) : InstallAuthorizationResult
    data class Withheld(val reason: String) : InstallAuthorizationResult
}

fun interface InstallAuthorization {
    suspend fun authorize(): InstallAuthorizationResult
}

/**
 * Leaf adapter for the C1-C server: immediately before commit it re-reads the authenticated,
 * device-scoped list and immutable manifest. A missing generation is deliberately unavailable,
 * not treated as a legacy/default generation.
 */
class CurrentAssignmentAuthorization(
    private val api: MdmApi,
    private val appId: Long,
    private val release: VerifiedRelease,
    private val identity: () -> InstallAuthorityIdentity?,
) : InstallAuthorization {
    override suspend fun authorize(): InstallAuthorizationResult {
        val authority = identity() ?: return InstallAuthorizationResult.Withheld(
            "Enrollment generation is unavailable; commit withheld",
        )
        val listed = try {
            api.getTrackedAppUpdates().body()
        } catch (_: Exception) {
            null
        } ?: return InstallAuthorizationResult.Withheld("Current assignment is unavailable")
        if (!hasCurrentAssignment(listed, appId, release.releaseId)) {
            return InstallAuthorizationResult.Withheld("Release is no longer uniquely assigned")
        }
        val manifest = try {
            api.getVerifiedReleaseManifest(appId, release.releaseId).body()
        } catch (_: Exception) {
            null
        } ?: return InstallAuthorizationResult.Withheld("Current release manifest is unavailable")
        if (!manifestMatches(manifest, release)) {
            return InstallAuthorizationResult.Withheld("Current immutable manifest changed")
        }
        if (identity() != authority) return InstallAuthorizationResult.Withheld("Enrollment changed during authorization")
        return InstallAuthorizationResult.Authorized(authority)
    }
}

internal fun hasCurrentAssignment(
    listed: List<TrackedAppUpdate>,
    appId: Long,
    releaseId: String,
): Boolean = listed.count { it.id == appId && it.releaseId == releaseId } == 1

internal fun installAuthorityIdentity(
    authority: Pair<String, String>?,
    configuredServerUrl: String,
): InstallAuthorityIdentity? {
    val (origin, generation) = authority ?: return null
    if (generation.isBlank() || canonicalInstallOrigin(configuredServerUrl) != origin) return null
    return InstallAuthorityIdentity(origin, generation)
}

private fun canonicalInstallOrigin(value: String): String? = try {
    val uri = URI(value.trim())
    if (uri.scheme?.lowercase() != "https" || uri.host.isNullOrBlank() ||
        uri.userInfo != null || uri.query != null || uri.fragment != null ||
        (uri.path != null && uri.path != "/" && uri.path.isNotEmpty())
    ) null else URI("https", null, uri.host.lowercase(), uri.port, "/", null, null)
        .toString().removeSuffix("/")
} catch (_: Exception) {
    null
}

private fun manifestMatches(manifest: VerifiedReleaseManifest, release: VerifiedRelease): Boolean =
    manifest.vpsReplacementAuthorized == release.vpsReplacementAuthorized &&
    manifest.releaseId == release.releaseId &&
        manifest.packageName == release.packageName &&
        manifest.versionCode == release.versionCode &&
        manifest.signerSha256.equals(release.signerSha256, ignoreCase = true) &&
        manifest.minSdk == release.minSdk &&
        manifest.nativeAbis.toSet() == release.supportedAbis &&
        manifest.files.size == release.files.size &&
        manifest.files.zip(release.files).all { (actual, expected) ->
            actual.name == expected.name &&
                actual.size == expected.size &&
                actual.sha256.equals(expected.sha256, ignoreCase = true)
        }
