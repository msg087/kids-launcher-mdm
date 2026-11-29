package com.kidslauncher.mdm.server

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RuntimeReconciliationStateTest {
    @Test
    fun concurrentWakeIsCoalescedButRetainedAfterCurrentPass() {
        val state = RuntimeReconciliationState()

        assertTrue(state.request())
        assertTrue(state.nextPass())
        assertFalse(state.request())
        assertTrue(state.nextPass())
        assertFalse(state.nextPass())
    }

    @Test
    fun failedPassLeavesWorkForTheNextWake() {
        val state = RuntimeReconciliationState()

        assertTrue(state.request())
        assertTrue(state.nextPass())
        state.failClosed()
        assertTrue(state.request())
        assertTrue(state.nextPass())
    }
}
