package com.kidslauncher.mdm.server

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.util.Log
import com.kidslauncher.mdm.notifyAppInstallResult
import com.kidslauncher.mdm.preferences.LauncherPreferences
import com.kidslauncher.mdm.server.dto.InstallProgressReport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

private const val LOG_TAG = "AppInstallReceiver"

/**
 * Receives the async result of [AppInstaller.installSilently], for every tracked app including
 * the launcher's own self-update. Manifest-registered (not dynamically) so delivery doesn't
 * depend on this app's process still being alive when the install actually completes - which
 * matters most for self-update: installing an update over the currently-running app can kill/
 * replace the process mid-flight, so on success this deliberately skips deleting the cache file
 * when the installed package is this app itself, rather than risk racing that replacement. Any
 * other package is always safe to clean up immediately regardless of outcome, since this app's
 * own process is never the one being replaced.
 */
class AppInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val status =
            intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        // All files of the install (base + split APKs); older pending intents only carry the base.
        val apkPaths = intent.getStringArrayExtra(APP_INSTALL_ALL_PATHS_EXTRA)?.toList()
            ?: listOfNotNull(intent.getStringExtra(APP_INSTALL_APK_PATH_EXTRA))
        val installKey = intent.getStringExtra(APP_INSTALL_KEY_EXTRA)
        val installName = intent.getStringExtra(APP_INSTALL_NAME_EXTRA) ?: installKey ?: "app"
        val isLauncher = intent.getBooleanExtra(APP_INSTALL_IS_LAUNCHER_EXTRA, false)
        val releaseTag = intent.getStringExtra(APP_INSTALL_RELEASE_TAG_EXTRA)
        val attemptId = intent.getStringExtra(APP_INSTALL_ATTEMPT_ID_EXTRA)
        val expectedPackage = intent.getStringExtra(APP_INSTALL_PACKAGE_NAME_EXTRA)
        val appId = installKey?.toLongOrNull()
        val operation = installKey?.let { TrackedAppUpdateState.operation(context, it) }

        // The PendingIntent is mutable for PackageInstaller's result extras. Its own static
        // extras are therefore untrusted: only a matching persisted operation may mutate state.
        if (operation == null || attemptId == null || operation.attemptId != attemptId ||
            operation.sessionId != intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, operation.sessionId ?: -1) ||
            expectedPackage != operation.packageName
        ) {
            Log.w(LOG_TAG, "Ignoring stale or unowned install callback")
            return
        }
        val currentIdentity = operation.canonicalServer?.let {
            currentInstallAuthorityIdentity(context, it, operation.isLauncher)
        }
        if (currentIdentity == null ||
            currentIdentity.canonicalServer != operation.canonicalServer ||
            currentIdentity.enrollmentGeneration != operation.enrollmentGeneration
        ) {
            TrackedAppUpdateState.updateOperation(context, installKey, attemptId) {
                it.copy(
                    state = InstallOperationState.QUARANTINED,
                    failureReason = "Callback belongs to an unknown enrollment identity",
                )
            }
            Log.w(LOG_TAG, "Quarantined callback for an old or unknown enrollment identity")
            return
        }

        when (status) {
            PackageInstaller.STATUS_SUCCESS -> {
                val installed = installedMatches(context, operation)
                if (!installed) {
                    fail(context, operation, "Android reported success but installed package does not match")
                    return
                }
                Log.i(LOG_TAG, "Installed $installKey successfully (${operation.releaseId})")
                TrackedAppUpdateState.updateOperation(context, installKey, attemptId) {
                    it.copy(state = InstallOperationState.INSTALLED)
                }
                if (releaseTag != null) {
                    TrackedAppUpdateState.recordInstalled(context, installKey, releaseTag, operation.releaseId)
                }
                appId?.let { notifyAppInstallResult(context, it, installName, success = true) }
            }
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                // Shouldn't happen as device owner with USER_ACTION_NOT_REQUIRED, but if it does
                // there's nothing this receiver can silently do about it - just log for
                // visibility rather than leaving the downloaded file behind unexplained. Leaves
                // the "Installing..." notification as-is - this isn't a resolved failure.
                Log.w(LOG_TAG, "Install of $installKey requires parent action: $message")
                TrackedAppUpdateState.updateOperation(context, installKey, attemptId) {
                    it.copy(state = InstallOperationState.NEEDS_PARENT_ACTION, failureReason = message)
                }
                appId?.let { notifyAppInstallResult(context, it, installName, success = false) }
            }
            else -> {
                Log.w(LOG_TAG, "Install of $installKey failed: status=$status message=$message")
                // Remembering the failed tag stops the next sync from re-attempting the exact
                // same doomed install every 2 minutes forever.
                TrackedAppUpdateState.updateOperation(context, installKey, attemptId) {
                    it.copy(state = InstallOperationState.FAILED, failureReason = message)
                }
                if (releaseTag != null) {
                    TrackedAppUpdateState.recordFailed(context, installKey, releaseTag, operation.releaseId)
                }
                appId?.let { notifyAppInstallResult(context, it, installName, success = false) }
                appId?.let {
                    reportInstallFailureToServer(context, it, message ?: "Android install status $status")
                }
            }
        }

        if(isLauncher && status!=PackageInstaller.STATUS_SUCCESS) AppNetworkPolicy.abortReplacement(context)
        // Not deleted on success for the launcher's own self-update: the running process is about
        // to be replaced anyway, and there's a real chance this callback never gets to finish
        // running before that happens. Any other app's file is always safe to clean up
        // immediately. isLauncher comes from the server (TrackedAppUpdate.isLauncher), not a
        // packageName == context.packageName comparison - a tracked app's package name is optional
        // now (see kid-phone-server's tracked_app_add.html) and can't be trusted for this.
        if (status != PackageInstaller.STATUS_SUCCESS || !isLauncher) {
            AppInstaller.deleteArtifacts(context, operation)
        }
    }

    private fun fail(context: Context, operation: InstallOperation, reason: String) {
        if(operation.isLauncher) AppNetworkPolicy.abortReplacement(context)
        TrackedAppUpdateState.updateOperation(context, operation.installKey, operation.attemptId) {
            it.copy(state = InstallOperationState.FAILED, failureReason = reason)
        }
        AppInstaller.deleteArtifacts(context, operation)
    }

    /**
     * Best-effort report so the admin site shows "Install failed" instead of silence - previously
     * a real `PackageInstaller` failure only ever produced a client-local, permanently-sticky
     * "don't retry this release" marker ([TrackedAppUpdateState.recordFailed]) with nothing
     * surfaced server-side, which looked from the admin's side exactly like the request never left
     * the device. `goAsync()` keeps this receiver's process alive long enough for the network call
     * to finish - same reasoning as [MdmDeviceAdminReceiver.onProfileProvisioningComplete].
     */
    private fun reportInstallFailureToServer(context: Context, trackedAppId: Long, reason: String) {
        val mdm = LauncherPreferences.mdm()
        val serverUrl = mdm.serverUrl()
        val deviceToken = mdm.deviceToken()
        if (serverUrl.isNullOrBlank() || deviceToken.isNullOrBlank()) return

        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val response = createMdmApi(serverUrl, deviceToken)
                    .reportInstallProgress(
                        InstallProgressReport(trackedAppId, percent = 0, failed = true, message = reason)
                    )
                if (!response.isSuccessful) {
                    Log.w(LOG_TAG, "Install failure report rejected: HTTP ${response.code()}")
                }
            } catch (e: Exception) {
                Log.w(LOG_TAG, "Failed to report install failure", e)
            } finally {
                pendingResult.finish()
            }
        }
    }
}
