/*
 * Smart Offline Sync planner, background coordinator, and JobScheduler service for Sonata Android.
 *
 * Keeps pinned playlists/albums and Liked Songs cached offline within a user-configured
 * storage budget (1–20 GB) and optional Wi-Fi-only constraint without ever deleting existing
 * downloads.
 */
package dev.sonata.android.data

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.util.Log
import androidx.compose.runtime.Immutable
import dev.sonata.android.SonataViewModel
import dev.sonata.android.isSelfHostedId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import uniffi.sonata_android.AndroidPersonalPlaylist
import uniffi.sonata_android.AndroidResolvedStream
import uniffi.sonata_android.AndroidServerProfile
import uniffi.sonata_android.AndroidTrack
import uniffi.sonata_android.SonataAndroidEngine

const val BYTES_PER_GB: Long = 1024L * 1024L * 1024L
const val DEFAULT_STORAGE_LIMIT_GB: Int = 2
const val MIN_STORAGE_LIMIT_GB: Int = 1
const val MAX_STORAGE_LIMIT_GB: Int = 20

data class SmartSyncConfig(
    val enabled: Boolean,
    val syncPinnedPlaylists: Boolean,
    val syncLikedSongs: Boolean,
    val wifiOnly: Boolean,
    val storageLimitBytes: Long,
)

fun SonataSettingsState.toSmartSyncConfig(): SmartSyncConfig = SmartSyncConfig(
    enabled = smartOfflineSyncEnabled,
    syncPinnedPlaylists = smartSyncPinnedPlaylists,
    syncLikedSongs = smartSyncLikedSongs,
    wifiOnly = smartSyncWifiOnly,
    storageLimitBytes = SmartOfflineSyncPlanner.storageLimitBytesForGb(smartSyncStorageLimitGb),
)

data class SmartSyncCandidate(
    val track: AndroidTrack,
    val collectionId: String,
    val priority: Int,
)

enum class SmartSyncStopReason {
    COMPLETED,
    DISABLED,
    NO_SOURCES,
    METERED_NETWORK,
    STORAGE_LIMIT_REACHED,
    CANCELLED,
    ERROR,
}

data class SmartSyncPlan(
    val pendingTracks: List<SmartSyncCandidate>,
    val alreadyDownloadedCount: Int,
    val skippedLocalCount: Int,
    val estimatedRemainingBudgetBytes: Long,
    val blockedReason: SmartSyncStopReason?,
)

@Immutable
data class SmartSyncStatus(
    val isRunning: Boolean = false,
    val downloadedThisRun: Int = 0,
    val pendingTotal: Int = 0,
    val lastRunAtMs: Long = 0L,
    val lastStopReason: SmartSyncStopReason? = null,
    val lastError: String? = null,
)

/**
 * Pure JVM-testable planner for Smart Offline Sync budgeting, ordering, and deduplication.
 */
object SmartOfflineSyncPlanner {
    private const val DEFAULT_TRACK_DURATION_SECS = 210L
    private const val MIN_ESTIMATED_DURATION_SECS = 30L
    private const val MAX_ESTIMATED_DURATION_SECS = 3600L

    fun storageLimitBytesForGb(gb: Int): Long =
        gb.coerceIn(MIN_STORAGE_LIMIT_GB, MAX_STORAGE_LIMIT_GB).toLong() * BYTES_PER_GB

    fun estimateTrackBytes(durationSecs: Long?, quality: DownloadQualityTier): Long {
        val clampedDuration = (durationSecs ?: DEFAULT_TRACK_DURATION_SECS)
            .coerceIn(MIN_ESTIMATED_DURATION_SECS, MAX_ESTIMATED_DURATION_SECS)
        val bytesPerSec = when (quality) {
            DownloadQualityTier.HIGHEST -> 40_000L
            DownloadQualityTier.HIGH -> 32_000L
            DownloadQualityTier.STANDARD -> 16_000L
            DownloadQualityTier.LOW -> 8_000L
        }
        return clampedDuration * bytesPerSec
    }

