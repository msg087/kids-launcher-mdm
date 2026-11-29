package com.kidslauncher.mdm.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PinAttemptPolicyTest {
    private val initial = PinAttemptState(
        failedAttempts = 0,
        lockedUntilWallMs = 0,
        lastObservedWallMs = 1_000L,
    )

    @Test
    fun `fifth incorrect attempt locks the same open dialog`() {
        var state = initial
        repeat(MAX_FAILED_PIN_ATTEMPTS - 1) {
            val (next, outcome) = updatePinAttemptState(state, 2_000L + it, pinMatches = false)
            assertTrue(outcome is PinAttemptOutcome.Incorrect)
            state = next
        }

        val (locked, outcome) = updatePinAttemptState(state, 3_000L, pinMatches = false)

        assertEquals(0, locked.failedAttempts)
        assertEquals(3_000L + PIN_LOCKOUT_MS, locked.lockedUntilWallMs)
        assertTrue(outcome is PinAttemptOutcome.Throttled)
    }

    @Test
    fun `a sixth guess in the same dialog remains throttled`() {
        var state = initial
        repeat(MAX_FAILED_PIN_ATTEMPTS) {
            state = updatePinAttemptState(state, 2_000L + it, pinMatches = false).first
        }

        val (_, outcome) = updatePinAttemptState(state, 3_000L, pinMatches = false)

        assertTrue(outcome is PinAttemptOutcome.Throttled)
    }

    @Test
    fun `correct PIN cannot bypass an active persisted lockout`() {
        val locked = initial.copy(lockedUntilWallMs = 10_000L)

        val (next, outcome) = updatePinAttemptState(locked, 2_000L, pinMatches = true)

        assertEquals(locked.failedAttempts, next.failedAttempts)
        assertTrue(outcome is PinAttemptOutcome.Throttled)
    }

    @Test
    fun `wall clock rollback keeps lockout until recorded deadline without extending it forever`() {
        val locked = initial.copy(
            lockedUntilWallMs = 10_000L,
            lastObservedWallMs = 8_000L,
        )

        val (duringRollback, throttled) = updatePinAttemptState(locked, 1_000L, pinMatches = true)
        assertEquals(8_000L, duringRollback.lastObservedWallMs)
        assertTrue(throttled is PinAttemptOutcome.Throttled)

        val (_, accepted) = updatePinAttemptState(duringRollback, 10_000L, pinMatches = true)
        assertTrue(accepted is PinAttemptOutcome.Accepted)
    }
}
