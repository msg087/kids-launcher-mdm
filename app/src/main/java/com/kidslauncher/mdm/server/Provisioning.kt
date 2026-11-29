package com.kidslauncher.mdm.server

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.PersistableBundle
import android.util.AtomicFile
import com.kidslauncher.mdm.preferences.LauncherPreferences
import com.kidslauncher.mdm.server.dto.EnrollRequest
import com.kidslauncher.mdm.server.dto.PermissionResult
import com.kidslauncher.mdm.server.dto.PolicyResponse
import com.kidslauncher.mdm.server.dto.ProvisioningExtras
import com.kidslauncher.mdm.ui.HomeActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.File
import java.io.IOException

private const val SETUP_FILE = "setup-operation.json"
private val provisioningMutex = Mutex()
private var activeReconciliation: Job? = null

@Volatile
var enrollmentListenerDeferred = false
    private set

fun startListenerAfterEnrollment(context: Context) {
    try {
        CommandListenerService.start(context)
        enrollmentListenerDeferred = false
    } catch (_: android.app.ForegroundServiceStartNotAllowedException) {
        enrollmentListenerDeferred = true
        SetupDiagnostics.record(context, "listener_deferred")
    }
}

private fun setupFile(context: Context) = AtomicFile(File(context.noBackupFilesDir, SETUP_FILE))

/** Private, AtomicFile-backed operation journal. noBackupFilesDir keeps bootstrap secrets out of
 * Android backup; diagnostics deliberately receive only stable reason codes. */
private object SetupStore {
    @Synchronized
    fun read(context: Context): SetupOperation? = try {
        val file = setupFile(context)
        val value = JSONObject(file.readFully().toString(Charsets.UTF_8))
        SetupOperation(
            serverUrl = value.getString("server_url"),
            enrollmentCode = value.getString("enrollment_code"),
            tailscaleAuthKey = value.optString("tailscale_auth_key"),
            recoveryProof = value.getString("recovery_proof"),
            savedAtMs = value.getLong("saved_at_ms"),
            phase = SetupPhase.valueOf(value.getString("phase")),
            failureCode = value.optString("failure_code").ifBlank { null },
            deviceId = value.takeIf { it.has("device_id") }?.getLong("device_id"),
            deviceToken = value.optString("device_token").ifBlank { null },
            // Generation is an opaque server string. In particular, do not coerce old numeric
            // state written by pre-C1 builds into a current authority claim.
            enrollmentGeneration = (value.opt("enrollment_generation") as? String)?.ifBlank { null },
            deviceTokenFingerprint = value.optString("device_token_fingerprint").ifBlank { null },
            policyRevision = value.takeIf { it.has("policy_revision") }?.getLong("policy_revision"),
            mandatoryControl = value.optString("mandatory_control").ifBlank { null },
        )
    } catch (_: java.io.FileNotFoundException) {
        null
    } catch (_: Exception) {
        SetupDiagnostics.record(context, "setup_state_unreadable")
        null
    }

    @Synchronized
    fun write(context: Context, operation: SetupOperation) {
        try {
            val out = setupFile(context).startWrite()
            try {
                val json = JSONObject()
                    .put("server_url", operation.serverUrl)
                    .put("enrollment_code", operation.enrollmentCode)
                    .put("tailscale_auth_key", operation.tailscaleAuthKey)
                    .put("recovery_proof", operation.recoveryProof)
                    .put("saved_at_ms", operation.savedAtMs)
                    .put("phase", operation.phase.name)
                    .putOpt("failure_code", operation.failureCode)
                    .putOpt("device_id", operation.deviceId)
                    .putOpt("device_token", operation.deviceToken)
                    .putOpt("enrollment_generation", operation.enrollmentGeneration)
                    .putOpt("device_token_fingerprint", operation.deviceTokenFingerprint)
                    .putOpt("policy_revision", operation.policyRevision)
                    .putOpt("mandatory_control", operation.mandatoryControl)
                out.write(json.toString().toByteArray(Charsets.UTF_8))
                setupFile(context).finishWrite(out)
            } catch (e: Exception) {
                setupFile(context).failWrite(out)
                throw e
            }
        } catch (_: IOException) {
            SetupDiagnostics.record(context, "setup_state_write_failed")
        }
    }
}

