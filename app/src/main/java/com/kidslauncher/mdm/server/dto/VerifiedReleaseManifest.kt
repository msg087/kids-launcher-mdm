package com.kidslauncher.mdm.server.dto

import kotlinx.serialization.Serializable

/** Candidate C1-C immutable release manifest from the verified-release server handoff. */
@Serializable
data class VerifiedReleaseManifest(
    val vpsReplacementAuthorized: Boolean = false,
    val releaseId: String,
    val packageName: String,
    val versionCode: Long,
    val signerSha256: String,
    val minSdk: Int,
    val nativeAbis: List<String> = emptyList(),
    val files: List<VerifiedReleaseManifestFile>,
)

@Serializable
data class VerifiedReleaseManifestFile(
    val role: String,
    val name: String,
    val size: Long,
    val sha256: String,
    val url: String,
)
