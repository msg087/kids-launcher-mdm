package com.kidslauncher.mdm.server

import java.util.UUID
import kotlinx.serialization.Serializable

@Serializable
enum class InstallOperationState {
    DOWNLOADING, VERIFIED, COMMITTING, INSTALLED, FAILED, NEEDS_PARENT_ACTION, QUARANTINED
}

/** Persisted ownership record. Session IDs and callback tokens are never accepted without it. */
@Serializable
data class InstallOperation(
    val attemptId: String = UUID.randomUUID().toString(),
    val releaseId: String,
    val releaseTag: String,
    val packageName: String,
    val versionCode: Long,
    val signerSha256: String,
    val canonicalServer: String? = null,
    val enrollmentGeneration: String? = null,
    val installKey: String,
    val displayName: String,
    val isLauncher: Boolean,
    val artifactPaths: List<String>,
    val state: InstallOperationState = InstallOperationState.DOWNLOADING,
    val sessionId: Int? = null,
    val createdAtMs: Long = System.currentTimeMillis(),
    val updatedAtMs: Long = System.currentTimeMillis(),
    val failureReason: String? = null,
)
