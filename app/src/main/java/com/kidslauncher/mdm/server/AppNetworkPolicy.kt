package com.kidslauncher.mdm.server

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.app.admin.PreferentialNetworkServiceConfig
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Process
import android.os.SystemClock
import android.util.Log
import com.kidslauncher.mdm.preferences.LauncherPreferences
import com.kidslauncher.mdm.launcherPreferencesReady
import com.kidslauncher.mdm.server.dto.EnforcementControlResult
import kotlinx.serialization.Serializable

@Serializable
private data class NetworkDeadlineState(val boot: Int, val wall: Long, val elapsed: Long, val expires: Map<String, Long>)

internal fun restoredNetworkWindow(savedBoot:Int, boot:Int, savedWall:Long, wall:Long, savedElapsed:Long, now:Long, end:Long, minutes:Int):Long? {
    val remaining=if(savedBoot>=0 && savedBoot==boot) end-now
        else if(wall>=savedWall) end-savedElapsed-(wall-savedWall) else -1
    return remaining.takeIf { minutes in 1..1440 && it in 1..minutes*60_000L }
}

internal fun networkControlOutcome(desired:Boolean, configured:Boolean, tunnel:Boolean, ownLockdown:Boolean, failed:Boolean):String = when {
    failed -> "failed"
    !desired && ownLockdown -> "failed"
    !desired -> "applied"
    !configured -> "failed"
    !tunnel -> "pending"
    else -> "applied"
}

internal fun requiresNetworkEnforcement(rules:Map<String,Int>):Boolean = rules.values.any { it in 0..1440 }
internal fun expireNetworkWindows(deadlines: MutableMap<String, Long>, now: Long) {
    deadlines.entries.removeAll { it.value <= now }
}
internal fun replacementGuardCanRelease(ownerPid:Int,currentPid:Int,tunnelCurrent:Boolean,newBoot:Boolean=false):Boolean =
    ownerPid!=0 && (ownerPid!=currentPid || newBoot) && tunnelCurrent

/** Policy-driven VPN lockdown: denied UIDs are excluded from the DNS tunnel and omitted from
 * lockdown exceptions. Allowed UIDs keep normal split-route traffic and DNS filtering.
 * The launcher/recovery/shared UIDs are never selected as independently blockable apps. */
