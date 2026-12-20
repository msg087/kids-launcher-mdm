package com.kidslauncher.mdm.server.dto

import kotlinx.serialization.Serializable

/** Body for `POST /api/devices/status` - a best-effort heartbeat; a failed send must never affect
 * the local lock decision, only the admin site's visibility into it. */
@Serializable
data class StatusReportRequest(
    val googlePlayCompatibility: Boolean? = null,
    val googlePlayContainment: Boolean? = null,
    val networkUsage: NetworkUsage? = null,
    val mediaVolume: Int? = null,
    val mediaOutput: String? = null,
    val volumeEnforcement: String? = null,
    val lockReason: String,
    val kioskEngaged: Boolean,
    val installedApps: List<InstalledApp>? = null,
    val appVersion: String? = null,
    val appVersionCode: Int? = null,
    val dnsForwardingStatus: String? = null,
    val offlineOverrideUsed: Boolean = false,
    val location: LocationReport? = null,
    /** Whether Android's usage access is granted - app-group daily limits need it. */
    val usageAccessGranted: Boolean? = null,
    /** `available` only when GET_USAGE_STATS can be queried; otherwise limits are unprovable. */
    val usageAccessState: String? = null,
    /** Platform usage events are best-effort foreground accounting, not exact multiwindow/PiP time. */
    val usageAccounting: String? = null,
    val appGroupUsage: List<AppGroupUsageReport>? = null,
    val permissionResults: List<PermissionResult>? = null,
    /** Desired DPM controls and their setter/readback outcome, bounded on-device. */
    val enforcementControls: List<EnforcementControlResult>? = null,
    /** Intended packages are separate from Android's observed NONE/PINNED/LOCKED mode. */
    val desiredLockTaskPackages: List<String>? = null,
    val observedLockTaskMode: String? = null,
    val launcherPolicyV2: Boolean,
    /**
     * Kept false until the server supplies an authenticated enrollment generation and time basis.
     * This prevents it from issuing expiry-bound destructive work to this client.
     */
    val durableCommandsV1: Boolean = false,
    val onlineWipeV1: Boolean = false,
    val sdkInt: Int? = null,
    val abiList: List<String>? = null,
    val buildFingerprint: String? = null,
    val lastAppliedPolicyRevision: Long? = null,
    val controlFailures: List<ControlFailure>? = null,
)

@Serializable
data class ControlFailure(val control: String, val reason: String)

@Serializable
data class NetworkUsage(val state: String, val enforcement: String, val bootUp: Long, val bootDown: Long, val apps: List<NetworkCounter>)
@Serializable
data class NetworkCounter(val name: String, val up: Long, val down: Long)
