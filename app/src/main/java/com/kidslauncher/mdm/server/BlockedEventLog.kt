package com.kidslauncher.mdm.server

import android.content.Context
import androidx.preference.PreferenceManager
import com.kidslauncher.mdm.preferences.LauncherPreferences
import com.kidslauncher.mdm.server.dto.ParentEvent
import com.kidslauncher.mdm.server.dto.RejectedParentEvent
import java.net.URI
import java.time.Instant
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

private const val MAX_ACTIVE = 200
private const val MAX_QUARANTINE = 100
private const val MAX_DEDUP_DOMAINS = 512
private const val DNS_DEDUP_MS = 10 * 60 * 1000L

@Serializable
private data class QueuedEvent(
    val eventId: String, val eventType: String, val observedAt: String, val policyRevision: Long?,
    val payload: JsonObject, val priority: String, val origin: String, val generation: String,
)
@Serializable private data class QuarantinedEvent(val event: QueuedEvent, val reasonCode: String)
internal data class QueueIdentity(val origin: String, val generation: String)
internal data class ParentEventSnapshot(val identity: QueueIdentity, val events: List<ParentEvent>)
private data class QueueState(
    val active: List<QueuedEvent>,
    val quarantine: List<QuarantinedEvent>,
    val overflowCount: Long,
)

/**
 * C1-D's only client-side event queue. Rows are bound to 04's authenticated
 * setup authority, not a locally generated substitute. Any authority change,
 * including re-enrollment on the same origin, quarantines old rows before
 * they can be uploaded.
 */
