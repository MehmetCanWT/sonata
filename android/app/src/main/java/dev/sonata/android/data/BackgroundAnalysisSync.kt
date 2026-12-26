/*
 * Silent offline background audio analysis scheduled strictly while charging + device idle.
 * Uses Android's native JobScheduler (no WorkManager dependency) and never downloads models.
 */
package dev.sonata.android.data

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.util.Log
import dev.sonata.android.playback.AndroidAutomixEngine
import dev.sonata.android.playback.SonataHfModelsManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import uniffi.sonata_android.AndroidTrack
import uniffi.sonata_android.SonataAndroidEngine
import java.io.File

data class BackgroundAnalysisCandidate(
    val track: AndroidTrack,
    val localPath: String,
    val hasCachedAnalysis: Boolean,
)

/**
 * Pure JVM-testable selector for charging-only background audio analysis runs.
 */
object BackgroundAnalysisPlanner {
    const val MAX_TRACKS_PER_RUN = 15

    fun selectBatch(
        candidates: List<BackgroundAnalysisCandidate>,
        maxTracks: Int = MAX_TRACKS_PER_RUN,
    ): List<BackgroundAnalysisCandidate> {
        if (maxTracks <= 0) return emptyList()
        val seen = HashSet<String>()
        return candidates
            .asSequence()
            .filter { !it.hasCachedAnalysis && it.track.id.isNotBlank() && it.localPath.isNotBlank() }
            .filter { seen.add(it.track.id) }
            .take(maxTracks)
            .toList()
    }
}

object BackgroundAnalysisScheduler {
    const val JOB_ID: Int = 0x50A7A35
    private const val PERIODIC_MS: Long = 6L * 60L * 60L * 1000L
    private const val FLEX_MS: Long = 60L * 60L * 1000L

    fun syncSchedule(context: Context, settings: SonataSettingsState) {
        val appContext = context.applicationContext
        val scheduler = appContext.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
        if (!settings.backgroundChargingAnalysisEnabled) {
            scheduler.cancel(JOB_ID)
            return
        }
        if (scheduler.getPendingJob(JOB_ID) != null) return
        val component = ComponentName(appContext, BackgroundAnalysisJobService::class.java)
        val job = JobInfo.Builder(JOB_ID, component)
            .setPeriodic(PERIODIC_MS, FLEX_MS)
            .setRequiresCharging(true)
            .setRequiresDeviceIdle(true)
            .setRequiresBatteryNotLow(true)
            .setRequiresStorageNotLow(true)
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_NONE)
            .setPersisted(false)
            .build()
        scheduler.schedule(job)
    }
}

class BackgroundAnalysisJobService : JobService() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var analysisJob: Job? = null

    override fun onStartJob(params: JobParameters?): Boolean {
        analysisJob?.cancel()
        analysisJob = serviceScope.launch {
            var engine: SonataAndroidEngine? = null
            var downloadManager: SonataDownloadManager? = null
            try {
                val appContext = applicationContext
                val settings = SonataPreferences(appContext).ensureLoadedState()
                if (!settings.backgroundChargingAnalysisEnabled) return@launch

                engine = SonataAndroidEngine(
                    configDir = appContext.filesDir.absolutePath,
                    cacheDir = appContext.cacheDir.absolutePath,
                )
                val gateway = NativeSonataEngineGateway(engine)
                val models = SonataHfModelsManager.refreshStatus(gateway = gateway, verifyHashes = false)
                val beatReady = models.any { it.kind == "beat_this" && it.installed }
                if (!beatReady) {
                    Log.d(TAG, "Skipping charging analysis: beat_this model not installed locally")
                    return@launch
                }

                downloadManager = SonataDownloadManager(appContext)
                downloadManager.isDownloaded("")
                val rawDownloads = downloadManager.downloads.value
                val modelsDir = File(appContext.filesDir, "models")
                val candidates = rawDownloads.mapNotNull { rec ->
                    val localUri = downloadManager.localUriFor(rec.videoId) ?: return@mapNotNull null
                    val plainPath = localUri.removePrefix("file://").trim()
                    val file = File(plainPath)
                    if (!file.isFile || !file.canRead()) return@mapNotNull null
                    val cached = runSuspendCatching { gateway.getCachedTrackAnalysis(rec.videoId) }.getOrNull()
                    BackgroundAnalysisCandidate(
                        track = AndroidTrack(
                            id = rec.videoId,
                            title = rec.title,
                            artist = rec.artist,
                            album = rec.album.orEmpty(),
                            durationSecs = rec.durationSecs.takeIf { it > 0L }?.toULong(),
                            thumbnailUrl = rec.coverUrl,
                            liked = false,
                            albumId = null,
                            isExplicit = false,
                        ),
                        localPath = file.absolutePath,
                        hasCachedAnalysis = cached != null,
                    )
                }
                val batch = BackgroundAnalysisPlanner.selectBatch(candidates)
                if (batch.isEmpty()) return@launch

                val automixEngine = AndroidAutomixEngine(gateway = gateway)
                for (item in batch) {
                    ensureActive()
                    runSuspendCatching {
                        automixEngine.resolveOrAnalyzeTrack(
                            context = appContext,
                            modelsDir = modelsDir,
                            track = item.track,
                            localUri = null,
                            localPath = item.localPath,
                            streamUrl = null,
                            headers = emptyMap(),
                            isOutro = false,
                            knownDurationSecs = item.track.durationSecs?.toDouble(),
                            modelsStatus = models,
                            clapEnabled = settings.clapEnabled,
                        )
                    }.onFailure { err ->
                        Log.w(TAG, "Background analysis skipped track=${item.track.id}: ${err.message}")
                    }
                }
            } catch (_: CancellationException) {
                // Cooperative cancellation from onStopJob
            } catch (t: Throwable) {
                Log.w(TAG, "Charging analysis job failed: ${t.message}")
            } finally {
                dev.sonata.android.data.runCatchingUnit { engine?.close() }
                downloadManager?.close()
                jobFinished(params, false)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        analysisJob?.cancel()
        return true
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "SonataBgAnalysis"
    }
}
