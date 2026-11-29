package com.kidslauncher.mdm.server

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import com.kidslauncher.mdm.isUserUnlocked
import com.kidslauncher.mdm.launcherPreferencesReady
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val POST_SETUP_RECONCILIATION_JOB_ID = 0x4B4D44
private const val POST_SETUP_RECONCILIATION_BACKOFF_MS = 30_000L

/**
 * Schedules the one durable continuation of native provisioning. Re-scheduling this fixed job ID
 * replaces a duplicate request rather than creating parallel enrollment attempts.
 */
internal fun schedulePostSetupReconciliation(context: Context): Boolean {
    val scheduler = context.getSystemService(JobScheduler::class.java)
    if (scheduler.getPendingJob(POST_SETUP_RECONCILIATION_JOB_ID) != null) return true
    val job = JobInfo.Builder(
        POST_SETUP_RECONCILIATION_JOB_ID,
        ComponentName(context, PostSetupReconciliationJobService::class.java),
    )
        .setPersisted(true)
        .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
        .setBackoffCriteria(
            POST_SETUP_RECONCILIATION_BACKOFF_MS,
            JobInfo.BACKOFF_POLICY_EXPONENTIAL,
        )
        .build()
    val accepted = scheduler.schedule(job) == JobScheduler.RESULT_SUCCESS
    SetupDiagnostics.record(
        context,
        if (accepted) "Scheduled post-setup reconciliation" else "Could not schedule post-setup reconciliation",
    )
    return accepted
}

/**
 * Runs the potentially long enrollment/policy work after Android's provisioning wizard has
 * finished. It is intentionally not direct-boot-aware: setup state is credential-encrypted.
 */
class PostSetupReconciliationJobService : JobService() {
    private var work: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        // JobService callbacks and completion both run on the main thread. A stopped
        // dispatch cannot finish a replacement job when its IO operation returns later.
        work?.cancel()
        work = CoroutineScope(Dispatchers.Main).launch {
            val reschedule = try {
                withContext(Dispatchers.IO) { shouldReschedule() }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // A transient storage/service failure is equivalent to a retryable setup attempt.
                true
            }
            jobFinished(params, reschedule)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        work?.cancel()
        work = null
        // The JobScheduler applies the bounded exponential backoff configured above.
        return true
    }

    private suspend fun shouldReschedule(): Boolean {
        // Application initialization and setup storage both require credential-encrypted storage.
        // Returning true asks JobScheduler to retry after unlock/setup rather than touching either
        // while the direct-boot HOME surface is active.
        if (!isUserUnlocked(this) || !launcherPreferencesReady || !androidSetupComplete(this)) {
            return true
        }
        if (!hasDurableSetupHandoff(applicationContext)) return false

        val before = setupReadiness(applicationContext)
        if (before.childUsePermitted) return false
        if (!before.retryable) return false

        reconcileProvisioning(applicationContext).join()
        val after = setupReadiness(applicationContext)
        return !after.childUsePermitted && after.retryable
    }

}
