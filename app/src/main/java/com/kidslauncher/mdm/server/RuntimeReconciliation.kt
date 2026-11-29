package com.kidslauncher.mdm.server

/**
 * Pure bounded wake coalescer. At most one reconciliation is active and one further pass is kept
 * dirty while it runs; callers never create an unbounded queue of equivalent whole-policy pulls.
 */
internal class RuntimeReconciliationState {
    private var running = false
    private var dirty = false

    @Synchronized
    fun request(): Boolean {
        dirty = true
        if (running) return false
        running = true
        return true
    }

    @Synchronized
    fun nextPass(): Boolean {
        if (!dirty) {
            running = false
            return false
        }
        dirty = false
        return true
    }

    @Synchronized
    fun failClosed() {
        running = false
        // Retain dirty so the next external wake cannot be lost.
        dirty = true
    }
}
