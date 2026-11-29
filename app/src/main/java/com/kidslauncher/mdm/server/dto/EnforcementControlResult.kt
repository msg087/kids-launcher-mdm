package com.kidslauncher.mdm.server.dto

import kotlinx.serialization.Serializable

/** A bounded desired-versus-observed DPM control result; never infer success from no exception. */
@Serializable
data class EnforcementControlResult(
    val control: String,
    val desired: String,
    val outcome: String,
    val observed: String? = null,
    val detail: String? = null,
)
