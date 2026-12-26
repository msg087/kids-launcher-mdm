package com.kidslauncher.mdm.server

import android.app.admin.DevicePolicyManager
import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.UserManager
import android.telecom.TelecomManager
import android.util.Log
import com.kidslauncher.mdm.server.dto.PolicyResponse
import com.kidslauncher.mdm.server.dto.EnforcementControlResult
import com.kidslauncher.mdm.preferences.LauncherPreferences
import kotlinx.serialization.encodeToString
import com.kidslauncher.mdm.ui.HomeActivity

private const val LOG_TAG = "AppEnforcer"

/**
 * Lock-task features while the bedtime/screen-time/parent lock screen is up - deliberately not the
 * policy's own `lockTaskFeatures`, which always turns on recents (OVERVIEW) and the notification
 * shade (NOTIFICATIONS) for normal kiosk use. Those two were how a kid got past the lock screen.
 * HOME is off too (nothing to go "home" to). KEYGUARD must stay on no matter what - see
 * kid-phone-server's CLAUDE.md on the boot deadlock it prevents. SYSTEM_INFO (clock/battery) and
 * GLOBAL_ACTIONS (power menu, so the phone can still be turned off or restarted) don't reach any
 * app.
 */
private const val LOCKED_LOCK_TASK_FEATURES = DevicePolicyManager.LOCK_TASK_FEATURE_KEYGUARD or
    DevicePolicyManager.LOCK_TASK_FEATURE_SYSTEM_INFO or
    DevicePolicyManager.LOCK_TASK_FEATURE_GLOBAL_ACTIONS

/** applicationId of the kids-mdm-browser fork - see [AppEnforcer.applyBrowserPolicy]. */
private const val BROWSER_PACKAGE_NAME = "com.kidsmdm.browser"

/**
 * The set of packages [AppEnforcer] will ever consider suspending/hiding, and that
 * [com.kidslauncher.mdm.server.MdmSyncWorker]'s status report offers the admin site as
 * allow/restrict checkboxes - the two must stay in sync, or the admin could check a box for an
 * app this loop then silently never acts on.
 *
 * A direct [PackageManager] query, not the launcher's own `Application.apps` (LauncherApps-based)
 * list: that excludes apps already hidden via [android.app.admin.DevicePolicyManager.setApplicationHidden],
 * so relying on it here would mean a hidden app could never be found again to un-hide it - a
 * permanent one-way lock. But a raw, unfiltered [PackageManager.getInstalledApplications] is
 * actively dangerous: it includes core OS/system packages that must never be suspended (doing so
 * can crash or boot-loop the device - this is not hypothetical, it happened during development).
 * So: third-party (non-system) apps are always included, and system apps only if they expose a
 * launcher (home-screen) icon - see the function's own doc comment for why this replaced an
 * earlier hand-maintained package-name allowlist.
 */
private fun controllableInventory(context: Context): List<ApplicationInfo> {
    val pm = context.packageManager
    // MATCH_UNINSTALLED_PACKAGES is required here, or this list silently drops any package this
    // same enforcer has already hidden via setApplicationHidden - PackageManager excludes hidden
    // packages from getInstalledApplications() by default. Without this flag, a hidden app can
    // never be found again to un-hide it: a permanent one-way lock, and exactly the bug this
    // function was written to avoid in the first place (see the class-level doc above).
    //
    // System apps are included only if they expose a launcher (home-screen) icon - a real,
    // user-facing app a kid could actually open - rather than via a hand-maintained package-name
    // allowlist. The allowlist approach (this file's history) worked for the GrapheneOS test
    // device but left a GMS/OEM device (Chrome, Play Store, Gmail, YouTube, Maps, the
    // manufacturer's own Camera/Gallery/Messages, ...) with almost nothing controllable, since
    // none of those package names were in the list. A launcher-intent check is device-agnostic:
    // it naturally includes exactly the apps a kid can tap open, and naturally excludes headless
    // system services/components (SystemUI, telephony internals, resource overlays, ...) since
    // those don't expose a launcher activity in the first place - without needing to enumerate
    // every OEM's package names by hand. MATCH_UNINSTALLED_PACKAGES on this query too, for the
    // same already-hidden-app reason as above.
    val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    val launchablePackages = pm.queryIntentActivities(launcherIntent, PackageManager.MATCH_UNINSTALLED_PACKAGES)
        .mapNotNull { it.activityInfo?.packageName }
        .toSet()

    val bootExempt = bootExemptPackages(context)
    val serviceDependencies = protectedServicePackages(context)
    return pm.getInstalledApplications(PackageManager.MATCH_UNINSTALLED_PACKAGES)
        .filter { info ->
            (info.flags and ApplicationInfo.FLAG_SYSTEM) == 0 ||
                info.packageName in launchablePackages
        }
        .filter { it.packageName !in bootExempt && it.packageName !in serviceDependencies }
        .distinctBy { it.packageName }
}

// Inventory includes factory apps declined during Android setup. Hidden installed apps
// retain FLAG_INSTALLED and must remain eligible for enforcement and unhide recovery.
internal fun controllablePackages(context: Context, includeUninstalled: Boolean = false): List<String> =
    controllableInventory(context).filter { includeUninstalled || installedForCurrentUser(it.flags) }
        .map { it.packageName }

internal fun installedForCurrentUser(flags: Int) = flags and ApplicationInfo.FLAG_INSTALLED != 0

private const val GOOGLE_POLICY_HOLDER = "com.google.android.apps.work.clouddpc"

internal fun containedSystemException(pkg: String, blocked: Boolean, system: Boolean,
                                     roleHolder: String?, verified: Boolean, permitted: Boolean): Boolean =
    blocked && verified && !permitted &&
        ((pkg == SETTINGS_PACKAGE && system) || (pkg == GOOGLE_POLICY_HOLDER && pkg == roleHolder))

