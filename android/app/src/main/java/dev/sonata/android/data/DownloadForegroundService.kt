/*
 * Foreground Service, WakeLock lifecycle, and JobScheduler fallback for offline downloads.
 *
 * Keeps the Android process prioritized while screen is off or app is backgrounded,
 * releases CPU wake locks when paused for network/Wi-Fi, and resumes persisted queues
 * even after OS process termination.
 */
package dev.sonata.android.data

import android.app.Service
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import dev.sonata.android.SonataViewModel
import dev.sonata.android.isSelfHostedId
import dev.sonata.android.ui.i18n.resolveAppSonataStrings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import uniffi.sonata_android.AndroidResolvedStream
import uniffi.sonata_android.AndroidTrack
import uniffi.sonata_android.SonataAndroidEngine

internal object DownloadRuntimeBridge {
    const val PENDING_QUEUE_PREFS_NAME = "sonata_downloads"
    const val KEY_PENDING_QUEUE_JSON = "pending_download_queue_v1"

    @Volatile
    var notificationBuilder: (() -> android.app.Notification)? = null

    @Volatile
    var onResumeRequested: (() -> Unit)? = null

    @Volatile
    var hasPendingWork: (() -> Boolean)? = null

    @Volatile
    var wifiOnlyProvider: (() -> Boolean)? = null

    fun readPersistedPendingQueue(context: Context): List<DownloadQueueItem> {
        val raw = context.applicationContext
            .getSharedPreferences(PENDING_QUEUE_PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_PENDING_QUEUE_JSON, null)
        return DownloadQueueCoordinator.deserializeQueue(raw)
    }

    fun writePersistedPendingQueue(context: Context, items: List<DownloadQueueItem>) {
        val prefs = context.applicationContext
            .getSharedPreferences(PENDING_QUEUE_PREFS_NAME, Context.MODE_PRIVATE)
        if (items.isEmpty()) {
            prefs.edit().remove(KEY_PENDING_QUEUE_JSON).apply()
        } else {
            prefs.edit()
                .putString(KEY_PENDING_QUEUE_JSON, DownloadQueueCoordinator.serializeQueue(items))
                .apply()
        }
    }

    fun hasPersistedPendingQueue(context: Context): Boolean =
        readPersistedPendingQueue(context).isNotEmpty()
}

class DownloadForegroundService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification = DownloadRuntimeBridge.notificationBuilder?.invoke()
            ?: DownloadNotificationController(applicationContext) {
                resolveAppSonataStrings(applicationContext)
            }.buildForegroundNotification()

        ServiceCompat.startForeground(
            this,
            DownloadNotificationController.NOTIFICATION_ID,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )

        val hasWork = DownloadRuntimeBridge.hasPendingWork?.invoke()
            ?: DownloadRuntimeBridge.hasPersistedPendingQueue(applicationContext)
        if (!hasWork) {
            updateWakeLock(applicationContext, active = false)
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
            return START_NOT_STICKY
        }

        DownloadRuntimeBridge.onResumeRequested?.invoke()
        return START_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        updateWakeLock(applicationContext, active = false)
        val wifiOnly = DownloadRuntimeBridge.wifiOnlyProvider?.invoke()
            ?: SonataPreferences(applicationContext).state.value.wifiOnlyDownloads
        if (DownloadRuntimeBridge.hasPendingWork?.invoke() == true ||
            DownloadRuntimeBridge.hasPersistedPendingQueue(applicationContext)
        ) {
            DownloadResumeScheduler.schedule(applicationContext, wifiOnly)
        }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_DETACH)
        stopSelf(startId)
    }

    override fun onDestroy() {
        updateWakeLock(applicationContext, active = false)
        super.onDestroy()
    }

    companion object {
        private const val TAG = "SonataDownloadService"
        private const val WAKELOCK_TAG = "Sonata:OfflineDownloadWakeLock"
        private const val WAKELOCK_TIMEOUT_MS = 10L * 60L * 1000L

        private val wakeLockMutex = Any()
        private var wakeLock: PowerManager.WakeLock? = null

        fun start(context: Context) {
            val appContext = context.applicationContext
            val intent = Intent(appContext, DownloadForegroundService::class.java)
            runCatching {
                ContextCompat.startForegroundService(appContext, intent)
            }.onFailure { err ->
                Log.w(TAG, "Unable to start foreground service: ${err.message}")
            }
        }

        fun stop(context: Context) {
            updateWakeLock(context, active = false)
            val appContext = context.applicationContext
            runCatching {
                appContext.stopService(Intent(appContext, DownloadForegroundService::class.java))
            }
        }

        fun updateWakeLock(context: Context, active: Boolean) {
            synchronized(wakeLockMutex) {
                if (active) {
                    val wl = wakeLock ?: (context.applicationContext
                        .getSystemService(Context.POWER_SERVICE) as? PowerManager)
                        ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKELOCK_TAG)
                        ?.apply { setReferenceCounted(false) }
                        ?.also { wakeLock = it }
                    runCatching {
                        wl?.acquire(WAKELOCK_TIMEOUT_MS)
                    }
                } else {
                    val wl = wakeLock ?: return
                    runCatching {
                        if (wl.isHeld) {
                            wl.release()
                        }
                    }
                }
            }
        }
    }
}

