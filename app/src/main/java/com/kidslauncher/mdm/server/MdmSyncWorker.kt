package com.kidslauncher.mdm.server

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.SystemClock
import android.os.Build
import android.util.Log
import com.kidslauncher.mdm.BuildConfig
import com.kidslauncher.mdm.R
import com.kidslauncher.mdm.notifyAppInstallResult
import com.kidslauncher.mdm.notifyAppInstalling
import com.kidslauncher.mdm.server.dto.CommandResultRequest
import com.kidslauncher.mdm.server.dto.DirectDownloadFile
import com.kidslauncher.mdm.server.dto.DirectDownloads
import com.kidslauncher.mdm.server.dto.InstallProgressReport
import com.kidslauncher.mdm.server.dto.InstalledApp
import com.kidslauncher.mdm.server.dto.LocationReport
import com.kidslauncher.mdm.server.dto.PendingCommand
import com.kidslauncher.mdm.server.dto.PolicyResponse
import com.kidslauncher.mdm.server.dto.StatusReportRequest
import com.kidslauncher.mdm.server.dto.TrackedAppUpdate
import com.kidslauncher.mdm.preferences.LauncherPreferences
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import okhttp3.ResponseBody
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.util.Calendar
import kotlin.math.roundToInt

private const val LOG_TAG = "MdmSyncWorker"

// CommandListenerService's periodic timer, its SSE push-nudge handler, and the Settings screen's
// "Sync now" button each independently call performMdmSync with no coordination between them -
// confirmed live that two overlapping calls processing the same pending tracked-app update (most
// often the launcher's own self-update, which is in every device's batch whenever a new build's
// published) race on the shared per-app cache file: one call's AppInstallReceiver cleanup (delete
// on failure) can delete the file a second, still-in-flight call just wrote, or corrupt it
// mid-write - producing exactly the INSTALL_PARSE_FAILED_NO_CERTIFICATES / FileNotFoundException
// failures seen in logcat. withLock (not tryLock-and-skip) so a sync that lands while another's
// already running queues and still completes, rather than silently no-oping - the trade-off is an
// occasional redundant back-to-back sync when two triggers land close together, which is cheap
// compared to a corrupted install.
private val syncMutex = Mutex()
private val installerMutex = Mutex()
private val dnsPolicyMutex = Mutex()
internal fun dnsPolicyIsCurrent(
    expected: BootState.Credentials?,
    current: BootState.Credentials?,
    expectedVersion: String?,
    currentVersion: String?,
): Boolean = expected != null && expected == current &&
    !expectedVersion.isNullOrBlank() && expectedVersion == currentVersion
private val deferredWorkScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
private val deferredWorkLock = Any()
private var deferredWorkerRunning = false
private var pendingDeferredWork: DeferredMdmWork? = null

private data class DeferredMdmWork(
    val policy: PolicyResponse?,
    val authority: InstallAuthorityIdentity,
)

/**
 * Combined heartbeat + policy sync: policy fetch/cache/evaluate, app allowlist + kiosk
 * enforcement, best-effort status report. Shared by [CommandListenerService]'s periodic timer
 * and push-nudge handling, and the Settings screen's "Sync now" dev action, so all three go
 * through the exact same logic.
 *
 * Returns true only if the server was actually reached this cycle (a fresh policy fetch
 * succeeded) - every sub-step below (status report, update check) already fails silently and
 * falls back to cached state on its own, so this is the one signal that reflects whether real
 * network contact happened, for callers like the "Sync now" button that want to tell the user
 * the truth about whether it worked.
 */
