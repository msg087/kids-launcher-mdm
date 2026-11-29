package com.kidslauncher.mdm.server

import java.net.URI
import java.security.SecureRandom

/** Persisted facts about setup. READY is derived only after every mandatory fact is observed. */
enum class SetupPhase {
    WAITING_FOR_OWNER, ENROLLING, FETCHING_INITIAL_POLICY, APPLYING_MANDATORY_CONTROLS, READY, RECOVERY,
}

enum class SetupAction {
    WAIT_FOR_DEVICE_OWNER, RETRY_NETWORK, SCAN_NEW_QR, CONTACT_PARENT, NONE,
}

data class SetupReadiness(
    val phase: SetupPhase,
    val nextAction: SetupAction,
    val retryable: Boolean,
    val failedControl: String? = null,
    val acceptedPolicyRevision: Long? = null,
    val appliedPolicyRevision: Long? = null,
    val childUsePermitted: Boolean = false,
)

data class SetupOperation(
    val serverUrl: String,
    val enrollmentCode: String,
    val tailscaleAuthKey: String,
    val recoveryProof: String,
    val savedAtMs: Long,
    val phase: SetupPhase = SetupPhase.WAITING_FOR_OWNER,
    val failureCode: String? = null,
    val deviceId: Long? = null,
    val deviceToken: String? = null,
    /** Opaque server-issued authority generation; never parsed, sorted, or coerced. */
    val enrollmentGeneration: String? = null,
    /** SHA-256 fingerprint of the issued bearer, retained only to verify its local binding. */
    val deviceTokenFingerprint: String? = null,
    val policyRevision: Long? = null,
    val mandatoryControl: String? = null,
) {
    fun readiness(): SetupReadiness = when (phase) {
        SetupPhase.READY -> SetupReadiness(phase, SetupAction.NONE, false, acceptedPolicyRevision = policyRevision,
            appliedPolicyRevision = policyRevision, childUsePermitted = true)
        SetupPhase.WAITING_FOR_OWNER -> SetupReadiness(phase, SetupAction.WAIT_FOR_DEVICE_OWNER, true)
        SetupPhase.ENROLLING, SetupPhase.FETCHING_INITIAL_POLICY, SetupPhase.APPLYING_MANDATORY_CONTROLS ->
            SetupReadiness(phase, SetupAction.RETRY_NETWORK, true, failedControl = mandatoryControl)
        SetupPhase.RECOVERY -> SetupReadiness(
            phase,
            if (failureCode in setOf("bootstrap_expired", "invalid_bootstrap", "enrollment_rejected", "token_revoked")) {
                SetupAction.SCAN_NEW_QR
            } else SetupAction.CONTACT_PARENT,
            failureCode !in setOf("bootstrap_expired", "invalid_bootstrap", "enrollment_rejected", "token_revoked"),
            failedControl = mandatoryControl ?: failureCode,
        )
    }
}

internal object SetupLifecycle {
    private val enrollmentCodePattern = Regex("^[A-Za-z0-9_-]{8,256}$")

    fun canonicalHttpsOrigin(value: String): String? = try {
        val uri = URI(value.trim())
        if (uri.scheme?.lowercase() != "https" || uri.host.isNullOrBlank() ||
            uri.userInfo != null || uri.query != null || uri.fragment != null ||
            (uri.path != null && uri.path != "/" && uri.path.isNotEmpty())
        ) null else URI("https", null, uri.host.lowercase(), uri.port, "/", null, null).toString().removeSuffix("/")
    } catch (_: Exception) {
        null
    }

    fun validEnrollmentCode(value: String) = enrollmentCodePattern.matches(value)

    fun newRecoveryProof(random: SecureRandom = SecureRandom()): String =
        ByteArray(32).also(random::nextBytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }

    fun bootstrap(
        serverUrl: String,
        enrollmentCode: String,
        tailscaleAuthKey: String,
        nowMs: Long,
        recoveryProof: String = newRecoveryProof(),
    ): SetupOperation? {
        val origin = canonicalHttpsOrigin(serverUrl) ?: return null
        if (!validEnrollmentCode(enrollmentCode) || !recoveryProof.matches(Regex("^[0-9a-f]{64}$"))) return null
        return SetupOperation(origin, enrollmentCode, tailscaleAuthKey, recoveryProof, nowMs)
    }

    fun expired(operation: SetupOperation, nowMs: Long) = nowMs - operation.savedAtMs > 30 * 60_000L

    fun enrollmentAccepted(
        operation: SetupOperation,
        deviceId: Long,
        deviceToken: String,
        generation: String,
    ) = operation.copy(
        phase = SetupPhase.FETCHING_INITIAL_POLICY,
        deviceId = deviceId,
        deviceToken = deviceToken,
        enrollmentGeneration = generation,
        deviceTokenFingerprint = tokenFingerprint(deviceToken),
        failureCode = null,
    )

    fun readyAfterMandatoryControls(operation: SetupOperation, policyRevision: Long?) =
        operation.copy(
            enrollmentCode = "",
            tailscaleAuthKey = "",
            recoveryProof = "",
            deviceToken = null,
            phase = SetupPhase.READY,
            policyRevision = policyRevision,
            failureCode = null,
            mandatoryControl = null,
        )

    fun tokenFingerprint(token: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(token.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    fun failed(operation: SetupOperation, code: String, control: String? = null) =
        operation.copy(phase = SetupPhase.RECOVERY, failureCode = code, mandatoryControl = control)
}
