package com.kidslauncher.mdm.server

import android.content.Context
import com.kidslauncher.mdm.preferences.LauncherPreferences
import java.security.MessageDigest
import java.security.spec.KeySpec
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/** Must match PIN_PBKDF2_ROUNDS/PIN_HASH_LEN in kid-phone-server's src/security.rs - the server
 * computes the hash+salt this device caches and verifies against, so both sides need the exact
 * same PBKDF2 parameters or a correct PIN would simply never verify. */
private const val PIN_PBKDF2_ROUNDS = 210_000
private const val PIN_HASH_LEN_BYTES = 32

private const val OVERRIDE_DURATION_MS = 2 * 60 * 60 * 1000L
private const val LAST_OBSERVED_PIN_WALL_MS_KEY = "settings_mdm_offline_override_last_observed_wall_ms"

/**
 * The offline "unlock code" failsafe: verifies a PIN entered directly on the phone against the
 * hash+salt cached from the last successful policy sync ([PolicyResponse.overridePinHash]/
 * [PolicyResponse.overridePinSalt]), entirely without network. On a match, immediately re-runs
 * [AppEnforcer] treating the policy as fully open so restrictions lift right away rather than
 * waiting for the next scheduled sync - [AppEnforcer.apply] already treats `offline_override_active`
 * as "ignore whatever policy I'm handed," so this just passes `null`. See
 * [com.kidslauncher.mdm.ui.LockActivity] for the entry point.
 */
object OfflineOverride {
    sealed interface Verification {
        data object Accepted : Verification
        data class Incorrect(val remainingAttempts: Int) : Verification
        data class Throttled(val untilWallMs: Long) : Verification
        data object Unavailable : Verification
    }

    fun isConfigured(): Boolean {
        val mdm = LauncherPreferences.mdm()
        return !mdm.overridePinHash().isNullOrEmpty() && !mdm.overridePinSalt().isNullOrEmpty()
    }

    /** True while a locally-verified override is still within its time window - self-clears (and
     * returns false) once expired, so a stale flag can never linger past its own timeout even if
     * the device never manages to sync again. Checked by both [AppEnforcer] (to treat the policy
     * as fully open) and [MdmSyncWorker] (to force the lock decision to [LockReason.NONE]). */
    fun isActive(): Boolean {
        val mdm = LauncherPreferences.mdm()
        if (!mdm.offlineOverrideActive()) return false
        if (System.currentTimeMillis() > mdm.offlineOverrideExpiresAt()) {
            clear()
            return false
        }
        return true
    }

    /** Called once real server contact is restored (a successful policy fetch, not the
     * cached-fallback path) - the override's whole job is done the moment the device can hear
     * from the server again, so real policy should reassert immediately rather than waiting out
     * the rest of the time window. */
    fun clear() {
        writeOverrideState(active = false, expiresAtWallMs = 0)
    }

    fun isLockedOut(): Boolean = synchronized(this) {
        val state = readAttemptState()
        val effectiveNow = maxOf(System.currentTimeMillis(), state.lastObservedWallMs)
        if (effectiveNow != state.lastObservedWallMs) {
            writeAttemptState(state.copy(lastObservedWallMs = effectiveNow))
        }
        effectiveNow < state.lockedUntilWallMs
    }

