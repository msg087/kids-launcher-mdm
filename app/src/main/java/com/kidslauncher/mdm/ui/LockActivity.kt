package com.kidslauncher.mdm.ui

import com.kidslauncher.mdm.server.androidSetupComplete
import com.kidslauncher.mdm.server.setupReadiness

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.EditText
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import com.kidslauncher.mdm.R
import com.kidslauncher.mdm.databinding.ActivityLockBinding
import com.kidslauncher.mdm.server.LockReason
import com.kidslauncher.mdm.server.OfflineOverride
import com.kidslauncher.mdm.server.reevaluateLockReasonFromCache
import com.kidslauncher.mdm.preferences.LauncherPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val LOCK_REASON_REFRESH_INTERVAL_MS = 60_000L
private const val LOG_TAG = "LockActivity"

/**
 * Full-screen block shown while [LockReason] (from [com.kidslauncher.mdm.server.MdmSyncWorker])
 * is anything other than [LockReason.NONE]. No way to dismiss it besides the lock actually
 * clearing on its own, or the visible "Enter unlock code" button - a deliberately undisguised
 * entry point for [OfflineOverride], since the PIN itself is the actual security boundary here,
 * not the button being hard to find.
 */
class LockActivity : UIObjectActivity() {
    private lateinit var binding: ActivityLockBinding

    private val sharedPreferencesListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, prefKey ->
            if (prefKey == LauncherPreferences.mdm().keys().lockReason()) {
                finishIfUnlocked()
            } else if (prefKey == LauncherPreferences.mdm().keys().kioskEnabled()) {
                // A sync can flip the lock on (showing this screen) a moment before AppEnforcer
                // finishes pinning on its background thread.
                ensureLockTaskEngaged()
            }
        }

    private val refreshHandler = Handler(Looper.getMainLooper())

    // Re-checks the schedule against the device's own clock every minute while this screen is
    // showing - otherwise the lock would only ever clear whenever the next ~15-minute background
    // sync happens to land, which could leave someone stuck well after their allowed time began.
    private val refreshRunnable = object : Runnable {
        override fun run() {
            reevaluateLockReasonFromCache(this@LockActivity)
            refreshHandler.postDelayed(this, LOCK_REASON_REFRESH_INTERVAL_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        binding = ActivityLockBinding.inflate(layoutInflater)
        setContentView(binding.root)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {}
        })

        binding.lockUnlockCodeButton.setOnClickListener { showUnlockCodeDialog() }
    }

    private fun showUnlockCodeDialog() {
        if (!OfflineOverride.isConfigured()) {
            Toast.makeText(this, R.string.lock_unlock_code_not_configured, Toast.LENGTH_LONG).show()
            return
        }
        val dialog = AlertDialog.Builder(this, R.style.AlertDialogCustom).apply {
            setTitle(R.string.lock_unlock_code_dialog_title)
            setView(R.layout.dialog_offline_override_pin)
            setNegativeButton(android.R.string.cancel) { d, _ -> d.cancel() }
            setPositiveButton(android.R.string.ok, null)
        }.create()
        dialog.show()

        // Overriding the positive button's listener after show() (rather than in the builder)
        // keeps the dialog open on a wrong code instead of dismissing - the whole point of a
        // failsafe is not making the parent re-open the dialog and re-type everything after one
        // typo.
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val input = dialog.findViewById<EditText>(R.id.dialog_offline_override_pin_input)
            val pin = input?.text?.toString().orEmpty()
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = false
            lifecycleScope.launch {
                when (withContext(Dispatchers.Default) { OfflineOverride.verifyPin(pin) }) {
                    OfflineOverride.Verification.Accepted -> {
                        withContext(Dispatchers.IO) { OfflineOverride.activate(this@LockActivity) }
                        if (!isFinishing && !isDestroyed) {
                            dialog.dismiss()
                            finish()
                        }
                    }
                    is OfflineOverride.Verification.Throttled -> {
                        Toast.makeText(
                            this@LockActivity,
                            R.string.lock_unlock_code_locked_out,
                            Toast.LENGTH_LONG,
                        ).show()
                        dialog.dismiss()
                    }
                    is OfflineOverride.Verification.Incorrect -> {
                        Toast.makeText(
                            this@LockActivity,
                            R.string.lock_unlock_code_wrong,
                            Toast.LENGTH_SHORT,
                        ).show()
                        input?.text?.clear()
                        dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = true
                    }
                    OfflineOverride.Verification.Unavailable -> {
                        Toast.makeText(
                            this@LockActivity,
                            R.string.lock_unlock_code_not_configured,
                            Toast.LENGTH_LONG,
                        ).show()
                        dialog.dismiss()
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        LauncherPreferences.getSharedPreferences()
            .registerOnSharedPreferenceChangeListener(sharedPreferencesListener)
        refreshHandler.post(refreshRunnable)
        updateMessageOrFinish()
    }

    override fun onStop() {
        refreshHandler.removeCallbacks(refreshRunnable)
        LauncherPreferences.getSharedPreferences()
            .unregisterOnSharedPreferenceChangeListener(sharedPreferencesListener)
        super.onStop()
    }

    private fun finishIfUnlocked() {
        if (LauncherPreferences.mdm().lockReason() == LockReason.NONE) {
            finish()
        } else {
            updateMessageOrFinish()
        }
    }

    private fun updateMessageOrFinish() {
        when (LauncherPreferences.mdm().lockReason()) {
            LockReason.BEDTIME -> binding.lockMessage.setText(R.string.lock_reason_bedtime)
            LockReason.SCREEN_TIME -> binding.lockMessage.setText(R.string.lock_reason_screen_time)
            LockReason.PARENT -> binding.lockMessage.setText(R.string.lock_reason_parent)
            LockReason.NONE -> finish()
        }
    }

    override fun onResume() {
        super.onResume()
        if (!canShowLockScreen(this)) {
            finish()
            return
        }
        ensureLockTaskEngaged()
    }

    /**
     * AppEnforcer always pins the device while locked (see its applyKioskState), but entering
     * lock-task mode still takes an Activity calling startLockTask() - normally HomeActivity's
     * reconcileKioskMode(), which only runs when the home screen resumes. This screen can come up
     * without that happening first (e.g. the lock engaging while the kid is inside another app), so
     * it starts lock-task itself rather than sitting there with recents and the notification shade
     * still reachable until the next time Home is pressed.
     */
    private fun ensureLockTaskEngaged() {
        if (!LauncherPreferences.mdm().kioskEnabled()) return
        val activityManager = getSystemService(ACTIVITY_SERVICE) as ActivityManager
        // Screen pinning is a user-owned state, not evidence that this DPC's managed lock task
        // policy applied. Do not silently treat PINNED as LOCKED or attempt to stop it.
        if (activityManager.lockTaskModeState == ActivityManager.LOCK_TASK_MODE_LOCKED) return
        try {
            startLockTask()
        } catch (e: Exception) {
            Log.w(LOG_TAG, "startLockTask from the lock screen failed", e)
        }
    }

    companion object {
        private fun canShowLockScreen(context: Context) =
            androidSetupComplete(context) && setupReadiness(context).childUsePermitted

        fun start(context: Context) {
            if (!canShowLockScreen(context)) return
            val intent = Intent(context, LockActivity::class.java)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }
    }
}