    fun plan(
        config: SmartSyncConfig,
        candidates: List<SmartSyncCandidate>,
        downloadedIds: Set<String>,
        currentDownloadedBytes: Long,
        isMeteredNetwork: Boolean,
    ): SmartSyncPlan {
        val remainingBudget = (config.storageLimitBytes - currentDownloadedBytes).coerceAtLeast(0L)
        if (!config.enabled) {
            return SmartSyncPlan(
                pendingTracks = emptyList(),
                alreadyDownloadedCount = 0,
                skippedLocalCount = 0,
                estimatedRemainingBudgetBytes = remainingBudget,
                blockedReason = SmartSyncStopReason.DISABLED,
            )
        }
        if (!config.syncPinnedPlaylists && !config.syncLikedSongs) {
            return SmartSyncPlan(
                pendingTracks = emptyList(),
                alreadyDownloadedCount = 0,
                skippedLocalCount = 0,
                estimatedRemainingBudgetBytes = remainingBudget,
                blockedReason = SmartSyncStopReason.NO_SOURCES,
            )
        }
        if (config.wifiOnly && isMeteredNetwork) {
            return SmartSyncPlan(
                pendingTracks = emptyList(),
                alreadyDownloadedCount = 0,
                skippedLocalCount = 0,
                estimatedRemainingBudgetBytes = remainingBudget,
                blockedReason = SmartSyncStopReason.METERED_NETWORK,
            )
        }
        if (currentDownloadedBytes >= config.storageLimitBytes) {
            return SmartSyncPlan(
                pendingTracks = emptyList(),
                alreadyDownloadedCount = 0,
                skippedLocalCount = 0,
                estimatedRemainingBudgetBytes = 0L,
                blockedReason = SmartSyncStopReason.STORAGE_LIMIT_REACHED,
            )
        }

        val ordered = candidates.sortedBy { it.priority }
        val seenIds = HashSet<String>(ordered.size)
        val pending = ArrayList<SmartSyncCandidate>(ordered.size)
        var alreadyDownloadedCount = 0
        var skippedLocalCount = 0

        for (candidate in ordered) {
            val id = candidate.track.id
            if (id.isBlank() || id.startsWith("local:", ignoreCase = true)) {
                skippedLocalCount++
                continue
            }
            if (!seenIds.add(id)) {
                continue
            }
            if (id in downloadedIds) {
                alreadyDownloadedCount++
                continue
            }
            pending.add(candidate)
        }

        return SmartSyncPlan(
            pendingTracks = pending,
            alreadyDownloadedCount = alreadyDownloadedCount,
            skippedLocalCount = skippedLocalCount,
            estimatedRemainingBudgetBytes = remainingBudget,
            blockedReason = null,
        )
    }

    fun canContinueDownloading(
        currentDownloadedBytes: Long,
        storageLimitBytes: Long,
        nextEstimatedBytes: Long,
        wifiOnly: Boolean,
        isMeteredNetwork: Boolean,
    ): SmartSyncStopReason? {
        if (wifiOnly && isMeteredNetwork) {
            return SmartSyncStopReason.METERED_NETWORK
        }
        if (currentDownloadedBytes >= storageLimitBytes ||
            currentDownloadedBytes + nextEstimatedBytes > storageLimitBytes
        ) {
            return SmartSyncStopReason.STORAGE_LIMIT_REACHED
        }
        return null
    }
}

/**
 * Coordinates Smart Offline Sync runs across foreground ViewModel triggers and background JobService runs.
 */
object SmartOfflineSyncCoordinator {
    private const val TAG = "SonataSmartSync"
    private const val SONATA_PREFS_NAME = "sonata_prefs"
    private const val KEY_PINNED_COLLECTIONS = "pinned_collections_v1"
    private const val KEY_LAST_RUN_MS = "smart_sync_last_run_ms"
    private const val LIKED_SONGS_COLLECTION_ID = "VLLM"
    private const val LIKED_SONGS_PRIORITY = 1_000_000

