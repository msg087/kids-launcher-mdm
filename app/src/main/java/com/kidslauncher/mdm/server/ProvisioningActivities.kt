package com.kidslauncher.mdm.server

import android.app.Activity
import android.app.admin.DevicePolicyManager
import android.content.Intent
import android.os.Bundle
import android.os.PersistableBundle
import android.util.Log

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
 * granted, and won't finish provisioning until it returns [RESULT_OK]. Android setup success is
 * deliberately withheld until enrollment, a first policy, and mandatory local application have
 * been observed. A failure leaves setup protected and returns canceled for the wizard's recovery
 * route; it must never fall through into ordinary child Home.
 */
class ProvisioningComplianceActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.i(LOG_TAG, "ADMIN_POLICY_COMPLIANCE - starting auto-enroll")
        SetupDiagnostics.record(this, "Android started policy compliance")
        if (intent.adminExtrasBundle() == null) {
            SetupDiagnostics.record(this, "No QR bundle on compliance intent; checking saved handoff")
        }
        applyNativeProvisioningExtrasOnce(this, intent.adminExtrasBundle()) {
            runOnUiThread {
                val readiness = setupReadiness(this)
                setResult(if (readiness.childUsePermitted) RESULT_OK else RESULT_CANCELED)
                finish()
            }
        }
    }
}
