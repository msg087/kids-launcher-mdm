package com.kidslauncher.mdm.server

import android.os.SystemClock

/**
 * Short-lived, process-local proof that the parent PIN was entered successfully. It intentionally
 * is not persisted: restarting the process, leaving Settings, or waiting for expiry requires a
 * fresh PIN instead of turning a past authentication into durable administration access.
 */
object ParentAuthorization {
    private const val SESSION_DURATION_MS = 10 * 60 * 1000L
    private var expiresAtElapsedMs = 0L

    @Synchronized
    fun grant() {
        expiresAtElapsedMs = SystemClock.elapsedRealtime() + SESSION_DURATION_MS
    }

    @Synchronized
    fun hasValidSession(): Boolean {
        if (SystemClock.elapsedRealtime() >= expiresAtElapsedMs) {
            expiresAtElapsedMs = 0L
            return false
        }
        return true
    }

    @Synchronized
    fun invalidate() {
        expiresAtElapsedMs = 0L
    }
}
