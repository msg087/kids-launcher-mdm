package com.kidslauncher.mdm.server.dto

import kotlinx.serialization.Serializable

/** Candidate C1 enrollment request. recoveryProof is a persisted 32-byte hex idempotency proof. */
@Serializable
data class EnrollRequest(
    val enrollmentCode: String,
    val recoveryProof: String,
)
