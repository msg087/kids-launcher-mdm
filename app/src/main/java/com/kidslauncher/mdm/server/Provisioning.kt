package com.kidslauncher.mdm.server

import android.content.Context
import android.app.admin.DevicePolicyManager
import android.util.AtomicFile
import android.os.PersistableBundle
import android.util.Log
import com.kidslauncher.mdm.preferences.LauncherPreferences
import com.kidslauncher.mdm.server.dto.EnrollRequest
import com.kidslauncher.mdm.server.dto.ProvisioningExtras
import java.io.File
import java.io.IOException
import org.json.JSONObject
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

private const val LOG_TAG = "Provisioning"

/**
 * Saves the server URL/Tailscale key and enrolls in one shot from a [ProvisioningExtras] -
 * shared by [com.kidslauncher.mdm.server.MdmDeviceAdminReceiver.onProfileProvisioningComplete]
 * (Android's native zero-touch flow) and the in-app QR scanner (for devices like GrapheneOS where
 * that native flow has no trigger at all), so there is exactly one enroll code path regardless of
 * how Device Owner was granted - by this point it already has been, either way.
 *
 * Must be called off the main thread - [TsnetClient.connectFromPreferences] blocks (up to 30s)
 * establishing the tailnet connection before the enroll call runs. This is deliberate, not just a
 * blocking-call accident: a `server_url` on the `*.ts.net` domain is only resolvable *through*
 * that connection - [createMdmApi] silently falls back to the device's normal (public) DNS/network
 * path if tsnet hasn't connected yet, which can never resolve a MagicDNS hostname and previously
 * surfaced as a confusing "can't resolve host" failure on the very first scan, before tsnet had
 * any chance to come up at all.
 */
suspend fun applyProvisioningExtras(context: Context, extras: ProvisioningExtras): Result<Unit> {
    val mdm = LauncherPreferences.mdm()
    mdm.serverUrl(extras.serverUrl)
    if (extras.tailscaleAuthKey.isNotBlank()) {
        mdm.tailscaleAuthKey(extras.tailscaleAuthKey)
    }

    // No-ops immediately if no auth key is configured (nothing to connect) or a connection from
    // earlier already exists - safe to call unconditionally rather than checking either case here.
    SetupDiagnostics.record(context, "Preparing enrollment connection")
    val tailnetIp = TsnetClient.connectFromPreferences(context)
    if (extras.tailscaleAuthKey.isNotBlank() && tailnetIp == null && !TsnetClient.connected) {
        Log.w(LOG_TAG, "Tailnet connection failed or timed out before enroll attempt")
    }

    return try {
        SetupDiagnostics.record(context, "Contacting enrollment endpoint")
        val response = createMdmApi(extras.serverUrl).enroll(EnrollRequest(extras.enrollmentCode))
        val body = response.body()
        if (response.isSuccessful && body != null) {
            mdm.deviceToken(body.deviceToken)
            mdm.enrolled(true)
            SetupDiagnostics.record(context, "Enrollment accepted (HTTP ${response.code()})")
            startListenerAfterEnrollment(context)
            Result.success(Unit)
        } else {
            SetupDiagnostics.record(context, "Enrollment rejected (HTTP ${response.code()})")
            Result.failure(EnrollmentHttpError(response.code()))
        }
    } catch (e: Exception) {
        SetupDiagnostics.record(context, "Enrollment connection failed: ${e.javaClass.simpleName}")
        Result.failure(e)
    }
}

private class EnrollmentHttpError(val status: Int) : Exception("HTTP $status")

@Volatile
var enrollmentListenerDeferred = false
    private set

fun startListenerAfterEnrollment(context: Context) {
    try {
        CommandListenerService.start(context)
        enrollmentListenerDeferred = false
    } catch (_: android.app.ForegroundServiceStartNotAllowedException) {
        enrollmentListenerDeferred = true
        SetupDiagnostics.record(context, "Android deferred background service; retry on Home")
    }
}

private val nativeEnrollment = Mutex()
private fun pendingFile(context: Context) = AtomicFile(File(context.noBackupFilesDir, "pending-setup.json"))