    /**
     * Checks the persisted throttle boundary, verifies a PIN, and persists the resulting attempt
     * state in one synchronized transaction for every caller. This is intentionally blocking
     * PBKDF2 work; UI callers must invoke it from a background dispatcher.
     */
    fun verifyPin(pin: String): Verification = synchronized(this) {
        val mdm = LauncherPreferences.mdm()
        val hashHex = mdm.overridePinHash()
        val saltHex = mdm.overridePinSalt()
        if (hashHex.isNullOrEmpty() || saltHex.isNullOrEmpty()) return Verification.Unavailable

        val before = readAttemptState()
        val now = System.currentTimeMillis()
        val (_, preflight) = updatePinAttemptState(before, now, pinMatches = true)
        if (preflight is PinAttemptOutcome.Throttled) {
            writeAttemptState(before.copy(lastObservedWallMs = maxOf(now, before.lastObservedWallMs)))
            return Verification.Throttled(preflight.untilWallMs)
        }

        val matches = try {
            val salt = hexToBytes(saltHex)
            val expected = hexToBytes(hashHex)
            val spec: KeySpec =
                PBEKeySpec(pin.toCharArray(), salt, PIN_PBKDF2_ROUNDS, PIN_HASH_LEN_BYTES * 8)
            val actual = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                .generateSecret(spec)
                .encoded
            MessageDigest.isEqual(actual, expected)
        } catch (_: Exception) {
            return Verification.Unavailable
        }

        val (updated, outcome) = updatePinAttemptState(before, now, matches)
        if (!writeAttemptState(updated)) {
            return Verification.Unavailable
        }
        return when (outcome) {
            PinAttemptOutcome.Accepted -> Verification.Accepted
            is PinAttemptOutcome.Incorrect -> Verification.Incorrect(outcome.remainingAttempts)
            is PinAttemptOutcome.Throttled -> Verification.Throttled(outcome.untilWallMs)
        }
    }

    /** Lifts all restrictions for [OVERRIDE_DURATION_MS] - call only after [verifyPin] succeeds. */
    fun activate(context: Context) {
        writeOverrideState(
            active = true,
            expiresAtWallMs = System.currentTimeMillis() + OVERRIDE_DURATION_MS,
            usedPendingReport = true,
        )
        AppEnforcer.apply(context, cachedPolicy())
    }

    private fun hexToBytes(hex: String): ByteArray = ByteArray(hex.length / 2) { i ->
        require(hex.length % 2 == 0)
        val high = Character.digit(hex[i * 2], 16)
        val low = Character.digit(hex[i * 2 + 1], 16)
        require(high >= 0 && low >= 0)
        ((high shl 4) + low).toByte()
    }

    private fun readAttemptState(): PinAttemptState {
        val mdm = LauncherPreferences.mdm()
        val preferences = LauncherPreferences.getSharedPreferences()
        return PinAttemptState(
            failedAttempts = mdm.offlineOverrideFailedAttempts(),
            lockedUntilWallMs = mdm.offlineOverrideLockedUntil(),
            lastObservedWallMs = preferences.getLong(LAST_OBSERVED_PIN_WALL_MS_KEY, 0),
        )
    }

    /** commit, rather than the generated async setters, because process death must not lose a try. */
    private fun writeAttemptState(state: PinAttemptState): Boolean {
        val keys = LauncherPreferences.mdm().keys()
        return LauncherPreferences.getSharedPreferences().edit()
            .putInt(keys.offlineOverrideFailedAttempts(), state.failedAttempts)
            .putLong(keys.offlineOverrideLockedUntil(), state.lockedUntilWallMs)
            .putLong(LAST_OBSERVED_PIN_WALL_MS_KEY, state.lastObservedWallMs)
            .commit()
    }

    /**
     * An override is an emergency recovery capability, so its activation and expiry must survive a
     * process death before enforcement is relaxed. Generated preference setters use apply(), which
     * is deliberately unsuitable for this write-ahead boundary.
     */
    private fun writeOverrideState(
        active: Boolean,
        expiresAtWallMs: Long,
        usedPendingReport: Boolean? = null,
    ): Boolean {
        val keys = LauncherPreferences.mdm().keys()
        val editor = LauncherPreferences.getSharedPreferences().edit()
            .putBoolean(keys.offlineOverrideActive(), active)
            .putLong(keys.offlineOverrideExpiresAt(), expiresAtWallMs)
        usedPendingReport?.let { editor.putBoolean(keys.offlineOverrideUsedPendingReport(), it) }
        return editor.commit()
    }
}
