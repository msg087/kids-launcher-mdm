package com.kidslauncher.mdm.server

import android.Manifest
import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import android.widget.Toast
import com.kidslauncher.mdm.R
import com.kidslauncher.mdm.preferences.LauncherPreferences
import com.kidslauncher.mdm.server.dto.AppGroupPolicy
import com.kidslauncher.mdm.server.dto.AppGroupUsageReport
import com.kidslauncher.mdm.server.dto.PolicyResponse
import java.util.Calendar
import java.util.Locale

private const val LOG_TAG = "AppGroups"

/** Why an app group's apps are blocked right now - reported to the server by name. */
enum class GroupBlockReason { PAUSED, OUTSIDE_HOURS, TIME_UP, LEARNING_GOAL, TRACKING_UNAVAILABLE }

/** [AppGroupPolicy.overrideMode] values - anything else (including null) means "follow the rules". */
const val GROUP_OVERRIDE_PAUSE = "pause"
const val GROUP_OVERRIDE_ALLOW = "allow"

/** One foreground-relevant usage event, reduced to what [AppGroupRules.foregroundTime] needs. */
data class ForegroundEvent(val timeMs: Long, val packageName: String?, val kind: Kind) {
    enum class Kind { RESUMED, PAUSED, SCREEN_OFF }
}

/**
 * Pure decision logic for app groups - no Android dependencies, so it's unit-tested
 * (AppGroupRulesTest) and works from the cached policy while offline, same as [KidModeEnforcer].
 */
object AppGroupRules {

    /**
     * Why [group] is blocked at [now], or null when its apps are usable. A parent's override wins
     * (Pause blocks, Allow lets everything through), then allowed hours, then the daily limit.
     * [usedMinutes] null means time can't be counted (no usage access) - the limit is then not
     * enforced rather than blocking the group forever; hours and Pause still apply.
     */
    fun blockReason(group: AppGroupPolicy, now: Calendar, usedMinutes: Int?, learnedMinutes: Int? = null): GroupBlockReason? {
        when (activeOverride(group, now.timeInMillis)) {
            GROUP_OVERRIDE_PAUSE -> return GroupBlockReason.PAUSED
            GROUP_OVERRIDE_ALLOW -> return null
        }
        val start = group.allowedStartMinutes
        val end = group.allowedEndMinutes
        if (start != null && end != null && start != end) {
            val minuteOfDay = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
            if (!KidModeEnforcer.inWindow(minuteOfDay, start, end)) return GroupBlockReason.OUTSIDE_HOURS
        }
        val limit = group.dailyLimitMinutes
        if (limit != null && usedMinutes != null && usedMinutes >= limit) return GroupBlockReason.TIME_UP
        val goalSkipped = group.timePasses["*"]?.let { it.mode == "goal" && now.timeInMillis < it.untilMs } == true
        if (group.learningGroupId != null && !goalSkipped) {
            val goal = group.learningGoalMinutes ?: return GroupBlockReason.TRACKING_UNAVAILABLE
            if (learnedMinutes == null) return GroupBlockReason.TRACKING_UNAVAILABLE
            if (learnedMinutes < goal) return GroupBlockReason.LEARNING_GOAL
        }
        return null
    }

    /** [AppGroupPolicy.overrideMode] if it's a known value that hasn't expired yet, else null. */
    fun activeOverride(group: AppGroupPolicy, nowMillis: Long): String? {
        val mode = group.overrideMode ?: return null
        if (mode != GROUP_OVERRIDE_PAUSE && mode != GROUP_OVERRIDE_ALLOW) return null
        val until = group.overrideUntilMs
        if (until != null && nowMillis >= until) return null
        return mode
    }

    /**
     * Pure scheduling hint. A usage-limit crossing still needs the service's normal one-minute
     * usage tick because usage time can advance between known clock transitions.
     */
    fun nextTransitionAt(group: AppGroupPolicy, now: Calendar, usedMinutes: Int?, learnedMinutes: Int? = null,
                         lookAheadMinutes: Int = 8 * 24 * 60): Long? {
        val current = blockReason(group, now, usedMinutes, learnedMinutes)
        val cursor = now.clone() as Calendar
        cursor.set(Calendar.SECOND, 0)
        cursor.set(Calendar.MILLISECOND, 0)
        cursor.add(Calendar.MINUTE, 1)
        repeat(lookAheadMinutes) {
            val today = cursor.get(Calendar.DAY_OF_YEAR) == now.get(Calendar.DAY_OF_YEAR)
            if (blockReason(group, cursor, if (today) usedMinutes else usedMinutes?.let { 0 },
                    if (today) learnedMinutes else learnedMinutes?.let { 0 }) != current) return cursor.timeInMillis
            cursor.add(Calendar.MINUTE, 1)
        }
        return group.overrideUntilMs?.takeIf { it > now.timeInMillis }
    }

