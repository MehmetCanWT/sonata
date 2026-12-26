/*
 * Periodic background keep-alive JobService for extension signed sessions.
 *
 * Silently rolls over active HMAC signed sessions via pure HTTP refresh before they expire
 * while the app is closed — zero UI, zero WebView, and never initiates interactive challenges.
 */
package dev.sonata.android.data

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import uniffi.sonata_android.SonataAndroidEngine

object ExtensionSessionKeepAliveScheduler {
    const val JOB_ID: Int = 0x50A7A34
    private const val KEEP_ALIVE_INTERVAL_MS: Long = 45L * 60L * 1000L
    private const val KEEP_ALIVE_FLEX_MS: Long = 15L * 60L * 1000L

    fun syncSchedule(context: Context, enabled: Boolean) {
        val appContext = context.applicationContext
        val scheduler = appContext.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler
            ?: return
        if (!enabled) {
            dev.sonata.android.data.runCatchingUnit { scheduler.cancel(JOB_ID) }
            return
        }
        if (scheduler.getPendingJob(JOB_ID) != null) return
        val component = ComponentName(appContext, ExtensionSessionKeepAliveJobService::class.java)
        val jobInfo = JobInfo.Builder(JOB_ID, component)
            .setPeriodic(KEEP_ALIVE_INTERVAL_MS, KEEP_ALIVE_FLEX_MS)
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setPersisted(false)
            .build()
        dev.sonata.android.data.runCatchingUnit { scheduler.schedule(jobInfo) }
    }
}

class ExtensionSessionKeepAliveJobService : JobService() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var refreshJob: Job? = null

    override fun onStartJob(params: JobParameters?): Boolean {
        refreshJob?.cancel()
        refreshJob = serviceScope.launch {
            try {
                refreshActiveSignedSessions()
            } catch (_: CancellationException) {
                // Job cancelled by OS.
            } finally {
                jobFinished(params, false)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        refreshJob?.cancel()
        return false
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    private suspend fun refreshActiveSignedSessions() {
        val appContext = applicationContext
        var rawEngine: SonataAndroidEngine? = null
        try {
            val raw = SonataAndroidEngine(
                configDir = appContext.filesDir.absolutePath,
                cacheDir = appContext.cacheDir.absolutePath,
            ).also { rawEngine = it }
            val extensions: ExtensionsGateway = NativeSonataEngineGateway(raw)
            val report = runSuspendCatching {
                extensions.extensionsMaintainSessions(
                    allowInteractive = false,
                    canOfferInteractive = false,
                )
            }.getOrNull() ?: return
            if (!report.hasSignedSessionExtension) {
                ExtensionSessionKeepAliveScheduler.syncSchedule(appContext, enabled = false)
            }
        } finally {
            dev.sonata.android.data.runCatchingUnit { rawEngine?.close() }
        }
    }
}
