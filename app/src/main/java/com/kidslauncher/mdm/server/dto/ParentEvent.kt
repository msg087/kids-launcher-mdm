package com.kidslauncher.mdm.server.dto

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

@Serializable
data class ParentEvent(val eventId: String, val eventType: String, val observedAt: String?, val policyRevision: Long?, val payload: JsonElement)

@Serializable
data class ParentEventBatch(val events: List<ParentEvent>)

@Serializable
data class RejectedParentEvent(val eventId: String, val reasonCode: String, val retryable: Boolean)

@Serializable
data class ParentEventBatchResult(val acceptedEventIds: List<String> = emptyList(), val rejectedEvents: List<RejectedParentEvent> = emptyList())
