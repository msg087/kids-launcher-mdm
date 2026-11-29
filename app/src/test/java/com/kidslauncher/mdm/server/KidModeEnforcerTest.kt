package com.kidslauncher.mdm.server

import com.kidslauncher.mdm.server.dto.PolicyResponse
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Calendar

class KidModeEnforcerTest {

    private fun calendarAt(dayOfWeek: Int, hour: Int, minute: Int): Calendar =
        Calendar.getInstance().apply {
            set(Calendar.DAY_OF_WEEK, dayOfWeek)
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, minute)
            set(Calendar.SECOND, 0)
        }

    @Test
    fun `null policy is never locked`() {
        assertEquals(
            LockReason.NONE,
            KidModeEnforcer.evaluate(null, calendarAt(Calendar.MONDAY, 23, 0))
        )
    }

    @Test
    fun `policy with no schedule fields set is never locked`() {
        assertEquals(
            LockReason.NONE,
            KidModeEnforcer.evaluate(PolicyResponse(), calendarAt(Calendar.MONDAY, 23, 0))
        )
    }

    @Test
    fun `bedtime window wraps overnight and locks inside it`() {
        val policy = PolicyResponse(
            bedtimeStartMinutes = 21 * 60, // 21:00
            bedtimeEndMinutes = 7 * 60,    // 07:00
        )

        assertEquals(
            LockReason.BEDTIME,
            KidModeEnforcer.evaluate(policy, calendarAt(Calendar.MONDAY, 23, 0))
        )
        assertEquals(
            LockReason.BEDTIME,
            KidModeEnforcer.evaluate(policy, calendarAt(Calendar.MONDAY, 3, 0))
        )
        assertEquals(
            LockReason.BEDTIME,
            KidModeEnforcer.evaluate(policy, calendarAt(Calendar.MONDAY, 21, 0))
        )
        assertEquals(
            "bedtime end is exclusive",
            LockReason.NONE,
            KidModeEnforcer.evaluate(policy, calendarAt(Calendar.MONDAY, 7, 0))
        )
    }

    @Test
    fun `bedtime start equal to end means no restriction`() {
        val policy = PolicyResponse(
            bedtimeStartMinutes = 0,
            bedtimeEndMinutes = 0,
        )
        assertEquals(
            LockReason.NONE,
            KidModeEnforcer.evaluate(policy, calendarAt(Calendar.MONDAY, 0, 0))
        )
        assertEquals(
            LockReason.NONE,
            KidModeEnforcer.evaluate(policy, calendarAt(Calendar.MONDAY, 12, 0))
        )
    }

    @Test
    fun `weekday screen time window locks outside allowed hours`() {
        val policy = PolicyResponse(
            weekdayStartMinutes = 9 * 60,  // 09:00
            weekdayEndMinutes = 19 * 60,   // 19:00
        )

        assertEquals(
            LockReason.SCREEN_TIME,
            KidModeEnforcer.evaluate(policy, calendarAt(Calendar.TUESDAY, 8, 0))
        )
        assertEquals(
            LockReason.NONE,
            KidModeEnforcer.evaluate(policy, calendarAt(Calendar.TUESDAY, 12, 0))
        )
        assertEquals(
            LockReason.SCREEN_TIME,
            KidModeEnforcer.evaluate(policy, calendarAt(Calendar.TUESDAY, 19, 0))
        )
    }

    @Test
    fun `weekday start equal to end means always allowed`() {
        val policy = PolicyResponse(
            weekdayStartMinutes = 600,
            weekdayEndMinutes = 600,
        )
        assertEquals(
            LockReason.NONE,
            KidModeEnforcer.evaluate(policy, calendarAt(Calendar.TUESDAY, 3, 0))
        )
    }

    @Test
    fun `weekend uses weekend window not weekday window`() {
        val policy = PolicyResponse(
            weekdayStartMinutes = 9 * 60,
            weekdayEndMinutes = 19 * 60,
            weekendStartMinutes = 0,
            weekendEndMinutes = 0, // unrestricted on weekends
        )

        // Would be SCREEN_TIME under the weekday window, but it's a Saturday.
        assertEquals(
            LockReason.NONE,
            KidModeEnforcer.evaluate(policy, calendarAt(Calendar.SATURDAY, 3, 0))
        )
    }

    private val bedtimePolicy = PolicyResponse(
        bedtimeStartMinutes = 21 * 60,
        bedtimeEndMinutes = 7 * 60,
    )

    @Test
    fun `parent lock beats an open schedule`() {
        val policy = PolicyResponse(lockOverride = LOCK_OVERRIDE_LOCK)
        assertEquals(
            LockReason.PARENT,
            KidModeEnforcer.evaluate(policy, calendarAt(Calendar.MONDAY, 12, 0))
        )
    }

    @Test
    fun `parent unlock beats bedtime`() {
        val policy = bedtimePolicy.copy(lockOverride = LOCK_OVERRIDE_UNLOCK)
        assertEquals(
            LockReason.NONE,
            KidModeEnforcer.evaluate(policy, calendarAt(Calendar.MONDAY, 23, 0))
        )
    }

    @Test
    fun `override falls back to the schedule once it expires`() {
        val now = calendarAt(Calendar.MONDAY, 23, 0)
        val active = bedtimePolicy.copy(
            lockOverride = LOCK_OVERRIDE_UNLOCK,
            lockOverrideUntilMs = now.timeInMillis + 60_000,
        )
        assertEquals(LockReason.NONE, KidModeEnforcer.evaluate(active, now))

        val expired = active.copy(lockOverrideUntilMs = now.timeInMillis)
        assertEquals(LockReason.BEDTIME, KidModeEnforcer.evaluate(expired, now))
    }

    @Test
    fun `unknown override value is ignored`() {
        val policy = bedtimePolicy.copy(lockOverride = "something-new")
        assertEquals(
            LockReason.BEDTIME,
            KidModeEnforcer.evaluate(policy, calendarAt(Calendar.MONDAY, 23, 0))
        )
    }

    @Test fun `next transition finds overnight bedtime end in local time`() {
        val now = calendarAt(Calendar.MONDAY, 23, 59)
        val transition = KidModeEnforcer.nextTransitionAt(bedtimePolicy, now)!!
        val atTransition = (now.clone() as Calendar).apply { timeInMillis = transition }
        assertEquals(7, atTransition.get(Calendar.HOUR_OF_DAY))
        assertEquals(0, atTransition.get(Calendar.MINUTE))
        assertEquals(LockReason.NONE, KidModeEnforcer.evaluate(bedtimePolicy, atTransition))
    }
}
