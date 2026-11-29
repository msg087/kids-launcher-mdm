package com.kidslauncher.mdm.server

import com.kidslauncher.mdm.server.dto.AppGroupPolicy
import com.kidslauncher.mdm.server.dto.PolicyResponse
import java.util.Calendar
import org.junit.Assert.assertEquals
import org.junit.Test

class LocalPolicySchedulingTest {
    private fun at(hour: Int, minute: Int): Calendar = Calendar.getInstance().apply {
        set(Calendar.HOUR_OF_DAY, hour)
        set(Calendar.MINUTE, minute)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }

    @Test
    fun lockScheduleFindsTheNextOvernightBoundaryInLocalTime() {
        val now = at(23, 59)
        val policy = PolicyResponse(bedtimeStartMinutes = 21 * 60, bedtimeEndMinutes = 7 * 60)

        val next = KidModeEnforcer.nextTransitionAt(policy, now)!!
        val transition = (now.clone() as Calendar).apply { timeInMillis = next }

        assertEquals(7, transition.get(Calendar.HOUR_OF_DAY))
        assertEquals(0, transition.get(Calendar.MINUTE))
        assertEquals(LockReason.NONE, KidModeEnforcer.evaluate(policy, transition))
    }

    @Test
    fun groupScheduleFindsTheNextOvernightAllowedHoursBoundary() {
        val now = at(23, 59)
        val group = AppGroupPolicy(
            id = 1,
            name = "Streaming",
            packages = listOf("tv.example"),
            allowedStartMinutes = 22 * 60,
            allowedEndMinutes = 2 * 60,
        )

        val next = AppGroupRules.nextTransitionAt(group, now, usedMinutes = 0)!!
        val transition = (now.clone() as Calendar).apply { timeInMillis = next }

        assertEquals(2, transition.get(Calendar.HOUR_OF_DAY))
        assertEquals(0, transition.get(Calendar.MINUTE))
        assertEquals(
            GroupBlockReason.OUTSIDE_HOURS,
            AppGroupRules.blockReason(group, transition, usedMinutes = 0),
        )
    }
}
