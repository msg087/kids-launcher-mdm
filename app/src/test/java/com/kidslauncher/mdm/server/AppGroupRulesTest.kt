package com.kidslauncher.mdm.server

import com.kidslauncher.mdm.server.ForegroundEvent.Kind.PAUSED
import com.kidslauncher.mdm.server.ForegroundEvent.Kind.RESUMED
import com.kidslauncher.mdm.server.ForegroundEvent.Kind.SCREEN_OFF
import com.kidslauncher.mdm.server.dto.AppGroupPolicy
import com.kidslauncher.mdm.server.dto.TimePass
import com.kidslauncher.mdm.server.dto.PolicyResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Calendar

class AppGroupRulesTest {
    @Test
    fun `offline passes expire on either clock and never carry across boot or policy changes`() {
        val pass = OfflineParentPasses.Pass("tablet", 7, 3, 100, 200, 110)
        val policy = PolicyResponse(policyEpoch = "tablet", policyRevision = 7, appGroups = listOf(
            AppGroupPolicy(-2, "Paused", listOf("game", "other"), overrideMode = "pause"),
            group(limit = 10).copy(packages = listOf("game"))
        ))
        assertEquals(true, pass.active(policy, 3, 150, 60))
        assertEquals(false, pass.active(policy, 3, 200, 60))
        assertEquals(false, pass.active(policy, 3, 150, 110))
        assertEquals(false, pass.active(policy, 4, 150, 60))
        assertEquals(false, pass.active(policy.copy(policyRevision = 8), 3, 150, 60))
        assertEquals(false, pass.active(policy.copy(policyEpoch = "other"), 3, 150, 60))
        val applied = OfflineParentPasses.withPasses(policy, mapOf("game" to pass))
        assertEquals(setOf("game"), applied.first().timePasses.keys)
        assertEquals(policy.appGroups.last(), applied.last())
        assertEquals(emptyMap<String, TimePass>(), policy.appGroups.first().timePasses)
    }
    @Test
    fun `learn first covers new and grouped apps and resets manual sessions at midnight`() {
        val learning = group().copy(id = 4, packages = listOf("books", "math"),
            learnFirstMinutes = 10, learnFirstDaily = true)
        val totals = mapOf("books" to 330_000L, "math" to 270_000L)
        val session = learning.copy(learnFirstAction = "start", learnFirstAtMs = 200L)
        assertEquals(0, AppGroups.learningRemaining(learning, 100, totals, null))
        assertEquals(8, AppGroups.learningRemaining(session, 100, totals, mapOf("books" to 120_000L)))
        assertNull(AppGroups.learningRemaining(session, 100, null, null))
        val skip = session.copy(learnFirstAction = "skip")
        assertEquals(0, AppGroups.learningRemaining(skip, 100, null, null))
        assertEquals(10, AppGroups.learningRemaining(skip, 300, emptyMap(), null))
        assertEquals(0, AppGroups.learningRemaining(session.copy(learnFirstDaily = false), 300, null, null))
        val games = group().copy(packages = listOf("race", "other"), timePasses = mapOf("race" to TimePass("allow", 500)))
        val apps = setOf("books", "math", "race", "other", "new", "com.android.vending")
        assertEquals(setOf("other", "new"), AppGroups.learningBlocked(learning, listOf(games), apps, 499))
        assertEquals(setOf("race", "other", "new"), AppGroups.learningBlocked(learning, listOf(games), apps, 500))
    }