suspend fun performMdmSync(context: Context, policyFailure: (String) -> Unit = {}): Boolean = syncMutex.withLock {
    if (!androidSetupComplete(context)) return false
    val mdm = LauncherPreferences.mdm()
    val serverUrl = mdm.serverUrl()
    val deviceToken = mdm.deviceToken()
    if (serverUrl.isNullOrBlank() || deviceToken.isNullOrBlank()) {
        policyFailure("policy_credentials_missing")
        return false
    }
    // Keeps Find My Device's before-first-unlock copy of these two in step - see BootState.
    BootState.mirror(context)

    // The embedded tailnet connection (see CLAUDE.md) is kicked off eagerly from
    // Application.onCreate() - this is a retry-until-connected backstop for whenever that hasn't
    // succeeded yet (no auth key configured at startup, transient failure, ...), so createMdmApi
    // below can pick up TsnetClient's SOCKS5 proxy. No-ops if already connected or no key is set.

    val api = createMdmApi(serverUrl, deviceToken)
    val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
    val admin = ComponentName(context, MdmDeviceAdminReceiver::class.java)

    val fetchedPolicy = fetchPolicy(api, policyFailure)
    // A transport success is not authority to replace the accepted local policy. In particular,
    // never let a corrupt/newer-incompatible response or a revision rollback reopen a device.
    val freshPolicy = fetchedPolicy?.takeIf { acceptFetchedPolicy(it) }
    if (fetchedPolicy != null && freshPolicy == null) policyFailure("policy_authority_rejected")
    if (freshPolicy != null) {
        if(!freshPolicy.googlePlayCompatibility && ParentGoogleSetup.isActive()) ParentGoogleSetup.close(context)
        BootState.prefs(context).edit().putInt("speakerMax", freshPolicy.speakerMax)
            .putInt("wiredMax", freshPolicy.wiredMax).putInt("bluetoothMax", freshPolicy.bluetoothMax).apply()
        MediaVolume.evaluate(context)
        // Real server contact just succeeded - the offline override's whole job (bridging the gap
        // until the device can hear from the server again) is done, so let real policy reassert
        // immediately rather than waiting out the rest of its time window.
        OfflineOverride.clear()
        // Cache the hash+salt into their own preference slots (not just inside the serialized
        // kid_mode_policy blob) - this is what lets OfflineOverride verify a locally-entered PIN
        // with zero network at all, which is the entire point of the offline failsafe.
        mdm.overridePinHash(freshPolicy.overridePinHash)
        mdm.overridePinSalt(freshPolicy.overridePinSalt)
        // KidVpnService reads this cached value directly (it never talks to the network itself for
        // policy) - see DnsFilterEngine.resolveUpstream.
        mdm.dnsUpstreamProvider(freshPolicy.dnsUpstreamProvider)
        // DNS is an independent enforcement control, not an application install.
        // A failed setup control must not strand an enrolled device on a stale list.
        val credentials = BootState.credentials(context)
        deferredWorkScope.launch {
            dnsPolicyMutex.withLock {
                fun stillCurrent() = dnsPolicyIsCurrent(
                    credentials, BootState.credentials(context),
                    freshPolicy.dnsFilterVersion, cachedPolicy()?.dnsFilterVersion,
                )
                if (stillCurrent()) {
                    DnsFilterEngine.refreshIfNeeded(context, api, freshPolicy.dnsFilterVersion, ::stillCurrent)
                }
            }
        }
        // Only ever dispatched off a genuinely fresh fetch, never the cached fallback below - the
        // cached policy blob can still hold a `pendingCommand` from a past cycle that's already
        // been delivered and consumed server-side, and replaying it from cache while offline would
        // re-run an old command (harmless for ring, not for lock/wipe).
        dispatchPendingCommand(context, api, dpm, admin, freshPolicy.pendingCommand)
        // Same "only off a genuinely fresh fetch" reasoning as the pending-command dispatch above -
        // the server clears an entry once a status report confirms the package is gone, so acting
        // on a stale cached list while offline would just be redundant, not actively harmful, but
        // there's no reason to.
        // Do not change the package set while Android's own setup flow is still active. The
        // server retains these entries until a later, post-wizard sync confirms convergence.
        if (androidSetupComplete(context)) {
            freshPolicy.packagesToUninstall.forEach { AppInstaller.uninstallSilently(context, it) }
        }
    }
    val policy = freshPolicy ?: cachedPolicy()

    val reason = if (OfflineOverride.isActive() || mdm.restrictionsPaused()) LockReason.NONE else {
        KidModeEnforcer.evaluate(policy, Calendar.getInstance())
    }
    mdm.lockReason(reason)

    val permissionResults = AppEnforcer.apply(context, policy)
    // Provisioning's ready gate consumes observed enforcement outcomes through this narrow seam.
    // No-op for normally-running devices with no setup operation.
    if (freshPolicy != null) recordMandatorySetupResult(context, permissionResults)
    val enforcementControls = AppEnforcer.lastControlResults()
    val desiredLockTaskPackages = AppEnforcer.lastDesiredLockTaskPackages()
    val observedLockTaskMode = AppEnforcer.observedLockTaskMode(context)
    val controlFailures = permissionResults
        .filter { permissionOutcomeBlocksCompliance(it.outcome) }
        .map { com.kidslauncher.mdm.server.dto.ControlFailure("${it.packageName}:${it.permission}",
            "requested=${it.state} outcome=${it.outcome} ${it.detail}".take(500)) }
        .toMutableList()
    enforcementControls
        .filter { it.outcome !in setOf("applied", "unchanged", "not_applicable") }
        .forEach { controlFailures += com.kidslauncher.mdm.server.dto.ControlFailure(
            it.control, "desired=${it.desired}, observed=${it.observed ?: "unavailable"} ${it.detail.orEmpty()}".take(500),
        ) }
    val kioskConverged = if (desiredLockTaskPackages.isEmpty()) {
        observedLockTaskMode == "none"
    } else {
        observedLockTaskMode == "locked"
    }
    if (!kioskConverged) {
        controlFailures += com.kidslauncher.mdm.server.dto.ControlFailure(
            "lock_task_mode",
            "desired=${if (desiredLockTaskPackages.isEmpty()) "none" else "managed"}, observed=$observedLockTaskMode",
        )
    }

    // A `ring`/`locate` command means the admin explicitly wants to know where the device is right
    // now, worth the cost of an active GPS/network fix - every other sync (the background chain,
    // push-triggered syncs, and manual "Sync now") just reads whatever's cached/throttled instead,
    // so location isn't forcing an active fetch (visible location indicator, slower sync) on every
    // single cycle.
    val forceFreshLocation = freshPolicy?.pendingCommand?.command in setOf("ring", "locate")

    // Best-effort - a failed report must never affect the lock decision above.
    try {
        val volume = MediaVolume.evaluate(context)
        val usage = AppGroups.usageReport(context, policy)
        val response = api.sendStatus(
            StatusReportRequest(
                googlePlayCompatibility = policy?.googlePlayCompatibility,
                googlePlayContainment = AppEnforcer.verifiedGoogleContainment(context,policy),
                networkUsage = try { NetworkMeter.snapshot(context) } catch (e: RuntimeException) {
                    Log.w(LOG_TAG, "Network usage report unavailable", e)
                    null
                },
                mediaVolume = volume.percent,
                mediaOutput = volume.output,
                volumeEnforcement = volume.status,
                lockReason = reason.name,
                kioskEngaged = observedLockTaskMode in setOf("locked", "pinned"),
                installedApps = collectInstalledApps(context, usage),
                onlineWipeV1 = dpm.isDeviceOwnerApp(context.packageName),
                launcherPolicyV2 = true,
                appVersion = BuildConfig.VERSION_NAME,
                appVersionCode = BuildConfig.VERSION_CODE,
                dnsForwardingStatus = KidVpnService.forwardingStatus(),
                offlineOverrideUsed = mdm.offlineOverrideUsedPendingReport(),
                // A status heartbeat is still useful to the coordinator during setup, but a
                // location read can turn on Android's visible privacy indicator. Keep the wizard
                // free of management side effects; normal reporting resumes after it completes.
                location = if (androidSetupComplete(context)) {
                    currentLocationReport(context, dpm, admin, forceFreshLocation)
                } else {
                    null
                },
                usageAccessGranted = AppGroups.hasUsageAccess(context),
                usageAccessState = if (AppGroups.hasUsageAccess(context)) "available" else "unavailable",
                usageAccounting = "usage_events_foreground_best_effort",
                appGroupUsage = usage.reports,
                permissionResults = permissionResults,
                enforcementControls = enforcementControls,
                desiredLockTaskPackages = desiredLockTaskPackages,
                observedLockTaskMode = observedLockTaskMode,
                sdkInt = Build.VERSION.SDK_INT,
                abiList = Build.SUPPORTED_ABIS.toList(),
                buildFingerprint = Build.FINGERPRINT,
                // A desired revision becomes applied only after every mandatory control reports a
                // converged result; failures remain explicit rather than producing a false green.
                // Setup policies may intentionally withhold normal controls; never acknowledge
                // their revision as applied before the provisioning state is explicitly active.
                lastAppliedPolicyRevision = freshPolicy?.policyRevision?.takeIf {
                    freshPolicy.policyState == "active" && controlFailures.isEmpty()
                },
                controlFailures = controlFailures,
            )
        )
        if (!response.isSuccessful) {
            Log.w(LOG_TAG, "Status report rejected: HTTP ${response.code()}")
        } else {
            // Clear only after the server accepts the report.
            mdm.offlineOverrideUsedPendingReport(false)
        }
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        Log.w(LOG_TAG, "Status report failed", e)
    }

    // Large APK transfers, DNS-list parsing and telemetry are deliberately detached from the
    // short control path above. A policy/command wake must never wait behind them.
    requestDeferredMdmWork(context.applicationContext, freshPolicy, serverUrl)

    return freshPolicy != null
}