    /**
     * Foreground time per package between [fromMs] and [toMs], from time-ordered [events] (which
     * may start before [fromMs], so an app already open at midnight is counted from midnight).
     * This is necessarily best-effort: UsageEvents does not provide exact multiwindow/PiP
     * foreground duration semantics. A resume of another app is treated as a switch (the normal
     * platform event sequence); unknown/missing pauses can undercount a concurrent surface rather
     * than inventing precision. Also returns the package still in the foreground at [toMs].
     */
    fun foregroundTime(events: List<ForegroundEvent>, fromMs: Long, toMs: Long): Pair<Map<String, Long>, String?> {
        val totals = HashMap<String, Long>()
        var current: String? = null
        var since = 0L
        fun close(at: Long) {
            val pkg = current ?: return
            val start = maxOf(since, fromMs)
            val end = minOf(at, toMs)
            if (end > start) totals[pkg] = (totals[pkg] ?: 0L) + (end - start)
            current = null
        }
        for (event in events) {
            if (event.timeMs > toMs) break
            when (event.kind) {
                ForegroundEvent.Kind.RESUMED -> if (event.packageName != current) {
                    close(event.timeMs)
                    current = event.packageName
                    since = event.timeMs
                }
                ForegroundEvent.Kind.PAUSED -> if (event.packageName == current) close(event.timeMs)
                ForegroundEvent.Kind.SCREEN_OFF -> close(event.timeMs)
            }
        }
        val stillOpen = current
        close(toMs)
        return totals to stillOpen
    }
}

/**
 * App groups on the device (server v0.23.0+): a parent-named set of apps sharing one daily limit,
 * one allowed-hours window and one Pause/Allow override. A blocked group's apps are *suspended*
 * (greyed out, Android's "can't open" dialog) but never hidden or uninstalled - unlike apps off the
 * allowlist, which [AppEnforcer] also hides. Time is counted on the device from Android's own usage
 * events, so it keeps working offline; it needs usage access, which a Device Owner can't grant
 * itself (only system-only observer APIs exempt it - checked against AOSP's UsageStatsService), so
 * a parent allows it once from this app's Settings ("App time tracking").
 *
 * Enforcement runs from [AppEnforcer.apply] on every sync and from [tick], which
 * [CommandListenerService] calls every minute so a limit or a window edge lands on time rather
 * than up to five minutes late. Lifted entirely while the offline override or the pause kill-switch
 * is on, like every other restriction (see this repo's CLAUDE.md standing rule).
 */
object AppGroups {
    private val learningMessage = androidx.lifecycle.MutableLiveData<String?>()
    val learningNotice: androidx.lifecycle.LiveData<String?> get() = learningMessage

    /** How far before midnight to read events, so an app already open at midnight is counted. */
    private const val LOOKBACK_MS = 3 * 60 * 60 * 1000L

    data class GroupState(
        val group: AppGroupPolicy, val usedMinutes: Int?, val blockReason: GroupBlockReason?,
        val learnedMinutes: Int?, val blocked: Set<String>,
        val remaining: Int? = null,
    )

    data class Evaluation(val states: List<GroupState>, val foregroundPackage: String?, val passUntil: Long? = null) {
        val blockedPackages: Set<String>
            get() = states.flatMap { it.blocked }.toSet()
    }

    private val NONE = Evaluation(emptyList(), null)

    /** The packages last suspended because of a blocked group - lets [tick] skip all work when
     * nothing changed. Null until the first [enforce] after process start. */
    @Volatile
    private var lastApplied: Set<String>? = null

    fun hasUsageAccess(context: Context): Boolean = try {
        val appOps = context.getSystemService(AppOpsManager::class.java)
        val mode = appOps.unsafeCheckOpNoThrow(
            AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName
        )
        if (mode == AppOpsManager.MODE_DEFAULT) {
            context.checkSelfPermission(Manifest.permission.PACKAGE_USAGE_STATS) == PackageManager.PERMISSION_GRANTED
        } else {
            mode == AppOpsManager.MODE_ALLOWED
        }
    } catch (e: Exception) {
        Log.w(LOG_TAG, "Couldn't check usage access", e)
        false
    }

