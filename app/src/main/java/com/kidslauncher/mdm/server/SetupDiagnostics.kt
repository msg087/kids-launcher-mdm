package com.kidslauncher.mdm.server

import android.content.Context
import android.util.Log
import java.io.File
import java.io.IOException
import java.time.Instant

/** Only pass stage names and status codes, never intent contents, URLs or exception messages. */
object SetupDiagnostics {
    private fun file(context: Context) =
        File(context.noBackupFilesDir, "provisioning-events.txt")

    @Synchronized
    fun record(context: Context, stage: String) {
        Log.i("KidsMDMSetup", stage)
        try {
            val log = file(context)
            val lines = if (log.exists()) log.readLines().takeLast(39) else emptyList()
            log.writeText((lines + "${Instant.now()}  $stage").joinToString("\n"))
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
}
