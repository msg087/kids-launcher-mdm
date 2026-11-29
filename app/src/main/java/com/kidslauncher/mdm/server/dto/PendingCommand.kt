package com.kidslauncher.mdm.server.dto

import kotlinx.serialization.Serializable

/** The oldest undelivered remote command for this device, if any - see
 * [PolicyResponse.pendingCommand]. [command] is one of "ring" | "lock" | "wipe". */
@Serializable
data class PendingCommand(
    val id: Long,
    val command: String,
    /** Non-reused server identity. Older servers omit it; those commands are safe-action only. */
    val commandUuid: String? = null,
    /** Server SQLite UTC timestamp. It is not an authenticated clock sample. */
    val expiresAt: String? = null,
)
