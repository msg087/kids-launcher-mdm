package com.kidslauncher.mdm.server

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import com.kidslauncher.mdm.server.dto.PolicyResponse
import com.kidslauncher.mdm.server.dto.TimePass
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.util.Calendar

/** Local exceptions are bound to the current enrollment, policy revision and boot.
 * They never modify the cached server policy or activate the full recovery override. */
internal object OfflineParentPasses {
    const val LEARNING = "learn-first"
    const val PAUSED_APPS = -2L
    private const val PREFS = "offline_parent_passes"
    private const val KEY = "passes"

    @Serializable
    data class Pass(
        val epoch: String, val revision: Long, val boot: Int,
        val start: Long, val until: Long, val elapsedUntil: Long,
    ) {
        fun active(policy: PolicyResponse, currentBoot: Int, now: Long, elapsed: Long) =
            boot >= 0 && currentBoot == boot && epoch == policy.policyEpoch &&
                revision == policy.policyRevision && now >= start && now < until && elapsed < elapsedUntil
    }

    private fun boot(context: Context) =
        Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)

    fun targets(policy: PolicyResponse): Set<String> = buildSet {
        if (policy.appGroups.any { it.learnFirstMinutes != null }) add(LEARNING)
        policy.appGroups.filter { it.id == PAUSED_APPS }.forEach { addAll(it.packages) }
    }

    fun active(context: Context, policy: PolicyResponse, now: Long): Map<String, Pass> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null)
            ?: return emptyMap()
        val saved = runCatching { ServerJson.decodeFromString<Map<String, Pass>>(raw) }
            .getOrNull() ?: return emptyMap()
        val currentBoot = boot(context)
        val elapsed = SystemClock.elapsedRealtime()
        val eligible = targets(policy)
        return saved.filter { (target, pass) ->
            target in eligible && pass.active(policy, currentBoot, now, elapsed)
        }
    }

    fun withPasses(policy: PolicyResponse, passes: Map<String, Pass>) = policy.appGroups.map { group ->
        if (group.id != PAUSED_APPS) group else {
            val times = group.timePasses.toMutableMap()
            for (pkg in group.packages) {
                val pass = passes[pkg] ?: continue
                if ((times[pkg]?.untilMs ?: 0L) < pass.until) times[pkg] = TimePass("allow", pass.until)
            }
            group.copy(timePasses = times)
        }
    }

    /** Only called after a fresh, throttled PIN verification for this exact choice. */
    @Synchronized
    fun change(context: Context, expected: PolicyResponse, target: String, minutes: Int): Boolean {
        val policy = cachedPolicy() ?: return false
        val epoch = policy.policyEpoch?.takeIf { it.isNotBlank() } ?: return false
        val revision = policy.policyRevision ?: return false
        val currentBoot = boot(context)
        if (currentBoot < 0 || policy.policyState != "active" || epoch != expected.policyEpoch ||
            revision != expected.policyRevision || policy.overridePinHash != expected.overridePinHash ||
            target !in targets(policy) || !OfflineOverride.isConfigured()) return false
        val clock = Calendar.getInstance()
        val now = clock.timeInMillis
        val passes = active(context, policy, now).toMutableMap()
        if (minutes == 0) {
            passes.remove(target)
        } else {
            if (minutes !in listOf(15, 30, 60)) return false
            val nextDay = clock.apply {
                add(Calendar.DAY_OF_MONTH, 1)
                set(Calendar.HOUR_OF_DAY, 0)
                set(Calendar.MINUTE, 0)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }.timeInMillis
            val until = minOf(now + minutes * 60_000L, nextDay)
            passes[target] = Pass(epoch, revision, currentBoot, now, until,
                SystemClock.elapsedRealtime() + (until - now))
        }
        if (!context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY, ServerJson.encodeToString(passes)).commit()) return false
        AppGroups.tick(context)
        return true
    }
}