internal object AppNetworkPolicy {
    private var rules = emptyMap<String, Int>()
    private val deadlines = mutableMapOf<String, Long>()
    private var deadlinesLoaded = false
    private var persistedDeadlineEntries: Map<String,Long>? = null
    private fun boot(context:Context)=android.provider.Settings.Global.getInt(context.contentResolver,"boot_count",-1)
    private fun loadDeadlines(context:Context) {
        if(deadlinesLoaded) return
        deadlinesLoaded=true
        val saved=BootState.prefs(context).getString("networkDeadlineState",null) ?: return
        val state=runCatching { ServerJson.decodeFromString<NetworkDeadlineState>(saved) }.getOrNull() ?: return
        val now=SystemClock.elapsedRealtime()
        val wall=System.currentTimeMillis()
        for((pkg,end) in state.expires) {
            val minutes=rules[pkg] ?: rules["*"] ?: continue
            val remaining=restoredNetworkWindow(state.boot,boot(context),state.wall,wall,state.elapsed,now,end,minutes)
            if(remaining!=null) deadlines[pkg]=now+remaining
        }
    }
    private fun saveDeadlines(context:Context) {
        val entries=deadlines.toMap()
        if(entries==persistedDeadlineEntries) return
        val json=ServerJson.encodeToString(NetworkDeadlineState(boot(context),System.currentTimeMillis(),SystemClock.elapsedRealtime(),deadlines.toMap()))
        if(deadlines.isEmpty()) {
            BootState.prefs(context).edit().remove("networkDeadlineState").commit()
        } else {
            BootState.prefs(context).edit().putString("networkDeadlineState",json).commit()
        }
        persistedDeadlineEntries=entries
    }
    @Volatile var status = "No rules"
        private set
    @Volatile private var blocked = emptySet<String>()
    @Volatile private var failure: String? = null
    @Volatile private var unsupported = emptySet<String>()
    @Volatile private var expectedExceptions = emptySet<String>()
    @Synchronized fun observation(context: Context): EnforcementControlResult {
        val desired=enabled(context)
        return try {
            val dpm=context.getSystemService(DevicePolicyManager::class.java)
            val admin=ComponentName(context,MdmDeviceAdminReceiver::class.java)
            val lockdown=dpm.isAlwaysOnVpnLockdownEnabled(admin)
            val own=dpm.getAlwaysOnVpnPackage(admin)==context.packageName
            val excluded=KidVpnService.appliedFirewallExclusions()
            val allowed=dpm.getAlwaysOnVpnLockdownWhitelist(admin).orEmpty()
            val configured=own && lockdown && allowed==expectedExceptions && blocked.none { it in allowed }
            val tunnel=excluded?.containsAll(blocked)==true && KidVpnService.isTunnelCurrent()
            val outcome=if(desired && unsupported.isNotEmpty()) "unsupported" else networkControlOutcome(desired,configured,tunnel,lockdown && own,failure!=null)
            EnforcementControlResult("network_firewall","enabled=$desired denied=${blocked.size}",outcome,
                "own_vpn=$own lockdown=$lockdown tunnel_exclusions=${excluded?.size ?: -1}",
                failure ?: if(unsupported.isNotEmpty()) "Cannot restrict: ${unsupported.joinToString().take(180)}" else "OS policy and active tunnel readback; not a traffic-probe claim")
        } catch(e:RuntimeException) {
            EnforcementControlResult("network_firewall","enabled=$desired","failed",detail=e.javaClass.simpleName)
        }
    }
    fun blockedPackages(): Set<String> = blocked
    private fun recoveryActive(context:Context):Boolean =
        BootState.prefs(context).getLong("networkRecoveryUntil",0)>System.currentTimeMillis()
    fun enabled(context: Context): Boolean = requiresNetworkEnforcement(rules) && !recoveryActive(context)
    fun enforceVpn(context: Context) = apply(context.applicationContext)
    /** Managed self-updates briefly fail closed instead of letting exempt apps bypass a dead DNS VPN. */
    @Synchronized fun guardReplacement(context:Context) {
        if(!LauncherPreferences.mdm().vpnFilterEnabled()) return
        check(KidVpnService.isTunnelCurrent()) { "Current DNS tunnel required before replacing launcher" }
        val prefs=BootState.prefs(context)
        check(prefs.edit().putInt("vpnReplacementPid",Process.myPid()).putInt("vpnReplacementBoot",boot(context)).commit())
        try {
            val dpm=context.getSystemService(DevicePolicyManager::class.java)
            val admin=ComponentName(context,MdmDeviceAdminReceiver::class.java)
            dpm.setAlwaysOnVpnPackage(admin,context.packageName,true,setOf(context.packageName))
            check(dpm.isAlwaysOnVpnLockdownEnabled(admin) && dpm.getAlwaysOnVpnPackage(admin)==context.packageName &&
                dpm.getAlwaysOnVpnLockdownWhitelist(admin)==setOf(context.packageName)) { "Update network guard readback failed" }
        } catch(e:Exception) {
            prefs.edit().remove("vpnReplacementPid").putBoolean("ownsVpnFirewall",true).commit()
            restore(context)
            throw e
        }
    }
    @Synchronized fun replacementTunnelReady(context:Context) {
        val pid=BootState.prefs(context).getInt("vpnReplacementPid",0)
        val newBoot=BootState.prefs(context).getInt("vpnReplacementBoot",-1)!=boot(context)
        if(replacementGuardCanRelease(pid,Process.myPid(),KidVpnService.isTunnelCurrent(),newBoot)) {
            BootState.prefs(context).edit().remove("vpnReplacementPid").putBoolean("ownsVpnFirewall",true).commit()
            restore(context)
        }
    }
    @Synchronized fun abortReplacement(context:Context) {
        if(BootState.prefs(context).contains("vpnReplacementPid") && recoveryActive(context)) {
            BootState.prefs(context).edit().remove("vpnReplacementPid").putBoolean("ownsVpnFirewall",true).commit()
        }
        if(BootState.prefs(context).contains("vpnReplacementPid")) {
            BootState.prefs(context).edit().remove("vpnReplacementPid").putBoolean("ownsVpnFirewall",true).commit()
            restore(context)
        }
    }