/** One coalesced bulk lane. It cannot hold [syncMutex] or create one queued coroutine per wake. */
private fun requestDeferredMdmWork(
    context: Context,
    policy: PolicyResponse?,
    serverUrl: String,
) {
    val authority = currentInstallAuthorityIdentity(context, serverUrl, launcherOnly = true) ?: return
    val launchWorker = synchronized(deferredWorkLock) {
        // Keep only the newest accepted policy/authority. A same-origin re-enrollment therefore
        // replaces, rather than queues behind, work authenticated for the old generation.
        pendingDeferredWork = DeferredMdmWork(policy, authority)
        if (deferredWorkerRunning) false else {
            deferredWorkerRunning = true
            true
        }
    }
    if (launchWorker) deferredWorkScope.launch {
        try {
            while (true) {
                val work = synchronized(deferredWorkLock) {
                    pendingDeferredWork?.also { pendingDeferredWork = null }.also {
                        if (it == null) deferredWorkerRunning = false
                    }
                } ?: return@launch
                try {
                    performDeferredMdmWork(context, work)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(LOG_TAG, "Deferred MDM work failed", e)
                }
            }
        } finally {
            synchronized(deferredWorkLock) {
                // The normal empty-queue exit clears this while holding the same lock, closing
                // the race where a new wake could otherwise strand pending work behind us.
                if (deferredWorkerRunning) deferredWorkerRunning = false
            }
        }
    }
}

private suspend fun performDeferredMdmWork(context: Context, work: DeferredMdmWork) {
    // This lane installs tracked apps. A worker queued just before (or during) native
    // provisioning must not outlive the setup gate and mutate the device under the wizard.
    if (!androidSetupComplete(context)) return
    if (work.policy == null || currentInstallAuthorityIdentity(context, work.authority.canonicalServer) == null) {
        val api = currentApiForAuthority(context, work.authority, launcherOnly = true)?.api ?: return
        checkForTrackedAppUpdates(context, api, work.authority, launcherOnly = true)
        return
    }
    // A queued wake is inert after re-enrollment, even when the server origin did not change.
    if (currentInstallAuthorityIdentity(context, work.authority.canonicalServer) != work.authority) return
    // Parent evidence is latency-sensitive and must not sit behind APK transfers.
    reportParentEvents(context, work.authority)
    val api = currentApiForAuthority(context, work.authority)?.api ?: return
    if (currentInstallAuthorityIdentity(context, work.authority.canonicalServer) != work.authority) return
    checkForTrackedAppUpdates(context, api, work.authority)
}

private data class AuthorizedMdmApi(val api: MdmApi, val serverUrl: String)

/** Reads a fresh bearer only while it still belongs to [authority]. */
private fun currentApiForAuthority(
    context: Context,
    authority: InstallAuthorityIdentity,
    launcherOnly: Boolean = false,
): AuthorizedMdmApi? {
    val credentials = BootState.credentials(context) ?: return null
    if (currentInstallAuthorityIdentity(context, credentials.serverUrl, launcherOnly) != authority) return null
    return AuthorizedMdmApi(createMdmApi(credentials.serverUrl, credentials.deviceToken), credentials.serverUrl)
}

/** Drains whatever [KidVpnService] has queued via [BlockedEventLog] since the last successful
 * report - best-effort, same as the status report above; only clears the queue once the server
 * call actually succeeds, so a failed report doesn't silently lose events. */
private suspend fun reportParentEvents(context: Context, authority: InstallAuthorityIdentity) {
    val snapshotApi = currentApiForAuthority(context, authority) ?: return
    val batch = BlockedEventLog.snapshot(context, snapshotApi.serverUrl) ?: return
    if (batch.events.isEmpty()) return
    if (batch.identity != QueueIdentity(authority.canonicalServer, authority.enrollmentGeneration)) return
    // Re-read both authority and bearer after snapshotting, so a re-enrollment cannot post a new
    // generation's batch using a stale token captured by an earlier sync.
    val dispatchApi = currentApiForAuthority(context, authority) ?: return
    try {
        val response = dispatchApi.api.sendParentEvents(
            com.kidslauncher.mdm.server.dto.ParentEventBatch(batch.events),
        )
        if (response.isSuccessful) {
            val result = response.body() ?: return
            BlockedEventLog.applyResult(
                context, batch.identity, batch.events.mapTo(HashSet()) { it.eventId },
                result.acceptedEventIds.toSet(), result.rejectedEvents,
            )
        } else {
            Log.w(LOG_TAG, "Parent event report failed: HTTP ${response.code()}")
        }
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        Log.w(LOG_TAG, "Parent event report failed", e)
    }
}

/**
 * Find My Device's remote-command dispatch - ring/stop_ring/lock/wipe, or `locate` (a no-op here;
 * a location reading is already attached to every status report regardless, via
 * [currentLocationReport] below, so `locate` exists purely as a way for the admin site to nudge an
 * out-of-cycle report sooner, not a distinct on-device action). No result is ever reported for
 * `wipe` - the device is gone by the time it would report back.
 */
