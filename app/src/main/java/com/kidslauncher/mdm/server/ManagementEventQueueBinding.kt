package com.kidslauncher.mdm.server

import android.content.Context

/**
 * Installs 05's bounded handoff only after credential-encrypted preferences
 * are ready. Candidates flow into [BlockedEventLog], preserving that queue's
 * origin/generation binding, persistence, priority, ACK intersection, and
 * quarantine rules.
 */
internal fun installManagementEventQueueBinding(context: Context) {
    val applicationContext = context.applicationContext
    ManagementEventProducer.installSink(ManagementEventSink { candidate ->
        BlockedEventLog.recordManagementCandidate(applicationContext, candidate)
    })
}
