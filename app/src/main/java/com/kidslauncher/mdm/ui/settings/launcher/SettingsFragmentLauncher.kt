package com.kidslauncher.mdm.ui.settings.launcher

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanIntentResult
import com.journeyapps.barcodescanner.ScanOptions
import com.kidslauncher.mdm.BuildConfig
import com.kidslauncher.mdm.R
import com.kidslauncher.mdm.copyToClipboard
import com.kidslauncher.mdm.getDeviceInfo
import com.kidslauncher.mdm.server.AppEnforcer
import com.kidslauncher.mdm.server.AppGroups
import com.kidslauncher.mdm.server.BlockedEventLog
import com.kidslauncher.mdm.server.OfflineOverride
import com.kidslauncher.mdm.server.MdmDeviceAdminReceiver
import com.kidslauncher.mdm.server.QuickControls
import com.kidslauncher.mdm.server.UnifiedPushRegistrationReceiver
import com.kidslauncher.mdm.server.UnifiedPushRelay
import com.kidslauncher.mdm.server.applyProvisioningExtras
import com.kidslauncher.mdm.server.SetupDiagnostics
import com.kidslauncher.mdm.server.cachedPolicy
import com.kidslauncher.mdm.server.dto.ProvisioningExtras
import com.kidslauncher.mdm.server.performBrowserHistorySync
import com.kidslauncher.mdm.server.performJournalSync
import com.kidslauncher.mdm.server.performMdmSync
import com.kidslauncher.mdm.server.reevaluateLockReasonFromCache
import com.kidslauncher.mdm.openAppsList
import com.kidslauncher.mdm.preferences.LauncherPreferences
import com.kidslauncher.mdm.ui.LegalInfoActivity
import com.kidslauncher.mdm.ui.PlaySignInActivity
import com.kidslauncher.mdm.ui.settings.SettingsActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val LOG_TAG = "SettingsFragmentLauncher"

/**
 * "Set"/"Not set" alone left no way to tell *which* key is configured, or to notice a stale one
 * from a prior scan - reported directly after the Tailscale key visibly worked but the summary
 * gave no indication anything had actually changed. Shows just enough (a masked prefix plus the
 * real last 4 characters) to recognize the value without displaying the secret itself on a screen
 * anyone glancing at the phone could read.
 */
private fun maskedSecretSummary(value: String?): String {
    if (value.isNullOrBlank()) return "Not set"
    val tail = value.takeLast(4)
    return "••••••••$tail"
}


/**
 * The [SettingsFragmentLauncher] holds all of the app's settings on a single screen.
 */
class SettingsFragmentLauncher : PreferenceFragmentCompat() {

    // Must be registered unconditionally before the fragment reaches CREATED - registering this
    // lazily inside a click listener (e.g. only when the "Scan setup QR" preference is tapped)
    // throws, per the Activity Result API's own contract.
    private val scanSetupQrLauncher = registerForActivityResult(ScanContract()) { result ->
        handleSetupQrScanResult(result)
    }

    /** True while restrictions are lifted only so the parent can grant usage access - restored in
     * [onResume] once they come back. See [openUsageAccessSettings]. */
    private var liftedForUsageAccess = false
    private var overrideReportPendingBefore = false

