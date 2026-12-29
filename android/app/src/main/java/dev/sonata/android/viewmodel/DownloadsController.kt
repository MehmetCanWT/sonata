/*
 * Domain controller owning offline track & companion music video downloads,
 * Smart Offline Sync coordination, storage stats, and media/image cache clearing.
 */
package dev.sonata.android.viewmodel

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import dev.sonata.android.PlaybackService
import dev.sonata.android.SonataViewModel
import dev.sonata.android.data.ActiveDownload
import dev.sonata.android.data.DownloadForegroundService
import dev.sonata.android.data.DownloadNetworkState
import dev.sonata.android.data.DownloadNotificationController
import dev.sonata.android.data.DownloadQualityPolicy
import dev.sonata.android.data.DownloadQualityTier
import dev.sonata.android.data.DownloadQueueCoordinator
import dev.sonata.android.data.DownloadQueueItem
import dev.sonata.android.data.DownloadResumeScheduler
import dev.sonata.android.data.DownloadStorageLocation
import dev.sonata.android.data.DownloadRuntimeBridge
import dev.sonata.android.data.DownloadedTrackInput
import dev.sonata.android.data.DownloadedTrackRecord
import dev.sonata.android.data.HomeFeedSwrCache
import dev.sonata.android.data.LosslessUpgradeStatus
import dev.sonata.android.data.MANUAL_DOWNLOAD_OWNER
import dev.sonata.android.data.OfflineVideoMedia
import dev.sonata.android.data.PageCacheStore
import dev.sonata.android.data.SmbClient
import dev.sonata.android.data.SmbProfileRegistry
import dev.sonata.android.data.SmartOfflineSyncCoordinator
import dev.sonata.android.data.SmartSyncStatus
import dev.sonata.android.data.ExtensionsGateway
import dev.sonata.android.data.MediaStreamGateway
import dev.sonata.android.data.SonataDownloadManager
import dev.sonata.android.data.SonataPreferences
import dev.sonata.android.data.isLocalTrackId
import dev.sonata.android.data.resolveYtmFallbackCoverUrl
import dev.sonata.android.data.runSuspendCatching
import dev.sonata.android.isSelfHostedId
import dev.sonata.android.ui.i18n.SonataStrings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import uniffi.sonata_android.AndroidMusicVideoCandidate
import uniffi.sonata_android.AndroidResolvedMusicVideo
import uniffi.sonata_android.AndroidResolvedStream
import uniffi.sonata_android.AndroidServerProfile
import uniffi.sonata_android.AndroidTrack

