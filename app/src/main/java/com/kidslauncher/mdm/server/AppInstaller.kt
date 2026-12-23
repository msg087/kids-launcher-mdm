package com.kidslauncher.mdm.server

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import java.io.File

private const val LOG_TAG = "AppInstaller"
const val APP_INSTALL_ACTION = "com.kidslauncher.mdm.APP_INSTALL_RESULT"
const val APP_INSTALL_APK_PATH_EXTRA = "apk_path"
/** Every downloaded file of the install (base + split APKs), so [AppInstallReceiver] can delete
 * them all - [APP_INSTALL_APK_PATH_EXTRA] stays the base APK. */
const val APP_INSTALL_ALL_PATHS_EXTRA = "apk_paths"
const val APP_INSTALL_KEY_EXTRA = "install_key"
const val APP_INSTALL_NAME_EXTRA = "install_name"
const val APP_INSTALL_IS_LAUNCHER_EXTRA = "is_launcher"
const val APP_INSTALL_RELEASE_TAG_EXTRA = "release_tag"
const val APP_INSTALL_ATTEMPT_ID_EXTRA = "attempt_id"
const val APP_INSTALL_PACKAGE_NAME_EXTRA = "expected_package_name"
const val APP_UNINSTALL_ACTION = "com.kidslauncher.mdm.APP_UNINSTALL_RESULT"
const val APP_UNINSTALL_PACKAGE_NAME_EXTRA = "package_name"
internal const val PRODUCTION_LAUNCHER_SIGNER_SHA256 =
    "7212a57fc358f304fe775f3b227737355afb3f8a08969685e9fb571e6cbb5d8e"

/** An unreadable existing install source is not permission to overwrite that installation. */
internal fun vpsReplacementBlocked(pm: PackageManager, packageName: String): Boolean {
    val info = try {
        pm.getApplicationInfo(packageName, PackageManager.MATCH_UNINSTALLED_PACKAGES)
    } catch (_: PackageManager.NameNotFoundException) {
        return false
    } catch (_: Exception) {
        return true
    }
    if (info.flags and ApplicationInfo.FLAG_INSTALLED == 0) return false
    return runCatching {
        preservePlayInstallation(pm.getInstallSourceInfo(packageName).installingPackageName)
    }.getOrDefault(true)
}

/**
 * Silently installs a downloaded APK for any tracked app - a third-party app (e.g. Tailscale) or
 * the launcher's own self-update, both go through this exact same function now - via Device
 * Owner's [PackageInstaller] privilege. [PackageInstaller.SessionParams.MODE_FULL_INSTALL]
 * determines install-vs-update purely from the APK's own embedded package name, so no special
 * handling is needed either way at this layer; the one place self-update genuinely differs is
 * [AppInstallReceiver] skipping its cache-file cleanup on success, since installing over yourself
 * risks the process dying before that line gets to run - see [isLauncher].
 */