    @Test
    fun `individual resume expires offline and cannot skip learning or other limits`() {
        val now = at(10, 0)
        val pause = AppGroupPolicy(-2, "Paused", listOf("game"), overrideMode = "pause",
            timePasses = mapOf("game" to TimePass("allow", now.timeInMillis + 60_000)))
        val learning = group().copy(packages = listOf("books"))
        assertEquals(setOf("game"), AppGroups.learningBlocked(learning, listOf(pause), setOf("game"), now.timeInMillis))
        val games = group(limit = 10).copy(packages = listOf("game"))
        fun blocked() = AppGroups.groupStates(listOf(pause, games), mapOf("game" to 600_000L), now).map { it.blocked }
        assertEquals(listOf(emptySet<String>(), setOf("game")), blocked())
        now.add(Calendar.MINUTE, 1)
        assertEquals(listOf(setOf("game"), setOf("game")), blocked())
    }
    @Test
    fun `individual passes expire offline and a goal skip cannot bypass group hours or limits`() {
        val now = at(10, 0)
        val end = now.timeInMillis + 900_000L
        val apps = listOf("puzzle", "racing", "drawing")
        val games = group(limit = 30).copy(packages = apps, learningGroupId = 2, learningGoalMinutes = 15,
            timePasses = mapOf("puzzle" to TimePass("allow", end), "drawing" to TimePass("goal", end)))
        fun blocked(g: AppGroupPolicy, minutes: Long) =
            AppGroups.groupStates(listOf(g), mapOf("racing" to minutes * 60_000L), now).single().blocked
        assertEquals(setOf("racing"), blocked(games, 0))
        assertEquals(setOf("racing", "drawing"), blocked(games, 30))
        val skipped = games.copy(timePasses = mapOf("*" to TimePass("goal", end)))
        assertEquals(emptySet<String>(), blocked(skipped, 0))
        assertEquals(apps.toSet(), blocked(skipped, 30))
        assertEquals(apps.toSet(), blocked(skipped.copy(allowedStartMinutes = 720, allowedEndMinutes = 840), 0))
        now.timeInMillis = end
        assertEquals(apps.toSet(), blocked(games, 0))
        assertEquals(apps.toSet(), blocked(skipped, 0))
    }
    @Test
    fun `daily goal combines apps before rounding and never grants extra game time`() {
        val learning = group().copy(id = 2, packages = listOf("books", "math"))
        val games = group(limit = 30).copy(learningGroupId = 2, learningGoalMinutes = 20)
        val now = at(19, 0)
        fun reason(totals: Map<String, Long>?, target: AppGroupPolicy = games) =
            AppGroups.groupStates(listOf(target, learning), totals, now).first().blockReason
        val met = mapOf("books" to 599_000L, "math" to 601_000L)
        assertEquals(GroupBlockReason.LEARNING_GOAL, reason(met + ("math" to 600_999L)))
        assertNull(reason(met))
        assertEquals(GroupBlockReason.TIME_UP, reason(met + ("tv.example" to 1_800_000L)))
        assertEquals(GroupBlockReason.OUTSIDE_HOURS, reason(met, games.copy(allowedStartMinutes = 600, allowedEndMinutes = 900)))
        assertEquals(GroupBlockReason.TRACKING_UNAVAILABLE, reason(null))
        assertNull(reason(null, games.copy(overrideMode = "allow")))
        assertEquals(GroupBlockReason.PAUSED, reason(met, games.copy(overrideMode = "pause")))
        assertEquals(at(0, 0).apply { add(Calendar.DAY_OF_MONTH, 1) }.timeInMillis,
            AppGroupRules.nextTransitionAt(games, now, 0, 20))
    }

    private fun at(hour: Int, minute: Int): Calendar = Calendar.getInstance().apply {
        set(Calendar.HOUR_OF_DAY, hour)
        set(Calendar.MINUTE, minute)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }

    private fun group(
        limit: Int? = null,
        start: Int? = null,
        end: Int? = null,
        override: String? = null,
        overrideUntil: Long? = null,
    ) = AppGroupPolicy(
        id = 1,
        name = "Streaming",
        packages = listOf("tv.example"),
        dailyLimitMinutes = limit,
        allowedStartMinutes = start,
        allowedEndMinutes = end,
        overrideMode = override,
        overrideUntilMs = overrideUntil,
    )

    @Test
    fun `group with no rules is never blocked`() {
        assertNull(AppGroupRules.blockReason(group(), at(23, 0), usedMinutes = 500))
    }

    @Test
    fun `daily limit blocks once used up, and only when time can be counted`() {
        val g = group(limit = 60)
        assertNull(AppGroupRules.blockReason(g, at(12, 0), usedMinutes = 59))
        assertEquals(GroupBlockReason.TIME_UP, AppGroupRules.blockReason(g, at(12, 0), usedMinutes = 60))
        // No usage access: the limit can't be enforced, so it isn't (rather than blocking forever).
        assertNull(AppGroupRules.blockReason(g, at(12, 0), usedMinutes = null))
    }

