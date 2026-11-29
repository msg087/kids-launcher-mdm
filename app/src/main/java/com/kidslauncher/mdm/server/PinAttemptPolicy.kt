package com.kidslauncher.mdm.server

internal const val MAX_FAILED_PIN_ATTEMPTS = 5
internal const val PIN_LOCKOUT_MS = 15 * 60 * 1000L

internal data class PinAttemptState(
    val failedAttempts: Int,
    val lockedUntilWallMs: Long,
    val lastObservedWallMs: Long,
)

internal sealed interface PinAttemptOutcome {
    data object Accepted : PinAttemptOutcome
    data class Incorrect(val remainingAttempts: Int) : PinAttemptOutcome
    data class Throttled(val untilWallMs: Long) : PinAttemptOutcome
}

/**
 * Pure lockout transition. The effective clock never moves backwards within persisted observed
 * time. A rollback therefore cannot clear a lockout; advancing the wall clock past the recorded
 * deadline (or simply waiting) always recovers it, rather than creating a permanent lockout.
 */
internal fun updatePinAttemptState(
    state: PinAttemptState,
    nowWallMs: Long,
    pinMatches: Boolean,
): Pair<PinAttemptState, PinAttemptOutcome> {
    val effectiveNow = maxOf(nowWallMs, state.lastObservedWallMs)
    if (effectiveNow < state.lockedUntilWallMs) {
        return state.copy(lastObservedWallMs = effectiveNow) to
            PinAttemptOutcome.Throttled(state.lockedUntilWallMs)
    }
    if (pinMatches) {
        return PinAttemptState(0, 0, effectiveNow) to PinAttemptOutcome.Accepted
    }

    val attempts = state.failedAttempts + 1
    return if (attempts >= MAX_FAILED_PIN_ATTEMPTS) {
        PinAttemptState(0, effectiveNow + PIN_LOCKOUT_MS, effectiveNow) to
            PinAttemptOutcome.Throttled(effectiveNow + PIN_LOCKOUT_MS)
    } else {
        PinAttemptState(attempts, 0, effectiveNow) to
            PinAttemptOutcome.Incorrect(MAX_FAILED_PIN_ATTEMPTS - attempts)
    }
}
