package com.kidslauncher.mdm.ui.settings

import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.SharedPreferences
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import com.kidslauncher.mdm.R
import com.kidslauncher.mdm.databinding.SettingsBinding
import com.kidslauncher.mdm.preferences.LauncherPreferences
import com.kidslauncher.mdm.server.OfflineOverride
import com.kidslauncher.mdm.server.ParentAuthorization
import com.kidslauncher.mdm.ui.UIObjectActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The [SettingsActivity] holds all of the app's settings on a single page.
 *
 * Settings are closed automatically if the activity goes `onPause` unexpectedly.
 *
 * Gated behind the same offline-override PIN (if one is configured) so a kid can't tamper with
 * enrollment/sync/the restrictions-pause switch below. The gate is a non-cancelable modal dialog
 * shown on top of the normally-inflated content rather than deferring content/binding setup,
 * since [com.kidslauncher.mdm.ui.UIObject]'s `onStart()` unconditionally calls [setOnClicks],
 * which needs [binding] to already exist.
 */
class SettingsActivity : UIObjectActivity() {

    private val sharedPreferencesListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, prefKey ->
            if (prefKey?.startsWith("theme.") == true ||
                prefKey?.startsWith("display.") == true
            ) {
                recreate()
            }
        }
    private lateinit var binding: SettingsBinding
    private var pinGateShown = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Initialise layout
        binding = SettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // Invisible (not gone - still needs to be measured/laid out for setOnClicks() to work
        // once onStart() runs) until the PIN gate below passes, so a kid can't glimpse the
        // settings list behind the dialog before entering the code.
        if (LauncherPreferences.mdm().enrolled() || OfflineOverride.isConfigured()) {
            binding.root.visibility = View.INVISIBLE
        }
    }

    override fun onStart() {
        super.onStart()
        LauncherPreferences.getSharedPreferences()
            .registerOnSharedPreferenceChangeListener(sharedPreferencesListener)

        if (!pinGateShown && requiresParentAuthorization()) {
            pinGateShown = true
            showPinGate()
        } else if (!requiresParentAuthorization()) {
            // An unenrolled device can show the limited provisioning flow. Once management begins,
            // a missing cached recovery PIN is a recovery-required state, never open admin access.
            binding.root.visibility = View.VISIBLE
        }
    }

    private fun requiresParentAuthorization(): Boolean =
        LauncherPreferences.mdm().enrolled() || OfflineOverride.isConfigured()

    /**
     * Called at preference/action boundaries as well as when entering the activity, so an expired
     * session cannot continue to make administrative changes on an already-visible screen.
     */
    fun hasParentAuthorization(): Boolean =
        !requiresParentAuthorization() || ParentAuthorization.hasValidSession()

    private fun showPinGate() {
        if (!OfflineOverride.isConfigured()) {
            Toast.makeText(this, R.string.settings_gate_recovery_required, Toast.LENGTH_LONG).show()
            finish()
            return
        }

        if (ParentAuthorization.hasValidSession()) {
            binding.root.visibility = View.VISIBLE
            return
        }

        val dialog = AlertDialog.Builder(this, R.style.AlertDialogCustom).apply {
            setTitle(R.string.settings_gate_dialog_title)
            setView(R.layout.dialog_offline_override_pin)
            setCancelable(false)
            setNegativeButton(android.R.string.cancel) { _, _ -> finish() }
            setPositiveButton(android.R.string.ok, null)
        }.create()
        dialog.show()

        // Overridden after show() so a wrong PIN re-prompts instead of dismissing/finishing.
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val input = dialog.findViewById<EditText>(R.id.dialog_offline_override_pin_input)
            val pin = input?.text?.toString().orEmpty()
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = false
            lifecycleScope.launch {
                val result = withContext(Dispatchers.Default) { OfflineOverride.verifyPin(pin) }
                if (isFinishing || isDestroyed) return@launch
                when (result) {
                    OfflineOverride.Verification.Accepted -> {
                        ParentAuthorization.grant()
                        binding.root.visibility = View.VISIBLE
                        dialog.dismiss()
                    }
                    is OfflineOverride.Verification.Throttled -> {
                        Toast.makeText(
                            this@SettingsActivity,
                            R.string.lock_unlock_code_locked_out,
                            Toast.LENGTH_LONG,
                        ).show()
                        dialog.dismiss()
                        finish()
                    }
                    is OfflineOverride.Verification.Incorrect -> {
                        Toast.makeText(
                            this@SettingsActivity,
                            R.string.lock_unlock_code_wrong,
                            Toast.LENGTH_SHORT,
                        ).show()
                        input?.text?.clear()
                        dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = true
                    }
                    OfflineOverride.Verification.Unavailable -> {
                        Toast.makeText(
                            this@SettingsActivity,
                            R.string.settings_gate_recovery_required,
                            Toast.LENGTH_LONG,
                        ).show()
                        dialog.dismiss()
                        finish()
                    }
                }
            }
        }
    }

    override fun onPause() {
        LauncherPreferences.getSharedPreferences()
            .unregisterOnSharedPreferenceChangeListener(sharedPreferencesListener)
        super.onPause()
    }

    override fun onRestart() {
        super.onRestart()
        if (requiresParentAuthorization() && !ParentAuthorization.hasValidSession()) {
            binding.root.visibility = View.INVISIBLE
            pinGateShown = false
        }
    }

    override fun setOnClicks() {
        // As older APIs somehow do not recognize the xml defined onClick
        binding.settingsClose.setOnClickListener { finish() }
        // open device settings (see https://stackoverflow.com/a/62092663/12787264)
        binding.settingsSystem.setOnClickListener {
            if (!hasParentAuthorization()) {
                Toast.makeText(this, R.string.settings_gate_session_expired, Toast.LENGTH_LONG).show()
                finish()
                return@setOnClickListener
            }
            try {
                val intent = Intent(Settings.ACTION_SETTINGS)
                val target = intent.resolveActivity(packageManager)?.packageName
                val kiosk = getSystemService(android.app.ActivityManager::class.java)
                    .lockTaskModeState != android.app.ActivityManager.LOCK_TASK_MODE_NONE
                val policy = getSystemService(android.app.admin.DevicePolicyManager::class.java)
                if (kiosk && (target == null || !policy.isLockTaskPermitted(target))) {
                    AlertDialog.Builder(this)
                        .setTitle(R.string.home_parent_settings)
                        .setMessage(R.string.parent_settings_kiosk_hint)
                        .setPositiveButton(android.R.string.ok, null)
                        .show()
                } else {
                    startActivity(intent)
                }
            } catch (_: ActivityNotFoundException) {
                // The system Settings app is suspended/hidden when it's not in the KidMode
                // allowlist - there is then nothing to resolve this intent to.
                Toast.makeText(this, R.string.toast_system_settings_unavailable, Toast.LENGTH_LONG)
                    .show()
            }
        }
    }

    /**
     * Keep an authenticated parent session while they move into one of this screen's child flows,
     * but explicitly close it when Android is told that the user is leaving this task (Home,
     * Recents, or another task). This avoids both a navigation PIN loop and a reusable Settings
     * session after the parent flow has been left.
     */
    override fun onUserLeaveHint() {
        if (requiresParentAuthorization()) {
            pinGateShown = false
            ParentAuthorization.invalidate()
            binding.root.visibility = View.INVISIBLE
        }
        super.onUserLeaveHint()
    }

    override fun onDestroy() {
        // Back, Close, and an external caller finishing this exported entry point do not always
        // produce onUserLeaveHint(). Do not leave a reusable parent proof behind after this flow
        // has ended; normal child activities keep this Activity alive and retain the session.
        if (isFinishing && requiresParentAuthorization()) {
            ParentAuthorization.invalidate()
        }
        super.onDestroy()
    }
}