    private data class PinnedSource(
        val id: String,
        val isAlbum: Boolean,
    )

    private val syncMutex = Mutex()
    private val _status = MutableStateFlow(SmartSyncStatus())
    val status: StateFlow<SmartSyncStatus> = _status.asStateFlow()

    @Volatile
    private var attachedPreferences: SonataPreferences? = null

    @Volatile
    private var attachedDownloadManager: SonataDownloadManager? = null

    @Volatile
    private var attachedEngine: SonataEngineGateway? = null

    @Volatile
    private var activeJob: Job? = null

    fun attachRuntime(
        context: Context,
        preferences: SonataPreferences,
        downloadManager: SonataDownloadManager,
        engine: SonataEngineGateway,
    ) {
        attachedPreferences = preferences
        attachedDownloadManager = downloadManager
        attachedEngine = engine
        val lastRun = readLastRunAtMs(context.applicationContext)
        if (lastRun > 0L) {
            _status.update { current ->
                if (current.lastRunAtMs == 0L) current.copy(lastRunAtMs = lastRun) else current
            }
        }
    }

    fun detachRuntime(
        preferences: SonataPreferences? = null,
        downloadManager: SonataDownloadManager? = null,
        engine: SonataEngineGateway? = null,
    ) {
        if (preferences == null || attachedPreferences === preferences) {
            attachedPreferences = null
        }
        if (downloadManager == null || attachedDownloadManager === downloadManager) {
            attachedDownloadManager = null
        }
        if (engine == null || attachedEngine === engine) {
            attachedEngine = null
        }
    }

    fun lastRunAtMs(context: Context): Long {
        val persisted = readLastRunAtMs(context.applicationContext)
        return maxOf(_status.value.lastRunAtMs, persisted)
    }

    fun cancel() {
        activeJob?.cancel()
    }

