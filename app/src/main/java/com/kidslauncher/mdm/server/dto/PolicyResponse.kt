package com.kidslauncher.mdm.server.dto

import kotlinx.serialization.Serializable

/**
 * Response from `GET /api/devices/policy`. Legacy responses omit [appAccessMode], where null/empty
 * [allowlist] retains the old unrestricted meaning. New-capability allowlist mode treats an empty
 * list as no optional/user applications; unrestricted is an explicit parent choice. Minute
 * fields are minutes-since-midnight, same representation [com.kidslauncher.mdm.server.KidModeEnforcer]
 * already expects - null or a matching start/end means "no restriction" for that window.
 * [kioskDesired] is the server-authoritative kiosk switch: the admin site sets it, the device
 * applies it automatically on its next sync - there is no on-device way to change it.
 * [lockTaskFeatures] is the raw bitmask for `DevicePolicyManager.setLockTaskFeatures` (0 = every
 * system-chrome feature disabled while pinned, matching this app's previous hardcoded behavior).
 * [overridePinHash]/[overridePinSalt] back the offline override PIN (see [com.kidslauncher.mdm.ui.LockActivity])
 * - both null means no PIN is configured for this device.
 * [quickControlsMask] is the raw bitmask for which switches show up on the launcher's
 * swipe-left-from-home "Quick Controls" screen (1 = WiFi, 2 = Bluetooth, 4 = brightness) - see
 * [com.kidslauncher.mdm.ui.quickcontrols.QuickControlsActivity].
 * [pendingCommand] is Find My Device's remote-command queue (ring/lock/wipe) - see
 * [com.kidslauncher.mdm.server.LocateCommands] and [MdmSyncWorker]'s dispatch of it.
 * [dnsFilterVersion]/[dnsUpstreamProvider] are the on-device DNS filtering fields - see
 * [com.kidslauncher.mdm.server.DnsFilterEngine]. The standalone-Tailscale-app fields
 * (`requireTailscale`/`tailscaleExitNodeId`) and the DoT-to-Pi Private DNS field
 * (`forcePrivateDnsToPi`) that used to live here are gone along with the code that read them - see
 * this repo's CLAUDE.md for the on-device-filtering/embedded-tsnet migration this was part of.
 * [vpnFilterEnabled] is a per-device admin toggle for [com.kidslauncher.mdm.server.KidVpnService]
 * itself (not a blocklist/domain setting) - see [com.kidslauncher.mdm.server.AppEnforcer.applyVpnRestrictions].
 * Defaults true; a parent can turn off ad/content filtering for a specific kid's device entirely.
 * [packagesToUninstall] are packages the admin unchecked in the "Apps to install" list while they
 * were still on the device - [MdmSyncWorker] uninstalls each silently (Device Owner privilege, no
 * confirmation dialog) on every sync where this is non-empty; the server clears an entry once a
 * later status report confirms the package is actually gone, not on any client-side acknowledgement.
 * [lockOverride] is a parent's "Lock now" (`"lock"`) / "Unlock now" (`"unlock"`) from the admin
 * site, beating the bedtime/screen-time schedule until [lockOverrideUntilMs] (epoch millis,
 * checked against the device clock; null = until the parent puts it back on the schedule). null
 * means follow the schedule - see [com.kidslauncher.mdm.server.KidModeEnforcer].
 * [appGroups] are the parent's app groups (shared daily limit / allowed hours / pause per group) -
 * see [com.kidslauncher.mdm.server.AppGroups]. Empty from servers older than v0.23.0.
 * [vpnBypassPackages] are apps left out of [com.kidslauncher.mdm.server.KidVpnService]'s tunnel
 * entirely, for apps that refuse to work while a VPN is running (server v0.26.0+).
 */
@Serializable
data class PolicyResponse(
    val networkRules: Map<String, Int> = emptyMap(),
    val speakerMax: Int = 100,
    val wiredMax: Int = 100,
    val bluetoothMax: Int = 100,
    /** Enrollment-generation authority from server Prompt 02; changes require identity reconciliation. */
    val policyEpoch: String? = null,
    /** Durable server authority; stale revisions are rejected before replacing the local cache. */
    val policyRevision: Long? = null,
    /** `setup_required` or `active` when the server supports the policy-state capability. */
    val policyState: String? = null,
    /** `allowlist` or explicitly-authorized `unrestricted`; absent retains legacy wire behavior. */
    val appAccessMode: String? = null,
    val allowlist: List<String>? = null,
    val weekdayStartMinutes: Int? = null,
    val weekdayEndMinutes: Int? = null,
    val weekendStartMinutes: Int? = null,
    val weekendEndMinutes: Int? = null,
    val bedtimeStartMinutes: Int? = null,
    val bedtimeEndMinutes: Int? = null,
    val kioskDesired: Boolean = false,
    val kioskPauseUntilMs: Long = 0,
    val lockTaskFeatures: Long = 0,
    val overridePinHash: String? = null,
    val overridePinSalt: String? = null,
    val quickControlsMask: Long = 0,
    val pendingCommand: PendingCommand? = null,
    val vpnFilterEnabled: Boolean = true,
    val googlePlayCompatibility: Boolean = false,
    val dnsFilterVersion: String? = null,
    val dnsUpstreamProvider: String = "cloudflare",
    val packagesToUninstall: List<String> = emptyList(),
    val lockOverride: String? = null,
    val lockOverrideUntilMs: Long? = null,
    val appGroups: List<AppGroupPolicy> = emptyList(),
    val vpnBypassPackages: List<String> = emptyList(),
    /** Runtime-permission and hardware policy enforced by the Device Owner. */
    val permissionPolicy: PermissionPolicy? = null,
)

/**
 * `defaults` applies to every safe, user-facing installed app that declares the named dangerous
 * permission; `apps` then overrides that result for one such app. The launcher and headless/core
 * system packages are deliberately outside this broad scope (see PermissionPolicyEnforcer).
 */
@Serializable
data class PermissionPolicy(
    val defaultState: String = "default",
    val cameraDisabled: Boolean = false,
    val microphoneDisabled: Boolean = false,
    val defaults: Map<String, String> = emptyMap(),
    val apps: Map<String, Map<String, String>> = emptyMap(),
    val denyUnlisted: Boolean = false,
)
