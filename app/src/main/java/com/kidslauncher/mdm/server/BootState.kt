package com.kidslauncher.mdm.server

import android.content.Context
import android.content.SharedPreferences
import com.kidslauncher.mdm.launcherPreferencesReady
import com.kidslauncher.mdm.preferences.LauncherPreferences

/**
 * The two values Find My Device needs before the first unlock after a reboot - the server URL and
 * this device's API token - mirrored into device-protected storage, which (unlike
 * [LauncherPreferences]' credential-encrypted storage) is readable from boot. Deliberately nothing
 * else: device-protected storage is encrypted with a hardware-bound key that doesn't depend on the
 * user's PIN, so anything here is only as safe as the phone is against a before-first-unlock
 * exploit. Network-rule and volume caches below are also device-protected for offline recovery.
 *
 * [LauncherPreferences] stays the source of truth; [mirror] copies from it whenever the app runs
 * unlocked ([com.kidslauncher.mdm.Application.initAfterUnlock] and every [performMdmSync]), so a
 * re-enroll or server URL change reaches this copy within one sync.
 */
object BootState {
    private const val PREFS_NAME = "boot_state"
    private const val KEY_SERVER_URL = "server_url"
    private const val KEY_DEVICE_TOKEN = "device_token"
    private const val KEY_ENROLLMENT_GENERATION = "enrollment_generation"

    data class Credentials(
        val serverUrl: String,
        val deviceToken: String,
        val enrollmentGeneration: String? = null,
    )

    /** Device-protected [SharedPreferences] - safe to use before the first unlock. */
    fun prefs(context: Context): SharedPreferences =
        context.createDeviceProtectedStorageContext()
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** Unlocked only - reads [LauncherPreferences]. */
    fun mirror(context: Context) {
        // Remove only the obsolete transport credential; enrollment/token/cache stay intact.
        LauncherPreferences.getSharedPreferences().edit().remove("mdm.tailscale_auth_key").apply()
        val mdm = LauncherPreferences.mdm()
        val serverUrl = mdm.serverUrl()
        val deviceToken = mdm.deviceToken()
        val prefs = prefs(context)
        val sameIdentity = prefs.getString(KEY_SERVER_URL, null) == serverUrl &&
            prefs.getString(KEY_DEVICE_TOKEN, null) == deviceToken
        if (sameIdentity) {
            return
        }
        prefs.edit()
            .putString(KEY_SERVER_URL, serverUrl)
            .putString(KEY_DEVICE_TOKEN, deviceToken)
            // A token/origin change is a new authority until enrollment supplies its generation.
            .remove(KEY_ENROLLMENT_GENERATION)
            .remove("speakerMax").remove("wiredMax").remove("bluetoothMax")
            .remove("networkRules")
            .remove("networkDeadlineState")
            .remove("networkRecoveryUntil")
            .remove("vpnFirewallEnabled").remove("ownsVpnFirewall")
            .apply()
    }

    /**
     * The server URL + device token from whichever store is readable right now - null if this
     * device isn't enrolled. Safe to call before or after the first unlock.
     */
    fun credentials(context: Context): Credentials? {
        val serverUrl: String?
        val deviceToken: String?
        if (launcherPreferencesReady) {
            val mdm = LauncherPreferences.mdm()
            serverUrl = mdm.serverUrl()
            deviceToken = mdm.deviceToken()
        } else {
            val prefs = prefs(context)
            serverUrl = prefs.getString(KEY_SERVER_URL, null)
            deviceToken = prefs.getString(KEY_DEVICE_TOKEN, null)
        }
        if (serverUrl.isNullOrBlank() || deviceToken.isNullOrBlank()) return null
        return Credentials(serverUrl, deviceToken, prefs(context).getString(KEY_ENROLLMENT_GENERATION, null))
    }

    /** Called only after a successful enrollment response. Old-generation ledger rows stay inert. */
    fun recordEnrollmentGeneration(context: Context, generation: String?) {
        if (generation == prefs(context).getString(KEY_ENROLLMENT_GENERATION, null)) return
        prefs(context).edit().putString(KEY_ENROLLMENT_GENERATION, generation)
            .remove("networkRules").remove("networkDeadlineState").remove("networkRecoveryUntil").remove("vpnFirewallEnabled").remove("ownsVpnFirewall").remove("speakerMax").remove("wiredMax").remove("bluetoothMax").commit()
    }

}