/** Read-only projection for setup/recovery UI (prompt 10 integration seam). */
fun setupReadiness(context: Context): SetupReadiness {
    val operation = SetupStore.read(context) ?: return SetupReadiness(
        SetupPhase.RECOVERY, SetupAction.SCAN_NEW_QR, false, failedControl = "missing_bootstrap",
    )
    if (operation.phase == SetupPhase.READY && !hasDurableSetupHandoff(context)) {
        return SetupLifecycle.failed(operation, "ready_authority_invalid").readiness()
    }
    return operation.readiness()
}

/**
 * Current local authority for sibling runtime consumers (06/07/08).
 *
 * The pair is `(canonicalHttpsOrigin, opaqueEnrollmentGeneration)`. It never contains a bearer
 * token. A value is available only after a verified READY transition, while this package remains
 * Device Owner and the currently stored bearer still matches the enrolled operation's fingerprint.
 */
fun currentSetupAuthority(context: Context): Pair<String, String>? {
    val operation = SetupStore.read(context) ?: return null
    val credentials = BootState.credentials(context) ?: return null
    val owner = context.getSystemService(DevicePolicyManager::class.java)
        .isDeviceOwnerApp(context.packageName)
    if (!SetupLifecycle.hasVerifiedReadyAuthority(
            operation, owner, credentials.serverUrl, credentials.deviceToken,
            credentials.enrollmentGeneration,
        )
    ) return null
    return operation.serverUrl to operation.enrollmentGeneration!!
}

/** An enrolled Device Owner may repair its own pinned launcher before ordinary installs open. */
internal fun launcherUpdateAuthority(context: Context): Pair<String, String>? {
    currentSetupAuthority(context)?.let { return it }
    if (!androidSetupComplete(context) ||
        !context.getSystemService(DevicePolicyManager::class.java).isDeviceOwnerApp(context.packageName)
    ) return null
    val operation = SetupStore.read(context) ?: return null
    val generation = operation.enrollmentGeneration ?: return null
    val live = BootState.credentials(context) ?: return null
    if (!SetupLifecycle.hasDurableHandoff(operation) ||
        operation.deviceToken == null || live.deviceToken != operation.deviceToken ||
        live.enrollmentGeneration != generation ||
        SetupLifecycle.canonicalHttpsOrigin(live.serverUrl) != operation.serverUrl
    ) return null
    return operation.serverUrl to generation
}

fun rememberProvisioningExtras(context: Context, bundle: PersistableBundle?) {
    val extras = ProvisioningExtras.fromAdminExtrasBundle(bundle) ?: return
    val operation = SetupLifecycle.bootstrap(
        extras.serverUrl, extras.enrollmentCode, extras.tailscaleAuthKey, System.currentTimeMillis(),
    )
    if (operation == null) {
        SetupDiagnostics.record(context, "invalid_bootstrap")
        return
    }
    persistProvisioningOperation(context, operation, replaceCompletedAuthority = false)
}

/** In-app QR callers use this after parser validation. */
suspend fun applyProvisioningExtras(context: Context, extras: ProvisioningExtras): Result<Unit> {
    val operation = SetupLifecycle.bootstrap(
        extras.serverUrl, extras.enrollmentCode, extras.tailscaleAuthKey, System.currentTimeMillis(),
    ) ?: return Result.failure(IllegalArgumentException("invalid setup handoff"))
    return provisioningMutex.withLock {
        persistProvisioningOperation(context, operation, replaceCompletedAuthority = true)
        reconcileProvisioningLocked(context.applicationContext)
    }
}

/** Native callback replays cannot replace READY; an explicit in-app scan may. */
private fun persistProvisioningOperation(
    context: Context,
    replacement: SetupOperation,
    replaceCompletedAuthority: Boolean,
) = synchronized(SetupStore) {
    val existing = SetupStore.read(context)
    if (existing?.phase == SetupPhase.READY && !replaceCompletedAuthority) return@synchronized
    if (existing?.serverUrl == replacement.serverUrl && existing.enrollmentCode == replacement.enrollmentCode) return@synchronized
    SetupStore.write(context, replacement)
}