internal suspend fun dispatchPendingCommand(
    context: Context,
    api: MdmApi,
    dpm: DevicePolicyManager,
    admin: ComponentName,
    pending: PendingCommand?,
) {
    // Commands can lock/ring the device. Do not let a freshly provisioned Device Owner interrupt
    // Android's compliance/setup wizard; the still-pending command is reconsidered next sync.
    if (pending == null || !androidSetupComplete(context) ||
        !dpm.isDeviceOwnerApp(context.packageName)
    ) return
    val credentials = BootState.credentials(context) ?: return
    val server = CommandLedger.canonicalServer(credentials.serverUrl) ?: return
    val generation = credentials.enrollmentGeneration
    val uuid = pending.commandUuid
    if (uuid.isNullOrBlank()) {
        // Restored SQLite ids can collide. Do not perform destructive legacy work.
        if (pending.command !in setOf("ring", "stop_ring", "lock", "locate")) return
        dispatchLegacyCommand(context, api, dpm, admin, pending)
        return
    }
    if (pending.command == "wipe") {
        if (SetupLifecycle.canonicalHttpsOrigin(credentials.serverUrl) == null ||
            generation.isNullOrBlank() || !uuid.matches(Regex("[0-9a-f]{32}"))
        ) return
        val started = android.os.SystemClock.elapsedRealtime()
        val remaining = try {
            api.claimWipe(uuid, generation).body() ?: return
        } catch (_: java.io.IOException) {
            return
        }
        val latest = BootState.credentials(context)
        // Subtract the entire round-trip plus one second for the server's whole-second clock.
        // A lost or stale response cannot be reused; another claim is refused by the server.
        if (latest == credentials && remaining in 2L..120L &&
            android.os.SystemClock.elapsedRealtime() - started < (remaining - 1) * 1000 &&
            dpm.isDeviceOwnerApp(context.packageName)
        ) {
            try {
                dpm.wipeDevice(0)
            } catch (_: SecurityException) {
                Log.w(LOG_TAG, "Android refused the authorized factory reset")
            }
        }
        return
    }
    if (CommandLedger.find(context, server, generation, uuid) != null) {
        retryCommandResults(context, api, server, generation)
        return
    }

    val accepted = CommandLedger.Record(
        server, generation, pending.id, uuid, pending.command, pending.expiresAt, "accepted",
    )
    CommandLedger.put(context, accepted) // durable receipt before any effect
    if (!reportCommandResult(api, pending.id, uuid, "accepted", success = true, message = null)) {
        // The server's phase machine requires receipt first; defer rather than falsely claiming
        // execution or performing an action it may no longer authorize.
        return
    }
    // From here until the terminal write, a process death leaves an honest unknown outcome rather
    // than replaying an action whose effect may already have happened.
    CommandLedger.put(context, accepted.copy(state = "unknown", success = false, message = "interrupted during execution"))

    val (success, message) = when (pending.command) {
        "ring" -> { LocateCommands.ring(context); true to "ringing" }
        "stop_ring" -> { LocateCommands.stopRingAndRestore(context); true to "stopped" }
        "lock" -> LocateCommands.lock(dpm, admin).let { it to if (it) "locked" else "failed to lock" }
        "locate" -> true to "attached to next report"
        else -> MediaVolume.command(context, pending.command)
    }
    CommandLedger.put(
        context,
        accepted.copy(state = if (success) "executed" else "failed", success = success, message = message),
    )
    retryCommandResults(context, api, server, generation)
}

private suspend fun dispatchLegacyCommand(
    context: Context,
    api: MdmApi,
    dpm: DevicePolicyManager,
    admin: ComponentName,
    pending: PendingCommand,
) {
    val (success, message) = when (pending.command) {
        "ring" -> { LocateCommands.ring(context); true to "ringing" }
        "stop_ring" -> { LocateCommands.stopRingAndRestore(context); true to "stopped" }
        "lock" -> LocateCommands.lock(dpm, admin).let { it to if (it) "locked" else "failed to lock" }
        "locate" -> true to "attached to next report"
        else -> false to "unsupported command"
    }
    reportCommandResult(api, pending.id, null, "executed", success, message)
}

private suspend fun retryCommandResults(context: Context, api: MdmApi, server: String, generation: String?) {
    CommandLedger.pendingResults(context, server, generation).forEach { record ->
        val phase = if (record.state == "accepted") "accepted" else "executed"
        if (reportCommandResult(api, record.id, record.uuid, phase, record.success ?: false, record.message)) {
            CommandLedger.put(context, record.copy(state = "reported"))
        }
    }
}

private suspend fun reportCommandResult(
    api: MdmApi,
    commandId: Long,
    commandUuid: String?,
    phase: String,
    success: Boolean,
    message: String?,
): Boolean {
    try {
        val response = api.sendCommandResult(
            CommandResultRequest(commandId, commandUuid, phase, success, message),
        )
        if (!response.isSuccessful) {
            Log.w(LOG_TAG, "Command result rejected for id=$commandId: HTTP ${response.code()}")
            return false
        }
        return true
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        Log.w(LOG_TAG, "Failed to report command result for id=$commandId", e)
        return false
    }
}

internal suspend fun currentLocationReport(
    context: Context,
    dpm: DevicePolicyManager,
    admin: ComponentName,
    forceFresh: Boolean,
): LocationReport? {
    if (!dpm.isDeviceOwnerApp(context.packageName)) return null
    val location = LocateCommands.currentLocation(context, dpm, admin, forceFresh) ?: return null
    return LocationReport(
        latitude = location.latitude,
        longitude = location.longitude,
        accuracyMeters = if (location.hasAccuracy()) location.accuracy else null,
        capturedAt = Instant.ofEpochMilli(location.time).toString(),
    )
}

/**
 * Downloads and silently installs a newer release for every app tracked server-side (see
 * kid-phone-server's `handlers::tracked_apps`) that's actually scoped to this device (or is the
 * launcher itself, see [TrackedAppUpdate.isLauncher] - always included regardless of scoping) -
 * either from a GitHub repo's Releases (e.g. Tailscale) or manually uploaded by an admin. The
 * launcher's own self-update goes through this exact same path now too, since it's just another
 * tracked app server-side - so there's no special-cased launcher-update code here at all. The one
 * real place self-update still differs is [AppInstallReceiver] skipping its cache-file cleanup on
 * success, since installing over yourself risks the process dying before that line runs. One
 * app's failure never affects another's, or the rest of the sync - *except* the launcher's own
 * self-update, which is why it's always processed last (see the reordering below): installing an
 * update over the running app can get this process SIGKILLed the moment [AppInstaller] commits
 * that session, and everything after that point in this function (any other app still queued in
 * this loop, [reportParentEvents] back in [performMdmSync]) would simply never run this cycle.
 * A committed [android.content.pm.PackageInstaller] session is handled by the OS from that point
 * on regardless of whether this process survives, so every other app's install is safe to have
 * already been kicked off first - it isn't reverted just because we don't stick around to see the
 * result.
 */
// Generous for a slow download+install over a poor connection, short enough that a genuinely
// abandoned attempt (process died mid-download, AppInstallReceiver's callback somehow never
// fired) doesn't block retries for long - see TrackedAppUpdateState.recordAttemptStarted's own
// doc comment for the actual bug this guards against.
private const val INSTALL_ATTEMPT_TIMEOUT_MS = 10 * 60 * 1000L

// A release that failed to install once is retried automatically after this window rather than
// being skipped forever - see TrackedAppUpdateState's own doc comment for the incident that
// motivated this (a release stuck failed from the since-fixed overlapping-install race showed zero
// notification and zero server-side visibility indefinitely, since nothing ever cleared
// lastFailedTag short of the upstream release itself changing).
private const val FAILED_RETRY_BACKOFF_MS = 60 * 60 * 1000L

