package com.kidslauncher.mdm.server

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

private const val LOG_TAG = "LockedBootReceiver"

/**
 * Starts [CommandListenerService] on the boot-complete broadcasts. `LOCKED_BOOT_COMPLETED` covers
 * before-first-unlock devices; the ordinary boot broadcast is a backstop for platforms that only
 * deliver that later. Deliberately not started from
 * [com.kidslauncher.mdm.Application.onCreate] instead: that runs during boot itself (HomeActivity is
 * the HOME screen boot waits on), and tsnet's native code crashing there could stall boot, whereas
 * by `LOCKED_BOOT_COMPLETED` boot has already finished and a crash only costs this service (with
 * [TsnetClient]'s crash-loop guard stopping retries after two).
 *
 * Only for an enrolled device that has already joined the tailnet - without both there's nothing
 * to connect to yet, and normal startup after unlock covers setup as before.
 */
class LockedBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_LOCKED_BOOT_COMPLETED &&
            intent.action != Intent.ACTION_BOOT_COMPLETED
        ) return
        // Do not put an FGS notification, command channel, or pre-unlock remote actions over the
        // native provisioning wizard. Its persisted post-setup reconciliation starts normal
        // management once USER_SETUP_COMPLETE is set.
        if (!androidSetupComplete(context)) {
            Log.i(LOG_TAG, "Android setup is still active - deferring command listener")
            return
        }
        // Restore expiry alarms (cleared by reboot) before any network/authentication attempt.
        ParentGoogleSetup.restoreLocked(context)
        AppNetworkPolicy.restore(context.applicationContext)
        val credentials = BootState.credentials(context)
        if (credentials == null) {
            Log.i(LOG_TAG, "Not enrolled - nothing to start")
            return
        }
        CommandListenerService.start(context)
    }
}
