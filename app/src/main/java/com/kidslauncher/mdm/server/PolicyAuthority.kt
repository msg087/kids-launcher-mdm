package com.kidslauncher.mdm.server

import com.kidslauncher.mdm.preferences.LauncherPreferences
import com.kidslauncher.mdm.server.dto.PolicyResponse
import java.security.MessageDigest

/** Binds accepted policy to the current server URL + enrollment token without duplicating either. */
internal fun policyAuthorityIdentity(serverUrl: String?, deviceToken: String?): String? {
    if (serverUrl.isNullOrBlank() || deviceToken.isNullOrBlank()) return null
    val bytes = "$serverUrl\u0000$deviceToken".toByteArray(Charsets.UTF_8)
    return MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }
}

internal fun acceptedPolicyAuthorityIdentity(): String? =
    LauncherPreferences.mdm().policyAuthorityIdentity()

internal fun saveAcceptedPolicyAuthorityIdentity(identity: String?) {
    LauncherPreferences.mdm().policyAuthorityIdentity(identity)
}

/** Pure authority/epoch gate, intentionally testable without Android preferences or transport. */
internal object PolicyAuthorityRules {
    fun rejection(previous: PolicyResponse?, incoming: PolicyResponse, sameAuthority: Boolean): String? {
        if (!sameAuthority || previous == null) return null
        val previousRevision = previous.policyRevision
        if (previousRevision != null && incoming.policyRevision == null) return "versioned authority downgraded"
        if (previousRevision != null && incoming.policyRevision!! < previousRevision) return "stale revision"
        if (previous.appAccessMode != null && incoming.appAccessMode == null) return "app-access capability removed"
        if (previous.policyEpoch != null && incoming.policyEpoch != previous.policyEpoch) {
            return "policy epoch changed for current identity"
        }
        return null
    }
}