private suspend fun checkForTrackedAppUpdates(context: Context, api: MdmApi, authority: InstallAuthorityIdentity, launcherOnly: Boolean = false): Unit = installerMutex.withLock {
    if (currentInstallAuthorityIdentity(context, authority.canonicalServer, launcherOnly) != authority) return
    val updates = try {
        api.getTrackedAppUpdates().body() ?: return
    } catch (e: Exception) {
        Log.w(LOG_TAG, "Tracked app update check failed", e)
        return
    }

    val (launcherUpdates, otherUpdates) = updates.partition { it.isLauncher }
    AppInstaller.reconcileOwnedOperations(context)
    val state = TrackedAppUpdateState.load()
    for (update in if (launcherOnly) launcherUpdates else otherUpdates + launcherUpdates) {
        if (!update.isLauncher && !update.vpsReplacementAuthorized && update.packageName.let { pkg ->
            vpsReplacementBlocked(context.packageManager, pkg)
        } == true) {
            Log.i(LOG_TAG, "Withholding VPS replacement of ${update.packageName}: Play-managed or source unreadable")
            continue
        }
        val releaseId = update.releaseId
        if (releaseId.isNullOrBlank()) {
            Log.w(LOG_TAG, "Skipping ${update.name}: legacy update has no immutable release_id")
            continue
        }
        val manifest = try {
            val response = api.getVerifiedReleaseManifest(update.id, releaseId)
            if (!response.isSuccessful || response.body() == null) {
                reportInstallFailure(api, update.id, "Release manifest unavailable (HTTP ${response.code()})")
            }
            response.body()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Skipping ${update.name}: release manifest unavailable", e)
            reportInstallFailure(api, update.id, "Could not retrieve release manifest")
            null
        } ?: continue
        if (update.isLauncher && (manifest.packageName != context.packageName ||
                manifest.versionCode <= BuildConfig.VERSION_CODE ||
                !manifest.signerSha256.equals(PRODUCTION_LAUNCHER_SIGNER_SHA256, true))) continue
        val verifiedRelease = VerifiedRelease(
            vpsReplacementAuthorized = manifest.vpsReplacementAuthorized,
            releaseId = manifest.releaseId,
            packageName = manifest.packageName,
            versionCode = manifest.versionCode,
            signerSha256 = manifest.signerSha256,
            minSdk = manifest.minSdk,
            supportedAbis = manifest.nativeAbis.toSet(),
            files = manifest.files.map { VerifiedReleaseFile(it.role, it.name, it.size, it.sha256) },
        )
        if (manifest.releaseId != releaseId || manifest.files.firstOrNull()?.role != "base" ||
            manifest.files.any { it.url.isBlank() } ||
            !verifiedRelease.isComplete()
        ) {
            Log.w(LOG_TAG, "Skipping ${update.name}: incomplete immutable release manifest")
            reportInstallFailure(api, update.id, "Release manifest incomplete or inconsistent")
            continue
        }
        val key = update.id.toString()
        val known = state[key]
        when (known?.operation?.state) {
            InstallOperationState.DOWNLOADING,
            InstallOperationState.VERIFIED,
            InstallOperationState.COMMITTING,
            InstallOperationState.NEEDS_PARENT_ACTION,
            InstallOperationState.QUARANTINED -> {
                Log.i(LOG_TAG, "Skipping ${update.name}: owned operation is ${known.operation.state}")
                continue
            }
            else -> Unit
        }
        if (releaseId == known?.lastInstalledReleaseId && installedMatches(context, verifiedRelease.packageName,
                verifiedRelease.versionCode, verifiedRelease.signerSha256)) {
            continue
        }
        val failedAt = known?.lastFailedAtMs
        if (releaseId == known?.lastFailedReleaseId &&
            failedAt != null &&
            System.currentTimeMillis() - failedAt < FAILED_RETRY_BACKOFF_MS
        ) {
            continue
        }
        val attemptStartedAt = known?.attemptStartedAtMs
        if (attemptStartedAt != null &&
            System.currentTimeMillis() - attemptStartedAt < INSTALL_ATTEMPT_TIMEOUT_MS
        ) {
            // A previous cycle already started this app's download+install and it hasn't resolved
            // yet (installSilently's commit() returns long before the real result arrives) - don't
            // fire a second, overlapping attempt for the same target. Confirmed live: checking a
            // second app while the first was still installing caused the first to restart from
            // this exact redundant re-attempt, and the second app's own attempt never completed.
            Log.i(LOG_TAG, "Skipping ${update.name} - an install attempt is already in flight")
            continue
        }

        TrackedAppUpdateState.recordAttemptStarted(context, key)
        // Shown for the whole download+install span, not just the install step - cancelled by
        // AppInstallReceiver once the real PackageInstaller result comes back, or explicitly here
        // on a download failure (AppInstallReceiver never runs in that case, since installSilently
        // is never reached).
        notifyAppInstalling(context, update.id, update.name)
        var attemptDirectory: File? = null
        var retainArtifacts = false
        try {
            // Unique per attempt (not just per app id) - defense in depth alongside the syncMutex
            // above: even a future caller that bypasses the mutex can't have two downloads corrupt
            // or delete each other's file if they never share a path. context.cacheDir is
            // OS-reclaimable under storage pressure, so a launcher self-update's file (deliberately
            // left behind on success - see AppInstallReceiver) doesn't need explicit cleanup here.
            val attempt = "tracked_app_${key}_${System.nanoTime()}"
            // The base APK first, then any split APKs (Google Play) - all installed together in
            // one session by installSilently. Progress is reported across all of them combined.
            val urls = manifest.files.map { it.url }
            val directory = File(context.cacheDir, attempt)
            check(directory.mkdir()) { "Could not create install staging directory" }
            attemptDirectory = directory
            val apkFiles = urls.mapIndexed { index, _ ->
                File(directory, if (index == 0) "base.apk" else "split$index.apk")
            }
            val sizes = manifest.files.map { it.size }
            val progress = DownloadProgress(
                context, api, update,
                fileCount = urls.size,
                totalBytes = if (sizes.all { it != null && it > 0 }) sizes.sumOf { it!! } else null,
            )
            // Straight from Google Play / GitHub when the server offers it (v0.25.0+), each file
            // checked against the server's copy; any file that can't be done that way comes from
            // the server instead. See DirectDownloader.
            val direct = directDownloadsFor(api, update, releaseId, urls.size)
            var downloadFailure: String? = null
            for ((index, url) in urls.withIndex()) {
                val directFile = direct?.files?.get(index)
                if (directFile != null &&
                    downloadDirect(
                        directFile, direct.source, apkFiles[index], progress, index,
                        manifest.files[index].size, manifest.files[index].sha256,
                    )
                ) {
                    continue
                }
                progress.setSource(SOURCE_SERVER)
                val response = api.downloadTrackedApp(url)
                val body = response.body()
                if (body == null) {
                    downloadFailure = "Download failed: HTTP ${response.code()} for file ${index + 1} of ${urls.size}"
                    break
                }
                val trustedFile = manifest.files[index]
                if (!copyWithProgressReports(
                        body, apkFiles[index], progress, index, trustedFile.size
                    ) { bytes, digest ->
                        bytes == trustedFile.size && digest.equals(trustedFile.sha256, ignoreCase = true)
                    }
                ) {
                    downloadFailure = "Downloaded file ${index + 1} did not match immutable manifest"
                    break
                }
            }
            if (direct != null) {
                Log.i(LOG_TAG, "${update.name}: download sources ${progress.sourcesUsed}")
            }
            if (downloadFailure != null) {
                apkFiles.forEach { it.delete() }
                notifyAppInstallResult(context, update.id, update.name, success = false)
                TrackedAppUpdateState.clearAttempt(context, key)
                reportInstallFailure(api, update.id, downloadFailure)
                continue
            }
            Log.i(LOG_TAG, "Downloaded ${update.packageName} ${update.releaseTag} (${apkFiles.size} file(s)), installing")
            progress.downloadFinished()
            when (val result = AppInstaller.installSilently(
                context, apkFiles, key, update.name, update.isLauncher, update.releaseTag, verifiedRelease,
                CurrentAssignmentAuthorization(api, update.id, verifiedRelease) {
                    currentInstallAuthorityIdentity(context, authority.canonicalServer, update.isLauncher)?.takeIf { it == authority }
                },
            )) {
                is InstallStartResult.Committing, is InstallStartResult.UnknownCommitted -> retainArtifacts = true
                is InstallStartResult.Failed -> reportInstallFailure(api, update.id, result.reason)
                is InstallStartResult.Ineligible -> reportInstallFailure(api, update.id, result.reason)
            }
            // Deliberately does NOT clear the in-flight marker here - installSilently's commit()
            // is async, so this attempt is still unresolved until AppInstallReceiver's
            // recordInstalled/recordFailed lands (or the timeout above reclaims it if that
            // callback never fires).
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Update check failed for ${update.packageName}", e)
            notifyAppInstallResult(context, update.id, update.name, success = false)
            TrackedAppUpdateState.clearAttempt(context, key)
            reportInstallFailure(api, update.id, "Download failed: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            if (!retainArtifacts) attemptDirectory?.deleteRecursively()
        }
    }
}

/** Binds installer ownership to 04's canonical origin and opaque persisted enrollment generation. */
internal fun currentInstallAuthorityIdentity(
    context: Context,
    configuredServerUrl: String,
    launcherOnly: Boolean = false,
): InstallAuthorityIdentity? =
    installAuthorityIdentity(if (launcherOnly) launcherUpdateAuthority(context) else currentSetupAuthority(context), configuredServerUrl)

private const val SOURCE_SERVER = "server"

/** The server's direct links for [update], or null - older server (404), no direct option, or
 * links that don't line up with this release's [fileCount] files. Never fails the install. */
private suspend fun directDownloadsFor(
    api: MdmApi,
    update: TrackedAppUpdate,
    releaseId: String,
    fileCount: Int,
): DirectDownloads? {
    val links = try {
        api.getDirectDownloads(update.id, releaseId).body()
    } catch (e: Exception) {
        Log.i(LOG_TAG, "No direct download links for ${update.name}", e)
        null
    } ?: return null
    if (links.releaseTag != update.releaseTag || links.releaseId != releaseId || links.files.size != fileCount) {
        Log.i(LOG_TAG, "Direct links for ${update.name} don't match this release, using the server")
        return null
    }
    return links
}

/** Downloads one file straight from its source into [apkFile]. True only if it arrived complete
 * and identical to the server's copy; otherwise [apkFile] is deleted and the caller downloads
 * that file from the server. */
private suspend fun downloadDirect(
    file: DirectDownloadFile,
    source: String,
    apkFile: File,
    progress: DownloadProgress,
    fileIndex: Int,
    maxBytes: Long,
    expectedSha256: String,
): Boolean {
    progress.setSource(source)
    return try {
        val body = DirectDownloader.open(file, source) ?: return false
        val matched = copyWithProgressReports(body, apkFile, progress, fileIndex, maxBytes) { bytes, sha256 ->
            (DirectDownloader.matches(file, bytes, sha256) &&
                bytes == maxBytes && sha256.equals(expectedSha256, ignoreCase = true)).also {
                if (!it) Log.w(LOG_TAG, "Direct download of file ${fileIndex + 1} doesn't match the server's copy ($bytes bytes)")
            }
        }
        if (!matched) {
            apkFile.delete()
            progress.fileFailed()
        }
        matched
    } catch (e: Exception) {
        Log.w(LOG_TAG, "Direct download of file ${fileIndex + 1} failed, using the server", e)
        apkFile.delete()
        progress.fileFailed()
        false
    }
}

/** Best-effort visibility for the admin site - a download-level failure here doesn't mark
 * [TrackedAppUpdateState.recordFailed] (a transient network hiccup should still retry next cycle,
 * see [TrackedAppUpdateState.clearAttempt]'s own doc comment), so this alone is what lets the
 * server show "Install failed" instead of the row just quietly staying "Not installed". */
private suspend fun reportInstallFailure(api: MdmApi, trackedAppId: Long, reason: String) {
    try {
        val response = api.reportInstallProgress(
            InstallProgressReport(trackedAppId, percent = 0, failed = true, message = reason)
        )
        if (!response.isSuccessful) Log.w(LOG_TAG, "Install failure report rejected: HTTP ${response.code()}")
    } catch (e: Exception) {
        Log.w(LOG_TAG, "Failed to report install failure", e)
    }
}

/**
 * Overall progress of one app's download (base APK plus any split APKs), measured in bytes when
 * the server sent every file's size (v0.24.5+), else by file. Drives the "Downloading X - 45% ·
 * about 6 min left" notification (at most once a second) and the reports the parent site's device
 * page shows (every 2%). Reporting is best-effort: a failed report never interrupts the download.
 */
private class DownloadProgress(
    private val context: Context,
    private val api: MdmApi,
    private val update: TrackedAppUpdate,
    private val fileCount: Int,
    private val totalBytes: Long?,
) {
    private var startedAt = SystemClock.elapsedRealtime()
    private var finishedFilesBytes = 0L
    private var lastReportedPercent = -1
    private var lastNotifiedAt = 0L
    private var source: String? = null

    /** Each file's source, in order, for the log - e.g. [google_play, google_play, server]. */
    val sourcesUsed = mutableListOf<String>()

    /** The next file comes from [newSource] - reported straight away when it changes, so the
     * parent site's "from Google Play" / "from this server" is right from the start. */
    fun setSource(newSource: String) {
        if (newSource != source) {
            source = newSource
            lastReportedPercent = -100
            lastNotifiedAt = 0L
            // A fresh time-left estimate - the new source's speed is nothing like the old one's.
            startedAt = SystemClock.elapsedRealtime()
            startPercent = null
        }
    }

    /** Overall percent when the current source started, for its time-left estimate. */
    private var startPercent: Int? = null

    /** The current file's direct download was discarded; it starts over from the server. */
    fun fileFailed() {
        sourcesUsed.add("${source ?: "?"} (failed)")
    }

    suspend fun onProgress(fileIndex: Int, fileBytesRead: Long, fileLength: Long, fileDone: Boolean) {
        val percent = when {
            totalBytes != null ->
                ((finishedFilesBytes + fileBytesRead) * 100 / totalBytes).toInt()
            fileLength > 0 ->
                (fileIndex * 100 + (fileBytesRead * 100 / fileLength).toInt()) / fileCount
            else -> return
        }.coerceIn(0, 99)
        if (startPercent == null) startPercent = percent
        if (fileDone) {
            finishedFilesBytes += fileBytesRead
            sourcesUsed.add(source ?: SOURCE_SERVER)
        }

        val now = SystemClock.elapsedRealtime()
        if (now - lastNotifiedAt >= 1000) {
            lastNotifiedAt = now
            notifyAppInstalling(context, update.id, update.name, percent, withSource(detail(percent, now)))
        }
        if (percent >= lastReportedPercent + 2) {
            lastReportedPercent = percent
            report(percent)
        }
    }

    /** Everything's downloaded and handed to Android - "Installing X…" here, and 100% to the
     * server, which shows "Installing…" from then on. */
    suspend fun downloadFinished() {
        notifyAppInstalling(context, update.id, update.name)
        report(100)
    }

    private fun withSource(detail: String): String {
        val from = when (source) {
            "google_play" -> R.string.download_source_google_play
            "github" -> R.string.download_source_github
            SOURCE_SERVER -> R.string.download_source_server
            else -> return detail
        }
        return context.getString(R.string.notification_app_progress_source, detail, context.getString(from))
    }

    private fun detail(percent: Int, now: Long): String {
        val elapsedSecs = (now - startedAt) / 1000.0
        // From this source's own progress since it started - a switch from a fast direct
        // download to the server (or back) changes the speed completely.
        val gained = percent - (startPercent ?: 0)
        if (percent <= 0 || elapsedSecs < 5 || gained <= 0) return "$percent%"
        val leftSecs = elapsedSecs * (100 - percent) / gained
        val left = if (leftSecs < 60) {
            context.getString(R.string.time_left_under_a_minute)
        } else {
            context.getString(R.string.time_left_minutes, (leftSecs / 60).roundToInt())
        }
        return context.getString(R.string.notification_app_progress_detail, percent, left)
    }

    private suspend fun report(percent: Int) {
        try {
            val response = api.reportInstallProgress(InstallProgressReport(update.id, percent, source = source))
            if (!response.isSuccessful) Log.w(LOG_TAG, "Install progress rejected: HTTP ${response.code()}")
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Failed to report install progress", e)
        }
    }
}

/** Copies [body]'s bytes to [apkFile], feeding [progress] as it goes. Returns the byte count and
 * lowercase hex SHA-256 of what was written, for checking a direct download (see
 * [downloadDirect]). [progress] is only told the file is done if [verify] accepts those. */
private suspend fun copyWithProgressReports(
    body: ResponseBody,
    apkFile: File,
    progress: DownloadProgress,
    fileIndex: Int,
    maxBytes: Long,
    verify: (bytes: Long, sha256: String) -> Boolean = { _, _ -> true },
): Boolean {
    val contentLength = body.contentLength()
    val digest = MessageDigest.getInstance("SHA-256")
    var bytesRead = 0L
    body.byteStream().use { input ->
        apkFile.outputStream().use { output ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                output.write(buffer, 0, read)
                digest.update(buffer, 0, read)
                bytesRead += read
                if (bytesRead > maxBytes) return false
                progress.onProgress(fileIndex, bytesRead, contentLength, fileDone = false)
            }
        }
    }
    val sha256 = digest.digest().joinToString("") { "%02x".format(it) }
    if (!verify(bytesRead, sha256)) return false
    progress.onProgress(fileIndex, bytesRead, contentLength, fileDone = true)
    return true
}