    /** Every group's state right now. [effectivePolicy] null (override active / no policy yet)
     * means nothing is blocked. Usage events are read whenever there are groups at all - for the
     * limits, and to know which app is on screen (see [enforce]). */
    fun evaluate(context: Context, effectivePolicy: PolicyResponse?, now: Calendar = Calendar.getInstance()): Evaluation {
        if (effectivePolicy == null || effectivePolicy.appGroups.isEmpty()) return NONE
        val passes = OfflineParentPasses.active(context, effectivePolicy, now.timeInMillis)
        val groups = OfflineParentPasses.withPasses(effectivePolicy, passes).filter { it.packages.isNotEmpty() }
        if (groups.isEmpty()) return NONE
        val usage = foregroundToday(context, now, groups)
        val states = groupStates(groups, usage?.totals, now)
        val gate = if (OfflineParentPasses.LEARNING in passes) null
            else learningGate(context, effectivePolicy, groups, usage, now)
        return Evaluation(states + listOfNotNull(gate), usage?.foreground, passes.values.minOfOrNull { it.until })
    }

    private data class Usage(val totals: Map<String, Long>, val foreground: String?, val session: Map<String, Long>?)

    internal fun learningRemaining(source: AppGroupPolicy, midnight: Long, totals: Map<String, Long>?,
                                   session: Map<String, Long>?): Int? {
        val target = source.learnFirstMinutes ?: return 0
        val action = source.learnFirstAction.takeIf { (source.learnFirstAtMs ?: 0L) >= midnight }
        if (action == "skip" || (action != "start" && !source.learnFirstDaily)) return 0
        val counts = (if (action == "start") session else totals) ?: return null
        val minutes = source.packages.distinct().sumOf { counts[it] ?: 0L } / 60_000L
        return (target - minutes.toInt()).coerceAtLeast(0)
    }

    internal fun learningBlocked(source: AppGroupPolicy, groups: List<AppGroupPolicy>,
                                 candidates: Set<String>, nowMs: Long): Set<String> {
        // Explicit parent exceptions still work. Existing hours, group limits and
        // pauses are evaluated separately and unioned with this set.
        val exempt = source.packages.toMutableSet()
        for (group in groups) {
            if (group.id < 0) continue // A temporary resume only lifts the individual pause.
            if (AppGroupRules.activeOverride(group, nowMs) == GROUP_OVERRIDE_ALLOW ||
                group.timePasses["*"]?.let { it.mode == "goal" && it.untilMs > nowMs } == true) {
                exempt.addAll(group.packages)
            }
            for (pkg in group.packages) {
                val pass = group.timePasses[pkg] ?: continue
                if (pass.untilMs > nowMs && pass.mode in setOf("goal", "allow")) exempt.add(pkg)
            }
        }
        return candidates - exempt - PARENT_ONLY_PACKAGES
    }

    // A local-only state covers even newly approved apps without changing group membership.
    private fun learningGate(context: Context, policy: PolicyResponse?, groups: List<AppGroupPolicy>,
                             usage: Usage?, now: Calendar): GroupState? {
        val source = groups.firstOrNull { it.learnFirstMinutes != null } ?: return null
        val remaining = learningRemaining(source, midnight(now), usage?.totals, usage?.session)
        if (remaining == 0) return null
        val access = PolicyAccessDecision.from(policy)
        if (access.protectedSetup || access.parentMaintenance) return null
        val candidates = if (access.unrestricted) controllablePackages(context).toSet() else access.allowedPackages
        val safe = candidates - context.packageName - protectedServicePackages(context) -
            homeProviderPackages(context.packageManager) -
            context.getSystemService(android.telecom.TelecomManager::class.java)?.defaultDialerPackage.orEmpty()
        val blocked = learningBlocked(source, groups, safe, now.timeInMillis)
        val reason = if (remaining == null) GroupBlockReason.TRACKING_UNAVAILABLE else GroupBlockReason.LEARNING_GOAL
        return GroupState(AppGroupPolicy(-1, context.getString(R.string.other_apps), blocked.toList()),
            null, reason, null, blocked, remaining)
    }

    private fun publishLearning(context: Context, policy: PolicyResponse?, evaluation: Evaluation) {
        val gate = evaluation.states.firstOrNull { it.group.id == -1L }
        val source = policy?.appGroups?.firstOrNull { it.learnFirstMinutes != null }
        val message = when {
            gate == null || source == null -> null
            gate.remaining == null -> context.getString(R.string.app_group_tracking_unavailable)
            else -> context.getString(R.string.home_learn_first, source.name, gate.remaining)
        }
        learningMessage.postValue(message)
    }