object AppInstaller {
    internal fun deleteArtifacts(context: Context, operation: InstallOperation) {
        operation.artifactPaths.map(::File).forEach { file ->
            file.delete()
            val directory = file.parentFile
            if (directory?.parentFile == context.cacheDir && directory.name.startsWith("tracked_app_")) {
                directory.delete() // Only removes an empty per-attempt directory; legacy files are flat.
            }
        }
    }
    /** Reconciles durable ownership after a process restart; committed sessions are never timed out. */
    fun reconcileOwnedOperations(context: Context) {
        val liveSessions = context.packageManager.packageInstaller.mySessions.map { it.sessionId }.toSet()
        TrackedAppUpdateState.load().forEach { (key, state) ->
            val operation = state.operation ?: return@forEach
            // Called under the same mutex as staging. Commit intent is persisted before
            // commit(), so these earlier states cannot be awaiting an installer callback.
            if (operation.state == InstallOperationState.DOWNLOADING || operation.state == InstallOperationState.VERIFIED) {
                if (operation.sessionId in liveSessions) {
                    context.packageManager.packageInstaller.abandonSession(requireNotNull(operation.sessionId))
                }
                deleteArtifacts(context, operation)
                TrackedAppUpdateState.updateOperation(context, key, operation.attemptId) {
                    it.copy(state = InstallOperationState.FAILED, failureReason = "Interrupted before commit")
                }
                TrackedAppUpdateState.clearAttempt(context, key)
                return@forEach
            }
            if (operation.state == InstallOperationState.INSTALLED) {
                // Self-update callbacks may be killed before cleanup. Retain only until the next
                // durable reconciliation, then remove owned bytes; never use arbitrary callback
                // paths as cleanup input.
                deleteArtifacts(context, operation)
                TrackedAppUpdateState.updateOperation(context, key, operation.attemptId) {
                    it.copy(artifactPaths = emptyList())
                }
                return@forEach
            }
            if (operation.state != InstallOperationState.COMMITTING) return@forEach
            if (operation.sessionId in liveSessions) return@forEach
            val currentIdentity = operation.canonicalServer?.let {
                currentInstallAuthorityIdentity(context, it, operation.isLauncher)
            }
            if (currentIdentity == null ||
                currentIdentity.canonicalServer != operation.canonicalServer ||
                currentIdentity.enrollmentGeneration != operation.enrollmentGeneration
            ) {
                TrackedAppUpdateState.updateOperation(context, key, operation.attemptId) {
                    it.copy(
                        state = InstallOperationState.QUARANTINED,
                        failureReason = "Recovered install belongs to an unknown enrollment identity",
                    )
                }
                Log.w(LOG_TAG, "Quarantined recovered install for an old or unknown enrollment identity")
                return@forEach
            }
            val installed = installedMatches(context, operation)
            TrackedAppUpdateState.updateOperation(context, key, operation.attemptId) {
                if (installed) it.copy(state = InstallOperationState.INSTALLED)
                else it.copy(state = InstallOperationState.FAILED, failureReason = "Committed session disappeared")
            }
            if (installed) {
                TrackedAppUpdateState.recordInstalled(context, key, operation.releaseTag, operation.releaseId)
            }
            if (!installed) deleteArtifacts(context, operation)
        }
    }

    /** [installKey] is [TrackedAppUpdate.id], stringified - an arbitrary-but-stable label for
     * [PackageInstaller.Session.openWrite]'s required "name" argument (which doesn't need to be a
     * real Android package name; Android determines the actually-installed package from the APK's
     * own signed manifest at commit time, not from this string). [displayName] is
     * [TrackedAppUpdate.name] - purely cosmetic, threaded through to [AppInstallReceiver] so it can
     * update the install-progress notification [MdmSyncWorker] shows under the same [installKey].
     * [isLauncher] is also threaded through to [AppInstallReceiver] so it can decide whether this
     * install is the launcher's own self-update without relying on a package-name string
     * comparison. */
    suspend fun installSilently(
        context: Context,
        apkFiles: List<File>,
        installKey: String,
        displayName: String,
        isLauncher: Boolean,
        releaseTag: String,
        release: VerifiedRelease,
        authorization: InstallAuthorization,
    ): InstallStartResult {
        if (!release.isComplete() || apkFiles.size != release.files.size) {
            apkFiles.forEach(File::delete)
            return InstallStartResult.Ineligible("Release manifest is incomplete")
        }
        if (isLauncher && release.packageName != context.packageName) {
            apkFiles.forEach(File::delete)
            return InstallStartResult.Ineligible("Launcher release package is not this production package")
        }
        if (isLauncher && !release.signerSha256.equals(PRODUCTION_LAUNCHER_SIGNER_SHA256, true)) {
            apkFiles.forEach(File::delete)
            return InstallStartResult.Ineligible("Launcher release signer is not the production lineage")
        }
        val verificationFailure = apkFiles.zip(release.files).firstNotNullOfOrNull { (file, trusted) ->
            when {
                file.length() != trusted.size -> "${trusted.name}: size mismatch"
                !sha256(file).equals(trusted.sha256, ignoreCase = true) -> "${trusted.name}: digest mismatch"
                else -> null
            }
        } ?: verifyApkSet(context.packageManager, apkFiles, release)
        if (verificationFailure != null) {
            apkFiles.forEach(File::delete)
            return InstallStartResult.Ineligible(verificationFailure)
        }
        if (!isLauncher && !release.vpsReplacementAuthorized && vpsReplacementBlocked(context.packageManager, release.packageName)) {
            apkFiles.forEach(File::delete)
            return InstallStartResult.Ineligible("Google Play manages this installed package; VPS replacement withheld")
        }
        val packageInstaller = context.packageManager.packageInstaller
        val params =
            PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }

