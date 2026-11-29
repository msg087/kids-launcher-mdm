package com.kidslauncher.mdm.server

import org.junit.Assert.assertEquals
import org.junit.Test

class ManagementEventProducerTest {
    @Test fun `producer gives the installed sink bounded typed candidates`() {
        var received: ManagementEventCandidate? = null
        ManagementEventProducer.installSink(ManagementEventSink { received = it })
        try {
            ManagementEventProducer.offer(
                ManagementEventCandidate(
                    ManagementEventCandidate.Type.POLICY_APPLY_FAILED,
                    control = "lock_task_features",
                    reason = "x".repeat(300),
                )
            )
            assertEquals(ManagementEventCandidate.Type.POLICY_APPLY_FAILED, received?.type)
            assertEquals(160, received?.reason?.length)
        } finally {
            ManagementEventProducer.installSink(null)
        }
    }
}