/**
 * Reports {packageName, label} for every app [AppEnforcer] is actually willing to suspend/hide,
 * so the admin site's allowlist checkboxes exactly match what checking one of them can affect -
 * see [controllablePackages] for why this is neither the launcher's own `Application.apps` list
 * (excludes already-hidden apps, a permanent lockout) nor a raw unfiltered PackageManager query
 * (would include core OS packages unsafe to ever suspend).
 */
private fun collectInstalledApps(context: Context, usage: AppGroups.UsageSnapshot): List<InstalledApp> {
    val pm = context.packageManager
    val dangerous = mutableMapOf<String, Boolean>()
    val protected = protectedServicePackages(context)
    val dpm = context.getSystemService(DevicePolicyManager::class.java)
    val admin = ComponentName(context,MdmDeviceAdminReceiver::class.java)
    return (controllablePackages(context, includeUninstalled = true) + protected).distinct()
        .filter { it != context.packageName }
        .mapNotNull { packageName ->
            try {
                // Same MATCH_UNINSTALLED_PACKAGES requirement as controllablePackages() - flags=0
                // throws NameNotFoundException for a hidden package just like it gets silently
                // excluded from getInstalledApplications(0), which would otherwise drop any
                // currently-unchecked app right back out of this report.
                val pkg = pm.getPackageInfo(packageName, PackageManager.MATCH_UNINSTALLED_PACKAGES or PackageManager.GET_PERMISSIONS)
                val info = pkg.applicationInfo ?: return@mapNotNull null
                InstalledApp(
                    installerPackage = runCatching { pm.getInstallSourceInfo(packageName).installingPackageName }.getOrNull(),
                    versionName = pkg.versionName,
                    versionCode = pkg.longVersionCode,
                    observedEnabled = info.enabled,
                    foregroundSeconds = usage.totals?.let { (it[packageName] ?: 0L) / 1000L },
                    usageDay = usage.day,
                    accessRestriction = usage.blocked[packageName]?.let { "app_group:$it" }
                        ?: LauncherPreferences.mdm().lockReason().takeIf { it != LockReason.NONE }?.let { "schedule_or_parent_lock:$it" },
                    packageName = packageName,
                    label = pm.getApplicationLabel(info).toString(),
                    preinstalled = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0,
                    installed = (info.flags and ApplicationInfo.FLAG_INSTALLED) != 0,
                    accessClass = if(packageName in protected) "protected_service" else "optional_app",
                    observedHidden = runCatching { dpm.isApplicationHidden(admin,packageName) }.getOrNull(),
                    observedSuspended = runCatching { pm.isPackageSuspended(packageName) }.getOrNull(),
                    runtimePermissions = pkg.requestedPermissions.orEmpty().filter { permission ->
                        dangerous.getOrPut(permission) {
                            try {
                                pm.getPermissionInfo(permission, 0).protection ==
                                    android.content.pm.PermissionInfo.PROTECTION_DANGEROUS
                            } catch (_: PackageManager.NameNotFoundException) {
                                false
                            }
                        }
                    },
                )
            } catch (e: PackageManager.NameNotFoundException) {
                null
            }
        }
        .distinctBy { it.packageName }
}