object BlockedEventLog {
    private val lock = Any()
    private val lastDns = object : LinkedHashMap<String, Long>(MAX_DEDUP_DOMAINS, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>) =
            size > MAX_DEDUP_DOMAINS
    }

    /** Best-effort eager reconciliation after enrollment; every queue operation
     * repeats it, so a failed/no-op call here cannot weaken identity isolation. */
    internal fun refreshAuthority(context: Context) = synchronized(lock) {
        reconcileAuthorityLocked(context)
    }

    /** Observed DNS evidence, not proof of child intent. */
    fun record(context: Context, domain: String, category: String) {
        synchronized(lock) {
            val now = System.currentTimeMillis()
            if (lastDns[domain]?.let { now - it < DNS_DEDUP_MS } == true) return
            if (enqueue(
                    context, "dns_block_observed", Instant.ofEpochMilli(now).toString(), null,
                    JsonObject(mapOf(
                        "domain" to JsonPrimitive(domain.take(253)),
                        "category" to JsonPrimitive(category.take(128)),
                    )),
                    "normal",
                )
            ) {
                lastDns[domain] = now
            }
        }
    }

    /** The sole persistence path for 05 enforcement/observation candidates. */
    internal fun recordManagementCandidate(context: Context, candidate: ManagementEventCandidate) {
        // Most reconciliations are already healthy. Avoid resolving labels and decoding
        // the whole journal once per package for recoveries that have no open episode.
        if (candidate.type == ManagementEventCandidate.Type.POLICY_APPLY_RECOVERED) {
            val (origin, generation) = currentSetupAuthority(context) ?: return
            val key = "control_failure:$origin:$generation:${candidate.control}:${candidate.packageName}"
            if (!PreferenceManager.getDefaultSharedPreferences(context).getBoolean(key, false)) return
        }
        val (eventType, priority) = when (candidate.type) {
            ManagementEventCandidate.Type.UNAUTHORIZED_PACKAGE_OBSERVED ->
                "unauthorized_package_observed" to "urgent"
            ManagementEventCandidate.Type.POLICY_APPLY_FAILED -> "policy_apply_failed" to "urgent"
            ManagementEventCandidate.Type.POLICY_APPLY_RECOVERED -> "policy_apply_recovered" to "normal"
            ManagementEventCandidate.Type.MANAGEMENT_STATE_CHANGED ->
                "management_state_changed" to "normal"
        }
        val payload = buildMap<String, JsonPrimitive> {
            candidate.packageName?.take(256)?.let { put("package_name", JsonPrimitive(it)) }
            candidate.control?.take(128)?.let { put("control", JsonPrimitive(it)) }
            put("reason", JsonPrimitive(candidate.reason.take(160)))
            candidate.desired?.let { put("desired", JsonPrimitive(it.take(500))) }
            candidate.observed?.let { put("observed", JsonPrimitive(it.take(500))) }
            put("severity", JsonPrimitive("error"))
            candidate.packageName?.let { pkg ->
                runCatching { context.packageManager.getApplicationInfo(pkg, android.content.pm.PackageManager.MATCH_UNINSTALLED_PACKAGES) }
                    .getOrNull()?.let { put("application_name", JsonPrimitive(context.packageManager.getApplicationLabel(it).toString())) }
            }
        }
        synchronized(lock) {
            val identity = reconcileAuthorityLocked(context) ?: return
            val prefs = PreferenceManager.getDefaultSharedPreferences(context)
            val key = "control_failure:${identity.origin}:${identity.generation}:${candidate.control}:${candidate.packageName}"
            if (candidate.type == ManagementEventCandidate.Type.POLICY_APPLY_RECOVERED && !prefs.getBoolean(key,false)) return
            if (enqueue(context, eventType, Instant.now().toString(), null, JsonObject(payload), priority)) {
                if (candidate.type == ManagementEventCandidate.Type.POLICY_APPLY_FAILED) prefs.edit().putBoolean(key,true).commit()
                if (candidate.type == ManagementEventCandidate.Type.POLICY_APPLY_RECOVERED) prefs.edit().remove(key).commit()
            }
        }
    }

    internal fun snapshot(context: Context, serverUrl: String): ParentEventSnapshot? = synchronized(lock) {
        val identity = reconcileAuthorityLocked(context) ?: return null
        if (origin(serverUrl) != identity.origin) return null
        val state = loadState(context) ?: return null
        val rows = state.active.filter { it.matches(identity) }
            .sortedWith(compareByDescending<QueuedEvent> { it.priority == "urgent" }.thenBy { it.observedAt })
            .take(50)
        ParentEventSnapshot(identity, rows.map {
            ParentEvent(it.eventId, it.eventType, it.observedAt, it.policyRevision, it.payload)
        })
    }

    /**
     * A delayed response is harmless: authority is reconciled again before its
     * IDs are considered, then ACK/rejection IDs are intersected with its batch.
     */
    internal fun applyResult(
        context: Context,
        identity: QueueIdentity,
        submitted: Set<String>,
        accepted: Set<String>,
        rejected: List<RejectedParentEvent>,
    ): Boolean = synchronized(lock) {
        if (reconcileAuthorityLocked(context) != identity) return@synchronized false
        val state = loadState(context) ?: return@synchronized false
        val acceptedHere = accepted.intersect(submitted)
        val permanent = rejected.filter { !it.retryable && it.eventId in submitted }.associateBy { it.eventId }
        val moved = state.active.filter { it.eventId in permanent && it.matches(identity) }.map {
            QuarantinedEvent(it, permanent.getValue(it.eventId).reasonCode.take(64))
        }
        val remaining = state.active.filterNot {
            it.matches(identity) && (it.eventId in acceptedHere || it.eventId in permanent)
        }
        val (quarantine, discarded) = trimQuarantine(state.quarantine + moved)
        persist(context, remaining, quarantine, state.overflowCount + discarded)
    }

    private fun enqueue(
        context: Context, type: String, observed: String, revision: Long?, payload: JsonObject, priority: String,
    ): Boolean {
        val identity = reconcileAuthorityLocked(context) ?: return false
        val state = loadState(context) ?: return false
        val rows = state.active.toMutableList()
        rows += QueuedEvent(
            UUID.randomUUID().toString(), type, observed, revision, payload, priority,
            identity.origin, identity.generation,
        )
        var overflow = state.overflowCount
        while (rows.size > MAX_ACTIVE) {
            rows.removeAt(rows.indexOfFirst { it.priority != "urgent" }.takeIf { it >= 0 } ?: 0)
            overflow++
        }
        return persist(context, rows, state.quarantine, overflow)
    }

    /**
     * Quarantine stale rows in one SharedPreferences editor commit. Corrupt
     * state or a failed commit stops the operation without treating data as
     * absent or changing the in-memory DNS deduplication state.
     */
    private fun reconcileAuthorityLocked(context: Context): QueueIdentity? {
        val authority = currentSetupAuthority(context)?.let { QueueIdentity(it.first, it.second) } ?: return null
        val state = loadState(context) ?: return null
        val stale = state.active.filterNot { it.matches(authority) }
        if (stale.isEmpty()) return authority
        val current = state.active.filter { it.matches(authority) }
        val (quarantine, discarded) = trimQuarantine(
            state.quarantine + stale.map { QuarantinedEvent(it, "authority_changed") },
        )
        return if (persist(
                context, current, quarantine, state.overflowCount + discarded,
            )
        ) authority else null
    }

    private fun QueuedEvent.matches(identity: QueueIdentity) =
        origin == identity.origin && generation == identity.generation

    /** Null means corrupt storage: fail closed rather than silently erasing it. */
    private fun loadState(context: Context): QueueState? {
        val mdm = LauncherPreferences.mdm()
        val active = decode<QueuedEvent>(mdm.parentEventQueueJson()) ?: return null
        val quarantine = decode<QuarantinedEvent>(mdm.parentEventQuarantineJson()) ?: return null
        return QueueState(active, quarantine, mdm.parentEventOverflowCount())
    }

    /** Overflow includes bounded quarantine eviction as well as active-queue eviction. */
    private fun trimQuarantine(rows: List<QuarantinedEvent>): Pair<List<QuarantinedEvent>, Long> {
        val discarded = (rows.size - MAX_QUARANTINE).coerceAtLeast(0).toLong()
        return rows.takeLast(MAX_QUARANTINE) to discarded
    }

    private inline fun <reified T> decode(raw: String?): List<T>? = try {
        if (raw == null) emptyList() else ServerJson.decodeFromString(raw)
    } catch (_: Exception) {
        null
    }

    private fun persist(
        context: Context,
        active: List<QueuedEvent>,
        quarantine: List<QuarantinedEvent>,
        overflowCount: Long,
    ): Boolean = prefs(context).edit()
        .putString(activeKey(), ServerJson.encodeToString(active))
        .putString(quarantineKey(), ServerJson.encodeToString(quarantine))
        .putLong(overflowKey(), overflowCount)
        .commit()

    private fun prefs(context: Context) = PreferenceManager.getDefaultSharedPreferences(context)
    private fun activeKey() = LauncherPreferences.mdm().keys().parentEventQueueJson()
    private fun quarantineKey() = LauncherPreferences.mdm().keys().parentEventQuarantineJson()
    private fun overflowKey() = LauncherPreferences.mdm().keys().parentEventOverflowCount()
    private fun origin(raw: String): String? = try {
        URI(raw).let {
            if (it.scheme == "https" && !it.host.isNullOrBlank() && it.userInfo == null) {
                "https://${it.host.lowercase()}${if (it.port in 1..65535) ":${it.port}" else ""}"
            } else null
        }
    } catch (_: Exception) {
        null
    }
}