/**
 * True only for a fully persisted, structurally valid handoff. READY additionally needs the
 * current Device Owner plus matching origin, bearer and generation; missing/corrupt/orphaned
 * state therefore fails closed.
 */
internal fun hasDurableSetupHandoff(context: Context): Boolean {
    val operation = SetupStore.read(context) ?: return false
    if (!SetupLifecycle.hasDurableHandoff(operation)) return false
    if (operation.phase != SetupPhase.READY) return true
    val credentials = BootState.credentials(context) ?: return false
    val owner = context.getSystemService(DevicePolicyManager::class.java)
        .isDeviceOwnerApp(context.packageName)
    return SetupLifecycle.hasVerifiedReadyAuthority(
        operation, owner, credentials.serverUrl, credentials.deviceToken,
        credentials.enrollmentGeneration,
    )
}

/** Candidate runtime entry point for prompt 06: invoke after boot/network restoration. */
@Synchronized
fun reconcileProvisioning(context: Context): Job {
    activeReconciliation?.takeIf { it.isActive }?.let { return it }
    val app = context.applicationContext
    return CoroutineScope(Dispatchers.IO).launch { reconcileProvisioningNow(app) }
        .also { activeReconciliation = it }
}

private suspend fun reconcileProvisioningNow(context: Context): Result<Unit> =
    provisioningMutex.withLock { reconcileProvisioningLocked(context) }