    override fun onPreferenceTreeClick(preference: Preference): Boolean {
        val settings = activity as? SettingsActivity
        if (settings != null && !settings.hasParentAuthorization()) {
            Toast.makeText(
                requireContext(),
                R.string.settings_gate_session_expired,
                Toast.LENGTH_LONG,
            ).show()
            activity?.finish()
            return true
        }
        return super.onPreferenceTreeClick(preference)
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        setPreferencesFromResource(R.xml.preferences, rootKey)

        val hiddenApps = findPreference<Preference>(
            LauncherPreferences.apps().keys().hidden()
        )
        hiddenApps?.setOnPreferenceClickListener {
            openAppsList(requireContext(), hidden = true)
            true
        }

        val licenses = findPreference<Preference>("settings_meta_licenses")
        licenses?.setOnPreferenceClickListener {
            startActivity(Intent(requireContext(), LegalInfoActivity::class.java))
            true
        }

        val version = findPreference<Preference>("settings_meta_version")
        version?.summary = BuildConfig.VERSION_NAME
        version?.setOnPreferenceClickListener {
            copyToClipboard(requireContext(), getDeviceInfo(requireContext()))
            true
        }

        val mdm = LauncherPreferences.mdm()

        findPreference<Preference>("settings_setup_log")?.setOnPreferenceClickListener {
            val context = requireContext()
            val log = SetupDiagnostics.read(context)
            AlertDialog.Builder(context)
                .setTitle(R.string.settings_setup_log)
                .setMessage(log.ifBlank { getString(R.string.settings_setup_log_empty) })
                .setPositiveButton(android.R.string.ok, null)
                .apply {
                    if (log.isNotBlank()) setNeutralButton(android.R.string.copy) { _, _ ->
                        copyToClipboard(context, log)
                    }
                }
                .show()
            true
        }

        val serverUrl = findPreference<Preference>(mdm.keys().serverUrl())
        serverUrl?.summary = mdm.serverUrl().orNotSet()
        serverUrl?.setOnPreferenceClickListener {
            showEditTextDialog(
                requireContext(),
                getString(R.string.settings_mdm_server_url),
                mdm.serverUrl()
            ) { value ->
                mdm.serverUrl(value)
                serverUrl.summary = value.orNotSet()
            }
            true
        }


        val scanSetupQr = findPreference<Preference>("settings_mdm_scan_setup_qr")
        scanSetupQr?.setOnPreferenceClickListener {
            launchSetupQrScanner()
            true
        }

        val enrollNow = findPreference<Preference>("settings_mdm_enroll_now")
        enrollNow?.setOnPreferenceClickListener {
            showEditTextDialog(
                requireContext(),
                getString(R.string.dialog_enrollment_code_title),
                currentValue = null,
            ) { code ->
                enrollWithServer(requireContext(), code)
            }
            true
        }

        val syncNow = findPreference<Preference>("settings_mdm_sync_now")
        syncNow?.setOnPreferenceClickListener {
            syncNowWithServer(requireContext())
            true
        }

        findPreference<Preference>("settings_mdm_play_signin")?.setOnPreferenceClickListener {
            // This private child continues the PIN-gated flow. Without this flag Android
            // calls SettingsActivity.onUserLeaveHint() before the child checks the PIN session.
            startActivity(Intent(requireContext(), PlaySignInActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NO_USER_ACTION))
            true
        }
        findPreference<Preference>("settings_mdm_play_games")?.setOnPreferenceClickListener {
            openParentPanel("com.google.android.gms", "com.google.android.gms.games.ui.settings.LAUNCH_GAMES_SETTINGS_V2")
            true
        }
        findPreference<Preference>("settings_mdm_navigation")?.setOnPreferenceClickListener {
            openParentPanel("com.android.settings", "com.android.settings.NAVIGATION_MODE_SETTINGS",
                "com.android.settings.NAVIGATION_SETTINGS", "com.zui.settings.navigation_settings")
            true
        }
        findPreference<Preference>("settings_mdm_google_device_setup")?.setOnPreferenceClickListener {
            val settings=activity as? SettingsActivity
            if(settings?.hasParentAuthorization()==true) {
                startActivity(Intent(requireContext(),com.kidslauncher.mdm.ui.GoogleAccountSetupActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NO_USER_ACTION))
            }
            true
        }

        findPreference<Preference>("settings_mdm_usage_access")?.setOnPreferenceClickListener {
            openUsageAccessSettings(requireContext())
            true
        }

        val restrictionsPaused = findPreference<Preference>(mdm.keys().restrictionsPaused())
        restrictionsPaused?.setOnPreferenceChangeListener { _, _ ->
            if ((activity as? SettingsActivity)?.hasParentAuthorization() != true) {
                activity?.finish()
                return@setOnPreferenceChangeListener false
            }
            // The Preference framework persists the new value right after this listener returns
            // true, synchronously within the same click - posting defers just past that write so
            // AppEnforcer.apply()/reevaluateLockReasonFromCache() (which both re-read the
            // preference themselves, rather than taking it as a parameter) see the new value.
            // No network call: this is what makes the toggle take effect immediately instead of
            // only on the next sync (which is what made it look broken while testing offline).
            //
            // The posted block itself must stay tiny and hand off to a background coroutine
            // rather than call AppEnforcer.apply() directly - confirmed live this froze the UI
            // thread for several seconds and triggered an ANR/force-close once apply() started
            // (re)starting KidVpnService, whose onCreate() does a synchronous disk read
            // (DnsFilterEngine.loadFromDisk) that's too slow for the main thread. AppEnforcer.apply()
            // was never actually cheap either (a DevicePolicyManager Binder call per changed
            // package), it just hadn't been reached by a slow enough operation to notice before.
            val context = requireContext()
            view?.post {
                CoroutineScope(Dispatchers.IO).launch {
                    AppEnforcer.apply(context, cachedPolicy())
                    reevaluateLockReasonFromCache(context)
                }
            }
            true
        }

        val unifiedPushEnabled =
            findPreference<Preference>(mdm.keys().unifiedpushDistributorEnabled())
        unifiedPushEnabled?.setOnPreferenceChangeListener { _, newValue ->
            val enabled = newValue as Boolean
            val context = requireContext()
            // The receiver's manifest declaration is exported unconditionally (see its own doc
            // comment on why), but this component-enabled flip is a second, independent gate: a
            // parent who's never touched this toggle should never have their phone silently
            // discoverable as a UnifiedPush distributor. DONT_KILL_APP since flipping this off
            // shouldn't restart the whole launcher process.
            context.packageManager.setComponentEnabledSetting(
                ComponentName(context, UnifiedPushRegistrationReceiver::class.java),
                if (enabled) {
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                } else {
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                },
                PackageManager.DONT_KILL_APP,
            )
            if (enabled) {
                UnifiedPushRelay.start(context.applicationContext)
            } else {
                UnifiedPushRelay.stop()
            }
            true
        }
    }