    @Synchronized fun restore(context: Context) {
        val saved = BootState.prefs(context).getString("networkRules", null)
        if(saved==null && BootState.prefs(context).getBoolean("ownsVpnFirewall",false)) {
            failure="Cached network rules missing; existing lockdown retained";status=failure!!;return
        }
        val decoded=if(saved==null) emptyMap() else runCatching { ServerJson.decodeFromString<Map<String,Int>>(saved) }.getOrNull()
        if(decoded==null || !validNetworkRules(decoded)) {
            failure="Cached network rules invalid; existing lockdown retained";status=failure!!;return
        }
        rules=decoded
        loadDeadlines(context)
        apply(context.applicationContext)
    }

    @Synchronized fun configure(context: Context, next: Map<String, Int>, recoveryUntil: Long = 0) {
        if(!validNetworkRules(next)) {failure="Invalid network rules; existing policy retained";status=failure!!;return}
        if(!BootState.prefs(context).edit().putLong("networkRecoveryUntil",recoveryUntil).commit()) {
            failure="Could not persist network recovery state";status=failure!!;return
        }
        if (rules != next) {
            deadlines.keys.removeAll { (rules[it] ?: rules["*"]) != (next[it] ?: next["*"]) }
            rules = next.toMap()
            if(!BootState.prefs(context).edit().putString("networkRules", ServerJson.encodeToString(rules)).remove("vpnFirewallEnabled").commit()) {
                failure="Could not persist network rules"; status=failure!!; return
            }
        }
        loadDeadlines(context)
        apply(context.applicationContext)
    }

    @Synchronized fun launch(context: Context, pkg: String, start: () -> Unit) {
        val minutes = rules[pkg] ?: rules["*"]
        val now = SystemClock.elapsedRealtime()
        val open = minutes != null && minutes in 1..1440 && (deadlines[pkg] ?: 0) <= now
        if (open) {
            deadlines[pkg] = now + minutes!! * 60_000L
            apply(context.applicationContext)
        }
        try { start() } catch (e: RuntimeException) {
            if (open) { deadlines.remove(pkg); apply(context.applicationContext) }
            throw e
        }
    }