private suspend fun reconcileProvisioningLocked(context: Context): Result<Unit> {
    if (!androidSetupComplete(context)) {
        return Result.failure(IllegalStateException("Android setup is still running"))
    }
    var operation = SetupStore.read(context)
        ?: return Result.failure(IllegalStateException("missing setup handoff"))
    if (operation.phase == SetupPhase.READY) {
        if (hasDurableSetupHandoff(context)) return Result.success(Unit)
        operation = SetupLifecycle.failed(operation, "ready_authority_invalid")
        SetupStore.write(context, operation)
        SetupDiagnostics.record(context, "ready_authority_invalid")
        return Result.failure(IllegalStateException("completed setup authority is invalid"))
    }
    if (!SetupLifecycle.hasDurableHandoff(operation)) {
        operation = SetupLifecycle.failed(operation, "invalid_bootstrap")
        SetupStore.write(context, operation)
        SetupDiagnostics.record(context, "invalid_bootstrap")
        return Result.failure(IllegalStateException("invalid setup handoff"))
    }
    if (SetupLifecycle.expired(operation, System.currentTimeMillis()) && operation.deviceToken == null) {
        operation = SetupLifecycle.failed(operation, "bootstrap_expired")
        SetupStore.write(context, operation)
        SetupDiagnostics.record(context, "bootstrap_expired")
        return Result.failure(IllegalStateException("bootstrap expired"))
    }
    val owner = context.getSystemService(DevicePolicyManager::class.java)
        .isDeviceOwnerApp(context.packageName)
    if (!owner) {
        SetupStore.write(context, operation.copy(phase = SetupPhase.WAITING_FOR_OWNER))
        SetupDiagnostics.record(context, "waiting_for_device_owner")
        return Result.failure(IllegalStateException("not device owner"))
    }
    if (operation.deviceToken == null) {
        operation = operation.copy(phase = SetupPhase.ENROLLING, failureCode = null)
        SetupStore.write(context, operation)
        val mdm = LauncherPreferences.mdm()
        mdm.serverUrl(operation.serverUrl)
        if (operation.tailscaleAuthKey.isNotBlank()) mdm.tailscaleAuthKey(operation.tailscaleAuthKey)
        try {
            // Private transport is optional: connection failure must not make ordinary HTTPS
            // impossible. createMdmApi selects tsnet only if it is actually available.
            if (operation.tailscaleAuthKey.isNotBlank()) TsnetClient.connectFromPreferences(context)
            val response = createMdmApi(operation.serverUrl).enroll(
                EnrollRequest(operation.enrollmentCode, operation.recoveryProof),
            )
            val body = response.body()
            if (!response.isSuccessful || body == null) {
                val code = if (response.code() in listOf(400, 401, 403, 404, 410)) "enrollment_rejected" else "enrollment_server_error"
                operation = SetupLifecycle.failed(operation, code)
                SetupStore.write(context, operation)
                SetupDiagnostics.record(context, code)
                return Result.failure(EnrollmentHttpError(response.code()))
            }
            // Persist issued bearer evidence before preferences; a restart can repeat this exact
            // idempotent request using recovery_proof if it dies between either durable write.
            operation = SetupLifecycle.enrollmentAccepted(operation, body.deviceId, body.deviceToken, body.enrollmentGeneration)
            SetupStore.write(context, operation)
            mdm.deviceToken(body.deviceToken)
            mdm.enrolled(true)
            BootState.mirror(context)
            BootState.recordEnrollmentGeneration(context, body.enrollmentGeneration)
            startListenerAfterEnrollment(context)
        } catch (e: Exception) {
            SetupStore.write(context, SetupLifecycle.failed(operation, "enrollment_network"))
            SetupDiagnostics.record(context, "enrollment_network")
            return Result.failure(e)
        }
    } else if (!LauncherPreferences.mdm().enrolled()) {
        LauncherPreferences.mdm().deviceToken(operation.deviceToken)
        LauncherPreferences.mdm().enrolled(true)
        BootState.mirror(context)
        BootState.recordEnrollmentGeneration(context, operation.enrollmentGeneration)
    }

    SetupStore.write(context, operation.copy(phase = SetupPhase.FETCHING_INITIAL_POLICY, failureCode = null))
    // On first contact the server can withhold an empty allowlist until it receives the
    // launcher's capabilities in the status POST at the end of that same sync. Fetch again
    // once, rather than canceling Android's provisioning wizard after a successful check-in.
    var reason = "policy_cache_unavailable"
    val reportFailure: (String) -> Unit = { reason = it }
    val policyFetched = performMdmSync(context, reportFailure) || performMdmSync(context, reportFailure)
    if (!policyFetched || cachedPolicy() == null) {
        if (policyFetched) reason = "policy_cache_unavailable"
        SetupStore.write(context, SetupLifecycle.failed(operation, "initial_policy_unavailable", reason))
        SetupDiagnostics.record(context, reason)
        return Result.failure(IllegalStateException("initial policy unavailable"))
    }
    return completeMandatorySetup(context, cachedPolicy())
}

/** Finishes a fresh-policy setup attempt only after observed control, owner, and HOME evidence. */
private fun completeMandatorySetup(context: Context, acceptedPolicy: PolicyResponse?): Result<Unit> {
    var operation = SetupStore.read(context)
        ?: return Result.failure(IllegalStateException("setup operation missing"))
    if (operation.phase == SetupPhase.RECOVERY) {
        return Result.failure(IllegalStateException("mandatory control was refused"))
    }
    val policy = acceptedPolicy ?: run {
        SetupDiagnostics.record(context, "initial_policy_unavailable")
        return Result.failure(IllegalStateException("accepted policy missing"))
    }
    if (policy.policyState == "setup_required") {
        operation = operation.copy(
            phase = SetupPhase.APPLYING_MANDATORY_CONTROLS,
            failureCode = null,
            mandatoryControl = "server_setup_required",
        )
        SetupStore.write(context, operation)
        SetupDiagnostics.record(context, "server_setup_required")
        return Result.failure(IllegalStateException("server still requires setup"))
    }
    val mandatoryFailure = AppEnforcer.mandatorySetupFailure(context, policy) ?: operation.mandatoryControl
    if (mandatoryFailure != null) {
        operation = operation.copy(
            phase = SetupPhase.APPLYING_MANDATORY_CONTROLS,
            failureCode = null,
            mandatoryControl = mandatoryFailure,
        )
        SetupStore.write(context, operation)
        SetupDiagnostics.record(context, "mandatory_control_refused")
        return Result.failure(IllegalStateException("mandatory control was not observed"))
    }
    // AppEnforcer ran inside performMdmSync against the freshly fetched policy. Re-check owner
    // afterwards so a stale preference can never convert an unmanaged launcher into READY.
    if (!context.getSystemService(DevicePolicyManager::class.java).isDeviceOwnerApp(context.packageName)) {
        SetupStore.write(context, SetupLifecycle.failed(operation, "owner_not_verified"))
        SetupDiagnostics.record(context, "owner_not_verified")
        return Result.failure(IllegalStateException("device owner lost"))
    }
    if (!homeComponentIsUsable(context)) {
        operation = operation.copy(
            phase = SetupPhase.APPLYING_MANDATORY_CONTROLS,
            failureCode = null,
            mandatoryControl = "home_component_unavailable",
        )
        SetupStore.write(context, operation)
        SetupDiagnostics.record(context, "home_component_unavailable")
        return Result.failure(IllegalStateException("home component unavailable"))
    }
    SetupStore.write(
        context,
        SetupLifecycle.readyAfterMandatoryControls(operation, policy.policyRevision),
    )
    BlockedEventLog.refreshAuthority(context)
    SetupDiagnostics.record(context, "setup_ready")
    return Result.success(Unit)
}