    suspend fun runSync(
        context: Context,
        @Suppress("UNUSED_PARAMETER") manual: Boolean = false,
    ): SmartSyncStatus = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        syncMutex.withLock {
            activeJob = currentCoroutineContext()[Job]
            var ownedDownloadManager: SonataDownloadManager? = null
            var ownedRawEngine: SonataAndroidEngine? = null
            try {
                val prefsStore = appContext.getSharedPreferences(SONATA_PREFS_NAME, Context.MODE_PRIVATE)
                val persistedLastRun = prefsStore.getLong(KEY_LAST_RUN_MS, _status.value.lastRunAtMs)

                val preferences = attachedPreferences ?: SonataPreferences(appContext)
                val settings = preferences.ensureLoadedState()
                val config = settings.toSmartSyncConfig()

                if (!config.enabled) {
                    val stopped = SmartSyncStatus(
                        isRunning = false,
                        downloadedThisRun = 0,
                        pendingTotal = 0,
                        lastRunAtMs = persistedLastRun,
                        lastStopReason = SmartSyncStopReason.DISABLED,
                        lastError = null,
                    )
                    _status.value = stopped
                    return@withLock stopped
                }

                if (!config.syncPinnedPlaylists && !config.syncLikedSongs) {
                    val stopped = SmartSyncStatus(
                        isRunning = false,
                        downloadedThisRun = 0,
                        pendingTotal = 0,
                        lastRunAtMs = persistedLastRun,
                        lastStopReason = SmartSyncStopReason.NO_SOURCES,
                        lastError = null,
                    )
                    _status.value = stopped
                    return@withLock stopped
                }

                val downloadManager = attachedDownloadManager
                    ?: SonataDownloadManager(appContext).also { ownedDownloadManager = it }

                if (config.wifiOnly && downloadManager.isOnMeteredNetwork()) {
                    val stopped = SmartSyncStatus(
                        isRunning = false,
                        downloadedThisRun = 0,
                        pendingTotal = 0,
                        lastRunAtMs = persistedLastRun,
                        lastStopReason = SmartSyncStopReason.METERED_NETWORK,
                        lastError = null,
                    )
                    _status.value = stopped
                    return@withLock stopped
                }

                val engine = attachedEngine ?: NativeSonataEngineGateway(
                    SonataAndroidEngine(
                        configDir = appContext.filesDir.absolutePath,
                        cacheDir = appContext.cacheDir.absolutePath,
                    ).also { ownedRawEngine = it },
                )

                _status.value = SmartSyncStatus(
                    isRunning = true,
                    downloadedThisRun = 0,
                    pendingTotal = 0,
                    lastRunAtMs = persistedLastRun,
                    lastStopReason = null,
                    lastError = null,
                )

                var downloadedThisRun = 0
                var pendingTotal = 0
                var stopReason: SmartSyncStopReason = SmartSyncStopReason.COMPLETED
                var lastError: String? = null
                var finalLastRunAtMs = persistedLastRun

                try {
                // Ensure DownloadManager has loaded its persisted index before reading snapshots.
                downloadManager.isDownloaded("")

                val servers = runSuspendCatching { engine.listServers() }.getOrDefault(emptyList())
                if (servers.isNotEmpty()) {
                    SmbProfileRegistry.replaceAll(servers)
                }

                val candidates = ArrayList<SmartSyncCandidate>()
                if (config.syncPinnedPlaylists) {
                    val pinnedSources = readPinnedSources(prefsStore)
                    var personalPlaylists: List<AndroidPersonalPlaylist>? = null
                    for ((idx, pinned) in pinnedSources.withIndex()) {
                        currentCoroutineContext().ensureActive()
                        val tracks = resolvePinnedCollectionTracks(
                            engine = engine,
                            pinned = pinned,
                            personalOnlyMode = settings.personalOnlyMode,
                            servers = servers,
                            getPersonalPlaylists = {
                                personalPlaylists
                                    ?: runSuspendCatching { engine.listPersonalPlaylists() }
                                        .getOrDefault(emptyList())
                                        .also { personalPlaylists = it }
                            },
                        )
                        tracks.forEach { track ->
                            candidates.add(
                                SmartSyncCandidate(
                                    track = track,
                                    collectionId = pinned.id,
                                    priority = idx,
                                ),
                            )
                        }
                    }
                }

                if (config.syncLikedSongs &&
                    !settings.personalOnlyMode &&
                    runCatching { engine.isSignedIn() }.getOrDefault(false)
                ) {
                    currentCoroutineContext().ensureActive()
                    val likedTracks = runSuspendCatching {
                        engine.fetchCollectionTracks(LIKED_SONGS_COLLECTION_ID)
                    }.getOrDefault(emptyList())
                    likedTracks.forEach { track ->
                        candidates.add(
                            SmartSyncCandidate(
                                track = track,
                                collectionId = LIKED_SONGS_COLLECTION_ID,
                                priority = LIKED_SONGS_PRIORITY,
                            ),
                        )
                    }
                }

                val downloadedIds = downloadManager.downloads.value.mapTo(HashSet()) { it.videoId }
                candidates.filter { it.track.id in downloadedIds }.forEach { candidate ->
                    downloadManager.attachCollectionMembership(candidate.track.id, candidate.collectionId)
                }
                var currentBytes = downloadManager.totalBytes.value
                val plan = SmartOfflineSyncPlanner.plan(
                    config = config,
                    candidates = candidates,
                    downloadedIds = downloadedIds,
                    currentDownloadedBytes = currentBytes,
                    isMeteredNetwork = downloadManager.isOnMeteredNetwork(),
                )

                if (plan.blockedReason != null) {
                    stopReason = plan.blockedReason
                } else {
                    pendingTotal = plan.pendingTracks.size
                    _status.update { it.copy(pendingTotal = pendingTotal) }

                    val signedIn = runCatching { engine.isSignedIn() }.getOrDefault(false)
                    val exportExternal = settings.usesExternalDownloadStorage()

                    for (candidate in plan.pendingTracks) {
                        currentCoroutineContext().ensureActive()
                        val liveSettings = preferences.state.value
                        if (!liveSettings.smartOfflineSyncEnabled) {
                            stopReason = SmartSyncStopReason.DISABLED
                            break
                        }

                        val nextEstBytes = SmartOfflineSyncPlanner.estimateTrackBytes(
                            durationSecs = candidate.track.durationSecs?.toLong(),
                            quality = liveSettings.downloadQuality,
                        )
                        val continueBlock = SmartOfflineSyncPlanner.canContinueDownloading(
                            currentDownloadedBytes = currentBytes,
                            storageLimitBytes = config.storageLimitBytes,
                            nextEstimatedBytes = nextEstBytes,
                            wifiOnly = config.wifiOnly,
                            isMeteredNetwork = downloadManager.isOnMeteredNetwork(),
                        )
                        if (continueBlock != null) {
                            stopReason = continueBlock
                            break
                        }

                        val stream = resolveStreamForSync(
                            engine = engine,
                            track = candidate.track,
                            settings = liveSettings,
                            signedIn = signedIn,
                        ) ?: continue

                        val input = DownloadedTrackInput(
                            videoId = candidate.track.id,
                            title = candidate.track.title,
                            artist = candidate.track.artist,
                            album = candidate.track.album.ifBlank { null },
                            durationSecs = candidate.track.durationSecs?.toLong() ?: 0L,
                            coverUrl = candidate.track.thumbnailUrl?.takeIf { it.isNotBlank() }
                                ?: resolveYtmFallbackCoverUrl(
                                    trackId = candidate.track.id,
                                    personalOnlyMode = liveSettings.personalOnlyMode,
                                ),
                            codec = stream.badge.ifBlank { null },
                        )

                        var result = downloadManager.downloadTrack(
                            track = input,
                            streamUrl = SonataViewModel.stripRangeQueryParam(stream.url),
                            exportToMusic = exportExternal,
                            collectionId = candidate.collectionId,
                            wifiOnly = config.wifiOnly,
                            headers = stream.headers.associate { it.name to it.value },
                        )

                        if (result.exceptionOrNull() is SonataDownloadManager.WifiOnlyNetworkException) {
                            stopReason = SmartSyncStopReason.METERED_NETWORK
                            break
                        }

                        if (result.isFailure &&
                            result.exceptionOrNull() !is SonataDownloadManager.DownloadAlreadyInProgressException &&
                            !candidate.track.id.startsWith("jiosaavn:") &&
                            !candidate.track.id.startsWith("smb:") &&
                            !isSelfHostedId(candidate.track.id)
                        ) {
                            val recovered = runSuspendCatching {
                                engine.resolveRecovery(candidate.track)
                            }.getOrNull()
                            if (recovered != null) {
                                result = downloadManager.downloadTrack(
                                    track = input.copy(codec = recovered.badge.ifBlank { input.codec }),
                                    streamUrl = SonataViewModel.stripRangeQueryParam(recovered.url),
                                    exportToMusic = exportExternal,
                                    collectionId = candidate.collectionId,
                                    wifiOnly = config.wifiOnly,
                                    headers = recovered.headers.associate { it.name to it.value },
                                )
                            }
                        }

                        if (result.exceptionOrNull() is SonataDownloadManager.WifiOnlyNetworkException) {
                            stopReason = SmartSyncStopReason.METERED_NETWORK
                            break
                        }

                        if (result.isSuccess) {
                            downloadedThisRun++
                            currentBytes = downloadManager.totalBytes.value
                            _status.update { it.copy(downloadedThisRun = downloadedThisRun) }
                        } else if (result.exceptionOrNull() !is SonataDownloadManager.DownloadAlreadyInProgressException) {
                            Log.w(
                                TAG,
                                "Smart sync track failed id=${candidate.track.id}: ${result.exceptionOrNull()?.message}",
                            )
                        }
                    }

                    if (stopReason == SmartSyncStopReason.COMPLETED) {
                        finalLastRunAtMs = System.currentTimeMillis()
                        prefsStore.edit().putLong(KEY_LAST_RUN_MS, finalLastRunAtMs).apply()
                    }
                }
                } catch (ce: CancellationException) {
                    stopReason = SmartSyncStopReason.CANCELLED
                    val cancelledStatus = SmartSyncStatus(
                        isRunning = false,
                        downloadedThisRun = downloadedThisRun,
                        pendingTotal = pendingTotal,
                        lastRunAtMs = finalLastRunAtMs,
                        lastStopReason = stopReason,
                        lastError = null,
                    )
                    _status.value = cancelledStatus
                    throw ce
                } catch (t: Throwable) {
                    Log.w(TAG, "Smart sync failed: ${t.message}")
                    stopReason = SmartSyncStopReason.ERROR
                    lastError = t.message
                }

                val finished = SmartSyncStatus(
                    isRunning = false,
                    downloadedThisRun = downloadedThisRun,
                    pendingTotal = pendingTotal,
                    lastRunAtMs = finalLastRunAtMs,
                    lastStopReason = stopReason,
                    lastError = lastError,
                )
                _status.value = finished
                finished
            } finally {
                activeJob = null
                runCatching { ownedRawEngine?.close() }
                ownedDownloadManager?.close()
            }
        }
    }

    private fun readLastRunAtMs(appContext: Context): Long =
        appContext.getSharedPreferences(SONATA_PREFS_NAME, Context.MODE_PRIVATE)
            .getLong(KEY_LAST_RUN_MS, 0L)

    private fun readPinnedSources(prefsStore: android.content.SharedPreferences): List<PinnedSource> {
        val raw = prefsStore.getString(KEY_PINNED_COLLECTIONS, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = obj.optString("id").trim()
                    if (id.isBlank() || id.startsWith("local:", ignoreCase = true)) continue
                    add(PinnedSource(id = id, isAlbum = obj.optBoolean("isAlbum", false)))
                }
            }
        }.getOrDefault(emptyList())
    }

    private suspend fun resolvePinnedCollectionTracks(
        engine: SonataEngineGateway,
        pinned: PinnedSource,
        personalOnlyMode: Boolean,
        servers: List<AndroidServerProfile>,
        getPersonalPlaylists: suspend () -> List<AndroidPersonalPlaylist>,
    ): List<AndroidTrack> {
        val id = pinned.id
        return when {
            id.startsWith("personal:", ignoreCase = true) -> {
                getPersonalPlaylists().firstOrNull { it.id == id }?.tracks.orEmpty()
            }
            id.startsWith("smb:", ignoreCase = true) -> {
                val srvId = id.removePrefix("smb:").substringBefore(':')
                val srv = servers.firstOrNull { it.id == srvId }
                if (srv != null) {
                    runSuspendCatching { SmbClient.getAlbumTracks(srv, id) }.getOrDefault(emptyList())
                } else {
                    runSuspendCatching { engine.getServerPlaylistTracks(id) }.getOrDefault(emptyList())
                }
            }
            id.startsWith("srv:", ignoreCase = true) || isSelfHostedId(id) -> {
                if (pinned.isAlbum) {
                    runSuspendCatching { engine.getServerAlbum(id).tracks }
                        .getOrElse { runSuspendCatching { engine.getServerPlaylistTracks(id) }.getOrDefault(emptyList()) }
                } else {
                    runSuspendCatching { engine.getServerPlaylistTracks(id) }
                        .getOrElse { runSuspendCatching { engine.getServerAlbum(id).tracks }.getOrDefault(emptyList()) }
                }
            }
            personalOnlyMode -> emptyList()
            else -> runSuspendCatching { engine.fetchCollectionTracks(id) }.getOrDefault(emptyList())
        }
    }

    private suspend fun resolveStreamForSync(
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
                    AndroidResolvedStream(
                        url = js.url,
                        badge = js.badge,
                        headers = emptyList(),
                    )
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
                    runSuspendCatching {
                        engine.findJiosaavnUpgrade(track, curKbps.toUInt())
                    }.getOrNull()?.let { js ->
                        val jsKbps = js.bitrateKbps.toInt()
                        if (jsKbps > curKbps) {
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

/**
 * Schedules periodic Smart Offline Sync jobs via Android's [JobScheduler].
 */
object SmartOfflineSyncScheduler {
    const val JOB_ID: Int = 0x50A7A32
    private const val SYNC_INTERVAL_MS: Long = 6L * 60L * 60L * 1000L
    private const val SYNC_FLEX_MS: Long = 60L * 60L * 1000L
    private const val SONATA_PREFS_NAME = "sonata_prefs"
    private const val KEY_SCHEDULED_WIFI_ONLY = "smart_sync_scheduled_wifi_only"

    fun syncSchedule(context: Context, settings: SonataSettingsState) {
        val appContext = context.applicationContext
        val scheduler = appContext.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler
            ?: return
        val prefs = appContext.getSharedPreferences(SONATA_PREFS_NAME, Context.MODE_PRIVATE)
        if (!settings.smartOfflineSyncEnabled ||
            (!settings.smartSyncPinnedPlaylists && !settings.smartSyncLikedSongs)
        ) {
            scheduler.cancel(JOB_ID)
            prefs.edit().remove(KEY_SCHEDULED_WIFI_ONLY).apply()
            return
        }

        val existing = scheduler.getPendingJob(JOB_ID)
        if (existing != null &&
            prefs.contains(KEY_SCHEDULED_WIFI_ONLY) &&
            prefs.getBoolean(KEY_SCHEDULED_WIFI_ONLY, settings.smartSyncWifiOnly) == settings.smartSyncWifiOnly
        ) {
            return
        }

        val networkType = if (settings.smartSyncWifiOnly) {
            JobInfo.NETWORK_TYPE_UNMETERED
        } else {
            JobInfo.NETWORK_TYPE_ANY
        }
        val component = ComponentName(appContext, SmartOfflineSyncJobService::class.java)
        val jobInfo = JobInfo.Builder(JOB_ID, component)
            .setPeriodic(SYNC_INTERVAL_MS, SYNC_FLEX_MS)
            .setRequiredNetworkType(networkType)
            .setRequiresStorageNotLow(true)
            .setPersisted(false)
            .build()
        if (scheduler.schedule(jobInfo) == JobScheduler.RESULT_SUCCESS) {
            prefs.edit().putBoolean(KEY_SCHEDULED_WIFI_ONLY, settings.smartSyncWifiOnly).apply()
        }
    }
}

/**
 * Background [JobService] executing Smart Offline Sync runs when device constraints are met.
 */
class SmartOfflineSyncJobService : JobService() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var syncJob: Job? = null

    override fun onStartJob(params: JobParameters?): Boolean {
        syncJob?.cancel()
        syncJob = serviceScope.launch {
            var needsReschedule = false
            try {
                val result = SmartOfflineSyncCoordinator.runSync(applicationContext, manual = false)
                needsReschedule = result.lastStopReason == SmartSyncStopReason.METERED_NETWORK ||
                    result.lastStopReason == SmartSyncStopReason.ERROR
            } catch (_: CancellationException) {
                needsReschedule = true
            } finally {
                jobFinished(params, needsReschedule)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        SmartOfflineSyncCoordinator.cancel()
        syncJob?.cancel()
        return true
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }
}
