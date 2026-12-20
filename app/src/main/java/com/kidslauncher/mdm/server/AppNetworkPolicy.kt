package com.kidslauncher.mdm.server

import android.app.AlarmManager
import android.app.admin.DevicePolicyManager
import android.app.admin.PreferentialNetworkServiceConfig
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock

/** Device-owner enterprise-only routing, without changing the existing DNS VPN. Never
 * submit an enabled config with an empty UID list: Android would apply it profile-wide. */
internal object AppNetworkPolicy {
    private var rules = emptyMap<String, Int>()
    private val deadlines = mutableMapOf<String, Long>()
    private val handler = Handler(Looper.getMainLooper())
    private var alarm: AlarmManager.OnAlarmListener? = null
    private var timer: Runnable? = null
    @Volatile var status = "No rules"
        private set

    @Synchronized fun restore(context: Context) {
        val saved = BootState.prefs(context).getString("networkRules", null)
        rules = saved?.let { runCatching { ServerJson.decodeFromString<Map<String, Int>>(it) }.getOrNull() }.orEmpty()
        apply(context.applicationContext)
    }

    @Synchronized fun configure(context: Context, next: Map<String, Int>) {
        if (rules != next) {
            deadlines.keys.removeAll { rules[it] != next[it] }
            rules = next.toMap()
            BootState.prefs(context).edit().putString("networkRules", ServerJson.encodeToString(rules)).apply()
        }
        apply(context.applicationContext)
    }

    @Synchronized fun launch(context: Context, pkg: String, start: () -> Unit) {
        val minutes = rules[pkg]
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

    @Synchronized private fun apply(context: Context) {
        val prefs = BootState.prefs(context)
        val owned = prefs.getBoolean("ownsNetworkConfig", false)
        if (rules.isEmpty() && !owned) { status = "No rules"; return }
        try {
            val dpm = context.getSystemService(DevicePolicyManager::class.java)
            if (!dpm.isDeviceOwnerApp(context.packageName)) { status = "Device owner required"; return }
            val current = dpm.preferentialNetworkServiceConfigs
            if (current.any { it.isEnabled && (!owned || it.networkId != 5 || !it.shouldBlockNonMatchingNetworks() ||
                        it.isFallbackToDefaultConnectionAllowed || it.includedUids.isEmpty()) }) {
                status = "Another enterprise routing policy is active"; return
            }
            val now = SystemClock.elapsedRealtime()
            deadlines.entries.removeAll { it.value <= now }
            val eligible = if (rules.isEmpty()) emptySet() else controllablePackages(context).toSet()
            val blocked = sortedSetOf<Int>()
            val skipped = mutableListOf<String>()
            for ((pkg, minutes) in rules) {
                val uid = runCatching { context.packageManager.getPackageUid(pkg, 0) }.getOrDefault(-1)
                if (minutes !in 0..1440 || pkg !in eligible || pkg == context.packageName || pkg == SETTINGS_PACKAGE ||
                    uid < Process.FIRST_APPLICATION_UID || uid == Process.myUid() || context.packageManager.getPackagesForUid(uid)?.size != 1) {
                    skipped.add(pkg); continue
                }
                if (pkg !in deadlines) blocked.add(uid)
            }
            val builder = PreferentialNetworkServiceConfig.Builder()
            if (blocked.isNotEmpty()) builder.setEnabled(true).setNetworkId(5)
                .setFallbackToDefaultConnectionAllowed(false).setShouldBlockNonMatchingNetworks(true)
                .setIncludedUids(blocked.toIntArray())
            val target = listOf(builder.build())
            if (current != target) {
                prefs.edit().putBoolean("ownsNetworkConfig", true).commit()
                dpm.preferentialNetworkServiceConfigs = target
                check(dpm.preferentialNetworkServiceConfigs == target)
            }
            prefs.edit().putBoolean("ownsNetworkConfig", blocked.isNotEmpty()).apply()
            status = "${blocked.size} restricted, ${deadlines.size} timed windows" +
                if (skipped.isEmpty()) "" else "; not applied: ${skipped.joinToString().take(150)}"
        } catch (e: RuntimeException) { status = "Android rejected routing policy: ${e.javaClass.simpleName}" }
        val alarms = context.getSystemService(AlarmManager::class.java)
        alarm?.let { alarms.cancel(it) }
        timer?.let(handler::removeCallbacks)
        deadlines.values.filter { it > SystemClock.elapsedRealtime() }.minOrNull()?.let { expiry ->
            val task = Runnable { apply(context) }
            timer = task
            handler.postDelayed(task, (expiry - SystemClock.elapsedRealtime()).coerceAtLeast(1))
            alarm = AlarmManager.OnAlarmListener { apply(context) }.also {
                try { alarms.setExact(AlarmManager.ELAPSED_REALTIME_WAKEUP, expiry, "app network window", it, handler) }
                catch (_: SecurityException) { /* foreground timer remains scheduled */ }
            }
        }
    }
}
