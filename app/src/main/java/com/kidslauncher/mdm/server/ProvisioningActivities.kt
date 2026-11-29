package com.kidslauncher.mdm.server

import android.app.Activity
import android.app.admin.DevicePolicyManager
import android.content.Intent
import android.os.Bundle
import android.os.PersistableBundle
import android.util.Log
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.kidslauncher.mdm.R

private const val LOG_TAG = "ProvisioningActivities"

private fun Intent.adminExtrasBundle(): PersistableBundle? =
    getParcelableExtra(
        DevicePolicyManager.EXTRA_PROVISIONING_ADMIN_EXTRAS_BUNDLE,
        PersistableBundle::class.java,
    )

/**
 * `GET_PROVISIONING_MODE` handler - Android 12+'s "admin-integrated" provisioning flow asks the
 * DPC which mode it wants right after downloading/installing it from the QR code's download URL.
 * Without an activity for this (and [ProvisioningComplianceActivity]), GMS setup wizards abort
 * QR provisioning with a bare "Can't set up device" and a factory-reset button - confirmed on a
 * Moto G Play 2024 (Android 14). This app only ever runs as a fully managed Device Owner, so the
 * answer is always the same. The admin extras are passed back through unchanged so they reach
 * [ProvisioningComplianceActivity] regardless of whether the platform forwards the original copy.
 */
class ProvisioningModeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.i(LOG_TAG, "GET_PROVISIONING_MODE - answering fully managed device")
        val extras = intent.adminExtrasBundle()
        val offered = intent.getIntegerArrayListExtra(DevicePolicyManager.EXTRA_PROVISIONING_ALLOWED_PROVISIONING_MODES)
        if (offered != null && DevicePolicyManager.PROVISIONING_MODE_FULLY_MANAGED_DEVICE !in offered) {
            SetupDiagnostics.record(this, "Android did not offer fully managed mode (offered: ${offered.joinToString()})")
            setResult(RESULT_CANCELED)
            finish()
            return
        }
        SetupDiagnostics.record(this, "Android requested management mode; returning fully managed")
        rememberProvisioningExtras(this, extras)
        val result = Intent().putExtra(
            DevicePolicyManager.EXTRA_PROVISIONING_MODE,
            DevicePolicyManager.PROVISIONING_MODE_FULLY_MANAGED_DEVICE,
        )
        extras?.let {
            result.putExtra(DevicePolicyManager.EXTRA_PROVISIONING_ADMIN_EXTRAS_BUNDLE, it)
        }
        setResult(RESULT_OK, result)
        finish()
    }
}

/**
 * `ADMIN_POLICY_COMPLIANCE` handler - the setup wizard launches this once Device Owner has been
 * granted, and won't finish provisioning until it returns [RESULT_OK]. This is only Android's
 * durable handoff boundary: it must not wait for enrollment, policy fetches, or initial sync.
 * Child use remains independently gated on a verified READY setup state.
 */
class ProvisioningComplianceActivity : Activity() {
    private lateinit var message: TextView
    private lateinit var retry: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.i(LOG_TAG, "ADMIN_POLICY_COMPLIANCE - starting auto-enroll")
        SetupDiagnostics.record(this, "Android started policy compliance")
        if (intent.adminExtrasBundle() == null) {
            SetupDiagnostics.record(this, "No QR bundle on compliance intent; checking saved handoff")
        }
        message = TextView(this).apply {
            gravity = Gravity.CENTER
            textSize = 20f
        }
        retry = Button(this).apply {
            setText(R.string.home_setup_retry)
            setOnClickListener { checkCompliance(null) }
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            val inset = (24 * resources.displayMetrics.density).toInt()
            setPadding(inset, inset, inset, inset)
            addView(message)
            addView(retry)
        })
        checkCompliance(intent.adminExtrasBundle())
    }

    private fun checkCompliance(extras: PersistableBundle?) {
        message.setText(R.string.compliance_checking)
        retry.visibility = View.GONE
        // Persist a valid callback bundle before acknowledging setup. A duplicate READY callback
        // may not include it, so the durable handoff is checked after this best-effort update.
        rememberProvisioningExtras(applicationContext, extras)
        val hasHandoff = hasDurableSetupHandoff(applicationContext)
        val owner = getSystemService(DevicePolicyManager::class.java).isDeviceOwnerApp(packageName)
        if (owner && hasHandoff && schedulePostSetupReconciliation(applicationContext)) {
            SetupDiagnostics.record(this, "Android compliance acknowledged durable setup handoff")
            setResult(RESULT_OK)
            finish()
            return
        }

        val reason = when {
            !owner -> "Android has not granted Device Owner. Return to Android setup."
            !hasHandoff ->
            "No valid setup handoff was saved. Scan the provisioning QR code again."
            else ->
                "Could not schedule setup completion. Return to Android setup and try again."
        }
        SetupDiagnostics.record(this, "Android compliance refused: $reason")
        message.text = reason
        retry.visibility = View.VISIBLE
        retry.setText(R.string.compliance_back)
        retry.setOnClickListener { setResult(RESULT_CANCELED); finish() }
    }
}