    @Test
    fun `allowed hours block outside the window, including overnight windows`() {
        val afternoon = group(start = 15 * 60, end = 20 * 60)
        assertEquals(GroupBlockReason.OUTSIDE_HOURS, AppGroupRules.blockReason(afternoon, at(14, 59), 0))
        assertNull(AppGroupRules.blockReason(afternoon, at(15, 0), 0))
        assertEquals(GroupBlockReason.OUTSIDE_HOURS, AppGroupRules.blockReason(afternoon, at(20, 0), 0))

        val overnight = group(start = 22 * 60, end = 2 * 60)
        assertNull(AppGroupRules.blockReason(overnight, at(23, 30), 0))
        assertNull(AppGroupRules.blockReason(overnight, at(1, 0), 0))
        assertEquals(GroupBlockReason.OUTSIDE_HOURS, AppGroupRules.blockReason(overnight, at(12, 0), 0))

        // start == end means "any time", same as the phone's main schedule.
        assertNull(AppGroupRules.blockReason(group(start = 600, end = 600), at(3, 0), 0))
    }

    @Test
    fun `parent pause and allow beat the rules until they expire`() {
        val now = at(12, 0)
        val later = now.timeInMillis + 60_000

        val paused = group(override = GROUP_OVERRIDE_PAUSE, overrideUntil = later)
        assertEquals(GroupBlockReason.PAUSED, AppGroupRules.blockReason(paused, now, 0))

        val allowed = group(limit = 30, start = 15 * 60, end = 16 * 60, override = GROUP_OVERRIDE_ALLOW)
        assertNull(AppGroupRules.blockReason(allowed, now, usedMinutes = 999))

        val expired = group(limit = 30, override = GROUP_OVERRIDE_ALLOW, overrideUntil = now.timeInMillis)
        assertEquals(GroupBlockReason.TIME_UP, AppGroupRules.blockReason(expired, now, usedMinutes = 30))

        assertNull(AppGroupRules.blockReason(group(override = "bogus"), now, 0))
    }

    @Test
    fun `foreground time counts one app at a time and clips to the day`() {
        val midnight = 1_000_000L
        val min = 60_000L
        val events = listOf(
            // Already open before midnight - only counted from midnight.
            ForegroundEvent(midnight - 10 * min, "tv.example", RESUMED),
            ForegroundEvent(midnight + 5 * min, "tv.example", PAUSED),
            ForegroundEvent(midnight + 6 * min, "game.example", RESUMED),
            // Switching straight to another app (no pause seen) ends the first one.
            ForegroundEvent(midnight + 10 * min, "tv.example", RESUMED),
            ForegroundEvent(midnight + 12 * min, null, SCREEN_OFF),
            // A pause for an app that isn't in front doesn't affect anything.
            ForegroundEvent(midnight + 13 * min, "game.example", PAUSED),
            ForegroundEvent(midnight + 20 * min, "game.example", RESUMED),
        )
        val (totals, onScreen) = AppGroupRules.foregroundTime(events, midnight, midnight + 25 * min)
        assertEquals(7 * min, totals["tv.example"])
        assertEquals(9 * min, totals["game.example"])
        assertEquals("game.example", onScreen)
    }

    @Test
    fun `nothing on screen after the screen goes off`() {
        val events = listOf(
            ForegroundEvent(0, "tv.example", RESUMED),
            ForegroundEvent(1_000, null, SCREEN_OFF),
        )
        val (totals, onScreen) = AppGroupRules.foregroundTime(events, 0, 5_000)
        assertEquals(1_000L, totals["tv.example"])
        assertNull(onScreen)
    }

    @Test
    fun `service lookahead catches the next minute without scanning distant transitions`() {
        val games = group(start = 22 * 60, end = 2 * 60)
        assertNull(AppGroupRules.nextTransitionAt(games, at(23, 59), 0, lookAheadMinutes = 1))
        val boundary = at(1, 59).apply { set(Calendar.SECOND, 53) }
        assertEquals(AppGroupRules.nextTransitionAt(games, boundary, 0),
            AppGroupRules.nextTransitionAt(games, boundary, 0, lookAheadMinutes = 1))
    }

    @Test
    fun `next group transition crosses overnight allowed-hours boundary`() {
        val now = at(23, 59)
        val transition = AppGroupRules.nextTransitionAt(
            group(start = 22 * 60, end = 2 * 60),
            now,
            usedMinutes = 0,
        )!!
        val atTransition = (now.clone() as Calendar).apply { timeInMillis = transition }
        assertEquals(2, atTransition.get(Calendar.HOUR_OF_DAY))
        assertEquals(0, atTransition.get(Calendar.MINUTE))
        assertEquals(
            GroupBlockReason.OUTSIDE_HOURS,
            AppGroupRules.blockReason(group(start = 22 * 60, end = 2 * 60), atTransition, 0),
        )
    }
}