private class EnrollmentHttpError(val status: Int) : Exception("HTTP $status")

/**
 * HOME must be an enabled, direct-boot-aware component of this package before setup is READY.
 * We intentionally do not require it to be the *currently selected* default HOME handler: during
 * admin-integrated provisioning the wizard still owns that handoff, so requiring it here creates
 * an unfinishable compliance loop.
 */
private fun homeComponentIsUsable(context: Context): Boolean = try {
    context.packageManager.getActivityInfo(
        ComponentName(context, HomeActivity::class.java),
        PackageManager.MATCH_DIRECT_BOOT_AWARE or PackageManager.MATCH_DIRECT_BOOT_UNAWARE,
    ).let { it.enabled && it.directBootAware }
} catch (_: Exception) {
    false
}

/**
 * Narrow integration seam for policy enforcement (prompt 05). The enforcement owner reports
 * observed mandatory control outcomes here; setup does not infer success from desired policy.
 */
internal fun recordMandatorySetupResult(context: Context, results: List<PermissionResult>) {
    val current = SetupStore.read(context) ?: return
    if (current.phase !in setOf(SetupPhase.FETCHING_INITIAL_POLICY, SetupPhase.APPLYING_MANDATORY_CONTROLS)) return
    if (cachedPolicy()?.policyState == "setup_required") {
        SetupStore.write(
            context,
            current.copy(
                phase = SetupPhase.APPLYING_MANDATORY_CONTROLS,
                failureCode = null,
                mandatoryControl = "server_setup_required",
            ),
        )
        return
    }
    val permissionFailure = results.firstOrNull {
        it.outcome !in setOf("applied", "unchanged", "not_applicable")
    }
    val controlFailure = AppEnforcer.mandatorySetupFailure(context, cachedPolicy())
    val updated = if (permissionFailure == null && controlFailure == null) {
        current.copy(phase = SetupPhase.APPLYING_MANDATORY_CONTROLS, mandatoryControl = null)
    } else {
        current.copy(
            phase = SetupPhase.APPLYING_MANDATORY_CONTROLS,
            failureCode = null,
            mandatoryControl = controlFailure ?: "${permissionFailure!!.packageName}:${permissionFailure.permission}",
        )
    }
    SetupStore.write(context, updated)
    if (permissionFailure != null || controlFailure != null) {
        SetupDiagnostics.record(context, "mandatory_control_refused")
    }
}

/** Native callbacks only persist and request reconciliation; receivers never own unbounded work. */
fun applyNativeProvisioningExtrasOnce(
    context: Context,
    bundle: PersistableBundle?,
    onDone: () -> Unit = {},
) {
    rememberProvisioningExtras(context.applicationContext, bundle)
    reconcileProvisioning(context.applicationContext).invokeOnCompletion { onDone() }
}