internal class DownloadsController(
    private val application: Application,
    private val env: CoreControllerEnv,
    private val slices: SharedStateSlices,
    private val streamCachePort: StreamCachePort,
    private val videoModePort: VideoModePort,
    private val libraryActionsPort: LibraryActionsPort,
    private val playbackActionsPort: PlaybackActionsPort,
    private val navigationPort: NavigationUiPort,
) : DownloadsPort {
    private val scope get() = env.scope
    private val ioDispatcher get() = env.ioDispatcher
    private val preferences get() = env.preferences
    private suspend fun mediaProvider(): MediaStreamGateway? = env.engineAccess.requireMediaStreamOrNull()
    private suspend fun extensionsProvider(): ExtensionsGateway? = env.engineAccess.requireExtensionsOrNull()
    private fun engineUnavailableMessage(): String = env.engineAccess.engineUnavailableMessage()
    private fun stringsProvider(): SonataStrings = env.stringsProvider()
    private fun statusEmitter(message: String) = env.emitStatus(message)
    private fun addToPlaylistStatusEmitter(message: String) = libraryActionsPort.setAddToPlaylistStatus(message)
    private fun serversProvider(): List<AndroidServerProfile> = slices.serversState.value.servers
    private fun signedInProvider(): Boolean = slices.authState.value.signedIn
    private fun likedTrackIdsProvider(): Set<String> = slices.libraryState.value.likedTrackIds
    private fun getCachedStream(trackId: String): AndroidResolvedStream? = streamCachePort.getCachedStream(trackId)
    private fun putCachedStream(trackId: String, stream: AndroidResolvedStream) = streamCachePort.putCachedStream(trackId, stream)
    private fun removeCachedStream(trackId: String): AndroidResolvedStream? = streamCachePort.removeCachedStream(trackId)
    private fun clearStreamCache() = streamCachePort.clearStreamCache()
    private fun activeCacheKeyRemover(trackId: String): String? = streamCachePort.removeActiveCacheKey(trackId)
    private fun activeTrackBadgeProvider(trackId: String): String? = streamCachePort.activeTrackBadge(trackId)
    private fun clearLyricsCacheState() = streamCachePort.clearLyricsFetchedMarker()
    private fun getCachedVideoCandidate(trackId: String): AndroidMusicVideoCandidate? = videoModePort.getCachedVideoCandidate(trackId)
    private fun putCachedVideoCandidate(trackId: String, candidate: AndroidMusicVideoCandidate?) =
        videoModePort.putCachedVideoCandidate(trackId, candidate)
    private suspend fun resolveOrFetchMusicVideo(videoId: String): AndroidResolvedMusicVideo? =
        videoModePort.resolveOrFetchMusicVideo(videoId)
    private fun onRefreshOpenDownloadsDetail() = libraryActionsPort.refreshOpenDownloadsCollectionIfVisible()
    private fun onPlayTracks(target: AndroidTrack, queue: List<AndroidTrack>) =
        playbackActionsPort.playTrack(target, queue)
    private fun onExtensionVerificationRequired(extId: String, authUrl: String) =
        navigationPort.requestExtensionVerification(extId, authUrl)

    val downloadManager = SonataDownloadManager(application)
    override fun isDownloaded(videoId: String): Boolean = downloadManager.isDownloaded(videoId)
    override fun isCollectionSynced(collectionId: String): Boolean = downloadManager.isCollectionSynced(collectionId)
    override fun localUriFor(videoId: String): String? = downloadManager.localUriFor(videoId)
    override fun localVideoFor(videoId: String): OfflineVideoMedia? = downloadManager.localVideoFor(videoId)
    override fun isLegacyAmazonAudio(record: DownloadedTrackRecord, uri: Uri): Boolean =
        downloadManager.isLegacyAmazonAudio(record, uri)
    internal val downloadNotifications = DownloadNotificationController(application) { stringsProvider() }

    val downloads: StateFlow<List<DownloadedTrackRecord>> = downloadManager.downloads
    val activeDownloads: StateFlow<Map<String, ActiveDownload>> = downloadManager.activeDownloads
    val downloadsTotalBytes: StateFlow<Long> = downloadManager.totalBytes
    val syncedCollectionIds: StateFlow<Set<String>> = downloadManager.syncedCollectionIds
    val smartSyncStatus: StateFlow<SmartSyncStatus> = SmartOfflineSyncCoordinator.status

    private val _losslessUpgradeStatus = MutableStateFlow(LosslessUpgradeStatus())
    val losslessUpgradeStatus: StateFlow<LosslessUpgradeStatus> = _losslessUpgradeStatus.asStateFlow()
    private val losslessUpgradeMutex = Mutex()

    private val workerScope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val queueCoordinator = DownloadQueueCoordinator(
        onQueueChanged = { items ->
            DownloadRuntimeBridge.writePersistedPendingQueue(application, items)
        },
    )
    private val repairRequests = MutableStateFlow(0L)
    private val workerLock = Any()
    private var workerJob: Job? = null
    private val networkStateSignal = MutableStateFlow(DownloadNetworkState.AVAILABLE)
    val queuedTrackIds: StateFlow<Set<String>> = queueCoordinator.queuedTrackIds
    val activeDownloadCollectionIds: StateFlow<Set<String>> = queueCoordinator.activeCollectionIds

    @Volatile
    private var likedSyncJob: Job? = null

    init {
        HomeFeedSwrCache.attachStore(PageCacheStore.getInstance(application))
        DownloadRuntimeBridge.notificationBuilder = { downloadNotifications.buildForegroundNotification() }
        DownloadRuntimeBridge.onResumeRequested = { ensureWorkerRunning() }
        DownloadRuntimeBridge.hasPendingWork = { queueCoordinator.totalQueuedCount() > 0 }
        DownloadRuntimeBridge.wifiOnlyProvider = { preferences.state.value.wifiOnlyDownloads }

        workerScope.launch {
            downloadManager.isDownloaded("")
            val persisted = DownloadRuntimeBridge.readPersistedPendingQueue(application)
            if (persisted.isNotEmpty()) {
                val remaining = ArrayList<DownloadQueueItem>(persisted.size)
                for (item in persisted) {
                    val validOwners = item.owners.filterTo(LinkedHashSet()) { owner ->
                        owner == MANUAL_DOWNLOAD_OWNER || downloadManager.isCollectionSynced(owner)
                    }
                    if (validOwners.isEmpty()) continue
                    val hasAudio = !downloadManager.needsAudioDownload(item.track.id, preferences.state.value.downloadQuality)
                    if (hasAudio) {
                        if (MANUAL_DOWNLOAD_OWNER in validOwners) {
                            downloadManager.markManualDownload(item.track.id)
                        }
                        validOwners
                            .filter { it != MANUAL_DOWNLOAD_OWNER }
                            .forEach { ownerCol ->
                                downloadManager.attachCollectionMembership(item.track.id, ownerCol)
                            }
                        if (!needsCompanionVideo(item.track)) {
                            continue
                        }
                    }
                    remaining.add(
                        item.copy(
                            owners = validOwners,
                            needsAudio = !hasAudio,
                            needsCompanionVideo = needsCompanionVideo(item.track),
                        ),
                    )
                }
                val restored = queueCoordinator.restorePersistedItems(remaining)
                if (restored > 0) {
                    downloadNotifications.syncRemainingTotal(restored)
                    ensureWorkerRunning()
                } else {
                    DownloadRuntimeBridge.writePersistedPendingQueue(application, emptyList())
                }
            }
            startLosslessUpgradeMonitor()
        }
    }

    fun retryLosslessRepairs() {
        workerScope.launch {
            downloadManager.resetLosslessMissHistory()
            repairRequests.update { it + 1 }
        }
    }

    fun triggerLosslessDownloadsUpgrade() {
        scope.launch(ioDispatcher) {
            scanAndUpgradeLossyDownloads(manual = true)
        }
    }

    private fun startLosslessUpgradeMonitor() {
        scope.launch(ioDispatcher) {
            while (isActive) {
                delay(LOSSLESS_UPGRADE_INTERVAL_MS)
                val cur = preferences.state.value
                if (cur.downloadQuality == DownloadQualityTier.LOSSLESS_FLAC && cur.autoUpgradeDownloadsToFlac) {
                    scanAndUpgradeLossyDownloads(manual = false)
                }
            }
        }
        scope.launch(ioDispatcher) {
            var initialized = false
            combine(
                preferences.state.map { it.downloadQuality to it.autoUpgradeDownloadsToFlac }.distinctUntilChanged(),
                repairRequests,
            ) { (quality, autoUpgrade), revision -> Triple(quality, autoUpgrade, revision) }
                .collect { (quality, autoUpgrade, revision) ->
                    if (!initialized) {
                        initialized = true
                        if (revision == 0L) return@collect
                    }
                    if (quality == DownloadQualityTier.LOSSLESS_FLAC && autoUpgrade) {
                        scanAndUpgradeLossyDownloads(manual = false)
                    }
                }
        }
    }

    internal suspend fun scanAndUpgradeLossyDownloads(manual: Boolean) {
        val s = stringsProvider()
        if (!losslessUpgradeMutex.tryLock()) {
            if (manual) {
                val snap = _losslessUpgradeStatus.value
                emitDownloadStatus(
                    s.updateDownloadsScanning(snap.totalCandidates.coerceAtLeast(1)),
                    s.updateDownloadsScanning(snap.totalCandidates.coerceAtLeast(1)),
                )
            }
            return
        }
        var checked = 0
        var upgraded = 0
        var totalCandidates = 0
        var abortedMessage: String? = null
        try {
            val settings = preferences.state.value
            val netState = downloadManager.evaluateNetworkState(settings.wifiOnlyDownloads)
            if (netState != DownloadNetworkState.AVAILABLE) {
                if (manual) {
                    abortedMessage = if (netState == DownloadNetworkState.WAITING_FOR_WIFI) {
                        s.wifiOnlyDownloadBlocked
                    } else {
                        s.downloadNotifWaitingNetwork
                    }
                }
                return
            }

            val media = resolveMediaWithRetry()
            val extensions = extensionsProvider()
            if (media == null || extensions == null) {
                if (manual) abortedMessage = engineUnavailableMessage()
                return
            }

            // Ensure persisted records are loaded before scanning.
            downloadManager.isDownloaded("")
            val nowMs = System.currentTimeMillis()
            val candidates = downloadManager.downloads.value.filter { rec ->
                !isLocalTrackId(rec.videoId) &&
                    !isSelfHostedId(rec.videoId) &&
                    !rec.videoId.startsWith("jiosaavn:") &&
                    !rec.videoId.startsWith("smb:") &&
                    downloadManager.isLossyDownload(rec) &&
                    (manual || DownloadQualityPolicy.shouldAutoCheckLossless(rec, nowMs))
            }
            totalCandidates = candidates.size
            if (candidates.isEmpty()) {
                if (manual) {
                    emitDownloadStatus(s.updateDownloadsAlreadyFlac, s.updateDownloadsAlreadyFlac)
                }
                return
            }

            val prevLastRun = _losslessUpgradeStatus.value.lastRunAtMs
            _losslessUpgradeStatus.value = LosslessUpgradeStatus(
                isRunning = true,
                checkedCount = 0,
                totalCandidates = totalCandidates,
                upgradedCount = 0,
                lastRunAtMs = prevLastRun,
            )
            if (manual) {
                val startMsg = s.updateDownloadsScanning(totalCandidates)
                emitDownloadStatus(startMsg, startMsg)
            }

            val signedIn = signedInProvider()
            for (record in candidates) {
                currentCoroutineContext().ensureActive()
                val liveSettings = preferences.state.value
                val liveNet = downloadManager.evaluateNetworkState(liveSettings.wifiOnlyDownloads)
                if (liveNet != DownloadNetworkState.AVAILABLE) {
                    if (manual) {
                        abortedMessage = if (liveNet == DownloadNetworkState.WAITING_FOR_WIFI) {
                            s.wifiOnlyDownloadBlocked
                        } else {
                            s.downloadNotifWaitingNetwork
                        }
                    }
                    break
                }

                val track = downloadedRecordToAndroidTrack(record)
                val losslessSettings = liveSettings.copy(downloadQuality = DownloadQualityTier.LOSSLESS_FLAC)
                var stream = dev.sonata.android.data.resolveDownloadStream(
                    media = media,
                    extensions = extensions,
                    track = track,
                    settings = losslessSettings,
                    signedIn = signedIn,
                    cached = null,
                    allowOpus = false,
                )
                if (stream == null && manual) {
                    stream = recoverDownloadAfterVerification(
                        media = media,
                        extensions = extensions,
                        track = track,
                        allowed = true,
                        allowOpus = false,
                    )
                }
                if (stream != null && DownloadQualityPolicy.isLossless(stream.badge)) {
                    val input = DownloadedTrackInput(
                        videoId = track.id,
                        title = track.title,
                        artist = track.artist,
                        album = track.album.ifBlank { null },
                        durationSecs = track.durationSecs?.toLong() ?: 0L,
                        coverUrl = resolvedDownloadCoverUrl(track),
                        codec = stream.badge.ifBlank { null },
                    )
                    val res = downloadManager.downloadTrack(
                        track = input,
                        streamUrl = SonataViewModel.stripRangeQueryParam(stream.url),
                        exportToMusic = liveSettings.usesExternalDownloadStorage(),
                        exportFolderRelativePath = liveSettings.downloadFolderRelativePath,
                        exportTreeUri = liveSettings.downloadFolderTreeUri,
                        collectionId = record.collectionId,
                        wifiOnly = liveSettings.wifiOnlyDownloads,
                        headers = stream.headers.associate { it.name to it.value },
                        verifySelectedCodec = true,
                    )
                    if (res.isSuccess) {
                        upgraded++
                        putCachedStream(track.id, stream)
                        evictPlaybackCaches(track.id)
                        onRefreshOpenDownloadsDetail()
                    } else if (res.exceptionOrNull() is SonataDownloadManager.WifiOnlyNetworkException) {
                        if (manual) abortedMessage = s.wifiOnlyDownloadBlocked
                        break
                    }
                } else {
                    if (dev.sonata.android.data.hasPendingExtensionVerification(extensions)) {
                        if (!manual) break
                    } else if (downloadManager.evaluateNetworkState(liveSettings.wifiOnlyDownloads) == DownloadNetworkState.AVAILABLE) {
                        downloadManager.recordLosslessMiss(record.videoId)
                    }
                }
                checked++
                _losslessUpgradeStatus.update {
                    it.copy(
                        checkedCount = checked,
                        upgradedCount = upgraded,
                    )
                }
            }
        } finally {
            _losslessUpgradeStatus.value = LosslessUpgradeStatus(
                isRunning = false,
                checkedCount = checked,
                totalCandidates = totalCandidates,
                upgradedCount = upgraded,
                lastRunAtMs = System.currentTimeMillis(),
            )
            losslessUpgradeMutex.unlock()
        }
        if (abortedMessage != null) {
            emitDownloadStatus(abortedMessage, abortedMessage)
        } else if (manual && totalCandidates > 0) {
            val doneMsg = if (upgraded > 0) {
                s.updateDownloadsUpgraded(upgraded)
            } else {
                s.updateDownloadsNoFlacFound(checked)
            }
            emitDownloadStatus(doneMsg, doneMsg)
        }
    }

    override fun downloadedRecordToTrack(record: DownloadedTrackRecord): AndroidTrack =
        downloadedRecordToAndroidTrack(record)

    fun downloadedRecordToAndroidTrack(record: DownloadedTrackRecord): AndroidTrack = AndroidTrack(
        id = record.videoId,
        title = record.title,
        artist = record.artist,
        album = record.album.orEmpty(),
        durationSecs = record.durationSecs.takeIf { it > 0L }?.toULong(),
        thumbnailUrl = record.coverUrl,
        liked = record.videoId in likedTrackIdsProvider(),
    )

    internal fun resolvedDownloadCoverUrl(track: AndroidTrack): String? =
        track.thumbnailUrl?.takeIf { it.isNotBlank() }
            ?: resolveYtmFallbackCoverUrl(
                trackId = track.id,
                personalOnlyMode = preferences.state.value.personalOnlyMode,
            )

    suspend fun resolveBestDownloadStream(
        media: MediaStreamGateway,
        extensions: ExtensionsGateway,
        track: AndroidTrack,
        allowOpus: Boolean,
        allowVerificationRecovery: Boolean = true,
    ): AndroidResolvedStream? {
        if (track.id.startsWith("smb:")) {
            SmbClient.parseTrackId(track.id)?.first?.let { serverId ->
                serversProvider().firstOrNull { it.id == serverId }?.let { SmbProfileRegistry.put(it) }
            }
        }
        val stream = dev.sonata.android.data.resolveDownloadStream(
            media, extensions, track, preferences.state.value, signedInProvider(), getCachedStream(track.id), allowOpus,
        ) ?: return recoverDownloadAfterVerification(media, extensions, track, allowVerificationRecovery, allowOpus)
        putCachedStream(track.id, stream)
        return stream
    }

    private suspend fun recoverDownloadAfterVerification(
        media: MediaStreamGateway,
        extensions: ExtensionsGateway,
        track: AndroidTrack,
        allowed: Boolean,
        allowOpus: Boolean,
    ): AndroidResolvedStream? {
        if (!allowed) return null
        val pending = runSuspendCatching { extensions.extensionsPendingVerification(null) }.getOrNull() ?: return null
        val id = pending.extensionId
        val url = pending.authUrl
        if (id.isBlank() || url.isBlank()) return null
        onExtensionVerificationRequired(id, url)
        // Keep the active queue item and its owners while a session is recovered.
        val authenticated = kotlinx.coroutines.withTimeoutOrNull(180_000L) {
            while (true) {
                delay(1_000L)
                val snapshot = runSuspendCatching { extensions.extensionsSnapshot() }.getOrNull() ?: continue
                if (snapshot.installed.any { it.id == id && it.sessionAuthenticated }) return@withTimeoutOrNull true
            }
            @Suppress("UNREACHABLE_CODE")
            false
        } ?: false
        if (!authenticated) return null
        removeCachedStream(track.id)
        return resolveBestDownloadStream(media, extensions, track, allowOpus, allowVerificationRecovery = false)
    }

    private fun needsCompanionVideo(track: AndroidTrack): Boolean =
        preferences.state.value.downloadVideosIfAvailable &&
            !track.id.startsWith("local:") &&
            !isSelfHostedId(track.id) &&
            downloadManager.localVideoFor(track.id) == null

    override fun downloadTrack(track: AndroidTrack, collectionId: String?) {
        if (track.id.isBlank() || isLocalTrackId(track.id)) return
        workerScope.launch {
            val s = stringsProvider()
            val wifiOnly = preferences.state.value.wifiOnlyDownloads
            val ownerKey = collectionId
                ?.takeIf { it.isNotBlank() }
                ?.let(SonataDownloadManager::normalizeCollectionOwnershipId)
                ?.takeIf { it.isNotEmpty() }
                ?: MANUAL_DOWNLOAD_OWNER
            val alreadyHasAudio = !downloadManager.needsAudioDownload(track.id, preferences.state.value.downloadQuality)
            val wantsCompanionVideo = needsCompanionVideo(track)
            if (alreadyHasAudio) {
                if (ownerKey == MANUAL_DOWNLOAD_OWNER) {
                    downloadManager.markManualDownload(track.id)
                } else {
                    downloadManager.attachCollectionMembership(track.id, ownerKey)
                }
                if (!wantsCompanionVideo) {
                    emitDownloadStatus(s.alreadyDownloadedNamed(track.title), s.alreadyDownloadedShort)
                    return@launch
                }
            }
            val res = queueCoordinator.enqueueTracks(
                tracks = listOf(track),
                owner = ownerKey,
                needsAudioPredicate = { downloadManager.needsAudioDownload(it, preferences.state.value.downloadQuality) },
                needsVideoPredicate = ::needsCompanionVideo,
            )
            if (res.newlyQueuedCount > 0) {
                downloadNotifications.onBatchEnqueued(res.newlyQueuedCount)
            }
            if (res.newlyQueuedCount > 0 || res.mergedIntoExistingCount > 0) {
                val netState = downloadManager.evaluateNetworkState(wifiOnly)
                val msg = when {
                    netState == DownloadNetworkState.WAITING_FOR_WIFI -> s.wifiOnlyDownloadBlocked
                    netState == DownloadNetworkState.WAITING_FOR_NETWORK -> s.downloadNotifWaitingNetwork
                    alreadyHasAudio && wantsCompanionVideo -> s.downloadingVideoStatus
                    else -> s.downloadingNamed(track.title)
                }
                emitDownloadStatus(msg, msg)
                ensureWorkerRunning()
            }
        }
    }

    fun toggleCollectionOfflineSync(tracks: List<AndroidTrack>, collectionId: String) {
        val normId = SonataDownloadManager.normalizeCollectionOwnershipId(collectionId)
        if (normId.isEmpty()) return
        if (downloadManager.isCollectionSynced(normId) || queueCoordinator.hasOwner(normId)) {
            unsyncAndCancelCollection(normId)
            return
        }
        if (tracks.isEmpty()) return
        downloadManager.markCollectionSynced(normId)
        scope.launch(ioDispatcher) {
            enqueueCollectionTracks(
                tracks = tracks,
                normId = normId,
                emitIfAlreadyDownloaded = true,
            )
        }
    }

    override fun downloadCollection(tracks: List<AndroidTrack>, collectionId: String) {
        toggleCollectionOfflineSync(tracks, collectionId)
    }

    private fun unsyncAndCancelCollection(normId: String) {
        if (normId == SonataDownloadManager.LIKED_MUSIC_COLLECTION_ID) {
            likedSyncJob?.cancel()
            likedSyncJob = null
            preferences.update { it.copy(autoDownloadLiked = false) }
        }
        downloadManager.unmarkCollectionSynced(normId)
        val cancelRes = queueCoordinator.cancelOwner(normId)
        if (cancelRes.removedPendingCount > 0) {
            downloadNotifications.onRemainingCancelled(cancelRes.removedPendingCount)
        }
        cancelRes.trackIdsToCancelActive.forEach { downloadManager.cancelDownload(it) }
        scope.launch(ioDispatcher) {
            val detachedTrackIds = downloadManager.getTrackIdsSyncedByCollection(normId)
            val removed = downloadManager.detachAllTracksFromCollectionAndPruneOrphans(normId)
            if (removed > 0) {
                detachedTrackIds.forEach { id ->
                    if (!downloadManager.isDownloaded(id)) {
                        evictPlaybackCaches(id)
                    }
                }
                onRefreshOpenDownloadsDetail()
            }
            val msg = stringsProvider().removedPlaylistDownloads(removed)
            emitDownloadStatus(msg, msg)
        }
    }

    override fun onTracksAddedToCollection(collectionId: String, tracks: List<AndroidTrack>) {
        val normId = SonataDownloadManager.normalizeCollectionOwnershipId(collectionId)
        if (normId.isEmpty() || !downloadManager.isCollectionSynced(normId)) return
        val eligible = tracks.filter { !isLocalTrackId(it.id) }.distinctBy { it.id }
        if (eligible.isNotEmpty()) {
            scope.launch(ioDispatcher) {
                enqueueCollectionTracks(
                    tracks = eligible,
                    normId = normId,
                    emitIfAlreadyDownloaded = false,
                )
            }
        }
    }

    override fun onTrackRemovedFromCollection(collectionId: String, trackId: String) {
        val normId = SonataDownloadManager.normalizeCollectionOwnershipId(collectionId)
        if (normId.isEmpty() || trackId.isBlank() || !downloadManager.isCollectionSynced(normId)) return
        val cancelRes = queueCoordinator.removeOwnerFromTrack(trackId, normId)
        if (cancelRes.removedFromPending) {
            downloadNotifications.onRemainingCancelled(1)
        }
        if (cancelRes.shouldCancelActive) {
            downloadManager.cancelDownload(trackId)
        }
        scope.launch(ioDispatcher) {
            if (downloadManager.detachCollectionAndPruneIfOrphaned(trackId, normId)) {
                evictPlaybackCaches(trackId)
                onRefreshOpenDownloadsDetail()
            }
        }
    }

    override fun reconcileSyncedCollection(collectionId: String, currentTracks: List<AndroidTrack>) {
        val normId = SonataDownloadManager.normalizeCollectionOwnershipId(collectionId)
        if (normId.isEmpty() || !downloadManager.isCollectionSynced(normId)) return
        val eligible = currentTracks.filter { !isLocalTrackId(it.id) }.distinctBy { it.id }
        scope.launch(ioDispatcher) {
            val currentIdSet = eligible.mapTo(HashSet()) { it.id }
            val trackedIds = downloadManager.getTrackIdsSyncedByCollection(normId)
            var prunedAny = false
            for (id in trackedIds) {
                if (id !in currentIdSet &&
                    downloadManager.detachCollectionAndPruneIfOrphaned(id, normId)
                ) {
                    evictPlaybackCaches(id)
                    prunedAny = true
                }
            }
            if (prunedAny) {
                onRefreshOpenDownloadsDetail()
            }
            if (eligible.isNotEmpty()) {
                enqueueCollectionTracks(
                    tracks = eligible,
                    normId = normId,
                    emitIfAlreadyDownloaded = false,
                )
            }
        }
    }

    fun onAutoDownloadLikedDisabled() {
        likedSyncJob?.cancel()
        likedSyncJob = null
        downloadManager.unmarkCollectionSynced(SonataDownloadManager.LIKED_MUSIC_COLLECTION_ID)
        val cancelRes = queueCoordinator.cancelOwner(SonataDownloadManager.LIKED_MUSIC_COLLECTION_ID)
        if (cancelRes.removedPendingCount > 0) {
            downloadNotifications.onRemainingCancelled(cancelRes.removedPendingCount)
        }
        cancelRes.trackIdsToCancelActive.forEach { downloadManager.cancelDownload(it) }
    }

    override fun syncLikedMusicAutoDownloads(
        likedTracks: List<AndroidTrack>,
        pruneRemoved: Boolean,
    ) {
        likedSyncJob?.cancel()
        downloadManager.markCollectionSynced(SonataDownloadManager.LIKED_MUSIC_COLLECTION_ID)
        likedSyncJob = scope.launch(ioDispatcher) {
            if (!downloadManager.isCollectionSynced(SonataDownloadManager.LIKED_MUSIC_COLLECTION_ID)) {
                return@launch
            }
            if (pruneRemoved) {
                val likedIdSet = likedTracks.mapTo(HashSet()) { it.id }
                val trackedLikedIds = downloadManager.getTrackIdsSyncedByCollection(
                    SonataDownloadManager.LIKED_MUSIC_COLLECTION_ID,
                )
                var prunedAny = false
                for (id in trackedLikedIds) {
                    if (id !in likedIdSet &&
                        downloadManager.detachCollectionAndPruneIfOrphaned(
                            id,
                            SonataDownloadManager.LIKED_MUSIC_COLLECTION_ID,
                        )
                    ) {
                        evictPlaybackCaches(id)
                        prunedAny = true
                    }
                }
                if (prunedAny) {
                    onRefreshOpenDownloadsDetail()
                }
            }
            val eligible = likedTracks.filter { !isLocalTrackId(it.id) }.distinctBy { it.id }
            if (eligible.isNotEmpty()) {
                enqueueCollectionTracks(
                    tracks = eligible,
                    normId = SonataDownloadManager.LIKED_MUSIC_COLLECTION_ID,
                    emitIfAlreadyDownloaded = false,
                )
            }
        }
    }

    override fun detachLikedTrackAndPruneIfOrphaned(trackId: String) {
        if (trackId.isBlank()) return
        val cancelRes = queueCoordinator.removeOwnerFromTrack(
            trackId,
            SonataDownloadManager.LIKED_MUSIC_COLLECTION_ID,
        )
        if (cancelRes.removedFromPending) {
            downloadNotifications.onRemainingCancelled(1)
        }
        if (cancelRes.shouldCancelActive) {
            downloadManager.cancelDownload(trackId)
        }
        scope.launch(ioDispatcher) {
            if (downloadManager.detachCollectionAndPruneIfOrphaned(
                    trackId,
                    SonataDownloadManager.LIKED_MUSIC_COLLECTION_ID,
                )
            ) {
                evictPlaybackCaches(trackId)
                onRefreshOpenDownloadsDetail()
            }
        }
    }

    private fun enqueueCollectionTracks(
        tracks: List<AndroidTrack>,
        normId: String,
        emitIfAlreadyDownloaded: Boolean,
    ) {
        if (tracks.isEmpty() || normId.isEmpty()) return
        if (!downloadManager.isCollectionSynced(normId)) return
        val s = stringsProvider()
        val unique = tracks
            .filter { it.id.isNotBlank() && !isLocalTrackId(it.id) }
            .distinctBy { it.id }
        if (unique.isEmpty()) return

        unique.filter { downloadManager.isDownloaded(it.id) }.forEach { existing ->
            downloadManager.attachCollectionMembership(existing.id, normId)
        }

        val hasMissing = unique.any { downloadManager.needsAudioDownload(it.id, preferences.state.value.downloadQuality) || needsCompanionVideo(it) }
        if (!hasMissing) {
            if (emitIfAlreadyDownloaded) {
                emitDownloadStatus(s.allTracksAlreadyDownloaded(unique.size), s.allTracksAlreadyDownloadedShort)
            }
            return
        }

        val wifiOnly = preferences.state.value.wifiOnlyDownloads
        val res = queueCoordinator.enqueueTracks(
            tracks = unique,
            owner = normId,
            needsAudioPredicate = { downloadManager.needsAudioDownload(it, preferences.state.value.downloadQuality) },
            needsVideoPredicate = ::needsCompanionVideo,
        )
        if (res.newlyQueuedCount == 0 && res.mergedIntoExistingCount == 0) {
            if (emitIfAlreadyDownloaded) {
                emitDownloadStatus(s.allTracksAlreadyDownloaded(unique.size), s.allTracksAlreadyDownloadedShort)
            }
            return
        }
        if (res.newlyQueuedCount > 0) {
            downloadNotifications.onBatchEnqueued(res.newlyQueuedCount)
        }
        val netState = downloadManager.evaluateNetworkState(wifiOnly)
        if (netState == DownloadNetworkState.WAITING_FOR_WIFI) {
            emitDownloadStatus(s.wifiOnlyDownloadBlocked, s.wifiOnlyDownloadBlocked)
        } else if (netState == DownloadNetworkState.WAITING_FOR_NETWORK) {
            emitDownloadStatus(s.downloadNotifWaitingNetwork, s.downloadNotifWaitingNetwork)
        } else if (emitIfAlreadyDownloaded) {
            val batchMsg = s.downloadingTracksCount(res.newlyQueuedCount + res.mergedIntoExistingCount)
            emitDownloadStatus(batchMsg, batchMsg)
        }
        ensureWorkerRunning()
    }

    private fun ensureWorkerRunning() {
        if (queueCoordinator.totalQueuedCount() == 0) return
        synchronized(workerLock) {
            if (workerJob?.isActive == true) return
            workerJob = workerScope.launch {
                runQueueWorker()
            }
        }
    }

    private fun registerConnectivityCallback(): ConnectivityManager.NetworkCallback? {
        val cm = application.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return null
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: android.net.Network) {
                networkStateSignal.value = downloadManager.evaluateNetworkState(
                    preferences.state.value.wifiOnlyDownloads,
                )
            }

            override fun onLost(network: android.net.Network) {
                networkStateSignal.value = downloadManager.evaluateNetworkState(
                    preferences.state.value.wifiOnlyDownloads,
                )
            }

            override fun onCapabilitiesChanged(
                network: android.net.Network,
                networkCapabilities: NetworkCapabilities,
            ) {
                networkStateSignal.value = downloadManager.evaluateNetworkState(
                    preferences.state.value.wifiOnlyDownloads,
                )
            }
        }
        return runCatching {
            cm.registerDefaultNetworkCallback(callback)
            callback
        }.getOrNull()
    }

    private fun unregisterConnectivityCallback(callback: ConnectivityManager.NetworkCallback?) {
        if (callback == null) return
        val cm = application.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return
        dev.sonata.android.data.runCatchingUnit { cm.unregisterNetworkCallback(callback) }
    }

    private suspend fun awaitAllowedNetwork(): Boolean {
        while (currentCoroutineContext().isActive) {
            if (queueCoordinator.totalQueuedCount() == 0) {
                return false
            }
            val wifiOnly = preferences.state.value.wifiOnlyDownloads
            val state = downloadManager.evaluateNetworkState(wifiOnly)
            if (state == DownloadNetworkState.AVAILABLE) {
                downloadNotifications.onResumedFromNetwork()
                DownloadResumeScheduler.cancel(application)
                return true
            }
            DownloadForegroundService.updateWakeLock(application, active = false)
            downloadNotifications.onPausedForNetwork(state)
            DownloadResumeScheduler.schedule(application, wifiOnly)
            combine(
                networkStateSignal,
                preferences.state.map { it.wifiOnlyDownloads }.distinctUntilChanged(),
                queueCoordinator.queuedTrackIds,
            ) { _, prefWifiOnly, _ ->
                downloadManager.evaluateNetworkState(prefWifiOnly) to queueCoordinator.totalQueuedCount()
            }.first { (netState, remaining) ->
                netState == DownloadNetworkState.AVAILABLE || remaining == 0
            }
        }
        return false
    }

    private suspend fun resolveMediaWithRetry(): MediaStreamGateway? {
        repeat(3) { attempt ->
            mediaProvider()?.let { return it }
            if (attempt < 2) delay(1_000L)
        }
        return null
    }

    private suspend fun runQueueWorker() {
        DownloadForegroundService.start(application)
        val netCallback = registerConnectivityCallback()
        val retryCounts = HashMap<String, Int>()
        val losslessTransfers = HashSet<String>()
        var stopServiceOnExit = false
        try {
            while (currentCoroutineContext().isActive) {
                if (!awaitAllowedNetwork()) break
                val item = queueCoordinator.pollNext() ?: break
                val track = item.track
                val wifiOnly = preferences.state.value.wifiOnlyDownloads
                if (downloadManager.evaluateNetworkState(wifiOnly) != DownloadNetworkState.AVAILABLE) {
                    queueCoordinator.requeueActiveAtFront(track.id)
                    continue
                }
                val media = resolveMediaWithRetry()
                val extensions = extensionsProvider()
                if (media == null || extensions == null) {
                    queueCoordinator.requeueActiveAtFront(track.id)
                    val msg = engineUnavailableMessage()
                    emitDownloadStatus(msg, msg)
                    stopServiceOnExit = true
                    break
                }

                DownloadForegroundService.updateWakeLock(application, active = true)
                val s = stringsProvider()
                val exportExternal = preferences.state.value.usesExternalDownloadStorage()
                val alreadyHasAudio = downloadManager.isDownloaded(track.id)
                val initialCollectionId = item.owners.firstOrNull {
                    it != MANUAL_DOWNLOAD_OWNER && downloadManager.isCollectionSynced(it)
                }
                val needsAudio = downloadManager.needsAudioDownload(track.id, preferences.state.value.downloadQuality)
                var audioReady = alreadyHasAudio
                var trackCompleted = false
                var blockedByWifi = false
                var requeuedForRetryOrNetwork = false

                try {
                    if (needsAudio) {
                        val stream = resolveBestDownloadStream(
                            media, extensions, track, allowOpus = !alreadyHasAudio && track.id !in losslessTransfers,
                        )
                        if (stream != null) {
                            if (DownloadQualityPolicy.accepts(DownloadQualityTier.LOSSLESS_FLAC, stream.badge)) {
                                losslessTransfers.add(track.id)
                            }
                            val input = DownloadedTrackInput(
                                videoId = track.id,
                                title = track.title,
                                artist = track.artist,
                                album = track.album.ifBlank { null },
                                durationSecs = track.durationSecs?.toLong() ?: 0L,
                                coverUrl = resolvedDownloadCoverUrl(track),
                                codec = stream.badge.ifBlank { null },
                            )
                            var res = downloadManager.downloadTrack(
                                track = input,
                                streamUrl = SonataViewModel.stripRangeQueryParam(stream.url),
                                exportToMusic = exportExternal,
                                exportFolderRelativePath = preferences.state.value.downloadFolderRelativePath,
                                exportTreeUri = preferences.state.value.downloadFolderTreeUri,
                                collectionId = initialCollectionId,
                                wifiOnly = wifiOnly,
                                headers = stream.headers.associate { it.name to it.value },
                                verifySelectedCodec = preferences.state.value.downloadQuality == DownloadQualityTier.LOSSLESS_FLAC,
                            )
                            val firstErr = res.exceptionOrNull()
                            if (firstErr is SonataDownloadManager.WifiOnlyNetworkException) {
                                blockedByWifi = true
                            } else if (res.isFailure &&
                                firstErr !is SonataDownloadManager.DownloadAlreadyInProgressException &&
                                !track.id.startsWith("jiosaavn:") &&
                                !isSelfHostedId(track.id)
                            ) {
                                val recovered = dev.sonata.android.data.recoverDownloadStream(
                                    media, extensions, track, preferences.state.value, signedInProvider(), stream,
                                )
                                if (recovered != null) {
                                    if (DownloadQualityPolicy.accepts(DownloadQualityTier.LOSSLESS_FLAC, recovered.badge)) {
                                        losslessTransfers.add(track.id)
                                    }
                                    putCachedStream(track.id, recovered)
                                    res = downloadManager.downloadTrack(
                                        track = input.copy(codec = recovered.badge.ifBlank { input.codec }),
                                        streamUrl = SonataViewModel.stripRangeQueryParam(recovered.url),
                                        exportToMusic = exportExternal,
                                        exportFolderRelativePath = preferences.state.value.downloadFolderRelativePath,
                                        exportTreeUri = preferences.state.value.downloadFolderTreeUri,
                                        collectionId = initialCollectionId,
                                        wifiOnly = wifiOnly,
                                        headers = recovered.headers.associate { it.name to it.value },
                                        verifySelectedCodec = preferences.state.value.downloadQuality == DownloadQualityTier.LOSSLESS_FLAC,
                                    )
                                }
                                if (res.exceptionOrNull() is SonataDownloadManager.WifiOnlyNetworkException) {
                                    blockedByWifi = true
                                }
                            }
                            if (res.isSuccess) {
                                audioReady = true
                                trackCompleted = true
                                retryCounts.remove(track.id)
                            } else if (!blockedByWifi) {
                                val err = res.exceptionOrNull()
                                val liveWifiOnly = preferences.state.value.wifiOnlyDownloads
                                val postNet = downloadManager.evaluateNetworkState(liveWifiOnly)
                                if (postNet != DownloadNetworkState.AVAILABLE) {
                                    requeuedForRetryOrNetwork = queueCoordinator.requeueActiveAtFront(track.id)
                                } else {
                                    val attempt = (retryCounts[track.id] ?: 0) + 1
                                    if (attempt <= MAX_TRANSIENT_RETRIES) {
                                        retryCounts[track.id] = attempt
                                        removeCachedStream(track.id)
                                        // On the last retry of a fresh download, permit YouTube Music fallback
                                        // if the lossless transfer itself keeps failing.
                                        if (attempt == MAX_TRANSIENT_RETRIES && !alreadyHasAudio) {
                                            losslessTransfers.remove(track.id)
                                        }
                                        requeuedForRetryOrNetwork = queueCoordinator.requeueActiveAtFront(track.id)
                                        if (requeuedForRetryOrNetwork) {
                                            delay(attempt * RETRY_BACKOFF_BASE_MS)
                                        }
                                    } else {
                                        retryCounts.remove(track.id)
                                        Log.w("SonataDownload", "downloadTrack failed id=${track.id}: ${err?.message}")
                                        if (item.owners.size == 1 && MANUAL_DOWNLOAD_OWNER in item.owners) {
                                            emitDownloadStatus(
                                                s.downloadFailedNamed(err?.message.orEmpty()),
                                                s.downloadFailedShort,
                                            )
                                        }
                                    }
                                }
                            }
                        } else if (!alreadyHasAudio) {
                            val liveWifiOnly = preferences.state.value.wifiOnlyDownloads
                            val postNet = downloadManager.evaluateNetworkState(liveWifiOnly)
                            if (postNet != DownloadNetworkState.AVAILABLE) {
                                requeuedForRetryOrNetwork = queueCoordinator.requeueActiveAtFront(track.id)
                            } else {
                                val attempt = (retryCounts[track.id] ?: 0) + 1
                                if (attempt <= MAX_TRANSIENT_RETRIES) {
                                    retryCounts[track.id] = attempt
                                    removeCachedStream(track.id)
                                    requeuedForRetryOrNetwork = queueCoordinator.requeueActiveAtFront(track.id)
                                    if (requeuedForRetryOrNetwork) {
                                        delay(attempt * RETRY_BACKOFF_BASE_MS)
                                    }
                                } else {
                                    retryCounts.remove(track.id)
                                    if (item.owners.size == 1 && MANUAL_DOWNLOAD_OWNER in item.owners) {
                                        emitDownloadStatus(s.downloadFailedStreamUnavailable, s.downloadFailedShort)
                                    }
                                }
                            }
                        }
                    }

                    if (!blockedByWifi &&
                        !requeuedForRetryOrNetwork &&
                        audioReady &&
                        item.needsCompanionVideo &&
                        needsCompanionVideo(track)
                    ) {
                        val videoOk = downloadCompanionMusicVideoIfEnabled(media, track, wifiOnly)
                        if (!needsAudio && alreadyHasAudio && videoOk) {
                            trackCompleted = true
                        }
                    }
                } finally {
                    if (blockedByWifi) {
                        queueCoordinator.requeueActiveAtFront(track.id)
                        emitDownloadStatus(s.wifiOnlyDownloadBlocked, s.wifiOnlyDownloadBlocked)
                    } else if (!requeuedForRetryOrNetwork) {
                        losslessTransfers.remove(track.id)
                        val finalOwners = queueCoordinator.completeActive(track.id)
                        if (audioReady) {
                            retryCounts.remove(track.id)
                            if (MANUAL_DOWNLOAD_OWNER in finalOwners) {
                                downloadManager.markManualDownload(track.id)
                            }
                            finalOwners
                                .filter { it != MANUAL_DOWNLOAD_OWNER && downloadManager.isCollectionSynced(it) }
                                .forEach { ownerCol ->
                                    downloadManager.attachCollectionMembership(track.id, ownerCol)
                                }
                            if (initialCollectionId != null &&
                                (initialCollectionId !in finalOwners || !downloadManager.isCollectionSynced(initialCollectionId))
                            ) {
                                if (downloadManager.detachCollectionAndPruneIfOrphaned(track.id, initialCollectionId)) {
                                    evictPlaybackCaches(track.id)
                                }
                            }
                            val validFinalOwners = finalOwners.filter {
                                it == MANUAL_DOWNLOAD_OWNER || downloadManager.isCollectionSynced(it)
                            }
                            if (!alreadyHasAudio && validFinalOwners.isEmpty()) {
                                downloadManager.removeDownload(track.id)
                                evictPlaybackCaches(track.id)
                            } else if (validFinalOwners.size == 1 && MANUAL_DOWNLOAD_OWNER in validFinalOwners && trackCompleted) {
                                val doneMsg = s.downloadedNamed(track.title)
                                emitDownloadStatus(doneMsg, doneMsg)
                            }
                            onRefreshOpenDownloadsDetail()
                            if (trackCompleted) {
                                downloadNotifications.onTrackCompleted()
                            } else if (validFinalOwners.isEmpty() || (needsAudio && alreadyHasAudio)) {
                                downloadNotifications.onRemainingCancelled(1)
                            } else if (needsAudio && !alreadyHasAudio) {
                                downloadNotifications.onTrackFailed()
                            } else {
                                downloadNotifications.onTrackCompleted()
                            }
                        } else {
                            if (finalOwners.isEmpty()) {
                                downloadNotifications.onRemainingCancelled(1)
                            } else {
                                downloadNotifications.onTrackFailed()
                            }
                        }
                    }
                }
            }
        } finally {
            unregisterConnectivityCallback(netCallback)
            DownloadForegroundService.updateWakeLock(application, active = false)
            synchronized(workerLock) {
                workerJob = null
            }
            if (queueCoordinator.totalQueuedCount() > 0 && workerScope.isActive && !stopServiceOnExit) {
                ensureWorkerRunning()
            } else if (queueCoordinator.totalQueuedCount() > 0 && workerScope.isActive) {
                // Only stop service if we intentionally broke out (e.g. engine unavailable); otherwise keep running.
                DownloadForegroundService.stop(application)
                downloadNotifications.onQueueIdle()
            } else {
                DownloadResumeScheduler.cancel(application)
                DownloadForegroundService.stop(application)
                downloadNotifications.onQueueIdle()
            }
        }
    }

    private fun evictPlaybackCaches(videoId: String) {
        val cached = removeCachedStream(videoId)
        PlaybackService.evictCacheKey(videoId)
        val rawCacheKey = activeCacheKeyRemover(videoId)
        if (rawCacheKey != null) {
            PlaybackService.evictCacheKey(rawCacheKey)
        }
        if (cached != null && cached.badge.isNotBlank()) {
            PlaybackService.evictCacheKey("$videoId:${cached.badge}")
        }
        val activeBadge = activeTrackBadgeProvider(videoId)
        if (!activeBadge.isNullOrBlank()) {
            PlaybackService.evictCacheKey("$videoId:$activeBadge")
        }
    }

    suspend fun downloadCompanionMusicVideoIfEnabled(
        media: MediaStreamGateway,
        track: AndroidTrack,
        wifiOnly: Boolean,
    ): Boolean {
        if (!preferences.state.value.downloadVideosIfAvailable || track.id.isBlank() || track.id.startsWith("local:")) {
            return false
        }
        if (downloadManager.localVideoFor(track.id) != null) return true
        return try {
            val cachedCandidate = getCachedVideoCandidate(track.id)
            val candidate = cachedCandidate
                ?: runSuspendCatching { media.resolveMusicVideoCandidate(track) }
                    .getOrNull()
                    ?.also { fetched -> putCachedVideoCandidate(track.id, fetched) }
                ?: return false

            val resolved = resolveOrFetchMusicVideo(candidate.videoId) ?: return false
            if (resolved.qualities.isEmpty()) return false
            val targetPref = preferences.state.value.videoDownloadQuality.toVideoQualityPreference()
            val selected = SonataViewModel.selectVideoQualityStream(
                qualities = resolved.qualities,
                preference = targetPref,
            ) ?: return false

            val input = DownloadedTrackInput(
                videoId = track.id,
                title = track.title,
                artist = track.artist,
                album = track.album.ifBlank { null },
                durationSecs = track.durationSecs?.toLong() ?: 0L,
                coverUrl = resolvedDownloadCoverUrl(track),
                codec = resolved.audioBadge.ifBlank { null },
            )
            val result = downloadManager.downloadCompanionVideo(
                track = input,
                videoUrl = selected.videoUrl,
                videoMimeHint = selected.mimeType.ifBlank { null },
                audioUrl = if (selected.isMuxed) null else resolved.audioUrl,
                qualityLabel = selected.qualityLabel.ifBlank { "${selected.height}p" },
                qualityHeight = selected.height.toInt(),
                syncSegments = candidate.syncSegments,
                wifiOnly = wifiOnly,
            )
            result.isSuccess
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Log.w("SonataDownload", "Companion video download skipped id=${track.id}: ${t.message}")
            false
        }
    }

    fun cancelDownload(videoId: String) {
        val cancelRes = queueCoordinator.cancelTrack(videoId)
        if (cancelRes.removedFromPending) {
            downloadNotifications.onRemainingCancelled(1)
        }
        downloadManager.cancelDownload(videoId)
    }

    fun removeDownload(videoId: String) {
        cancelDownload(videoId)
        scope.launch(ioDispatcher) {
            evictPlaybackCaches(videoId)
            downloadManager.removeDownload(videoId)
            onRefreshOpenDownloadsDetail()
        }
    }

    fun clearAllDownloads() {
        likedSyncJob?.cancel()
        likedSyncJob = null
        synchronized(workerLock) {
            workerJob?.cancel()
            workerJob = null
        }
        queueCoordinator.cancelAll()
        DownloadResumeScheduler.cancel(application)
        DownloadForegroundService.stop(application)
        downloadNotifications.onAllCancelled()
        workerScope.launch {
            downloadManager.clearAllDownloads()
            onRefreshOpenDownloadsDetail()
            statusEmitter(stringsProvider().downloadsClearedStatus)
        }
    }

    fun playDownloadedTrack(record: DownloadedTrackRecord) {
        val queue = downloads.value.map { downloadedRecordToAndroidTrack(it) }
        val target = queue.firstOrNull { it.id == record.videoId } ?: downloadedRecordToAndroidTrack(record)
        onPlayTracks(target, queue.ifEmpty { listOf(target) })
    }

    override fun triggerSmartOfflineSync(manual: Boolean) {
        scope.launch(ioDispatcher) {
            if (mediaProvider() == null) {
                if (manual) statusEmitter(engineUnavailableMessage())
                return@launch
            }
            SmartOfflineSyncCoordinator.runSync(application, manual = manual)
        }
    }

    fun cancelSmartOfflineSync() {
        SmartOfflineSyncCoordinator.cancel()
    }

    fun queryDownloadStorageStats(): SonataDownloadManager.DownloadStorageStats {
        val state = preferences.state.value
        return downloadManager.queryStorageStats(
            location = state.downloadStorageLocation,
            relativePath = state.downloadFolderRelativePath,
        )
    }

    fun moveDownloadsToSelectedFolder(
        location: DownloadStorageLocation,
        treeUri: String,
        relativePath: String,
    ) {
        scope.launch(ioDispatcher) {
            val lang = preferences.state.value.appLanguage
            val isTr = lang == dev.sonata.android.data.AppLanguage.TURKISH ||
                (lang == dev.sonata.android.data.AppLanguage.SYSTEM &&
                    java.util.Locale.getDefault().language.startsWith("tr", ignoreCase = true))
            val isRu = lang == dev.sonata.android.data.AppLanguage.RUSSIAN ||
                (lang == dev.sonata.android.data.AppLanguage.SYSTEM &&
                    java.util.Locale.getDefault().language.startsWith("ru", ignoreCase = true))
            val existingCount = downloadManager.downloads.value.size
            if (existingCount > 0) {
                val startMsg = when {
                    isTr -> "İndirilen şarkılar taşınıyor..."
                    isRu -> "Перенос загруженных треков..."
                    else -> "Moving downloaded tracks..."
                }
                statusEmitter(startMsg)
            }
            val result = downloadManager.migrateDownloadsToFolder(
                exportToMusic = location == DownloadStorageLocation.EXTERNAL,
                exportFolderRelativePath = relativePath,
                exportTreeUri = treeUri.takeIf { location == DownloadStorageLocation.EXTERNAL && it.isNotBlank() },
            )
            onRefreshOpenDownloadsDetail()
            val targetLabel = relativePath.ifBlank { stringsProvider().storageLocationInternal }
            val summary = when {
                result.movedCount == 0 && result.failedCount == 0 -> when {
                    isTr -> "İndirme klasörü ayarlandı: $targetLabel"
                    isRu -> "Папка загрузок выбрана: $targetLabel"
                    else -> "Download folder set: $targetLabel"
                }
                result.failedCount > 0 -> when {
                    isTr -> "${result.movedCount} şarkı taşındı, ${result.failedCount} başarısız"
                    isRu -> "Перенесено: ${result.movedCount}, ошибок: ${result.failedCount}"
                    else -> "Moved ${result.movedCount} tracks, ${result.failedCount} failed"
                }
                else -> when {
                    isTr -> "${result.movedCount} şarkı yeni klasöre taşındı"
                    isRu -> "Перенесено треков: ${result.movedCount}"
                    else -> "Moved ${result.movedCount} tracks to the selected folder"
                }
            }
            statusEmitter(summary)
        }
    }

    fun queryPageCacheBytes(): Long =
        PageCacheStore.getInstance(application).totalDiskBytes()

    @OptIn(UnstableApi::class)
    fun removeTrackFromCache(videoId: String) {
        if (videoId.isBlank()) return
        scope.launch(ioDispatcher) {
            evictPlaybackCaches(videoId)
            downloadManager.removeDownload(videoId)
            onRefreshOpenDownloadsDetail()
            statusEmitter(stringsProvider().removedFromCacheStatus)
        }
    }

    @OptIn(UnstableApi::class)
    fun clearMediaCache() {
        scope.launch(ioDispatcher) {
            val media = mediaProvider()
            clearStreamCache()
            clearLyricsCacheState()
            dev.sonata.android.data.runCatchingUnit { PlaybackService.clearMediaCache(application) }
            dev.sonata.android.data.runCatchingUnit { dev.sonata.android.ui.player.CanvasCache.clear(application) }
            dev.sonata.android.data.CanvasResolver.clearCache()
            dev.sonata.android.data.runCatchingUnit { PageCacheStore.getInstance(application).clearAll() }
            HomeFeedSwrCache.clearLegacySwrFiles(application.cacheDir)
            if (media != null) {
                runSuspendCatching { media.clearLyricsCache() }
            }
            statusEmitter(stringsProvider().mediaCacheClearedStatus)
        }
    }

    fun clearImageCache() {
        scope.launch(ioDispatcher) {
            dev.sonata.android.data.runCatchingUnit {
                val loader = coil3.SingletonImageLoader.get(application)
                loader.memoryCache?.clear()
                loader.diskCache?.clear()
            }
            dev.sonata.android.data.CanvasResolver.clearCache()
            statusEmitter(stringsProvider().imageCacheClearedStatus)
        }
    }

    private fun emitDownloadStatus(status: String, shortStatus: String) {
        statusEmitter(status)
        addToPlaylistStatusEmitter(shortStatus)
    }

    private companion object {
        const val MAX_TRANSIENT_RETRIES = 3
        const val RETRY_BACKOFF_BASE_MS = 2_500L
        const val LOSSLESS_UPGRADE_INTERVAL_MS = 30L * 60L * 1_000L
    }
}