private suspend fun fetchPolicy(api: MdmApi, failure: (String) -> Unit): PolicyResponse? {
    return try {
        val response = api.getPolicy()
        if (!response.isSuccessful) {
            failure("policy_http_${response.code()}")
            Log.w(LOG_TAG, "Policy fetch rejected: HTTP ${response.code()}")
            return null
        }
        response.body().also { if (it == null) failure("policy_empty_response") }
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        failure(policyFetchFailure(e))
        Log.w(LOG_TAG, "Policy fetch failed, falling back to cache", e)
        null
    }
}

internal fun policyFetchFailure(error: Exception): String = when (error) {
    is java.net.UnknownHostException -> "policy_dns_failed"
    is javax.net.ssl.SSLException -> "policy_tls_failed"
    is java.io.InterruptedIOException -> "policy_request_timeout"
    is java.net.ConnectException, is java.net.NoRouteToHostException -> "policy_connect_failed"
    is java.io.IOException -> "policy_connection_failed"
    else -> "policy_response_invalid"
}

/**
 * Stores only valid, non-rollback policy. Old servers have no revision/mode capability and keep
 * their historical behavior; once a revision is present, a lower revision can only be reconciled
 * by an explicit re-enrollment/epoch flow, not by silently re-authorizing old access.
 */
