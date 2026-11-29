package com.kidslauncher.mdm.server

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import java.net.URI

/**
 * Small device-protected command journal. It is intentionally separate from the policy cache:
 * a command receipt must survive a reboot before unlock, whereas a policy is CE-only.
 *
 * The current server does not provide an authenticated enrollment generation or server clock.
 * Consequently this ledger is used for idempotent safe commands and result retry only; wipe is
 * refused rather than guessing that an expiry is still valid after a reboot or clock rollback.
 */
internal object CommandLedger {
    private const val PREFS = "runtime_command_ledger"
    private const val KEY_RECORDS = "records"
    private const val MAX_RECORDS = 64

    @Serializable
    data class Record(
        val server: String,
        val enrollmentGeneration: String? = null,
        val id: Long,
        val uuid: String,
        val kind: String,
        val expiresAt: String? = null,
        val state: String,
        val success: Boolean? = null,
        val message: String? = null,
    )

    private fun prefs(context: Context) = context.createDeviceProtectedStorageContext()
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun canonicalServer(url: String): String? = try {
        URI(url).let { uri ->
            if (uri.scheme !in setOf("https", "http") || uri.host.isNullOrBlank()) null
            else "${uri.scheme.lowercase()}://${uri.host.lowercase()}${if (uri.port == -1) "" else ":${uri.port}"}"
        }
    } catch (_: Exception) {
        null
    }

    fun records(context: Context): List<Record> = try {
        ServerJson.decodeFromString(prefs(context).getString(KEY_RECORDS, "[]") ?: "[]")
    } catch (_: Exception) {
        emptyList()
    }

    fun find(context: Context, server: String, generation: String?, uuid: String): Record? =
        records(context).firstOrNull {
            it.server == server && it.enrollmentGeneration == generation && it.uuid == uuid
        }

    fun put(context: Context, record: Record) {
        val updated = (records(context).filterNot {
            it.server == record.server && it.enrollmentGeneration == record.enrollmentGeneration && it.uuid == record.uuid
        } +
            record).takeLast(MAX_RECORDS)
        // Receipt/result durability matters at a crash boundary.
        prefs(context).edit().putString(KEY_RECORDS, ServerJson.encodeToString(updated)).commit()
    }

    fun pendingResults(context: Context, server: String, generation: String?): List<Record> =
        records(context).filter {
            it.server == server && it.enrollmentGeneration == generation &&
                it.state in setOf("accepted", "executed", "failed", "unknown")
        }
}
