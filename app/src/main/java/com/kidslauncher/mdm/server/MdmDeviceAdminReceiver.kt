package com.kidslauncher.mdm.server

import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.os.PersistableBundle
import android.util.Log

private const val LOG_TAG = "MdmDeviceAdminReceiver"

/**
 * Minimal device-admin/device-owner receiver - enough for `adb shell dpm set-device-owner` to
 * accept this component. [onProfileProvisioningComplete] additionally auto-enrolls when Android's
 * native zero-touch QR flow was used (not available on GrapheneOS, which has no
 * ManagedProvisioning trigger - see kid-phone-server's `handlers::provisioning`) - the same
 * server URL/Tailscale key/enrollment code the in-app QR scanner applies for devices where that
 * flow isn't available at all.
 */
class MdmDeviceAdminReceiver : DeviceAdminReceiver() {
    override fun onLockTaskModeEntering(context: Context, intent: Intent, pkg: String) {
        super.onLockTaskModeEntering(context, intent, pkg)
        if (!com.kidslauncher.mdm.launcherPreferencesReady) return
        val pending = goAsync()
        Thread {
            try {
                // Includes return from parent maintenance: restore approved package access,
                // then allow Play background services only under verified child containment.
                AppEnforcer.enforceGoogleContainment(context.applicationContext)
                AppGroups.enforce(context.applicationContext, cachedPolicy())
            } catch (e: Exception) {
                Log.e(LOG_TAG, "Package reconciliation after kiosk entry failed", e)
            } finally {
                pending.finish()
            }
        }.start()
    }
    override fun onLockTaskModeExiting(context:Context,intent:Intent) {
        super.onLockTaskModeExiting(context,intent)
        if(!com.kidslauncher.mdm.launcherPreferencesReady) return
        val pending=goAsync()
        Thread {
            try {
                // Exit and re-entry callbacks run on different threads. A delayed exit
                // must not leave Play suspended after verified kiosk re-entry.
                synchronized(AppEnforcer) {
                    AppEnforcer.enforceGoogleContainment(context.applicationContext,
                        force = AppEnforcer.observedLockTaskMode(context) != "locked")
                }
            }
            finally { pending.finish() }
        }.start()
    }
    override fun onEnabled(context: Context, intent: Intent) {
        super.onEnabled(context, intent)
        Log.i(LOG_TAG, "Device admin enabled")
        SetupDiagnostics.record(context, "Android enabled device admin")
    }

    override fun onDisabled(context: Context, intent: Intent) {
        super.onDisabled(context, intent)
        Log.i(LOG_TAG, "Device admin disabled")
    }

    override fun onProfileProvisioningComplete(context: Context, intent: Intent) {
        super.onProfileProvisioningComplete(context, intent)
        Log.i(LOG_TAG, "Provisioning complete")
        SetupDiagnostics.record(context, "Android sent provisioning complete")

        val bundle = intent.getParcelableExtra(
            DevicePolicyManager.EXTRA_PROVISIONING_ADMIN_EXTRAS_BUNDLE,
            PersistableBundle::class.java,
        )

        // Persist first: Android can redeliver this callback without its extras, and the setup
        // wizard may kill this process immediately after we return RESULT_OK. A receiver must not
        // begin enrollment/network work itself; the persisted job is the one durable continuation.
        rememberProvisioningExtras(context.applicationContext, bundle)
        if (hasDurableSetupHandoff(context.applicationContext) &&
            schedulePostSetupReconciliation(context.applicationContext)
        ) {
            SetupDiagnostics.record(context, "Android scheduled durable setup handoff")
        } else {
            SetupDiagnostics.record(context, "Android could not schedule durable setup handoff")
        }
    }
}