object DownloadResumeScheduler {
    const val JOB_ID: Int = 0x50A7A33
    private const val MIN_LATENCY_MS = 2_000L

    fun schedule(context: Context, wifiOnly: Boolean) {
        val appContext = context.applicationContext
        val scheduler = appContext.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler
            ?: return
        val networkType = if (wifiOnly) {
            JobInfo.NETWORK_TYPE_UNMETERED
        } else {
            JobInfo.NETWORK_TYPE_ANY
        }
        val component = ComponentName(appContext, DownloadResumeJobService::class.java)
        val jobInfo = JobInfo.Builder(JOB_ID, component)
            .setRequiredNetworkType(networkType)
            .setMinimumLatency(MIN_LATENCY_MS)
            .setPersisted(false)
            .build()
        runCatching {
            scheduler.schedule(jobInfo)
        }
    }

    fun cancel(context: Context) {
        val scheduler = context.applicationContext
            .getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler
            ?: return
        runCatching {
            scheduler.cancel(JOB_ID)
        }
    }
}

class DownloadResumeJobService : JobService() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var resumeJob: Job? = null

    override fun onStartJob(params: JobParameters?): Boolean {
        val liveResume = DownloadRuntimeBridge.onResumeRequested
        if (liveResume != null) {
            liveResume.invoke()
            DownloadForegroundService.start(applicationContext)
            jobFinished(params, false)
            return false
        }
        if (!DownloadRuntimeBridge.hasPersistedPendingQueue(applicationContext)) {
            jobFinished(params, false)
            return false
        }

        resumeJob?.cancel()
        resumeJob = serviceScope.launch {
            var needsReschedule = false
            try {
                needsReschedule = drainPersistedQueueHeadless()
            } catch (_: CancellationException) {
                needsReschedule = DownloadRuntimeBridge.hasPersistedPendingQueue(applicationContext)
            } finally {
                jobFinished(params, needsReschedule)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        resumeJob?.cancel()
        return DownloadRuntimeBridge.hasPersistedPendingQueue(applicationContext)
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    private suspend fun drainPersistedQueueHeadless(): Boolean {
        val appContext = applicationContext
        val pendingItems = ArrayDeque(DownloadRuntimeBridge.readPersistedPendingQueue(appContext))
        if (pendingItems.isEmpty()) return false

        val preferences = SonataPreferences(appContext)
        val settings = preferences.ensureLoadedState()
        val downloadManager = SonataDownloadManager(appContext)
        val notifications = DownloadNotificationController(appContext) {
            resolveAppSonataStrings(appContext)
        }
        var rawEngine: SonataAndroidEngine? = null
        try {
            // Ensure DownloadManager loads persisted records before inspecting downloaded IDs.
            downloadManager.isDownloaded("")
            notifications.syncRemainingTotal(pendingItems.size)

            val netState = downloadManager.evaluateNetworkState(settings.wifiOnlyDownloads)
            if (netState != DownloadNetworkState.AVAILABLE) {
                notifications.onPausedForNetwork(netState)
                return true
            }

            val raw = SonataAndroidEngine(
                configDir = appContext.filesDir.absolutePath,
                cacheDir = appContext.cacheDir.absolutePath,
            ).also { rawEngine = it }
            val engine = NativeSonataEngineGateway(raw)
            val servers = runSuspendCatching { engine.listServers() }.getOrDefault(emptyList())
            if (servers.isNotEmpty()) {
                SmbProfileRegistry.replaceAll(servers)
            }
            val signedIn = runCatching { engine.isSignedIn() }.getOrDefault(false)
            val exportExternal = settings.usesExternalDownloadStorage()

            while (pendingItems.isNotEmpty()) {
                currentCoroutineContext().ensureActive()
                val liveSettings = preferences.state.value
                val liveNet = downloadManager.evaluateNetworkState(liveSettings.wifiOnlyDownloads)
                if (liveNet != DownloadNetworkState.AVAILABLE) {
                    notifications.onPausedForNetwork(liveNet)
                    return true
                }

                val item = pendingItems.first()
                val track = item.track
                val activeOwners = item.owners.filter {
                    it == MANUAL_DOWNLOAD_OWNER || downloadManager.isCollectionSynced(it)
                }.toSet()
                if (activeOwners.isEmpty()) {
                    pendingItems.removeFirst()
                    DownloadRuntimeBridge.writePersistedPendingQueue(appContext, pendingItems.toList())
                    notifications.onRemainingCancelled(1)
                    continue
                }

                if (downloadManager.isDownloaded(track.id)) {
                    applyHeadlessOwnership(downloadManager, track.id, activeOwners)
                    pendingItems.removeFirst()
                    DownloadRuntimeBridge.writePersistedPendingQueue(appContext, pendingItems.toList())
                    notifications.onTrackCompleted()
                    continue
                }

                val stream = resolveHeadlessStream(engine, track, liveSettings, signedIn)
                if (stream == null) {
                    val afterNet = downloadManager.evaluateNetworkState(liveSettings.wifiOnlyDownloads)
                    if (afterNet != DownloadNetworkState.AVAILABLE) {
                        notifications.onPausedForNetwork(afterNet)
                        return true
                    }
                    pendingItems.removeFirst()
                    DownloadRuntimeBridge.writePersistedPendingQueue(appContext, pendingItems.toList())
                    notifications.onTrackFailed()
                    continue
                }

                val initialCollectionId = activeOwners.firstOrNull {
                    it != MANUAL_DOWNLOAD_OWNER && downloadManager.isCollectionSynced(it)
                }
                val input = DownloadedTrackInput(
                    videoId = track.id,
                    title = track.title,
                    artist = track.artist,
                    album = track.album.ifBlank { null },
                    durationSecs = track.durationSecs?.toLong() ?: 0L,
                    coverUrl = track.thumbnailUrl?.takeIf { it.isNotBlank() }
                        ?: resolveYtmFallbackCoverUrl(
                            trackId = track.id,
                            personalOnlyMode = liveSettings.personalOnlyMode,
                        ),
                    codec = stream.badge.ifBlank { null },
                )
                var result = downloadManager.downloadTrack(
                    track = input,
                    streamUrl = SonataViewModel.stripRangeQueryParam(stream.url),
                    exportToMusic = exportExternal,
                    collectionId = initialCollectionId,
                    wifiOnly = liveSettings.wifiOnlyDownloads,
                    headers = stream.headers.associate { it.name to it.value },
                )
                if (result.exceptionOrNull() is SonataDownloadManager.WifiOnlyNetworkException) {
                    notifications.onPausedForNetwork(DownloadNetworkState.WAITING_FOR_WIFI)
                    return true
                }
                if (result.isFailure &&
                    result.exceptionOrNull() !is SonataDownloadManager.DownloadAlreadyInProgressException &&
                    !track.id.startsWith("jiosaavn:") &&
                    !track.id.startsWith("smb:") &&
                    !isSelfHostedId(track.id)
                ) {
                    val recovered = runSuspendCatching { engine.resolveRecovery(track) }.getOrNull()
                    if (recovered != null) {
                        result = downloadManager.downloadTrack(
                            track = input.copy(codec = recovered.badge.ifBlank { input.codec }),
                            streamUrl = SonataViewModel.stripRangeQueryParam(recovered.url),
                            exportToMusic = exportExternal,
                            collectionId = initialCollectionId,
                            wifiOnly = liveSettings.wifiOnlyDownloads,
                            headers = recovered.headers.associate { it.name to it.value },
                        )
                    }
                }
                if (result.exceptionOrNull() is SonataDownloadManager.WifiOnlyNetworkException) {
                    notifications.onPausedForNetwork(DownloadNetworkState.WAITING_FOR_WIFI)
                    return true
                }
                if (result.isFailure) {
                    val afterNet = downloadManager.evaluateNetworkState(liveSettings.wifiOnlyDownloads)
                    if (afterNet != DownloadNetworkState.AVAILABLE) {
                        notifications.onPausedForNetwork(afterNet)
                        return true
                    }
                    pendingItems.removeFirst()
                    DownloadRuntimeBridge.writePersistedPendingQueue(appContext, pendingItems.toList())
                    notifications.onTrackFailed()
                } else {
                    applyHeadlessOwnership(downloadManager, track.id, activeOwners)
                    pendingItems.removeFirst()
                    DownloadRuntimeBridge.writePersistedPendingQueue(appContext, pendingItems.toList())
                    notifications.onTrackCompleted()
                }
            }
            return false
        } finally {
            DownloadRuntimeBridge.writePersistedPendingQueue(appContext, pendingItems.toList())
            runCatching { rawEngine?.close() }
            downloadManager.close()
        }
    }

    private fun applyHeadlessOwnership(
        downloadManager: SonataDownloadManager,
        trackId: String,
        owners: Set<String>,
    ) {
        if (MANUAL_DOWNLOAD_OWNER in owners) {
            downloadManager.markManualDownload(trackId)
        }
        owners
            .filter { it != MANUAL_DOWNLOAD_OWNER && downloadManager.isCollectionSynced(it) }
            .forEach { ownerCol ->
                downloadManager.attachCollectionMembership(trackId, ownerCol)
            }
    }

    private suspend fun resolveHeadlessStream(
        engine: SonataEngineGateway,
        track: AndroidTrack,
        settings: SonataSettingsState,
        signedIn: Boolean,
    ): AndroidResolvedStream? {
        val quality = settings.downloadQuality
        val wantsHighOrHighest =
            quality == DownloadQualityTier.HIGHEST || quality == DownloadQualityTier.HIGH
        var stream = when {
            track.id.startsWith("jiosaavn:") -> {
                runSuspendCatching { engine.resolveJiosaavnById(track.id) }.getOrNull()?.let { js ->
                    AndroidResolvedStream(url = js.url, badge = js.badge, headers = emptyList())
                } ?: return null
            }
            track.id.startsWith("smb:") -> {
                val (srvId, relPath) = SmbClient.parseTrackId(track.id) ?: return null
                AndroidResolvedStream(
                    url = SmbClient.buildStreamUri(srvId, relPath),
                    badge = SmbClient.initialBadgeForTrack(srvId, relPath),
                    headers = emptyList(),
                )
            }
            else -> runSuspendCatching { engine.resolveStream(track) }.getOrNull() ?: return null
        }
        if (!settings.personalOnlyMode &&
            !track.id.startsWith("jiosaavn:") &&
            !track.id.startsWith("smb:") &&
            !isSelfHostedId(track.id) &&
            wantsHighOrHighest
        ) {
            if (SonataViewModel.shouldUpgradeStreamBadge(stream.badge, signedIn)) {
                runSuspendCatching { engine.resolveHifiUpgrade(track, stream) }
                    .getOrNull()
                    ?.let { upgraded -> stream = upgraded }
            }
            if (settings.downloadIncludeJioSaavn) {
                val curKbps = SonataViewModel.parseBitrateKbps(stream.badge).coerceAtLeast(0)
                if (quality == DownloadQualityTier.HIGHEST || curKbps < 256) {
                    runSuspendCatching { engine.findJiosaavnUpgrade(track, curKbps.toUInt()) }
                        .getOrNull()
                        ?.let { js ->
                            if (js.bitrateKbps.toInt() > curKbps) {
                                stream = AndroidResolvedStream(
                                    url = js.url,
                                    badge = js.badge,
                                    headers = emptyList(),
                                )
                            }
                        }
                }
            }
        }
        return stream
    }
}