        var sessionId: Int? = null
        var committed = false
        val operation = InstallOperation(
            releaseId = release.releaseId,
            releaseTag = releaseTag,
            packageName = release.packageName,
            versionCode = release.versionCode,
            signerSha256 = release.signerSha256,
            installKey = installKey,
            displayName = displayName,
            isLauncher = isLauncher,
            artifactPaths = apkFiles.map(File::getAbsolutePath),
        )
        TrackedAppUpdateState.recordOperation(context, installKey, operation)
        try {
            val createdSessionId = packageInstaller.createSession(params)
            sessionId = createdSessionId
            TrackedAppUpdateState.updateOperation(context, installKey, operation.attemptId) {
                it.copy(sessionId = createdSessionId, state = InstallOperationState.VERIFIED)
            }
            packageInstaller.openSession(createdSessionId).use { session ->
                // One session for the base APK and every split APK (Google Play apps) - Android
                // only accepts splits installed together with their base. Each write needs its
                // own name within the session; the base keeps installKey as before.
                apkFiles.forEachIndexed { index, apkFile ->
                    val name = if (index == 0) installKey else "$installKey.split$index"
                    apkFile.inputStream().use { input ->
                        session.openWrite(name, 0, apkFile.length()).use { output ->
                            input.copyTo(output)
                            session.fsync(output)
                        }
                    }
                }
                // This fetch is intentionally after transfer and immediately before commit: an
                // assignment withdrawn during a slow download cannot be installed. It fails
                // closed for offline, ambiguous, or generation-less authority.
                when (val authorized = authorization.authorize()) {
                    is InstallAuthorizationResult.Withheld -> {
                        TrackedAppUpdateState.updateOperation(context, installKey, operation.attemptId) {
                            it.copy(state = InstallOperationState.FAILED, failureReason = authorized.reason)
                        }
                        apkFiles.forEach(File::delete)
                        runCatching { packageInstaller.abandonSession(createdSessionId) }
                        return InstallStartResult.Ineligible(authorized.reason)
                    }
                    is InstallAuthorizationResult.Authorized -> {
                        TrackedAppUpdateState.updateOperation(context, installKey, operation.attemptId) {
                            it.copy(
                                canonicalServer = authorized.identity.canonicalServer,
                                enrollmentGeneration = authorized.identity.enrollmentGeneration,
                                state = InstallOperationState.VERIFIED,
                            )
                        }
                    }
                }

                if (!isLauncher && !release.vpsReplacementAuthorized && vpsReplacementBlocked(context.packageManager, release.packageName)) {
                    TrackedAppUpdateState.updateOperation(context, installKey, operation.attemptId) {
                        it.copy(state = InstallOperationState.FAILED, failureReason = "Google Play owns installed package")
                    }
                    runCatching { packageInstaller.abandonSession(createdSessionId) }
                    apkFiles.forEach(File::delete)
                    return InstallStartResult.Ineligible("Google Play owns installed package; VPS replacement withheld")
                }
                // Explicit component, not an implicit action + setPackage() - AppInstallReceiver's
                // manifest entry declares no <intent-filter> (it's app-internal only, never meant
                // to be triggered by anything outside this PendingIntent), and Android has nothing
                // to match an implicit broadcast against without one. Confirmed live: the broadcast
                // was being silently dropped every time, so recordInstalled/recordFailed never once
                // fired - this, not the apply()-vs-commit() write timing, was the actual reason the
                // self-update loop never stopped. setAction() is kept only for readability/logging;
                // resolution here is entirely by component.
                val resultIntent = Intent(context, AppInstallReceiver::class.java)
                    .setAction(APP_INSTALL_ACTION)
                    .putExtra(APP_INSTALL_APK_PATH_EXTRA, apkFiles.first().absolutePath)
                    .putExtra(APP_INSTALL_ALL_PATHS_EXTRA, apkFiles.map { it.absolutePath }.toTypedArray())
                    .putExtra(APP_INSTALL_KEY_EXTRA, installKey)
                    .putExtra(APP_INSTALL_NAME_EXTRA, displayName)
                    .putExtra(APP_INSTALL_IS_LAUNCHER_EXTRA, isLauncher)
                    .putExtra(APP_INSTALL_RELEASE_TAG_EXTRA, releaseTag)
                    .putExtra(APP_INSTALL_ATTEMPT_ID_EXTRA, operation.attemptId)
                    .putExtra(APP_INSTALL_PACKAGE_NAME_EXTRA, release.packageName)
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        PendingIntent.FLAG_MUTABLE
                    } else {
                        0
                    }
                val pendingIntent =
                    PendingIntent.getBroadcast(context, createdSessionId, resultIntent, flags)
                TrackedAppUpdateState.updateOperation(context, installKey, operation.attemptId) {
                    it.copy(state = InstallOperationState.COMMITTING)
                }
                if(isLauncher) AppNetworkPolicy.guardReplacement(context)
                session.commit(pendingIntent.intentSender)
                committed = true
            }
            return InstallStartResult.Committing(operation.attemptId, createdSessionId)
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Failed to start silent install of $installKey", e)
            if(isLauncher && !committed) AppNetworkPolicy.abortReplacement(context)
            if (!committed) {
                sessionId?.let { ownedSessionId ->
                    runCatching { packageInstaller.abandonSession(ownedSessionId) }
                }
            }
            if (!committed) apkFiles.forEach(File::delete)
            TrackedAppUpdateState.updateOperation(context, installKey, operation.attemptId) {
                it.copy(
                    state = if (committed) InstallOperationState.COMMITTING else InstallOperationState.FAILED,
                    failureReason = e.javaClass.simpleName,
                )
            }
            return if (committed) {
                InstallStartResult.UnknownCommitted(operation.attemptId, sessionId)
            } else {
                InstallStartResult.Failed(e.javaClass.simpleName)
            }
        }
    }

    /** Silently uninstalls [packageName] - no confirmation dialog, same Device Owner privilege
     * class as [installSilently]. Fire-and-forget: [AppUninstallReceiver] only logs the result,
     * since the server confirms completion itself from the next status report (see
     * [PolicyResponse.packagesToUninstall]'s doc comment) rather than needing an explicit
     * client-side acknowledgement. Uninstalling an already-absent package fails harmlessly. */
    fun uninstallSilently(context: Context, packageName: String) {
        try {
            if (packageName == context.packageName || packageName in bootExemptPackages(context) ||
                packageName in protectedServicePackages(context)) return
            val app = context.packageManager.getApplicationInfo(packageName, PackageManager.MATCH_UNINSTALLED_PACKAGES)
            if (app.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0) return
            // This path is called only for a fresh authenticated server removal.
            // Clear this admin's user-uninstall block for that explicit operation.
            val dpm=context.getSystemService(android.app.admin.DevicePolicyManager::class.java)
            dpm.setUninstallBlocked(android.content.ComponentName(context,MdmDeviceAdminReceiver::class.java),packageName,false)
            val resultIntent = Intent(context, AppUninstallReceiver::class.java)
                .setAction(APP_UNINSTALL_ACTION)
                .putExtra(APP_UNINSTALL_PACKAGE_NAME_EXTRA, packageName)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    PendingIntent.FLAG_MUTABLE
                } else {
                    0
                }
            val pendingIntent = PendingIntent.getBroadcast(
                context, packageName.hashCode(), resultIntent, flags
            )
            context.packageManager.packageInstaller.uninstall(packageName, pendingIntent.intentSender)
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Failed to start silent uninstall of $packageName", e)
        }
    }
}

sealed interface InstallStartResult {
    data class Committing(val attemptId: String, val sessionId: Int) : InstallStartResult
    data class UnknownCommitted(val attemptId: String, val sessionId: Int?) : InstallStartResult
    data class Ineligible(val reason: String) : InstallStartResult
    data class Failed(val reason: String) : InstallStartResult
}
