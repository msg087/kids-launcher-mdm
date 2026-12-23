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
        ParentAuthorization.invalidate()
        val prefs=BootState.prefs(context)
        if(!prefs.getBoolean(MARKER,false)) return
        // Arm retry BEFORE restoration: Binder failures or process death must leave recoverable work.
        runCatching { context.getSystemService(AlarmManager::class.java)
            .setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP,SystemClock.elapsedRealtime()+30_000,alarm(context)) }
        val cancel=cancelAuthentication
        cancelAuthentication=null
        runCatching { cancel?.invoke() }
        if(!com.kidslauncher.mdm.launcherPreferencesReady) { restoreLocked(context);return }
        try {
        AppNetworkPolicy.restore(context)
        reevaluateLockReasonFromCache(context)
        val policy=cachedPolicy()
        val permissions=AppEnforcer.apply(context,policy)
        context.startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        val accountBlocked=context.getSystemService(android.os.UserManager::class.java)
            .hasUserRestriction(android.os.UserManager.DISALLOW_MODIFY_ACCOUNTS)
        val restored=AppEnforcer.verifiedGoogleContainment(context,policy) && accountBlocked &&
            permissions.none { permissionOutcomeBlocksCompliance(it.outcome) } &&
            AppEnforcer.mandatorySetupFailure(context,policy)==null
        if(restored && prefs.edit().remove(MARKER).commit()) {
            context.getSystemService(AlarmManager::class.java).cancel(alarm(context))
        }
        } catch(e:Exception) {
            android.util.Log.e("ParentGoogleSetup","Child restoration pending; durable retry retained",e)
        }
    }
    fun registerCancellation(cancel:()->Unit) {
        if(isActive()) cancelAuthentication=cancel else cancel()
    }
    fun restoreLocked(context:Context) {
        if(!BootState.prefs(context).getBoolean(MARKER,false)) return
        val dpm=context.getSystemService(android.app.admin.DevicePolicyManager::class.java)
        val admin=android.content.ComponentName(context,MdmDeviceAdminReceiver::class.java)
        dpm.addUserRestriction(admin,android.os.UserManager.DISALLOW_MODIFY_ACCOUNTS)
        synchronized(AppEnforcer) { dpm.setLockTaskPackages(admin,arrayOf(context.packageName)) }
    }
    fun needsRecovery(context:Context) = !isActive() && BootState.prefs(context).getBoolean(MARKER,false)
}