    internal fun groupStates(groups: List<AppGroupPolicy>, totals: Map<String, Long>?, now: Calendar): List<GroupState> {
        val minutes = groups.filter { it.packages.isNotEmpty() }.associate { group ->
            group.id to totals?.let { (group.packages.distinct().sumOf { pkg -> it[pkg] ?: 0L } / 60_000L).toInt() }
        }
        return groups.map { group ->
            val used = minutes[group.id]
            val learned = minutes[group.learningGroupId]
            val reason = AppGroupRules.blockReason(group, now, used, learned)
            val goalOnly = reason == GroupBlockReason.LEARNING_GOAL || reason == GroupBlockReason.TRACKING_UNAVAILABLE
            val blocked = if (reason == null) emptySet() else group.packages.filterTo(mutableSetOf()) { pkg ->
                val pass = group.timePasses[pkg]
                pass == null || now.timeInMillis >= pass.untilMs ||
                    !(pass.mode == "allow" || (pass.mode == "goal" && goalOnly))
            }
            GroupState(group, used, reason, learned, blocked)
        }
    }

    data class UsageSnapshot(
        val day: String, val totals: Map<String, Long>?, val reports: List<AppGroupUsageReport>,
        val blocked: Map<String, GroupBlockReason>,
    )

    /** One device-local snapshot for group progress and individual app inventory. */
    fun usageReport(context: Context, policy: PolicyResponse?): UsageSnapshot {
        val mdm = LauncherPreferences.mdm()
        val overrideActive = OfflineOverride.isActive() || mdm.restrictionsPaused()
        val now = Calendar.getInstance()
        val day = String.format(
            Locale.ROOT, "%04d-%02d-%02d",
            now.get(Calendar.YEAR), now.get(Calendar.MONTH) + 1, now.get(Calendar.DAY_OF_MONTH),
        )
        // Count time even while restrictions are lifted, so the parent still sees it - just
        // nothing is blocked then.
        val passes = policy?.let { OfflineParentPasses.active(context, it, now.timeInMillis) }.orEmpty()
        val groups = policy?.let { OfflineParentPasses.withPasses(it, passes) }.orEmpty()
        val usage = foregroundToday(context, now, groups)
        val totals = usage?.totals
        val blocked = mutableMapOf<String, GroupBlockReason>()
        if (!overrideActive && OfflineParentPasses.LEARNING !in passes) learningGate(context, policy, groups, usage, now)?.let { gate ->
            gate.blocked.forEach { blocked[it] = checkNotNull(gate.blockReason) }
        }
        val reports = groupStates(groups, totals, now).mapNotNull { state ->
            if (!overrideActive && state.blockReason != null) {
                state.blocked.forEach { blocked[it] = state.blockReason }
            }
            if (state.group.id < 0) return@mapNotNull null
            AppGroupUsageReport(
                groupId = state.group.id,
                usedMinutes = state.usedMinutes,
                day = day,
                blockedReason = if (overrideActive) null else state.blockReason?.name,
                learnFirstAtMs = state.group.learnFirstAtMs,
                learnFirstRemaining = state.group.learnFirstMinutes?.let {
                    learningRemaining(state.group, midnight(now), totals, usage?.session)
                },
            )
        }
        return UsageSnapshot(day, totals, reports, blocked)
    }

    /**
     * Brings every controllable package's suspended/hidden state in line with [effectivePolicy]
     * (via [AppEnforcer.applyPackageStates]) - the one path both [AppEnforcer.apply] and [tick] use.
     * When a group has just become blocked while one of its apps is on screen, also sends the kid
     * back to the home screen: suspending an app doesn't close it if it's already open (AOSP's
     * onPackagesSuspendedChanged only updates recents). That needs usage access to know what's on
     * screen; without it the app stays open until the kid leaves it, then can't be reopened.
     */
    @Synchronized
    fun enforce(context: Context, effectivePolicy: PolicyResponse?, evaluation: Evaluation = evaluate(context, effectivePolicy)) {
        val blocked = evaluation.blockedPackages
        val previous = lastApplied
        AppEnforcer.applyPackageStates(context, effectivePolicy, blocked)
        publishLearning(context, effectivePolicy, evaluation)
        lastApplied = blocked

        val foreground = evaluation.foregroundPackage
        if (foreground != null && foreground in blocked && foreground !in previous.orEmpty()) {
            sendHome(context, evaluation.states.firstOrNull { foreground in it.blocked })
        }
    }