/** Some wizards deliver the QR bundle only to the mode activity. Keep it in private,
 * credential-protected, non-backed-up storage until Android grants Device Owner. */
@Synchronized
fun rememberProvisioningExtras(context: Context, bundle: PersistableBundle?) {
    val extras = ProvisioningExtras.fromAdminExtrasBundle(bundle) ?: return
    val pending = pendingFile(context)
    try {
        val stream = pending.startWrite()
        try {
            val data = JSONObject().put("server_url", extras.serverUrl)
                .put("tailscale_auth_key", extras.tailscaleAuthKey)
                .put("enrollment_code", extras.enrollmentCode)
                .put("saved", System.currentTimeMillis())
            stream.write(data.toString().toByteArray(Charsets.UTF_8))
            pending.finishWrite(stream)
        } catch (e: Exception) {
            pending.failWrite(stream)
            throw e
        }
    } catch (_: IOException) {
        SetupDiagnostics.record(context, "Could not save setup handoff")
    }
}

@Synchronized
private fun forgetPending(context: Context) = pendingFile(context).delete()

@Synchronized
private fun readPending(context: Context): ProvisioningExtras? {
    val file = pendingFile(context)
    if (!file.baseFile.exists()) return null
    return try {
        val data = JSONObject(file.readFully().toString(Charsets.UTF_8))
        if (System.currentTimeMillis() - data.getLong("saved") > 30 * 60_000L) {
            forgetPending(context)
            SetupDiagnostics.record(context, "Saved enrollment code expired; scan a fresh QR")
            null
        } else ProvisioningExtras(data.getString("server_url"), data.getString("tailscale_auth_key"), data.getString("enrollment_code"))
    } catch (_: Exception) {
        SetupDiagnostics.record(context, "Could not read saved setup handoff")
        null
    }
}

/**
 * Entry point for Android's native QR/zero-touch flow specifically. On Android 12+ the same
 * admin extras bundle reaches this app twice - once via [ProvisioningComplianceActivity]
 * (`ADMIN_POLICY_COMPLIANCE`) and once via
 * [MdmDeviceAdminReceiver.onProfileProvisioningComplete] - and which one fires (or whether both
 * do) varies by Android version and OEM setup wizard. Enrolling twice with the same single-use
 * enrollment code would race two device tokens. Serialize attempts, skip a completed enrollment,
 * and leave the saved handoff available to Home after a transient failure or process restart.
 *
 * Fire-and-forget on [Dispatchers.IO] - callers are a setup-wizard-blocking activity and a
 * broadcast receiver, neither of which should wait out [TsnetClient]'s up-to-30s connect. [onDone]
 * runs after the attempt either way (or immediately if skipped), for the receiver's `goAsync()`.
 */
fun applyNativeProvisioningExtrasOnce(
    context: Context,
    bundle: PersistableBundle?,
    onDone: () -> Unit = {},
) {
    val appContext = context.applicationContext
    rememberProvisioningExtras(appContext, bundle)
    CoroutineScope(Dispatchers.IO).launch {
        try {
            nativeEnrollment.withLock {
                if (LauncherPreferences.mdm().enrolled()) {
                    forgetPending(appContext)
                    return@withLock
                }
                val extras = readPending(appContext) ?: ProvisioningExtras.fromAdminExtrasBundle(bundle)
                if (extras == null) {
                    if (bundle != null) SetupDiagnostics.record(appContext, "QR handoff missing enrollment fields")
                    return@withLock
                }
                if (!appContext.getSystemService(DevicePolicyManager::class.java).isDeviceOwnerApp(appContext.packageName)) {
                    SetupDiagnostics.record(appContext, "Waiting for Android to grant Device Owner")
                    return@withLock
                }
                val outcome = applyProvisioningExtras(appContext, extras)
                val error = outcome.exceptionOrNull()
                if (outcome.isSuccess || (error is EnrollmentHttpError && error.status == 401)) {
                    forgetPending(appContext)
                }
            }
        } catch (e: Exception) {
            SetupDiagnostics.record(appContext, "Setup handoff failed: ${e.javaClass.simpleName}")
        } finally {
            onDone()
        }
    }
}