    @Synchronized private fun apply(context: Context, scheduleExpiry: Boolean = true) {
        if(BootState.prefs(context).contains("vpnReplacementPid")) {
            status="Self-update guard: child network blocked until the new DNS tunnel is ready"
            if(launcherPreferencesReady) KidVpnService.start(context)
            return
        }
        failure=null
        val prefs = BootState.prefs(context)
        val owned = prefs.getBoolean("ownsNetworkConfig", false)
        try {
            val dpm = context.getSystemService(DevicePolicyManager::class.java)
            if (!dpm.isDeviceOwnerApp(context.packageName)) { status = "Device owner required"; failure=status; return }
            val current = dpm.preferentialNetworkServiceConfigs
            // Retire only the old enterprise policy this launcher installed.
            if (owned && current.all { !it.isEnabled || it.networkId == 5 }) {
                dpm.preferentialNetworkServiceConfigs = listOf(PreferentialNetworkServiceConfig.Builder().build())
                prefs.edit().putBoolean("ownsNetworkConfig", false).commit()
            }
            val now = SystemClock.elapsedRealtime()
            expireNetworkWindows(deadlines, now)
            saveDeadlines(context)
            val eligible = if (rules.isEmpty()) emptySet() else (controllablePackages(context) + protectedServicePackages(context)).toSet() -
                bootExemptPackages(context) - setOf(context.packageName,SETTINGS_PACKAGE)
            val denied = sortedSetOf<String>()
            val skipped = mutableListOf<String>()
            val effective = eligible.associateWith { rules[it] ?: rules["*"] ?: -1 }
                .toMutableMap().apply { putAll(rules.filterKeys { it != "*" }) }
            for ((pkg, minutes) in effective) {
                if (minutes == -1) continue
                val uid = runCatching { context.packageManager.getPackageUid(pkg, 0) }.getOrDefault(-1)
                if(uid==-1) continue // Future installations are reconciled by package callbacks.
                if (minutes !in 0..1440 || pkg !in eligible || pkg == context.packageName || pkg == SETTINGS_PACKAGE ||
                    uid < Process.FIRST_APPLICATION_UID || uid == Process.myUid() || context.packageManager.getPackagesForUid(uid)?.size != 1) {
                    skipped.add(pkg); continue
                }
                if (pkg !in deadlines) denied.add(pkg)
            }
            unsupported=skipped.toSet()
            blocked = if (enabled(context)) denied else emptySet()
            val admin=ComponentName(context,MdmDeviceAdminReceiver::class.java)
            if (enabled(context)) {
                if (launcherPreferencesReady) LauncherPreferences.mdm().vpnFilterEnabled(true)
                val exceptions=context.packageManager.getInstalledApplications(
                    android.content.pm.PackageManager.MATCH_DIRECT_BOOT_AWARE or android.content.pm.PackageManager.MATCH_DIRECT_BOOT_UNAWARE
                ).map { it.packageName }.toSet() - denied
                expectedExceptions=exceptions
                if (!dpm.isAlwaysOnVpnLockdownEnabled(admin) || dpm.getAlwaysOnVpnPackage(admin)!=context.packageName ||
                    dpm.getAlwaysOnVpnLockdownWhitelist(admin)!=exceptions) {
                    dpm.setAlwaysOnVpnPackage(admin,context.packageName,true,exceptions)
                }
                prefs.edit().putBoolean("ownsVpnFirewall",true).commit()
                if (launcherPreferencesReady) KidVpnService.start(context)
                status="${denied.size} VPN-lockdown denied; ${deadlines.size} timed windows"
            } else {
                if (prefs.getBoolean("ownsVpnFirewall",false)) {
                    val filter=if(launcherPreferencesReady) LauncherPreferences.mdm().vpnFilterEnabled() else prefs.getBoolean("dnsFilterEnabled",true)
                    dpm.setAlwaysOnVpnPackage(admin,if(filter) context.packageName else null,false)
                    prefs.edit().putBoolean("ownsVpnFirewall",false).commit()
                    if(filter && launcherPreferencesReady) KidVpnService.start(context)
                }
                status=if(recoveryActive(context)) "Authenticated parent recovery active" else "No network restrictions; normal connectivity"
            }
            if (skipped.isNotEmpty()) status += "; excluded: ${skipped.joinToString().take(120)}"
        } catch (e: Exception) { status = "Android rejected routing policy: ${e.javaClass.simpleName}";failure=status }
        val alarms = context.getSystemService(AlarmManager::class.java)
        val expiryIntent=PendingIntent.getBroadcast(context,1210,Intent(context,NetworkExpiryReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        alarms.cancel(expiryIntent)
        val recovery=BootState.prefs(context).getLong("networkRecoveryUntil",0)
        val recoveryDeadline=if(recovery>System.currentTimeMillis() && recovery!=Long.MAX_VALUE)
            listOf(SystemClock.elapsedRealtime()+(recovery-System.currentTimeMillis())) else emptyList()
        (deadlines.values+recoveryDeadline).filter { scheduleExpiry && it > SystemClock.elapsedRealtime() }.minOrNull()?.let { expiry ->
            try {
                alarms.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP,expiry,expiryIntent)
                Log.i("NetworkExpiry", "Scheduled elapsed=$expiry windows=${deadlines.size}")
            }
            catch (_: SecurityException) {
                // Never leave a timed grant open when its revocation cannot survive process death.
                deadlines.clear()
                BootState.prefs(context).edit().remove("networkDeadlineState").commit()
                apply(context, scheduleExpiry = false)
                failure="Exact expiry alarms unavailable; timed access refused"
            }
        }
        Log.i("NetworkExpiry", "Reconciled enabled=${enabled(context)} denied=${blocked.size} windows=${deadlines.size}")
    }
}