/** Exempt only enabled service providers, never every system application. */
internal fun protectedServicePackages(context: Context): Set<String> {
    val keyboards = runCatching {
        context.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
            .enabledInputMethodList.map { it.packageName }
    }.getOrDefault(emptyList())
    val accessibility = runCatching {
        context.getSystemService(android.view.accessibility.AccessibilityManager::class.java)
            .getEnabledAccessibilityServiceList(android.accessibilityservice.AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            .map { it.resolveInfo.serviceInfo.packageName }
    }.getOrDefault(emptyList())
    return (keyboards + accessibility + listOf("com.google.android.gms", "com.google.android.gsf")).toSet()
}

/**
 * Last-moment gate shared by every launcher app tap. Package suspension is Android's immediate
 * enforcement for both app groups and the allowlist; the cached policy check additionally closes
 * the tiny window before a new restriction's Binder update lands.
 */
fun canLaunchChildApp(context: Context, packageName: String): Boolean {
    return try {
        // A native provisioning handoff may have granted Device Owner but still be waiting for
        // an initial policy/control observation. Do not turn that gap into unrestricted Home.
        val setup = setupReadiness(context)
        if (!setup.childUsePermitted) return false
        reevaluateLockReasonFromCache(context)
        if (LauncherPreferences.mdm().lockReason() != LockReason.NONE) return false
        if (OfflineOverride.isActive() || LauncherPreferences.mdm().restrictionsPaused()) return true

        val policy = cachedPolicy()
        if (!PolicyAccessDecision.from(policy).allows(packageName)) return false
        if (packageName in AppGroups.evaluate(context, policy).blockedPackages) return false
        !context.packageManager.isPackageSuspended(packageName)
    } catch (_: Exception) {
        false
    }
}

/**
 * Packages that must never be hidden/suspended so the phone can always finish booting: none, as
 * long as this app's own [HomeActivity] is direct-boot-aware (v0.51.0+) - it then resolves as HOME
 * before the first unlock by itself, so nothing else needs to. Otherwise, every
 * [homeProviderPackages] entry. Checked against the *installed* manifest at runtime rather than
 * assumed, so a future build that loses the flag fails safe (Settings stays visible) instead of
 * bricking boot.
 */
internal fun bootExemptPackages(context: Context): Set<String> =
    if (ownHomeIsDirectBootAware(context)) emptySet() else homeProviderPackages(context.packageManager)

private fun ownHomeIsDirectBootAware(context: Context): Boolean = try {
    context.packageManager.getActivityInfo(
        ComponentName(context, HomeActivity::class.java),
        PackageManager.MATCH_DIRECT_BOOT_AWARE or PackageManager.MATCH_DIRECT_BOOT_UNAWARE,
    ).directBootAware
} catch (e: Exception) {
    Log.w(LOG_TAG, "Couldn't read HomeActivity's directBootAware flag - assuming false", e)
    false
}

/** Foreground blocking is independent from licensing compatibility. */
internal fun PolicyResponse.kioskRequired(now: Long = System.currentTimeMillis()): Boolean =
    kioskDesired && !(policyState == "active" && kioskPauseUntilMs > now && kioskPauseUntilMs - now <= 60 * 60_000L)

private const val PLAY_STORE_PACKAGE = "com.android.vending"

/** Hard backstop for [homeProviderPackages] - hosts AOSP's `FallbackHome`. */
internal const val SETTINGS_PACKAGE = "com.android.settings"

/**
 * Every package (other than this one) that provides a HOME activity - must never be hidden or
 * suspended unless this app's own HOME is direct-boot-aware (see [bootExemptPackages]). Without
 * that, before the first unlock after a reboot its own
 * HomeActivity doesn't resolve, and the system's `FallbackHome` (inside the Settings app) is the
 * only thing that can. Hiding Settings - which used to happen whenever it wasn't on a device's
 * allowlist, since it has a launcher icon - left zero HOME candidates at boot:
 * `RootWindowContainer.startHomeOnAllDisplays` logs "No home screen found", never retries, and
 * the phone sits on the boot logo forever (`dumpsys user` stuck at `State: BOOTING`). Confirmed
 * live on the GrapheneOS Pixel (2026-10-28): `dumpsys package com.android.settings` showed
 * `hidden=true suspended=true` on exactly that stuck boot. Kids stay out of Settings via
 * lock-task pinning instead, which doesn't affect HOME resolution.
 *
 * Queried with every match flag that could otherwise drop a candidate - hidden (uninstalled-
 * for-user) packages, direct-boot-aware/unaware components, disabled components - since a
 * false negative here is a bricked boot, while a false positive only leaves one app unrestricted.
 */
internal fun homeProviderPackages(pm: PackageManager): Set<String> {
    val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
    val flags = PackageManager.MATCH_UNINSTALLED_PACKAGES or
        PackageManager.MATCH_DISABLED_COMPONENTS or
        PackageManager.MATCH_DIRECT_BOOT_AWARE or
        PackageManager.MATCH_DIRECT_BOOT_UNAWARE
    val found = try {
        pm.queryIntentActivities(homeIntent, flags).mapNotNull { it.activityInfo?.packageName }
    } catch (e: Exception) {
        Log.w(LOG_TAG, "HOME provider query failed - falling back to Settings only", e)
        emptyList()
    }
    return (found + SETTINGS_PACKAGE).toSet()
}

/**
     * Suspends/unsuspends installed apps to match the shared [PolicyAccessDecision] and app groups
     * ([AppGroups] - suspend only), and - only when the server says so via
 * [PolicyResponse.kioskDesired] - pins the device to the allowed packages via Android's Device
 * Owner lock-task API, plus the WiFi/Bluetooth radio restrictions below. Only acts when this app
 * is device owner - a no-op otherwise, so it's safe to ship before the phone is actually
 * re-provisioned.
 */
object AppEnforcer {
    private const val MAX_CONTROL_RESULTS = 100
    private val controlResults = ArrayDeque<EnforcementControlResult>()
    @Volatile private var desiredLockTaskPackages: List<String> = emptyList()
    @Volatile private var lastObservedLockTaskMode: String? = null

    @Synchronized
    private fun beginControlResults() {
        controlResults.clear()
        desiredLockTaskPackages = emptyList()
    }

    @Synchronized
    private fun recordControl(result: EnforcementControlResult) {
        if (controlResults.size < MAX_CONTROL_RESULTS) controlResults.addLast(result)
        else if (result.outcome !in setOf("applied", "unchanged", "not_applicable")) {
            val replace = controlResults.indexOfLast { it.outcome in setOf("applied", "unchanged", "not_applicable") }
            if (replace >= 0) controlResults[replace] = result
        }
        if (result.outcome in setOf("failed", "refused", "unsupported", "applied", "unchanged")) {
            ManagementEventProducer.offer(
                ManagementEventCandidate(
                    type = if (result.outcome in setOf("applied", "unchanged"))
                        ManagementEventCandidate.Type.POLICY_APPLY_RECOVERED else ManagementEventCandidate.Type.POLICY_APPLY_FAILED,
                    control = result.control,
                    packageName = result.control.substringAfter(':', "").takeIf { it.contains('.') }
                        ?: result.desired.substringBefore('=').takeIf { it.contains('.') && !it.contains(' ') },
                    desired = result.desired,
                    observed = result.observed,
                    reason = "${result.outcome}: ${result.detail ?: result.observed ?: result.desired}",
                )
            )
        }
    }

    @Synchronized
    fun lastControlResults(): List<EnforcementControlResult> = controlResults.toList()

    /**
     * Re-reads the small set of setup-critical DPM facts after [apply]. A READY transition must
     * never be inferred merely because a policy was fetched: package and lock-task setters can be
     * refused without throwing. This deliberately does not require the launcher to be selected as
     * the current default HOME handler; Android's provisioning wizard has not necessarily yielded
     * HOME yet, and making that a prerequisite would deadlock compliance setup.
     *
     * @return a stable failed-control code, or null when the observed setup controls converge.
     */
    internal fun mandatorySetupFailure(context: Context, policy: PolicyResponse?): String? {
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        if (!dpm.isDeviceOwnerApp(context.packageName)) return "device_owner_missing"

        val access = PolicyAccessDecision.from(policy)
        val needsKiosk = access.requiresManagedHome(policy?.kioskRequired() == true)
        if (needsKiosk) kioskConfigurationFailure(context, policy!!)?.let { return it }
        return try {
            setupControlFailure(lastControlResults(), access, needsKiosk, observedLockTaskMode(context),
                dpm::isLockTaskPermitted)
        } catch (_: RuntimeException) {
            "lock_task_state_unreadable"
        }
    }

    internal fun setupControlFailure(
        results: List<EnforcementControlResult>, access: PolicyAccessDecision, needsKiosk: Boolean,
        observedMode: String, permitted: (String) -> Boolean,
    ): String? {
        for (result in results) {
            if (result.outcome in setOf("applied", "unchanged", "not_applicable")) continue
            val pkg = result.desired.substringBefore('=')
            if (needsKiosk && result.outcome == "refused" &&
                result.control in setOf("package_suspension", "package_hidden") &&
                pkg in setOf(PLAY_STORE_PACKAGE, SETTINGS_PACKAGE, "com.google.android.apps.work.clouddpc") &&
                result.desired == "$pkg=true" && !access.allows(pkg) && !permitted(pkg)
            ) continue
            return "${result.control}:${result.outcome}"
        }
        return if (needsKiosk && observedMode != "locked") "managed_kiosk_pending" else null
    }

    internal fun canPinProtectedHome(context: Context): Boolean {
        if (!androidSetupComplete(context) || launcherUpdateAuthority(context) == null ||
            OfflineOverride.isActive() || LauncherPreferences.mdm().restrictionsPaused()) return false
        val policy = cachedPolicy() ?: return false
        return PolicyAccessDecision.from(policy).requiresManagedHome(policy.kioskRequired()) &&
            kioskConfigurationFailure(context, policy) == null
    }

    internal fun verifiedGoogleContainment(context:Context,policy:PolicyResponse?):Boolean {
        if(policy==null || !policy.kioskRequired() || ParentGoogleSetup.isActive() ||
            OfflineOverride.isActive() || LauncherPreferences.mdm().restrictionsPaused()) return false
        val access=PolicyAccessDecision.from(policy)
        if(access.unrestricted || access.protectedSetup) return false
        return runCatching {
            val dpm=context.getSystemService(DevicePolicyManager::class.java)
            val admin=ComponentName(context,MdmDeviceAdminReceiver::class.java)
            val flags=dpm.getLockTaskFeatures(admin)
            googleContainmentVerified(kioskConfigurationFailure(context,policy)==null,
                flags and DevicePolicyManager.LOCK_TASK_FEATURE_BLOCK_ACTIVITY_START_IN_TASK != 0 &&
                    flags and DevicePolicyManager.LOCK_TASK_FEATURE_KEYGUARD != 0,
                dpm.getLockTaskPackages(admin).any { it in PARENT_ONLY_PACKAGES },
                observedLockTaskMode(context)=="locked")
        }.getOrDefault(false)
    }

    @Synchronized
    internal fun enforceGoogleContainment(context:Context,force:Boolean=false) {
        if(OfflineOverride.isActive() || LauncherPreferences.mdm().restrictionsPaused()) return
        val policy=cachedPolicy()
        val backgroundAllowed = playBackgroundAllowed(policy?.googlePlayCompatibility == true,
            verifiedGoogleContainment(context,policy), force)
        try {
            val dpm=context.getSystemService(DevicePolicyManager::class.java)
            val admin=ComponentName(context,MdmDeviceAdminReceiver::class.java)
            val pm = context.packageManager
            if (!dpm.isDeviceOwnerApp(context.packageName)) return
            if (backgroundAllowed) {
                val info = pm.getApplicationInfo(PLAY_STORE_PACKAGE, PackageManager.MATCH_UNINSTALLED_PACKAGES)
                if (info.flags and ApplicationInfo.FLAG_INSTALLED == 0) dpm.enableSystemApp(admin, PLAY_STORE_PACKAGE)
                if (dpm.isApplicationHidden(admin, PLAY_STORE_PACKAGE)) dpm.setApplicationHidden(admin, PLAY_STORE_PACKAGE, false)
                if (!info.enabled) {
                    // Some OEMs protect this setting even from Device Owner. Report refusal;
                    // never pretend that an unavailable Play client is compatible.
                    pm.setApplicationEnabledSetting(PLAY_STORE_PACKAGE, PackageManager.COMPONENT_ENABLED_STATE_ENABLED, 0)
                }
            }
            // Do not query suspension before unhiding: hidden packages may not resolve.
            val desiredSuspended = !backgroundAllowed
            if (runCatching { pm.isPackageSuspended(PLAY_STORE_PACKAGE) }.getOrNull() != desiredSuspended)
                dpm.setPackagesSuspended(admin,arrayOf(PLAY_STORE_PACKAGE),desiredSuspended)
            val suspended=pm.isPackageSuspended(PLAY_STORE_PACKAGE)
            val hidden=dpm.isApplicationHidden(admin,PLAY_STORE_PACKAGE)
            val info=pm.getApplicationInfo(PLAY_STORE_PACKAGE,PackageManager.MATCH_UNINSTALLED_PACKAGES)
            val ready=info.enabled && info.flags and ApplicationInfo.FLAG_INSTALLED != 0 && !hidden && !suspended
            recordControl(EnforcementControlResult("play_foreground_containment",
                if(backgroundAllowed) "background_available; storefront_blocked_by_verified_lock_task" else "suspended",
                if(if(backgroundAllowed) ready else suspended) "applied" else "refused",
                observed="enabled=${info.enabled} hidden=$hidden suspended=$suspended",
                detail="compatibility=${policy?.googlePlayCompatibility} containment=${!force && verifiedGoogleContainment(context,policy)}"))
        } catch(_:PackageManager.NameNotFoundException) {
            recordControl(EnforcementControlResult("play_foreground_containment","client_available","not_applicable",
                detail="Google Play client not installed or not visible"))
        } catch(e:Exception) {
            recordControl(EnforcementControlResult("play_foreground_containment","suspended","failed",detail=e.javaClass.simpleName))
        }
    }

    @Synchronized
    private fun kioskConfigurationFailure(context: Context, policy: PolicyResponse): String? {
        val dpm = context.getSystemService(DevicePolicyManager::class.java)
        return try {
            val admin = ComponentName(context, MdmDeviceAdminReceiver::class.java)
            val allowed = PolicyAccessDecision.from(policy).allowedPackages
            val locked = LauncherPreferences.mdm().lockReason() != LockReason.NONE
            val expectedPackages = if (locked) lockedLockTaskPackages(context, allowed) else allowed + context.packageName
            val permitted = dpm.getLockTaskPackages(admin).toSet()
            if (!dpm.isDeviceOwnerApp(context.packageName) || permitted != expectedPackages ||
                !dpm.isLockTaskPermitted(context.packageName)) {
                "lock_task_packages_unverified"
            } else {
                val expectedFeatures = kioskFeatures(context, policy, locked, expectedPackages)
                if (dpm.getLockTaskFeatures(admin) != expectedFeatures) {
                    "lock_task_features_unverified"
                } else {
                    null
                }
            }
        } catch (_: Exception) {
            "lock_task_state_unreadable"
        }
    }

    fun lastDesiredLockTaskPackages(): List<String> = desiredLockTaskPackages

    /** Android's observed state, distinct from configured packages or a requested kiosk flag. */
    fun observedLockTaskMode(context: Context): String = try {
        when ((context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).lockTaskModeState) {
            ActivityManager.LOCK_TASK_MODE_LOCKED -> "locked"
            ActivityManager.LOCK_TASK_MODE_PINNED -> "pinned"
            else -> "none"
        }
    } catch (e: Exception) {
        "unavailable"
    }

    private fun recordManagementState(context: Context) {
        val observed = observedLockTaskMode(context)
        val prior = lastObservedLockTaskMode
        lastObservedLockTaskMode = observed
        if (prior != null && prior != observed) {
            ManagementEventProducer.offer(
                ManagementEventCandidate(
                    type = ManagementEventCandidate.Type.MANAGEMENT_STATE_CHANGED,
                    control = "lock_task_mode",
                    reason = "$prior->$observed",
                )
            )
        }
    }

    fun apply(context: Context, policy: PolicyResponse?): List<com.kidslauncher.mdm.server.dto.PermissionResult> {
        beginControlResults()
        // Device-owner provisioning grants policy authority before the platform setup wizard has
        // yielded HOME. Do not replace the wizard's HOME, hide/suspend any of its dependencies, or
        // pin/restrict the device in that interval. The next normal sync after setup completes
        // reapplies the accepted cached/fresh policy in full.
        if (!androidSetupComplete(context)) return emptyList()
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        if (!dpm.isDeviceOwnerApp(context.packageName)) {
            return PermissionPolicyEnforcer.apply(context, policy?.permissionPolicy)
        }
        val admin = ComponentName(context, MdmDeviceAdminReceiver::class.java)

        // Heal dependencies hidden by older policy without approving their foreground UI.
        for (pkg in protectedServicePackages(context)) {
            try {
                val info = context.packageManager.getApplicationInfo(pkg, PackageManager.MATCH_UNINSTALLED_PACKAGES)
                if(info.flags and ApplicationInfo.FLAG_INSTALLED == 0) continue
                val restored = !dpm.isApplicationHidden(admin,pkg) || dpm.setApplicationHidden(admin, pkg, false)
                val refused = if(context.packageManager.isPackageSuspended(pkg))
                    dpm.setPackagesSuspended(admin, arrayOf(pkg), false) else emptyArray()
                val normal = !dpm.isApplicationHidden(admin,pkg) && !context.packageManager.isPackageSuspended(pkg)
                recordControl(EnforcementControlResult("protected_service",pkg,
                    if(restored && refused.isEmpty() && normal) "applied" else "refused",
                    observed = "hidden=${dpm.isApplicationHidden(admin,pkg)} suspended=${context.packageManager.isPackageSuspended(pkg)}"))
            } catch (_: PackageManager.NameNotFoundException) {
                // Google components need not be installed on non-GMS devices.
            } catch (e: Exception) {
                recordControl(EnforcementControlResult("protected_service",pkg,"failed",detail=e.javaClass.simpleName))
            }
        }
        // While a locally-entered offline override is active, or a parent has flipped the manual
        // "pause all restrictions" kill-switch in Settings, deliberately open the device. A null
        // policy without one of those local escape hatches is instead protected setup; package
        // enforcement distinguishes those two cases below.
        val overrideActive = OfflineOverride.isActive() || LauncherPreferences.mdm().restrictionsPaused()
        // An override deliberately opens the device. In contrast, no accepted policy is protected
        // setup: no optional package is authorized until an active/legacy policy arrives.
        val effectivePolicy = if (overrideActive) null else policy

        enforceDefaultHome(dpm, admin, context)

        restoreBootExemptPackages(dpm, admin, context)

        restoreAllowedSystemApps(dpm, admin, context, policy?.allowlist?.filterNot { it == SETTINGS_PACKAGE })

        // Allowlist (hide + suspend) and app groups (suspend only) - see applyPackageStates.
        applyKioskState(context, dpm, admin, effectivePolicy)
        // Package recovery must use the newly verified kiosk configuration, not the old one.
        AppGroups.enforce(context, effectivePolicy)
        enforceGoogleContainment(context)

        applyRadioRestrictions(dpm, admin, childMode = !overrideActive)

        // Same "fully open" treatment as everything else while an override is active - confirmed
        // live this needs to include the VPN filter too: the whole point of the offline-override PIN
        // and the pause-restrictions kill-switch is a guaranteed working, unblocked device when
        // something's wrong, which can include the VPN/filter itself misbehaving. An earlier version
        // of this deliberately excluded vpnFilterEnabled from that (reasoning: an emergency escape
        // hatch for access restrictions shouldn't silently override a parent's separate content-
        // filtering choice) - wrong in practice, reverted. Only true-by-default (filtering on) when
        // no override is active AND no policy has ever been fetched, which has no admin choice yet
        // to respect.
        val vpnFilterEnabled = if (overrideActive) false else (policy?.vpnFilterEnabled ?: true)
        // Kept as last synced when there's no policy (offline, or before the first sync).
        policy?.let { cacheVpnBypassPackages(it.vpnBypassPackages) }
        val recoveryUntil=when {
            LauncherPreferences.mdm().restrictionsPaused() -> Long.MAX_VALUE
            OfflineOverride.isActive() -> LauncherPreferences.mdm().offlineOverrideExpiresAt()
            else -> 0L
        }
        AppNetworkPolicy.configure(context, policy?.networkRules.orEmpty(),recoveryUntil)
        applyVpnRestrictions(context, dpm, admin, vpnFilterEnabled)
        recordControl(AppNetworkPolicy.observation(context))

        applyPrivateDnsLock(dpm, admin)

        applySideloadRestriction(dpm, admin, blockSideloading = !overrideActive)
        // No DISALLOW_INSTALL_APPS: Android also blocks Device Owner installs.
        // Per-package uninstall protection preserves authenticated server removals.
        setRestriction(dpm, admin, UserManager.DISALLOW_MODIFY_ACCOUNTS, !overrideActive && !ParentGoogleSetup.isActive())
        setRestriction(dpm, admin, UserManager.DISALLOW_ADD_USER, !overrideActive)
        setRestriction(dpm, admin, UserManager.DISALLOW_USER_SWITCH, !overrideActive)
        setRestriction(dpm, admin, UserManager.DISALLOW_APPS_CONTROL, !overrideActive)

        applyBrowserPolicy(dpm, admin, context, locked = !overrideActive)
        recordManagementState(context)
        if(ParentGoogleSetup.isActive()) recordControl(EnforcementControlResult(
            "parent_google_setup","closed","pending",observed="temporary parent-authorized account setup"))

        // Permission denials/grants are distinct from schedule/visibility restrictions: an
        // offline override never temporarily lifts an explicit parent runtime denial. Hardware
        // camera/microphone restrictions likewise always follow the actual parent policy.
        return PermissionPolicyEnforcer.apply(
            context,
            policy?.permissionPolicy,
        )
    }

    /**
     * Brings every [controllablePackages] entry to one of three states: **hidden + suspended** when
     * it's off the shared [PolicyAccessDecision], **suspended only**
     * when it's allowed but in a currently-blocked app group ([groupBlocked], see [AppGroups]) -
     * the icon stays, greyed out, and Android shows its "can't open" dialog - or **normal**. The
     * default dialer gets no exception: a parent can pause "Phone" like any other app.
     * [effectivePolicy] is already null while an override is active, which opens everything.
     * Called from [apply] and from [AppGroups.tick] (every minute) via [AppGroups.enforce], so it
     * only touches a package whose state actually differs.
     */
    internal fun applyPackageStates(context: Context, effectivePolicy: PolicyResponse?, groupBlocked: Set<String>) {
        if (!androidSetupComplete(context)) return
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        if (!dpm.isDeviceOwnerApp(context.packageName)) return
        val admin = ComponentName(context, MdmDeviceAdminReceiver::class.java)
        val access = if (effectivePolicy == null &&
            (OfflineOverride.isActive() || LauncherPreferences.mdm().restrictionsPaused())
        ) {
            PolicyAccessDecision(protectedSetup = false, unrestricted = true, allowedPackages = emptySet(), parentMaintenance = true)
        } else {
            PolicyAccessDecision.from(effectivePolicy)
        }
        val ownPackage = context.packageName
        val pm = context.packageManager

        for (info in controllableInventory(context)) {
            val packageName = info.packageName
            if (packageName == ownPackage) continue
            if (!installedForCurrentUser(info.flags) && packageName != PLAY_STORE_PACKAGE) {
                if (access.allows(packageName) && !access.unrestricted && !access.parentMaintenance) {
                    // Approved factory app did not materialize after enableSystemApp.
                    recordControl(EnforcementControlResult("package_access:$packageName",
                        "installed=true", "refused", "installed=false"))
                }
                recoverPackageAlerts(packageName, "Not installed for this user",
                    includeAccess = !access.allows(packageName) || access.unrestricted || access.parentMaintenance,
                    includeUninstall = true)
                continue
            }
            // Play background availability is independent of child app approval and groups.
            // Dedicated reconciliation below owns its unhide/unsuspend/readback.
            if (packageName == PLAY_STORE_PACKAGE &&
                !OfflineOverride.isActive() && !LauncherPreferences.mdm().restrictionsPaused()) {
                applyUninstallProtection(dpm,admin,packageName,
                    uninstallProtectionRequired(false,packageName in effectivePolicy?.packagesToUninstall.orEmpty()))
                continue
            }
            applyUninstallProtection(dpm,admin,packageName,
                uninstallProtectionRequired(OfflineOverride.isActive() || LauncherPreferences.mdm().restrictionsPaused(),
                    packageName in effectivePolicy?.packagesToUninstall.orEmpty()))

            val notAllowed = !access.allows(packageName)
            // Keep Play installed, but do not promise Billing/Play Pass compatibility.
            val shouldBeHidden = notAllowed && hideUnapprovedPackage(packageName)
            // The default dialer is group-blockable like any other app, at the parent's request
            // (v0.54.1) - see this repo's CLAUDE.md on what that means for calls.
            // Play has its own branch above. Other packages never use its compatibility exception.
            val shouldBeSuspended = suspendForChildAccess(packageName, !notAllowed, false, packageName in groupBlocked)
            val contained = (packageName == SETTINGS_PACKAGE || packageName == GOOGLE_POLICY_HOLDER) &&
                containedSystemException(packageName, notAllowed, info.flags and ApplicationInfo.FLAG_SYSTEM != 0,
                    runCatching { dpm.devicePolicyManagementRoleHolderPackage }.getOrNull(),
                    verifiedGoogleContainment(context, effectivePolicy),
                    runCatching { dpm.isLockTaskPermitted(packageName) }.getOrDefault(true))
            var writeFailed = false
            // Hidden packages can be invisible to isPackageSuspended. Restore visibility
            // first; a failed suspension query must never skip mandatory unhide recovery.
            if (!shouldBeHidden) {
                try {
                    restorePackageVisibility(shouldBeHidden,
                        { dpm.isApplicationHidden(admin, packageName) },
                        { dpm.setApplicationHidden(admin, packageName, false); Unit })
                } catch (e: Exception) {
                    Log.w(LOG_TAG, "Unhide recovery failed for $packageName", e)
                }
            }
            val currentlyHidden = runCatching { dpm.isApplicationHidden(admin, packageName) }.getOrNull()
            val currentlySuspended = runCatching { pm.isPackageSuspended(packageName) }.getOrNull()

            // Both calls can fail *without* throwing - setPackagesSuspended returns the subset of
            // package names it couldn't act on (some privileged/protected system packages
            // silently refuse suspension by platform policy) and setApplicationHidden returns a
            // plain boolean. Discarding these previously made that failure mode invisible -
            // confirmed live with a carrier-privileged /product-partition system app that stayed
            // reachable despite being correctly excluded from the allowlist, with nothing in logs
            // to explain why.
            if (shouldBeSuspended != currentlySuspended) {
                try {
                    val notSuspended = dpm.setPackagesSuspended(admin, arrayOf(packageName), shouldBeSuspended)
                    val observed = try { pm.isPackageSuspended(packageName) } catch (_: Exception) { null }
                    if (!notSuspended.isNullOrEmpty() || observed != shouldBeSuspended) {
                        Log.w(LOG_TAG, "Platform refused to ${if (shouldBeSuspended) "suspend" else "unsuspend"} $packageName (setPackagesSuspended)")
                        if (!contained) recordControl(EnforcementControlResult(
                            control = "package_suspension", desired = "$packageName=$shouldBeSuspended",
                            outcome = "refused", observed = observed?.toString(),
                            detail = "failed_packages=${notSuspended?.joinToString()}",
                        ))
                    } else {
                        recordControl(EnforcementControlResult(
                            control = "package_suspension", desired = "$packageName=$shouldBeSuspended",
                            outcome = "applied", observed = observed?.toString(),
                        ))
                    }
                } catch (e: Exception) {
                    writeFailed = true
                    Log.w(LOG_TAG, "Failed to ${if (shouldBeSuspended) "suspend" else "unsuspend"} $packageName", e)
                    recordControl(EnforcementControlResult(
                        "package_suspension", "$packageName=$shouldBeSuspended", "failed",
                        detail = e.message ?: e.javaClass.simpleName,
                    ))
                }
            }
            if (shouldBeHidden != currentlyHidden) {
                try {
                    val hiddenOk = dpm.setApplicationHidden(admin, packageName, shouldBeHidden)
                    val observed = dpm.isApplicationHidden(admin, packageName)
                    if (!hiddenOk || observed != shouldBeHidden) {
                        Log.w(LOG_TAG, "Platform refused to ${if (shouldBeHidden) "hide" else "unhide"} $packageName (setApplicationHidden)")
                        if (!contained) recordControl(EnforcementControlResult(
                            control = "package_hidden", desired = "$packageName=$shouldBeHidden",
                            outcome = "refused", observed = observed.toString(),
                        ))
                    } else {
                        recordControl(EnforcementControlResult(
                            control = "package_hidden", desired = "$packageName=$shouldBeHidden",
                            outcome = "applied", observed = observed.toString(),
                        ))
                    }
                } catch (e: Exception) {
                    writeFailed = true
                    Log.w(LOG_TAG, "Failed to ${if (shouldBeHidden) "hide" else "unhide"} $packageName", e)
                    recordControl(EnforcementControlResult(
                        "package_hidden", "$packageName=$shouldBeHidden", "failed",
                        detail = e.message ?: e.javaClass.simpleName,
                    ))
                }
            }
            val hidden = runCatching { dpm.isApplicationHidden(admin, packageName) }.getOrNull()
            val suspended = runCatching { pm.isPackageSuspended(packageName) }.getOrNull()
            if (contained && !writeFailed && hidden != null && suspended != null &&
                !packageStatesMatch(shouldBeHidden, shouldBeSuspended, hidden, suspended)) {
                recordControl(EnforcementControlResult("package_access:$packageName", "foreground blocked",
                    "not_applicable", "hidden=$hidden suspended=$suspended", "Verified kiosk excludes system UI"))
                recoverPackageAlerts(packageName, "Foreground blocked by verified kiosk")
                continue
            }
            for ((control, desiredState, actualState) in listOf(
                Triple("package_hidden", shouldBeHidden, hidden),
                Triple("package_suspension", shouldBeSuspended, suspended),
            )) if (actualState == desiredState) {
                ManagementEventProducer.offer(ManagementEventCandidate(
                    type = ManagementEventCandidate.Type.POLICY_APPLY_RECOVERED,
                    control = control, packageName = packageName, reason = "Verified package state restored",
                    desired = "$packageName=$desiredState", observed = actualState.toString(),
                ))
            }
            if (packageStatesMatch(shouldBeHidden, shouldBeSuspended, hidden, suspended)) {
                ManagementEventProducer.offer(ManagementEventCandidate(
                    type = ManagementEventCandidate.Type.POLICY_APPLY_RECOVERED,
                    control = "package_access:$packageName", packageName = packageName,
                    reason = "Verified package access restored", desired = "hidden=$shouldBeHidden suspended=$shouldBeSuspended",
                    observed = "hidden=$hidden suspended=$suspended",
                ))
            }
            if (!packageStatesMatch(shouldBeHidden, shouldBeSuspended, hidden, suspended)) recordControl(EnforcementControlResult(
                control = "package_access:$packageName",
                desired = "hidden=$shouldBeHidden suspended=$shouldBeSuspended",
                outcome = "refused",
                observed = "hidden=$hidden suspended=$suspended",
                detail = "revision=${effectivePolicy?.policyRevision} reason=" +
                    if (notAllowed) "not_approved_by_accepted_policy" else if (packageName in groupBlocked) "app_group_blocked" else "approved",
            ))
        }
        enforceGoogleContainment(context)
    }

    // Close old per-control episodes, not just the composite row. The journal emits a
    // recovery only for a previously recorded failure in this enrollment.
    private fun recoverPackageAlerts(pkg: String, reason: String, includeAccess: Boolean = true,
                                     includeUninstall: Boolean = false) {
        val controls = mutableListOf("package_suspension", "package_hidden")
        if (includeAccess) controls += "package_access:$pkg"
        if (includeUninstall) controls += "uninstall_block"
        for (control in controls) ManagementEventProducer.offer(ManagementEventCandidate(
            type = ManagementEventCandidate.Type.POLICY_APPLY_RECOVERED,
            control = control, packageName = pkg, reason = reason, observed = reason,
        ))
    }

    /**
     * Just the lock-task half of [apply] - cheap enough (a few Binder calls, no per-package loop,
     * no VPN restarts) to run the moment the bedtime/screen-time lock engages or clears from
     * [reevaluateLockReasonFromCache], instead of leaving recents/notifications open until the
     * next full sync. Same override handling as [apply].
     */
    fun applyLockTaskState(context: Context, policy: PolicyResponse?) {
        if (!androidSetupComplete(context)) return
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        if (!dpm.isDeviceOwnerApp(context.packageName)) return
        val admin = ComponentName(context, MdmDeviceAdminReceiver::class.java)
        val overrideActive = OfflineOverride.isActive() || LauncherPreferences.mdm().restrictionsPaused()
        applyKioskState(context, dpm, admin, if (overrideActive) null else policy)
    }

    /**
     * Normally only engages lock-task/kiosk pinning when BOTH an allowlist is configured AND the
     * server says to via [PolicyResponse.kioskDesired] - the admin site is the sole source of truth
     * for this, there is no on-device switch. Still gated on an allowlist existing at all: pinning
     * with zero allowed packages would strand the device on nothing but the launcher itself.
     *
     * The exception is while the bedtime/screen-time/parent lock is on ([LockReason] not NONE):
     * then the device is always pinned, tighter than normal kiosk - see [LOCKED_LOCK_TASK_FEATURES]
     * and [lockedLockTaskPackages]. Before this, the lock screen got the policy's normal kiosk
     * features, which always include recents and the notification shade, so a kid could switch
     * straight back to an app (or tap a notification into one) from behind [com.kidslauncher.mdm.ui.LockActivity].
     * Stranding the device on the launcher is the point here, and the lock always has a way out:
     * the schedule, the parent's admin-site "Unlock now", or the offline override PIN on the lock
     * screen itself (which nulls [effectivePolicy], so this never pins while an override is active).
     */
    @Synchronized
    private fun applyKioskState(
        context: Context,
        dpm: DevicePolicyManager,
        admin: ComponentName,
        effectivePolicy: PolicyResponse?,
    ) {
        val mdm = LauncherPreferences.mdm()
        val ownPackage = context.packageName
        val access = PolicyAccessDecision.from(effectivePolicy)
        val allowedPackages = access.allowedPackages.takeIf { !access.unrestricted }
        val screenLocked = effectivePolicy != null && mdm.lockReason() != LockReason.NONE
        val shouldEngageKiosk = screenLocked || access.requiresManagedHome(effectivePolicy?.kioskRequired() == true || ParentGoogleSetup.isActive())
        val pinnedPackages =
            if (screenLocked) lockedLockTaskPackages(context, allowedPackages) else allowedPackages.orEmpty() + ownPackage

        if (!shouldEngageKiosk) {
            try {
                dpm.setLockTaskPackages(admin, emptyArray())
                mdm.kioskEnabled(false)
                desiredLockTaskPackages = emptyList()
                val observed = dpm.getLockTaskPackages(admin).toList()
                recordControl(EnforcementControlResult(
                    "lock_task_packages", "[]",
                    if (observed.isEmpty()) "applied" else "refused",
                    observed = observed.joinToString(),
                ))
            } catch (e: Exception) {
                Log.w(LOG_TAG, "Failed to unpin kiosk state", e)
                recordControl(EnforcementControlResult(
                    "lock_task_packages", "[]", "failed", detail = e.message ?: e.javaClass.simpleName,
                ))
            }
            return
        }

        // Order matters here, and it didn't before: setLockTaskFeatures (which carries the
        // keyguard-safe bit) must be verified *before* setLockTaskPackages ever pins the device,
        // and a failure here must skip pinning entirely rather than continue on with whatever
        // feature set the platform already had. The previous version called both DPM calls back
        // to back inside one try/catch that just logged and swallowed either failure - if
        // setLockTaskPackages succeeded but setLockTaskFeatures then threw (silently, for any
        // device-specific reason), the device would end up pinned with Android's own default
        // (non-keyguard) feature set. That's the exact condition that caused a real, unrecoverable-
        // except-via-hardware-recovery-mode boot deadlock before (GrapheneOS's auto-reboot, or any
        // plain reboot, re-locks storage pre-decrypt with no keyguard reachable and no launcher
        // resolvable either - see kid-phone-server's CLAUDE.md for the full incident). Failing
        // closed to "not pinned this cycle" is safe either way, since apply() re-runs every ~2
        // minutes (or sooner via SSE push) and will retry.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val features = kioskFeatures(context, effectivePolicy, screenLocked, pinnedPackages)
            if (!applyLockTaskFeaturesVerified(dpm, admin, features)) {
                Log.w(LOG_TAG, "Refusing to pin kiosk this cycle - lock task features never verified")
                return
            }
        }

        try {
            dpm.setLockTaskPackages(admin, pinnedPackages.toTypedArray())
            desiredLockTaskPackages = pinnedPackages.sorted()
            val observed = dpm.getLockTaskPackages(admin).toSet()
            val configured = pinnedPackages.all { it in observed }
            // This says only that configuration was accepted. observedLockTaskMode reports the
            // distinct runtime NONE/PINNED/LOCKED state to the status payload.
            mdm.kioskEnabled(configured)
            recordControl(EnforcementControlResult(
                "lock_task_packages", pinnedPackages.sorted().joinToString(),
                if (configured) "applied" else "refused",
                observed = observed.sorted().joinToString(),
            ))
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Failed to pin kiosk packages", e)
            recordControl(EnforcementControlResult(
                "lock_task_packages", pinnedPackages.sorted().joinToString(), "failed",
                detail = e.message ?: e.javaClass.simpleName,
            ))
        }
    }

    /**
     * What's pinned while the lock screen is up: the launcher itself, plus the default phone app
     * (if the kid is allowed it at all) so an incoming call can still come through - nothing else.
     * Every other allowed app's task gets closed by Android when it drops off this list, which is
     * what stops a kid launching one indirectly (e.g. a messenger's own "open" link from another
     * allowed app) while locked.
     */
    private fun lockedLockTaskPackages(context: Context, allowedPackages: Set<String>?): Set<String> {
        val dialer = defaultDialerPackage(context)
        val keepDialer = dialer != null && (allowedPackages == null || dialer in allowedPackages)
        return setOfNotNull(context.packageName, dialer.takeIf { keepDialer })
    }

    private fun kioskFeatures(context: Context, policy: PolicyResponse?, locked: Boolean, packages: Set<String>): Int {
        val requested = if (locked) LOCKED_LOCK_TASK_FEATURES else policy?.lockTaskFeatures?.toInt() ?: 0
        val features = (requested and DevicePolicyManager.LOCK_TASK_FEATURE_NOTIFICATIONS.inv()) or
            DevicePolicyManager.LOCK_TASK_FEATURE_BLOCK_ACTIVITY_START_IN_TASK
        if (features and DevicePolicyManager.LOCK_TASK_FEATURE_OVERVIEW == 0) return features
        // Some tablets implement Recents inside the stock launcher. Offering it while its
        // activity is forbidden produces Android's "System Launcher is not available" dialog.
        val resources = context.resources
        val id = resources.getIdentifier("config_recentsComponentName", "string", "android")
        val recents = if (id == 0) null else ComponentName.unflattenFromString(resources.getString(id))
        return featuresForRecentsProvider(features, recents?.packageName, packages)
    }

    internal fun featuresForRecentsProvider(features: Int, provider: String?, packages: Set<String>): Int =
        if (provider != null && provider !in packages) features and DevicePolicyManager.LOCK_TASK_FEATURE_OVERVIEW.inv()
        else features

    internal fun needsLocalRecents(context: Context): Boolean = runCatching {
        val overview = DevicePolicyManager.LOCK_TASK_FEATURE_OVERVIEW
        val admin = ComponentName(context, MdmDeviceAdminReceiver::class.java)
        val dpm = context.getSystemService(DevicePolicyManager::class.java)
        val policy = cachedPolicy() ?: return false
        policy.kioskRequired() && (policy.lockTaskFeatures.toInt() and overview) != 0 &&
            LauncherPreferences.mdm().lockReason() == LockReason.NONE &&
            !ParentGoogleSetup.isActive() && !ParentGoogleSetup.needsRecovery(context) &&
            !OfflineOverride.isActive() && !LauncherPreferences.mdm().restrictionsPaused() &&
            observedLockTaskMode(context) == "locked" && dpm.getLockTaskFeatures(admin) and overview == 0
    }.getOrDefault(false)

    /**
     * Android finishes locked tasks when their package leaves the lock-task list. Never
     * unpin Home, change features, or grant the stock launcher. Serialize with policy writes
     * and verification so a sync cannot mistake the temporary subset for missing containment.
     */
    internal fun closeChildTask(context: Context, pkg: String): Boolean {
        if (!needsLocalRecents(context) || !canLaunchChildApp(context, pkg) || pkg == context.packageName ||
            pkg in PARENT_ONLY_PACKAGES || pkg in protectedServicePackages(context) ||
            pkg == defaultDialerPackage(context) || pkg in homeProviderPackages(context.packageManager)
        ) return false
        val dpm = context.getSystemService(DevicePolicyManager::class.java)
        val admin = ComponentName(context, MdmDeviceAdminReceiver::class.java)
        fun activePolicy() = cachedPolicy()?.takeIf {
            LauncherPreferences.mdm().lockReason() == LockReason.NONE &&
                !ParentGoogleSetup.needsRecovery(context) && !ParentGoogleSetup.isActive() &&
                !OfflineOverride.isActive() && !LauncherPreferences.mdm().restrictionsPaused() &&
                PolicyAccessDecision.from(it).requiresManagedHome(it.kioskRequired()) &&
                observedLockTaskMode(context) == "locked"
        }
        return synchronized(this) {
            val policy = activePolicy() ?: return false
            if (!verifiedGoogleContainment(context, policy)) return false
            val packages = dpm.getLockTaskPackages(admin).toSet()
            if (pkg !in packages || context.packageName !in packages ||
                packages != PolicyAccessDecision.from(policy).allowedPackages + context.packageName
            ) return false
            val remaining = packages - pkg
            try {
                dpm.setLockTaskPackages(admin, remaining.toTypedArray())
                check(dpm.getLockTaskPackages(admin).toSet() == remaining)
            } finally {
                // Never replay an old allowlist over a schedule change or recovery.
                for (attempt in 1..2) {
                    val current = activePolicy() ?: break
                    if (dpm.getLockTaskPackages(admin).toSet() != remaining ||
                        !restoreAfterTaskClose(packages, PolicyAccessDecision.from(current), context.packageName)
                    ) break
                    try {
                        dpm.setLockTaskPackages(admin, packages.toTypedArray())
                    } catch (failure: RuntimeException) {
                        Log.w(LOG_TAG, "Could not restore task list on attempt $attempt", failure)
                    }
                }
            }
            verifiedGoogleContainment(context, activePolicy())
        }
    }

    private fun defaultDialerPackage(context: Context): String? = try {
        (context.getSystemService(Context.TELECOM_SERVICE) as TelecomManager).defaultDialerPackage
    } catch (e: Exception) {
        Log.w(LOG_TAG, "Couldn't read default dialer package", e)
        null
    }

    /**
     * setLockTaskFeatures is a cheap Binder call - one immediate retry after a failed
     * write-then-verify is trivial insurance against a transient platform hiccup, not a real
     * performance concern. Reads back [DevicePolicyManager.getLockTaskFeatures] rather than
     * trusting the setter not to throw, since a silent mismatch is exactly what would otherwise
     * let a device get pinned without the keyguard bit actually applied.
     */
    private fun applyLockTaskFeaturesVerified(dpm: DevicePolicyManager, admin: ComponentName, features: Int): Boolean {
        repeat(2) { attempt ->
            try {
                dpm.setLockTaskFeatures(admin, features)
                if (dpm.getLockTaskFeatures(admin) == features) {
                    recordControl(EnforcementControlResult(
                        "lock_task_features", features.toString(), "applied", observed = features.toString(),
                    ))
                    return true
                }
                Log.w(
                    LOG_TAG,
                    "setLockTaskFeatures didn't verify on attempt ${attempt + 1} " +
                        "(wanted $features, got ${dpm.getLockTaskFeatures(admin)})"
                )
            } catch (e: Exception) {
                Log.w(LOG_TAG, "setLockTaskFeatures threw on attempt ${attempt + 1}", e)
            }
        }
        recordControl(EnforcementControlResult(
            "lock_task_features", features.toString(), "refused",
            observed = try { dpm.getLockTaskFeatures(admin).toString() } catch (_: Exception) { null },
        ))
        return false
    }

    private fun applyRadioRestrictions(dpm: DevicePolicyManager, admin: ComponentName, childMode: Boolean) {
        setRestriction(dpm, admin, UserManager.DISALLOW_CONFIG_WIFI, childMode)
        setRestriction(dpm, admin, UserManager.DISALLOW_CHANGE_WIFI_STATE, childMode)
        setRestriction(dpm, admin, UserManager.DISALLOW_ADD_WIFI_CONFIG, childMode)
        setRestriction(dpm, admin, UserManager.DISALLOW_AIRPLANE_MODE, childMode)
        setRestriction(dpm, admin, UserManager.DISALLOW_BLUETOOTH, false)
        setRestriction(dpm, admin, UserManager.DISALLOW_CONFIG_BLUETOOTH, childMode)
    }

    /**
     * Sets Android's always-on-VPN requirement on the launcher's own package via
     * [DevicePolicyManager.setAlwaysOnVpnPackage] - [KidVpnService] is now the device's only VPN
     * (the standalone Tailscale app and its managed-config/exit-node plumbing are retired; tsnet is
     * embedded directly, see [TsnetClient], and doesn't register as a VpnService at all). This is
     * what makes Android auto-start/restart the service as needed, independent of anything this app
     * does itself.
     *
     * Lockdown is deliberately NOT enabled here - unconditional, not gated on any policy field,
     * because it's actively wrong for this VPN's design, not just risky. Confirmed live: with
     * lockdown on, once this VPN becomes the system default network, `dumpsys connectivity` showed
     * its routes as only the one fake-DNS-server address plus an explicit `::/0 unreachable` -
     * [KidVpnService] deliberately never adds a general/default route (see that class's doc comment
     * on why: it's what makes the "everything else flows over the real network untouched" design
     * work at all when NOT locked down). Lockdown forces every app's traffic onto this network
     * regardless of what routes it declares, so with no default route to fall back to, general
     * internet connectivity broke device-wide - not a hypothetical, reproduced on the very first
     * live test of this code. This is the exact same failure mode as the old
     * Tailscale-without-an-exit-node bug (github.com/tailscale/tailscale#12925) that motivated
     * gating lockdown on an exit node being configured for that VPN - except here there's no
     * equivalent "configure a broader route" escape hatch to gate on, since narrow routing is
     * permanent by design, not a transient unconfigured state. Without lockdown, Android's
     * always-on designation still auto-restarts the service and still blocks a kid from disabling
     * it via Settings (both Device-Owner-enforced); the only thing lost is that DNS briefly goes
     * unfiltered through the OS's normal path if the service is ever down, which is an acceptable
     * gap next to bricking the device's entire network.
     *
     * [vpnFilterEnabled] is [PolicyResponse.vpnFilterEnabled] - a per-device admin toggle for the
     * filter itself (independent of the lockdown discussion above). When off, both the always-on
     * designation and the running service are torn down; when on, both are (re)established. Also
     * caches the value so [com.kidslauncher.mdm.Application.onCreate]'s cold-start
     * [KidVpnService.start] call - which runs before any policy has ever been fetched - knows
     * whether to start the service at all, rather than always starting and then immediately
     * stopping it again once this function runs on the first sync.
     */
    /** Caches [PolicyResponse.vpnBypassPackages] for [KidVpnService], which compares it with the
     * apps its tunnel currently leaves out whenever [KidVpnService.start] runs (every apply) and
     * rebuilds the tunnel if they differ. */
    private fun cacheVpnBypassPackages(packages: List<String>) {
        val json = ServerJson.encodeToString(packages.distinct().sorted())
        if (json != LauncherPreferences.mdm().vpnBypassPackagesJson()) {
            LauncherPreferences.mdm().vpnBypassPackagesJson(json)
        }
    }

    /**
     * Sets up any preinstalled app the parent allowed that's on the phone but not installed for
     * this user - e.g. one skipped in the phone's own setup (confirmed on the Moto G Play: Clock
     * and Calculator ticked on the parent site, missing from the launcher and from Android's own
     * app list). [controllablePackages] reports such apps (it has to list packages Android doesn't
     * show, to find ones this app hid itself), so the parent sees them and can tick them;
     * `enableSystemApp` is the Device Owner way to install an existing system package for the
     * user. Hidden-by-us apps aren't affected - they keep `FLAG_INSTALLED`.
     */
    private fun restoreAllowedSystemApps(
        dpm: DevicePolicyManager,
        admin: ComponentName,
        context: Context,
        allowlist: List<String>?,
    ) {
        val pm = context.packageManager
        for (packageName in allowlist.orEmpty()) {
            val info = try {
                pm.getApplicationInfo(packageName, PackageManager.MATCH_UNINSTALLED_PACKAGES)
            } catch (e: PackageManager.NameNotFoundException) {
                continue
            }
            val system = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            val installed = (info.flags and ApplicationInfo.FLAG_INSTALLED) != 0
            if (!system || installed) continue
            try {
                dpm.enableSystemApp(admin, packageName)
                Log.i(LOG_TAG, "Set up preinstalled app $packageName for this user (allowed by parent)")
            } catch (e: Exception) {
                Log.w(LOG_TAG, "Couldn't set up preinstalled app $packageName", e)
            }
        }
    }

    private fun applyVpnRestrictions(
        context: Context,
        dpm: DevicePolicyManager,
        admin: ComponentName,
        vpnFilterEnabled: Boolean,
    ) {
        LauncherPreferences.mdm().vpnFilterEnabled(vpnFilterEnabled)
        BootState.prefs(context).edit().putBoolean("dnsFilterEnabled",vpnFilterEnabled).apply()
        try {
            if (AppNetworkPolicy.enabled(context)) {
                LauncherPreferences.mdm().vpnFilterEnabled(true)
                AppNetworkPolicy.enforceVpn(context)
                return
            }
            if (vpnFilterEnabled) {
                dpm.setAlwaysOnVpnPackage(admin, context.packageName, false)
                KidVpnService.start(context)
            } else {
                dpm.setAlwaysOnVpnPackage(admin, null, false)
                KidVpnService.stop(context)
            }
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Failed to apply VPN filter enabled state", e)
        }
    }

    /**
     * Locks Android's system-wide Private DNS to Opportunistic (never a specific host - the retired
     * DoT-to-Pi approach's `setGlobalPrivateDnsModeSpecifiedHost` call lived here previously, see
     * this repo's CLAUDE.md) and prevents it being switched away via
     * [UserManager.DISALLOW_CONFIG_PRIVATE_DNS]. Unconditional on every `apply()` call, not gated on
     * any policy field - closes the one gap [KidVpnService]'s DNS filtering can't otherwise cover on
     * its own: a kid manually switching Private DNS to Strict mode against some other resolver would
     * produce encrypted DoT traffic on port 853 that this app can't inspect, silently bypassing
     * filtering entirely. Opportunistic mode, by contrast, only *attempts* DoT and transparently
     * falls back to plain port-53 DNS if that fails - which is exactly what happens against
     * [KidVpnService]'s own fake DNS server, since it deliberately doesn't answer on port 853 (see
     * that class's doc comment on why it must stay DoT-silent for this to work).
     */
    private fun applyPrivateDnsLock(
        dpm: DevicePolicyManager,
        admin: ComponentName,
    ) {
        try {
            dpm.setGlobalPrivateDnsModeOpportunistic(admin)
            dpm.addUserRestriction(admin, UserManager.DISALLOW_CONFIG_PRIVATE_DNS)
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Failed to apply Private DNS lock", e)
        }
    }

    /**
     * Blocks installing apps from outside the device's trusted app store (sideloaded APKs - e.g.
     * one downloaded via an allowlisted browser). Not gated on any policy field, but - unlike
     * [applyPrivateDnsLock], which this was originally modeled on - IS lifted while an offline
     * override or the pause-restrictions kill-switch is active, via [blockSideloading]. Confirmed
     * live this needed to be the standing rule for every restriction added here going forward, not
     * just this one: the whole point of those overrides is a guaranteed, fully-unblocked device
     * when something's wrong, and there's no such thing as a restriction a parent can't reach
     * through their own offline PIN if they need to. Doesn't affect the device's own app store
     * (Play Store / GrapheneOS's, if present) installing or updating apps, nor this app's own
     * Device-Owner `PackageInstaller`-based tracked-app pushes (see `AppInstaller.kt`) - both go
     * through a privileged install path this restriction doesn't gate at all, only the
     * user-facing "install unknown apps" permission a browser/file manager would otherwise need.
     * Sets both the plain and device-wide ("_GLOBALLY") restrictions together since the public
     * docs don't clearly distinguish which one a Device Owner on a single-user device (no separate
     * work profile) actually needs to enforce this - costs nothing to set both.
     *
     * Doesn't, on its own, stop a kid from *opening* an already-installed app that isn't on the
     * allowlist - that's [enforceOnNewPackage]'s job for anything installed after this policy
     * first applied, same as the regular suspend/hide loop above for anything already present
     * ([enforceOnNewPackage] already respects the same overrides independently, since it runs
     * outside this function entirely - see its own doc comment).
     */
    private fun applySideloadRestriction(dpm: DevicePolicyManager, admin: ComponentName, blockSideloading: Boolean) {
        setRestriction(dpm, admin, UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES, blockSideloading)
        setRestriction(dpm, admin, UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY, blockSideloading)
    }

    /**
     * Pushes a Chrome enterprise-policy bundle to the kids-mdm-browser fork via Android's
     * managed-configuration mechanism (`DevicePolicyManager.setApplicationRestrictions` ->
     * Chrome's built-in `AppRestrictionsProvider` on the browser side - no browser-side patch
     * needed for this to take effect, only for it to *not* be strippable by the kid). A no-op if
     * the browser isn't installed (`NameNotFoundException`) - safe to call unconditionally on
     * every [apply] cycle, same tolerance pattern as every other per-package call in this file.
     *
     * Scope is deliberately narrow: DNS-based blocking is handled elsewhere (KidVpnService's
     * on-device filter / the server's DNS blocklist), so this only closes the browser-side gaps
     * that would otherwise route around it or hide activity from the history journal -
     * Secure DNS (would bypass the DNS filter entirely), Incognito/Guest mode (would hide
     * browsing from [performBrowserHistorySync]), developer tools and extension installs
     * (both plausible tamper vectors on a kid's device), and the browser's own proxy settings
     * (another potential bypass route). Same "fully open" treatment as every other restriction
     * in [apply] while an override is active - [locked] is false in that case and every value
     * below reverts to Chrome's un-managed default.
     *
     * Policy keys/types follow https://chromeenterprise.google/policies/ as of Chrome 151;
     * verify against `chrome://policy` on the actual device after the first build, since Android
     * app-restriction bundle typing (plain values vs. JSON-encoded strings for object/array
     * policies) isn't unit-testable from here.
     */
    private fun applyBrowserPolicy(dpm: DevicePolicyManager, admin: ComponentName, context: Context, locked: Boolean) {
        try {
            context.packageManager.getApplicationInfo(BROWSER_PACKAGE_NAME, 0)
        } catch (e: PackageManager.NameNotFoundException) {
            return
        }

        val bundle = if (!locked) {
            Bundle()
        } else {
            Bundle().apply {
                putString("DnsOverHttpsMode", "off")
                putInt("IncognitoModeAvailability", 1) // 1 = Disabled
                putBoolean("BrowserGuestModeEnabled", false)
                putInt("DeveloperToolsAvailability", 2) // 2 = DeveloperToolsDisallowed
                putStringArray("ExtensionInstallBlocklist", arrayOf("*"))
                // Object-valued policy - Chrome's Android provider expects these JSON-encoded,
                // unlike the scalar policies above (Android restriction bundles have no native
                // nested-object type).
                putString("ProxySettings", """{"ProxyMode":"system"}""")
            }
        }

        try {
            dpm.setApplicationRestrictions(admin, BROWSER_PACKAGE_NAME, bundle)
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Failed to set browser app restrictions", e)
        }
    }

    /**
     * Suspends/hides a single newly-installed package immediately if it's not on the current
     * allowlist, rather than waiting for the next full [apply] cycle (up to the 5-minute periodic-
     * sync backstop). Called from [com.kidslauncher.mdm.Application]'s `LauncherApps.Callback
     * .onPackageAdded`, which fires the instant Android finishes installing anything - on-device,
     * no network round-trip, regardless of whether the install came from an app store or (if
     * [applySideloadRestriction] hasn't been set, or the app was already present before it was) a
     * sideloaded APK. Deliberately narrower than a full [apply] pass: only this one package needs
     * checking, so there's no reason to re-touch every other controllable package's state on every
     * single install event.
     */
    fun enforceOnNewPackage(context: Context, packageName: String) {
        // LauncherApps callbacks can arrive while managed provisioning is still presenting its
        // wizard. Treat them exactly like the regular enforcement pass: a package install must not
        // make the wizard disappear underneath itself.
        if (!androidSetupComplete(context)) return
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        if (!dpm.isDeviceOwnerApp(context.packageName)) return
        if (packageName == context.packageName) return
        if (packageName in bootExemptPackages(context)) return
        // Package callbacks include headless/system updates too. The periodic path deliberately
        // never acts on those packages; keep this path identical rather than turning an OEM
        // dependency into a one-off suspension hazard.
        if (packageName !in controllablePackages(context)) return
        // Package install/update callbacks converge permission overrides without waiting for the
        // next server heartbeat. The policy is locally cached and therefore works offline too.
        PermissionPolicyEnforcer.enforcePackage(
            context,
            packageName,
            cachedPolicy()?.permissionPolicy,
        )
        if (OfflineOverride.isActive() || LauncherPreferences.mdm().restrictionsPaused()) return

        if(packageName==PLAY_STORE_PACKAGE) {
            enforceGoogleContainment(context)
            return
        }
        val admin = ComponentName(context, MdmDeviceAdminReceiver::class.java)
        applyUninstallProtection(dpm,admin,packageName,packageName !in cachedPolicy()?.packagesToUninstall.orEmpty())
        if (PolicyAccessDecision.from(cachedPolicy()).allows(packageName)) {
            // Play installs and re-approvals can retain old hidden/suspended state.
            // Reconcile both states while preserving app-group suspension.
            AppGroups.enforce(context, cachedPolicy())
            return
        }
        ManagementEventProducer.offer(
            ManagementEventCandidate(
                type = ManagementEventCandidate.Type.UNAUTHORIZED_PACKAGE_OBSERVED,
                packageName = packageName,
                reason = "package-added outside accepted policy",
            )
        )
        try {
            val notSuspended = dpm.setPackagesSuspended(admin, arrayOf(packageName), true)
            if (!notSuspended.isNullOrEmpty()) {
                Log.w(LOG_TAG, "Platform refused to suspend newly-installed $packageName")
            }
            val hiddenOk = dpm.setApplicationHidden(admin, packageName, hideUnapprovedPackage(packageName))
            if (!hiddenOk) {
                Log.w(LOG_TAG, "Platform refused to hide newly-installed $packageName")
            }
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Failed to suspend newly-installed $packageName", e)
        }
    }

    /**
     * Un-hides/un-suspends every [bootExemptPackages] entry on every [apply] - excluding them
     * from [controllablePackages] alone would leave a device that was enforced by an older build
     * (Settings already hidden) stuck that way forever, since the main loop no longer visits them.
     * A no-op while this app's own HOME is direct-boot-aware (the set is empty then).
     */
    private fun restoreBootExemptPackages(
        dpm: DevicePolicyManager,
        admin: ComponentName,
        context: Context,
    ) {
        val pm = context.packageManager
        for (packageName in bootExemptPackages(context) - context.packageName) {
            try {
                if (dpm.isApplicationHidden(admin, packageName)) {
                    val ok = dpm.setApplicationHidden(admin, packageName, false)
                    Log.i(LOG_TAG, "Un-hid HOME provider $packageName (ok=$ok)")
                }
                if (pm.isPackageSuspended(packageName)) {
                    val failed = dpm.setPackagesSuspended(admin, arrayOf(packageName), false)
                    Log.i(LOG_TAG, "Un-suspended HOME provider $packageName (failed=${failed?.toList()})")
                }
            } catch (e: PackageManager.NameNotFoundException) {
                // Not installed on this device (e.g. the hardcoded Settings backstop) - nothing to do.
            } catch (e: Exception) {
                Log.w(LOG_TAG, "Failed to restore HOME provider $packageName", e)
            }
        }
    }

    private fun applyUninstallProtection(dpm:DevicePolicyManager,admin:ComponentName,pkg:String,blocked:Boolean) {
        try {
            if(dpm.isUninstallBlocked(admin,pkg)!=blocked) dpm.setUninstallBlocked(admin,pkg,blocked)
            val observed=dpm.isUninstallBlocked(admin,pkg)
            recordControl(EnforcementControlResult("uninstall_block", "$pkg=$blocked",
                if(observed==blocked) "applied" else "refused", observed=observed.toString()))
        } catch(e:Exception) {
            recordControl(EnforcementControlResult("uninstall_block","$pkg=$blocked","failed",detail=e.javaClass.simpleName))
        }
    }

    private fun setRestriction(
        dpm: DevicePolicyManager,
        admin: ComponentName,
        restriction: String,
        enabled: Boolean,
    ) {
        try {
            val previous = dpm.getUserRestrictions(admin).getBoolean(restriction)
            if (previous == enabled) {
                recordControl(EnforcementControlResult("user_restriction:$restriction", enabled.toString(),
                    "unchanged", observed = previous.toString()))
                return
            }
            if (enabled) {
                dpm.addUserRestriction(admin, restriction)
            } else {
                dpm.clearUserRestriction(admin, restriction)
            }
            val observed = dpm.getUserRestrictions(admin).getBoolean(restriction)
            recordControl(EnforcementControlResult("user_restriction:$restriction", enabled.toString(),
                if (observed == enabled) "applied" else "refused", observed = observed.toString()))
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Failed to ${if (enabled) "add" else "clear"} restriction $restriction", e)
            recordControl(EnforcementControlResult("user_restriction:$restriction", enabled.toString(),
                "failed", detail = e.message ?: e.javaClass.simpleName))
        }
    }

    /**
     * The regular "set as default launcher" flow ([com.kidslauncher.mdm.setDefaultHomeScreen]) is
     * just a user-revocable preference - a reinstall/reboot race, or a kid holding down the home
     * button, can fall back to another HOME-capable app (e.g. the OS's own stock launcher) if one
     * is installed. As device owner we can pin this unconditionally instead.
     */
    private fun enforceDefaultHome(dpm: DevicePolicyManager, admin: ComponentName, context: Context) {
        val filter = IntentFilter(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
            addCategory(Intent.CATEGORY_DEFAULT)
        }
        try {
            dpm.addPersistentPreferredActivity(
                admin, filter, ComponentName(context, HomeActivity::class.java)
            )
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Failed to set persistent preferred HOME activity", e)
        }
    }
}
