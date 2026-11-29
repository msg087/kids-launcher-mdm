package com.kidslauncher.mdm.server

import android.content.Context
import android.util.Log
import java.io.File
import java.io.IOException
import java.time.Instant

/** Only stable reason codes are retained. Values resembling bootstrap/bearer/Wi-Fi/tailnet secrets
 * are replaced before they can reach logs or the on-device diagnostic screen. */
object SetupDiagnostics {
    private const val MAX_ENTRIES = 40
    private fun file(context: Context) =
        File(context.noBackupFilesDir, "provisioning-events.txt")

    @Synchronized
    fun record(context: Context, stage: String) {
        val safeStage = redact(stage)
        Log.i("KidsMDMSetup", safeStage)
        try {
            val log = file(context)
            val lines = if (log.exists()) log.readLines().takeLast(MAX_ENTRIES - 1) else emptyList()
            log.writeText((lines + "${Instant.now()}  $safeStage").joinToString("\n"))
        } catch (_: IOException) {
            Log.w("KidsMDMSetup", "Could not save setup log")
        }
    }

    @Synchronized
    fun read(context: Context): String = try {
        file(context).takeIf { it.exists() }?.readText().orEmpty()
    } catch (_: IOException) {
        ""
    }

    private fun redact(value: String): String = value
        .replace(Regex("(?i)(bearer|token|enrollment_code|recovery_proof|tailscale_auth_key|wifi_password)\\s*[:=]\\s*\\S+"), "\$1=<redacted>")
        .replace(Regex("tskey-[A-Za-z0-9_-]+"), "<redacted-tailnet-key>")
}