    /**
     * Every-minute check from [CommandListenerService] (unlocked mode only), so a limit or an
     * allowed-hours edge takes effect on time instead of at the next sync. Cheap when nothing
     * changed: one usage-events read (only when groups exist) and a set comparison.
     */
    fun tick(context: Context): Long? {
        try {
            val mdm = LauncherPreferences.mdm()
            val effectivePolicy =
                if (OfflineOverride.isActive() || mdm.restrictionsPaused()) null else cachedPolicy()
            val now = Calendar.getInstance()
            val evaluation = evaluate(context, effectivePolicy, now)
            if (evaluation.blockedPackages != lastApplied) enforce(context, effectivePolicy, evaluation)
            else publishLearning(context, effectivePolicy, evaluation)
            val nextGroup = evaluation.states.minOfOrNull { state ->
                val expiry = state.group.timePasses.values.map { it.untilMs }.filter { it > now.timeInMillis }.minOrNull()
                minOf(expiry ?: Long.MAX_VALUE, AppGroupRules.nextTransitionAt(
                    // The service always ticks within 60s. Only the next minute
                    // boundary can arrive sooner, even across a timezone transition.
                    state.group, now, state.usedMinutes, state.learnedMinutes, lookAheadMinutes = 1
                ) ?: Long.MAX_VALUE)
            }?.takeUnless { it == Long.MAX_VALUE }
            return listOfNotNull(nextGroup, evaluation.passUntil).minOrNull()
        } catch (e: Exception) {
            Log.w(LOG_TAG, "App group tick failed", e)
            return null
        }
    }

    private fun sendHome(context: Context, state: GroupState?) {
        try {
            // Device Owner is exempt from background-activity-start limits
            // (BackgroundActivityStartController's isDeviceOwner check), so this works from a
            // service.
            context.startActivity(
                Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_HOME)
                    .setPackage(context.packageName)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Couldn't return to the home screen", e)
        }
        val message = when (state?.blockReason) {
            GroupBlockReason.TIME_UP -> context.getString(R.string.app_group_time_up, state.group.name)
            GroupBlockReason.OUTSIDE_HOURS -> context.getString(R.string.app_group_outside_hours, state.group.name)
            GroupBlockReason.LEARNING_GOAL -> context.getString(R.string.app_group_learning_goal, state.group.name)
            GroupBlockReason.TRACKING_UNAVAILABLE -> context.getString(R.string.app_group_tracking_unavailable)
            else -> context.getString(R.string.app_group_paused, state?.group?.name.orEmpty())
        }
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(context, message, Toast.LENGTH_LONG).show()
        }
    }

    private fun midnight(now: Calendar) = (now.clone() as Calendar).apply {
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis

    private fun foregroundToday(context: Context, now: Calendar, groups: List<AppGroupPolicy>): Usage? {
        if (!hasUsageAccess(context)) return null
        val nowMs = now.timeInMillis
        val midnight = midnight(now)
        val events = try {
            context.getSystemService(UsageStatsManager::class.java)
                .queryEvents(midnight - LOOKBACK_MS, nowMs)
        } catch (e: Exception) {
            Log.w(LOG_TAG, "queryEvents failed", e)
            return null
        } ?: return null

        val list = ArrayList<ForegroundEvent>()
        val event = UsageEvents.Event()
        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            val kind = when (event.eventType) {
                UsageEvents.Event.ACTIVITY_RESUMED -> ForegroundEvent.Kind.RESUMED
                UsageEvents.Event.ACTIVITY_PAUSED,
                UsageEvents.Event.ACTIVITY_STOPPED -> ForegroundEvent.Kind.PAUSED
                UsageEvents.Event.SCREEN_NON_INTERACTIVE,
                UsageEvents.Event.DEVICE_SHUTDOWN -> ForegroundEvent.Kind.SCREEN_OFF
                else -> null
            } ?: continue
            list.add(ForegroundEvent(event.timeStamp, event.packageName, kind))
        }
        val (totals, foreground) = AppGroupRules.foregroundTime(list, midnight, nowMs)
        val started = groups.firstOrNull { it.learnFirstMinutes != null && it.learnFirstAction == "start" }
            ?.learnFirstAtMs?.takeIf { it >= midnight }
        return Usage(totals, foreground, started?.let { AppGroupRules.foregroundTime(list, it, nowMs).first })
    }
}