private fun acceptFetchedPolicy(policy: PolicyResponse): Boolean {
    if(!validNetworkRules(policy.networkRules)) {
        Log.w(LOG_TAG,"Rejected invalid network rules")
        return false
    }
    if (policy.policyRevision != null && policy.policyRevision < 0) {
        Log.w(LOG_TAG, "Rejected policy with negative revision")
        return false
    }
    if (policy.policyState != null && policy.policyState !in setOf("setup_required", "active")) {
        Log.w(LOG_TAG, "Rejected policy with unknown state ${policy.policyState}")
        return false
    }
    if (policy.appAccessMode != null && policy.appAccessMode !in setOf(
            POLICY_ACCESS_ALLOWLIST, POLICY_ACCESS_UNRESTRICTED,
        )
    ) {
        Log.w(LOG_TAG, "Rejected policy with unknown app access mode ${policy.appAccessMode}")
        return false
    }

    val mdm = LauncherPreferences.mdm()
    val identity = policyAuthorityIdentity(mdm.serverUrl(), mdm.deviceToken())
    val sameAuthority = acceptedPolicyAuthorityIdentity() == identity
    val previous = if (sameAuthority) mdm.kidModePolicy()?.let(::decodeCachedPolicy) else null
    PolicyAuthorityRules.rejection(previous, policy, sameAuthority)?.let { reason ->
        Log.w(LOG_TAG, "Rejected $reason; explicit re-enrollment reconciliation is required")
        return false
    }
    mdm.kidModePolicy(ServerJson.encodeToString(policy))
    saveAcceptedPolicyAuthorityIdentity(identity)
    return true
}

private fun decodeCachedPolicy(json: String): PolicyResponse? {
    return try {
        ServerJson.decodeFromString(json)
    } catch (e: Exception) {
        Log.w(LOG_TAG, "Failed to decode cached policy", e)
        null
    }
}

/**
 * The last policy fetched from the server, straight from the local cache - no network call.
 * Lets a purely-local toggle (e.g. Settings' "pause all restrictions" switch) re-run
 * [AppEnforcer.apply] immediately against the real policy instead of either waiting for the next
 * sync or passing `null` (which [AppEnforcer.apply] would otherwise read as "no restrictions" -
 * correct while the pause is being turned ON, but wrong the moment it's turned back OFF).
 */
fun cachedPolicy(): PolicyResponse? =
    LauncherPreferences.mdm().let { mdm ->
        if (acceptedPolicyAuthorityIdentity() != policyAuthorityIdentity(mdm.serverUrl(), mdm.deviceToken())) {
            null
        } else {
            mdm.kidModePolicy()?.let { decodeCachedPolicy(it) }
        }
    }

/**
 * Re-checks the bedtime/screen-time lock decision against the last-cached policy and the
 * device's own clock - no network call, so it works offline and doesn't wait for the next sync.
 * The home screen and lock screen both call this on a local timer while visible so the schedule
 * engages and releases promptly on both edges, not just whenever a sync happens to land.
 *
 * Whenever the decision flips, the lock-task pinning is re-applied right away too (see
 * [AppEnforcer.applyLockTaskState]) - the lock screen relies on it to keep recents and the
 * notification shade closed, so it can't wait for the next full sync.
 */
fun reevaluateLockReasonFromCache(context: Context) {
    val mdm = LauncherPreferences.mdm()
    val policy = cachedPolicy()
    val reason = if (OfflineOverride.isActive() || mdm.restrictionsPaused()) LockReason.NONE else {
        KidModeEnforcer.evaluate(policy, Calendar.getInstance())
    }
    if (mdm.lockReason() != reason) {
        mdm.lockReason(reason)
        AppEnforcer.applyLockTaskState(context.applicationContext, policy)
    }
}

// The periodic backstop sync used to be driven by a WorkManager OneTimeWorkRequest chain (each
// run rescheduling the next with a 5-minute delay) - confirmed live that this could go
// unexpectedly quiet for hours on an idle phone with the screen off, most likely Android's Doze/
// battery-optimization deferring the underlying JobScheduler dispatch, which WorkManager itself
// isn't exempt from. CommandListenerService already pays the cost of an always-on foreground
// service (exempt from Doze by design, that's the entire point of a foreground service) to hold
// its SSE connection open - it now also drives this periodic sync directly off its own timer
// instead, so there's no second, Doze-vulnerable scheduling mechanism to keep reliable.
