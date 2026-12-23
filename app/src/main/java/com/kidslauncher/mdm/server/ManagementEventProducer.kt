package com.kidslauncher.mdm.server

/**
 * Bounded typed handoff to Prompt 08's durable event journal. This owns neither persistence nor
 * upload: until 08 installs a sink, candidates are deliberately dropped rather than creating a
 * second queue with different identity/ACK semantics.
 */
internal data class ManagementEventCandidate(
    val type: Type,
    val packageName: String? = null,
    val control: String? = null,
    val reason: String,
    val desired: String? = null,
    val observed: String? = null,
) {
    enum class Type {
        UNAUTHORIZED_PACKAGE_OBSERVED,
        POLICY_APPLY_FAILED,
        POLICY_APPLY_RECOVERED,
        MANAGEMENT_STATE_CHANGED,
    }
}

internal fun interface ManagementEventSink {
    fun offer(candidate: ManagementEventCandidate)
}

internal object ManagementEventProducer {
    private const val MAX_REASON_LENGTH = 160
    @Volatile private var sink: ManagementEventSink? = null

    /** Prompt 08 installs its persistent, identity-bound sink here during application startup. */
    fun installSink(eventSink: ManagementEventSink?) {
        sink = eventSink
    }

    fun offer(candidate: ManagementEventCandidate) {
        val bounded = candidate.copy(reason = candidate.reason.take(MAX_REASON_LENGTH))
        try {
            sink?.offer(bounded)
        } catch (_: Exception) {
            // Enforcement must not be weakened by telemetry/journal failure.
        }
    }
}
