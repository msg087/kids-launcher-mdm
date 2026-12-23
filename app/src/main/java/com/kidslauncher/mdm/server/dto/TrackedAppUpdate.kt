package com.kidslauncher.mdm.server.dto

import kotlinx.serialization.Serializable

/** One entry from `GET /api/devices/apps` - an app tracked from a GitHub repo's Releases (see
 * kid-phone-server's `handlers::tracked_apps`), generalizing the launcher's own self-update to
 * arbitrary third-party apps. [downloadUrl] is per-entry (unlike the launcher's fixed download
 * endpoint) since there can be many tracked apps, each with its own cached APK. [id] is the
 * server's stable tracked-app id - what [MdmSyncWorker] actually keys install-state/caching off
 * of now, not [packageName] (typing a real Android package name is optional server-side these
 * days - see kid-phone-server's tracked_app_add.html - so it can no longer be trusted to be
 * present or unique). [isLauncher] replaces the old `packageName == BuildConfig.APPLICATION_ID`
 * string comparison for deciding whether an install is the launcher's own self-update. */
@Serializable
data class TrackedAppUpdate(
    val vpsReplacementAuthorized: Boolean = false,
    val id: Long,
    /** Admin-facing catalog name (e.g. "Tailscale") - used for the install-progress
     * notification, since [packageName] can be blank now. */
    val name: String,
    val packageName: String,
    val releaseTag: String,
    /** Immutable C1-C identity. Missing on a legacy server means this release is ineligible. */
    val releaseId: String? = null,
    val downloadUrl: String,
    /** Bytes in [downloadUrl]'s file (server v0.24.5+) - with the splits' sizes, lets progress
     * and time left be measured in bytes rather than per file. */
    val size: Long? = null,
    val isLauncher: Boolean,
    /** Split APKs (Google Play apps, server v0.24.0+) installed in the same session as
     * [downloadUrl]'s base APK - empty for a single-APK release. The server only sends these to
     * launchers that report a version code that can install them (v0.55.0+). */
    val splits: List<TrackedAppSplit> = emptyList(),
)

@Serializable
data class TrackedAppSplit(
    val name: String,
    val downloadUrl: String,
    val size: Long? = null,
)
