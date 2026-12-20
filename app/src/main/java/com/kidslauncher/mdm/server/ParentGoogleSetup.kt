package com.kidslauncher.mdm.server

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock

/** Narrow parent lease; never persists authorization or replaces the resolved child policy. */
internal fun parentGoogleLeaseValid(deadline:Long,now:Long):Boolean = deadline>0 && now<deadline
internal object ParentGoogleSetup {
    const val ACTION = "com.kidslauncher.mdm.GOOGLE_SETUP_EXPIRED"
    private const val MARKER = "google_setup_restore_required"
    @Volatile private var deadline = 0L
    @Volatile private var cancelAuthentication: (() -> Unit)? = null
    fun isActive(): Boolean = deadline > 0 && parentGoogleLeaseValid(deadline,SystemClock.elapsedRealtime())
    private fun alarm(context:Context) = PendingIntent.getBroadcast(context,1211,
        Intent(context,NetworkExpiryReceiver::class.java).setAction(ACTION),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    fun begin(context:Context) {
        check(ParentAuthorization.hasValidSession()) { "Parent authorization required" }
        check(cachedPolicy()?.googlePlayCompatibility == true) { "Enable Google compatibility on the parent dashboard first" }
        check(com.kidslauncher.mdm.preferences.LauncherPreferences.mdm().lockReason() == LockReason.NONE) {
            "Unlock the current schedule before account setup"
        }
        check(!com.kidslauncher.mdm.preferences.LauncherPreferences.mdm().restrictionsPaused() && !OfflineOverride.isActive()) {
            "End unrestricted recovery before starting account setup"
        }
        check(BootState.prefs(context).edit().putBoolean(MARKER,true).commit())
        deadline=SystemClock.elapsedRealtime()+5*60_000L
        try {
            context.getSystemService(AlarmManager::class.java)
                .setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP,deadline,alarm(context))
            AppEnforcer.apply(context,cachedPolicy())
        } catch(e:Exception) { close(context);throw e }
    }
    fun close(context:Context) {
        deadline=0
        val cancel=cancelAuthentication
        cancelAuthentication=null
        cancel?.invoke()
        context.getSystemService(AlarmManager::class.java).cancel(alarm(context))
        if(!com.kidslauncher.mdm.launcherPreferencesReady) { restoreLocked(context);return }
        AppNetworkPolicy.restore(context)
        reevaluateLockReasonFromCache(context)
        AppEnforcer.apply(context,cachedPolicy())
        context.startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        BootState.prefs(context).edit().remove(MARKER).commit()
        ParentAuthorization.invalidate()
    }
    fun registerCancellation(cancel:()->Unit) {
        if(isActive()) cancelAuthentication=cancel else cancel()
    }
    fun restoreLocked(context:Context) {
        if(!BootState.prefs(context).getBoolean(MARKER,false)) return
        val dpm=context.getSystemService(android.app.admin.DevicePolicyManager::class.java)
        val admin=android.content.ComponentName(context,MdmDeviceAdminReceiver::class.java)
        dpm.addUserRestriction(admin,android.os.UserManager.DISALLOW_MODIFY_ACCOUNTS)
        dpm.setLockTaskPackages(admin,arrayOf(context.packageName))
    }
    fun needsRecovery(context:Context) = !isActive() && BootState.prefs(context).getBoolean(MARKER,false)
}