    override fun onResume() {
        super.onResume()
        val context = requireContext()
        findPreference<Preference>("settings_mdm_usage_access")?.summary = getString(
            if (AppGroups.hasUsageAccess(context)) {
                R.string.settings_mdm_usage_access_granted
            } else {
                R.string.settings_mdm_usage_access_missing
            }
        )
        if (liftedForUsageAccess) {
            liftedForUsageAccess = false
            val reportWasPending = overrideReportPendingBefore
            CoroutineScope(Dispatchers.IO).launch {
                OfflineOverride.clear()
                // This wasn't a kid using the unlock code - don't flag it on the admin site as one.
                LauncherPreferences.mdm().offlineOverrideUsedPendingReport(reportWasPending)
                AppEnforcer.apply(context, cachedPolicy())
                reevaluateLockReasonFromCache(context)
            }
        }
    }

    /**
     * App-group time limits need Android's usage access, which a Device Owner can't grant itself
     * (see [AppGroups]), so the parent flips it once in system Settings. Kiosk pinning blocks the
     * system Settings app (and it may be hidden), so restrictions are lifted first through the
     * offline override - which expires by itself after two hours if this screen never comes back
     * (process killed, etc.) - and put back in [onResume].
     */
    // Never relax child policy or grant the whole GMS/Settings package for a single panel.
    private fun openParentPanel(target: String, vararg actions: String) {
        val host = activity as? SettingsActivity ?: return
        if (!host.hasParentAuthorization()) {
            host.finish()
            return
        }
        if (!LauncherPreferences.mdm().restrictionsPaused() ||
            host.getSystemService(android.app.ActivityManager::class.java).lockTaskModeState !=
                android.app.ActivityManager.LOCK_TASK_MODE_NONE) {
            Toast.makeText(host, "Pause restrictions first. Re-enable them before returning the tablet.", Toast.LENGTH_LONG).show()
            return
        }
        for (action in actions) {
            val panel = Intent(action).setPackage(target)
            val info = host.packageManager.resolveActivity(panel, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo ?: continue
            if (!info.exported || info.packageName != target ||
                info.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM == 0) continue
            try {
                startActivity(panel.setClassName(target, info.name))
                return
            } catch (_: ActivityNotFoundException) {
                continue
            } catch (_: SecurityException) {
                continue
            }
        }
        Toast.makeText(host, "This shortcut is unavailable. Open the panel from Android Settings.", Toast.LENGTH_LONG).show()
    }

    private fun openUsageAccessSettings(context: Context) {
        if (AppGroups.hasUsageAccess(context)) {
            Toast.makeText(context, R.string.settings_mdm_usage_access_granted, Toast.LENGTH_SHORT).show()
            return
        }
        val mdm = LauncherPreferences.mdm()
        val alreadyLifted = OfflineOverride.isActive() || mdm.restrictionsPaused()
        overrideReportPendingBefore = mdm.offlineOverrideUsedPendingReport()
        CoroutineScope(Dispatchers.IO).launch {
            if (!alreadyLifted) {
                OfflineOverride.activate(context)
                reevaluateLockReasonFromCache(context)
            }
            withContext(Dispatchers.Main) {
                liftedForUsageAccess = !alreadyLifted
                val forThisApp = Intent(
                    android.provider.Settings.ACTION_USAGE_ACCESS_SETTINGS,
                    Uri.fromParts("package", context.packageName, null),
                )
                try {
                    startActivity(forThisApp)
                } catch (e: ActivityNotFoundException) {
                    startActivity(Intent(android.provider.Settings.ACTION_USAGE_ACCESS_SETTINGS))
                }
                Toast.makeText(context, R.string.toast_mdm_usage_access_hint, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun String?.orNotSet(): String = this?.takeIf { it.isNotBlank() }
        ?: getString(R.string.settings_mdm_not_set)

    /**
     * [androidx.preference.EditTextPreference]'s built-in dialog doesn't pick up this app's
     * custom (dark) theme - it renders with invisible text/buttons. Uses the same themed
     * AlertDialog approach as the app-rename dialog instead.
     */
    private fun showEditTextDialog(
        context: Context,
        title: String,
        currentValue: String?,
        onSave: (String) -> Unit,
    ) {
        val dialog = AlertDialog.Builder(context, R.style.AlertDialogCustom).apply {
            setTitle(title)
            setView(R.layout.dialog_edit_text)
            setNegativeButton(android.R.string.cancel) { d, _ -> d.cancel() }
            setPositiveButton(android.R.string.ok) { d, _ ->
                val input = (d as? AlertDialog)?.findViewById<EditText>(R.id.dialog_edit_text_input)
                onSave(input?.text?.toString().orEmpty())
            }
        }.create()
        dialog.show()
        dialog.findViewById<EditText>(R.id.dialog_edit_text_input)?.setText(currentValue)
    }

    /**
     * Dev-testing shortcut: enrolls directly against the server URL typed into the preference
     * field above and the one-shot code shown on the admin site, over the local network, without
     * needing the full factory-reset -> scan-QR provisioning flow. Only touches the server's
     * durable setup lifecycle. It refuses to claim enrollment/ready without Device Owner.
     */
    private fun enrollWithServer(context: Context, enrollmentCode: String) {
        val mdm = LauncherPreferences.mdm()
        val serverUrl = mdm.serverUrl()

        if (serverUrl.isNullOrBlank()) {
            Toast.makeText(context, R.string.toast_mdm_enroll_missing_fields, Toast.LENGTH_LONG)
                .show()
            return
        }
        if (enrollmentCode.isBlank()) {
            Toast.makeText(context, R.string.toast_mdm_enroll_missing_code, Toast.LENGTH_LONG)
                .show()
            return
        }

        CoroutineScope(Dispatchers.IO).launch {
            val outcome = applyProvisioningExtras(
                context.applicationContext,
                ProvisioningExtras(serverUrl, "", enrollmentCode),
            )

            withContext(Dispatchers.Main) {
                outcome.onSuccess {
                    SetupDiagnostics.record(context, "manual_enrollment_ready")
                    BlockedEventLog.refreshAuthority(context)
                    Toast.makeText(context, R.string.toast_mdm_enroll_success, Toast.LENGTH_LONG)
                        .show()
                }.onFailure { e ->
                    Toast.makeText(
                        context,
                        context.getString(R.string.toast_mdm_enroll_failure, e.message),
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    /**
     * Launches ZXing's embedded scanner activity for the in-app "Scan setup QR" flow - the
     * GrapheneOS-friendly counterpart to Android's native zero-touch QR provisioning (which has
     * no trigger in that OS's setup wizard at all, see kid-phone-server's `handlers::provisioning`).
     * Only meaningful once Device Owner is already granted some other way (currently
     * `adb shell dpm set-device-owner`) - scanning here never touches Device Owner state itself,
     * only the server URL/Tailscale key/enrollment code that would otherwise need typing in by
     * hand across three separate preference dialogs.
     */
    private fun launchSetupQrScanner() {
        val context = requireContext()
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        val admin = ComponentName(context, MdmDeviceAdminReceiver::class.java)
        if (dpm.isDeviceOwnerApp(context.packageName)) {
            // Silent grant, same mechanism/precedent as QuickControls' other self-granted runtime
            // permissions - a kid-phone parent scanning this during setup shouldn't need to
            // navigate a system permission dialog first.
            QuickControls.selfGrantPermission(context, dpm, admin, android.Manifest.permission.CAMERA)
        }
        scanSetupQrLauncher.launch(
            ScanOptions()
                // false told CaptureActivity to dynamically recompute the camera preview's
                // rotation transform on the fly - but this app has no actual rotation handling of
                // its own to match, and letting the transform recalculate against an Activity that
                // in practice never rotates produced a badly skewed preview (a narrow off-center
                // strip with diagonal artifacts, no visible framing rectangle) reported live.
                // Locking to the orientation already in effect at launch sidesteps that
                // recalculation entirely.
                .setOrientationLocked(true)
                .setBeepEnabled(false)
                // Restricting to just QR (the only format this feature ever produces) skips
                // decoding every frame against every other barcode symbology ZXing supports by
                // default - a real, not cosmetic, difference in how fast/reliably a code is
                // recognized, not just a validation nicety.
                .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                .setPrompt(getString(R.string.settings_mdm_scan_setup_qr_prompt))
        )
    }

    private fun handleSetupQrScanResult(result: ScanIntentResult) {
        val context = requireContext()
        val contents = result.contents
        if (contents == null) {
            Toast.makeText(context, R.string.toast_mdm_scan_qr_cancelled, Toast.LENGTH_SHORT).show()
            return
        }

        val extras = ProvisioningExtras.fromQrJson(contents)
        if (extras == null) {
            Toast.makeText(context, R.string.toast_mdm_scan_qr_invalid, Toast.LENGTH_LONG).show()
            return
        }

        val appContext = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            val outcome = applyProvisioningExtras(appContext, extras)
            withContext(Dispatchers.Main) {
                outcome.onSuccess {
                    Toast.makeText(context, R.string.toast_mdm_enroll_success, Toast.LENGTH_LONG)
                        .show()
                    // Refresh preference summaries in place - applyProvisioningExtras persisted
                    // new values this screen already read into local vals in onCreatePreferences,
                    // so those closures' captured Preference views need an explicit update rather
                    // than relying on a full screen recreation. Read the actual persisted values
                    // back rather than trusting extras.tailscaleAuthKey directly - a blank value in
                    // the scanned QR leaves whatever key was already configured untouched, and the
                    // summary should reflect that instead of falsely showing "Not set".
                    val mdm = LauncherPreferences.mdm()
                    findPreference<Preference>(mdm.keys().serverUrl())?.summary = mdm.serverUrl()
                }.onFailure { e ->
                    Toast.makeText(
                        context,
                        context.getString(R.string.toast_mdm_enroll_failure, e.message),
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    /**
     * Dev-testing shortcut: runs the same policy fetch + enforcement cycle
     * [com.kidslauncher.mdm.server.CommandListenerService] runs periodically, immediately - avoids
     * waiting a full cycle per test iteration (e.g. right after changing the allowlist or kiosk
     * setting on the admin site). Also kicks off the journal/browser-history syncs the same way
     * [CommandListenerService] does off its own triggers - own coroutines, not awaited before the
     * toast below, since [performMdmSync]'s return value (whether policy fetch succeeded) is
     * already the more useful "did this reach the server at all" signal, and a slow media upload
     * from the journal sync shouldn't hold up that feedback.
     */
    private fun syncNowWithServer(context: Context) {
        val mdm = LauncherPreferences.mdm()
        if (mdm.serverUrl().isNullOrBlank() || mdm.deviceToken().isNullOrBlank()) {
            Toast.makeText(context, R.string.toast_mdm_enroll_missing_fields, Toast.LENGTH_LONG)
                .show()
            return
        }

        CoroutineScope(Dispatchers.IO).launch { performJournalSync(context) }
        CoroutineScope(Dispatchers.IO).launch { performBrowserHistorySync(context) }

        CoroutineScope(Dispatchers.IO).launch {
            val reachedServer = try {
                performMdmSync(context)
            } catch (e: Exception) {
                Log.w(LOG_TAG, "Manual sync failed", e)
                false
            }
            withContext(Dispatchers.Main) {
                val messageRes =
                    if (reachedServer) R.string.toast_mdm_sync_done else R.string.toast_mdm_sync_failed
                Toast.makeText(context, messageRes, Toast.LENGTH_SHORT).show()
            }
        }
    }
}
