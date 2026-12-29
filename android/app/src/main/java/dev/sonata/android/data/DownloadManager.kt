package dev.sonata.android.data

import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Environment
import android.os.StatFs
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.compose.runtime.Immutable
import dev.sonata.android.ui.i18n.EnglishSonataStrings
import dev.sonata.android.ui.i18n.SonataStrings
import dev.sonata.android.ui.i18n.resolveAppSonataStrings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import uniffi.sonata_android.AndroidMusicVideoSyncSegment
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.URL
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

enum class DownloadNetworkState {
    AVAILABLE,
    WAITING_FOR_WIFI,
    WAITING_FOR_NETWORK,
}

@Immutable
data class DownloadedTrackInput(
    val videoId: String,
    val title: String,
    val artist: String,
    val album: String? = null,
    val durationSecs: Long = 0L,
    val coverUrl: String? = null,
    val codec: String? = null,
)

@Immutable
data class OfflineVideoMedia(
    val videoUri: String,
    val audioUri: String?,
    val qualityLabel: String,
    val qualityHeight: Int,
    val syncSegments: List<AndroidMusicVideoSyncSegment> = emptyList(),
)

@Immutable
data class DownloadedTrackRecord(
    val videoId: String,
    val title: String,
    val artist: String,
    val album: String?,
    val durationSecs: Long,
    val coverUrl: String?,
    val localUri: String,
    val fileSizeBytes: Long,
    val downloadedAtMs: Long,
    val codec: String?,
    val collectionId: String? = null,
    val manualDownload: Boolean = false,
    val syncedCollectionIds: Set<String> = emptySet(),
    val localVideoUri: String? = null,
    val localVideoAudioUri: String? = null,
    val videoQualityLabel: String? = null,
    val videoQualityHeight: Int = 0,
    val videoFileSizeBytes: Long = 0L,
    val videoSyncSegments: List<AndroidMusicVideoSyncSegment> = emptyList(),
    val losslessMissCount: Int = 0,
    val lastLosslessCheckAtMs: Long = 0L,
) {
    val totalSizeBytes: Long
        get() = fileSizeBytes + videoFileSizeBytes

    val hasOfflineVideo: Boolean
        get() = !localVideoUri.isNullOrBlank()
}

@Immutable
data class ActiveDownload(
    val videoId: String,
    val title: String,
    val artist: String,
    val coverUrl: String?,
    val progress: Float,
    val status: String,
)

/**
 * Manages permanent offline track downloads for Sonata Android.
 *
 * Downloads progressive streams in bounded 1 MiB HTTP Range chunks with client-matched
 * googlevideo headers, writes atomically via `.part` files (private storage) or MediaStore
 * `IS_PENDING` rows (`Music/Sonata` on API 29+), and persists an index in SharedPreferences.
 */
class SonataDownloadManager(private val context: Context) {

    private val appContext = context.applicationContext
    private val prefs: SharedPreferences by lazy {
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }
    private val indexLock = Any()
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile
    private var recordsLoaded = false
    private val cancelFlags = ConcurrentHashMap<String, AtomicBoolean>()
    private val activeDownloadKeys: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private fun currentStrings(): SonataStrings = resolveAppSonataStrings(appContext)

    internal fun tryAcquireDownloadSlot(slotKey: String): Boolean = activeDownloadKeys.add(slotKey)

    internal fun releaseDownloadSlot(slotKey: String) {
        activeDownloadKeys.remove(slotKey)
    }

    fun close() {
        ioScope.cancel()
    }

    private val _downloads = MutableStateFlow<List<DownloadedTrackRecord>>(emptyList())
    val downloads: StateFlow<List<DownloadedTrackRecord>> = _downloads.asStateFlow()

    private val _activeDownloads = MutableStateFlow<Map<String, ActiveDownload>>(emptyMap())
    val activeDownloads: StateFlow<Map<String, ActiveDownload>> = _activeDownloads.asStateFlow()

    private val losslessChecks = ConcurrentHashMap<Pair<String, Long>, Boolean>()
    private val _totalBytes = MutableStateFlow(0L)
    val totalBytes: StateFlow<Long> = _totalBytes.asStateFlow()

    private val _syncedCollectionIds = MutableStateFlow<Set<String>>(emptySet())
    val syncedCollectionIds: StateFlow<Set<String>> = _syncedCollectionIds.asStateFlow()

    init {
        ioScope.launch {
            ensureLoaded()
        }
    }

    private fun ensureLoaded() {
        if (recordsLoaded) return
        // Read SharedPreferences and parse JSON outside indexLock to prevent main-thread contention.
        val loaded = loadPersistedRecords()
        val totalBytes = loaded.sumOf { it.totalSizeBytes }
        val (syncedIds, needsSeedPersist) = parsePersistedSyncedCollections(loaded)
        synchronized(indexLock) {
            if (recordsLoaded) return
            _downloads.value = loaded
            _totalBytes.value = totalBytes
            if (needsSeedPersist && syncedIds.isNotEmpty()) {
                persistSyncedCollectionsLocked(syncedIds)
            } else {
                _syncedCollectionIds.value = syncedIds
            }
            recordsLoaded = true
        }
    }

    private fun ensureLoadedLocked() {
        if (recordsLoaded) return
        val loaded = loadPersistedRecords()
        _downloads.value = loaded
        _totalBytes.value = loaded.sumOf { it.totalSizeBytes }
        _syncedCollectionIds.value = loadPersistedSyncedCollectionsLocked(loaded)
        recordsLoaded = true
    }

    /** Indicates a download was blocked because Wi-Fi only mode is enabled on a metered network. */
    class WifiOnlyNetworkException : IOException("Wi-Fi only downloads enabled")

    /** Indicates a download for the same track slot is already running concurrently. */
    class DownloadAlreadyInProgressException(videoId: String) :
        IllegalStateException("Download already in progress for $videoId")

    fun isOnMeteredNetwork(): Boolean {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        return runCatching { cm.isActiveNetworkMetered }.getOrDefault(false)
    }

    fun evaluateNetworkState(wifiOnly: Boolean): DownloadNetworkState {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return DownloadNetworkState.AVAILABLE
        val activeNetwork = cm.activeNetwork ?: return DownloadNetworkState.WAITING_FOR_NETWORK
        val caps = cm.getNetworkCapabilities(activeNetwork)
            ?: return DownloadNetworkState.WAITING_FOR_NETWORK
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
            return DownloadNetworkState.WAITING_FOR_NETWORK
        }
        if (wifiOnly && (cm.isActiveNetworkMetered || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))) {
            return DownloadNetworkState.WAITING_FOR_WIFI
        }
        return DownloadNetworkState.AVAILABLE
    }

    fun isDownloaded(videoId: String): Boolean = localUriFor(videoId) != null

    /**
     * Called by download workers and collection sync on an I/O dispatcher.
     *
     * Returns true only when the track does not yet have an offline audio file on disk.
     * Upgrading already-downloaded lossy tracks (e.g. Opus -> FLAC) is handled separately by
     * [dev.sonata.android.viewmodel.DownloadsController.scanAndUpgradeLossyDownloads] with a
     * persisted miss cap and cooldown so collection syncs and app launches never re-queue
     * existing downloads or spin up an endless "Downloading..." notification.
     */
    internal fun needsAudioDownload(
        videoId: String,
        @Suppress("UNUSED_PARAMETER") quality: DownloadQualityTier,
    ): Boolean = !isDownloaded(videoId)

    /** Records a failed FLAC lookup for an offline lossy track so auto-upgrades back off and stop. */
    internal fun recordLosslessMiss(videoId: String, nowMs: Long = System.currentTimeMillis()) {
        if (videoId.isBlank()) return
        synchronized(indexLock) {
            ensureLoadedLocked()
            val current = _downloads.value
            if (current.none { it.videoId == videoId }) return
            val updated = current.map { rec ->
                if (rec.videoId == videoId) {
                    rec.copy(
                        losslessMissCount = rec.losslessMissCount + 1,
                        lastLosslessCheckAtMs = nowMs,
                    )
                } else {
                    rec
                }
            }
            persistAndPublishLocked(updated)
        }
    }

    /** Clears persisted FLAC miss counters after an extension session is newly authenticated. */
    internal fun resetLosslessMissHistory() {
        synchronized(indexLock) {
            ensureLoadedLocked()
            val current = _downloads.value
            if (current.none { it.losslessMissCount > 0 || it.lastLosslessCheckAtMs > 0L }) return
            val updated = current.map { rec ->
                if (rec.losslessMissCount > 0 || rec.lastLosslessCheckAtMs > 0L) {
                    rec.copy(losslessMissCount = 0, lastLosslessCheckAtMs = 0L)
                } else {
                    rec
                }
            }
            persistAndPublishLocked(updated)
        }
    }

    /**
     * Returns true when [record] is an offline lossy file (e.g. Opus/AAC/legacy MP4) that
     * is eligible for upgrading to Lossless FLAC. Safe to call on an I/O dispatcher.
     */
    internal fun isLossyDownload(record: DownloadedTrackRecord): Boolean {
        if (isLocalTrackId(record.videoId) || record.videoId.startsWith("smb:") ||
            record.videoId.startsWith("jiosaavn:")
        ) return false
        if (!uriExists(record.localUri)) return false
        val key = record.localUri to record.downloadedAtMs
        val lossless = losslessChecks[key] ?: runCatching {
            val uri = Uri.parse(record.localUri)
            verifyDownloadedAudio(uri, expectLossless = true)
            !isLegacyAmazonAudio(record, uri)
        }.getOrDefault(false).also { losslessChecks[key] = it }
        return !lossless
    }

    internal fun isLegacyAmazonAudio(record: DownloadedTrackRecord, uri: Uri): Boolean =
        record.codec?.contains("Amazon", ignoreCase = true) == true &&
            runCatching { detectAudioContainer(uri) == "audio/mp4" }.getOrDefault(false)

    fun localUriFor(videoId: String): String? {
        if (!recordsLoaded) ensureLoaded()
        val record = _downloads.value.firstOrNull { it.videoId == videoId } ?: return null
        if (!uriExists(record.localUri)) {
            pruneMissingRecord(videoId)
            return null
        }
        return record.localUri
    }

    fun localVideoFor(videoId: String): OfflineVideoMedia? {
        ensureLoaded()
        val record = _downloads.value.firstOrNull { it.videoId == videoId } ?: return null
        val videoUri = record.localVideoUri?.takeIf { it.isNotBlank() } ?: return null
        val audioUri = record.localVideoAudioUri?.takeIf { it.isNotBlank() }
        val videoOk = uriExists(videoUri)
        val audioOk = audioUri == null || uriExists(audioUri)
        if (!videoOk || !audioOk) {
            pruneMissingVideo(videoId)
            return null
        }
        return OfflineVideoMedia(
            videoUri = videoUri,
            audioUri = audioUri,
            qualityLabel = record.videoQualityLabel?.takeIf { it.isNotBlank() }
                ?: if (record.videoQualityHeight > 0) "${record.videoQualityHeight}p" else "Video",
            qualityHeight = record.videoQualityHeight,
            syncSegments = record.videoSyncSegments,
        )
    }

    fun cancelDownload(videoId: String) {
        cancelFlags["audio:$videoId"]?.set(true)
        cancelFlags["video:$videoId"]?.set(true)
        _activeDownloads.update { it - videoId }
    }

    fun removeDownload(videoId: String) {
        cancelDownload(videoId)
        val removed = synchronized(indexLock) {
            ensureLoadedLocked()
            val current = _downloads.value
            val target = current.firstOrNull { it.videoId == videoId } ?: return
            val updated = current.filterNot { it.videoId == videoId }
            persistAndPublishLocked(updated)
            target
        }
        deleteBackedMedia(removed.localUri)
        removed.localVideoUri?.let(::deleteBackedMedia)
        removed.localVideoAudioUri?.let(::deleteBackedMedia)
    }

    fun markManualDownload(videoId: String): Boolean {
        if (videoId.isBlank()) return false
        synchronized(indexLock) {
            ensureLoadedLocked()
            val current = _downloads.value
            val existing = current.firstOrNull { it.videoId == videoId } ?: return false
            if (existing.manualDownload) return true
            val updated = current.map { rec ->
                if (rec.videoId == videoId) rec.copy(manualDownload = true) else rec
            }
            persistAndPublishLocked(updated)
            return true
        }
    }

    fun attachCollectionMembership(videoId: String, collectionId: String): Boolean {
        val normCol = normalizeCollectionOwnershipId(collectionId)
        if (videoId.isBlank() || normCol.isEmpty()) return false
        synchronized(indexLock) {
            ensureLoadedLocked()
            val current = _downloads.value
            val existing = current.firstOrNull { it.videoId == videoId } ?: return false
            val normalizedExisting = existing.syncedCollectionIds
                .map(::normalizeCollectionOwnershipId)
                .filter { it.isNotEmpty() }
                .toSet()
            val normalizedPrimary = existing.collectionId
                ?.let(::normalizeCollectionOwnershipId)
                ?.takeIf { it.isNotEmpty() }
            if (normCol in normalizedExisting &&
                normalizedPrimary != null &&
                normalizedExisting == existing.syncedCollectionIds &&
                normalizedPrimary == existing.collectionId
            ) {
                return true
            }
            val nextCollections = normalizedExisting + normCol
            val nextPrimary = normalizedPrimary ?: normCol
            val updated = current.map { rec ->
                if (rec.videoId == videoId) {
                    rec.copy(
                        collectionId = nextPrimary,
                        syncedCollectionIds = nextCollections,
                    )
                } else {
                    rec
                }
            }
            persistAndPublishLocked(updated)
            return true
        }
    }

    /**
     * Detaches [collectionId] from [videoId] and deletes its offline files only if neither
     * [DownloadedTrackRecord.manualDownload] is true nor any other synced collection still references it.
     */
    fun detachCollectionAndPruneIfOrphaned(videoId: String, collectionId: String): Boolean {
        val normCol = normalizeCollectionOwnershipId(collectionId)
        if (videoId.isBlank() || normCol.isEmpty()) return false
        var prunedRecord: DownloadedTrackRecord? = null
        synchronized(indexLock) {
            ensureLoadedLocked()
            val current = _downloads.value
            val existing = current.firstOrNull { it.videoId == videoId } ?: return false
            val remainingCollections = existing.syncedCollectionIds
                .map(::normalizeCollectionOwnershipId)
                .filterNot { it == normCol }
                .toSet()
            val hadLegacyMatch = existing.collectionId?.let(::normalizeCollectionOwnershipId) == normCol
            if (remainingCollections == existing.syncedCollectionIds && !hadLegacyMatch) {
                return false
            }
            if (!existing.manualDownload && remainingCollections.isEmpty()) {
                cancelDownload(videoId)
                prunedRecord = existing
                persistAndPublishLocked(current.filterNot { it.videoId == videoId })
            } else {
                val nextPrimary = remainingCollections.firstOrNull()
                val updated = current.map { rec ->
                    if (rec.videoId == videoId) {
                        rec.copy(
                            collectionId = nextPrimary,
                            syncedCollectionIds = remainingCollections,
                        )
                    } else {
                        rec
                    }
                }
                persistAndPublishLocked(updated)
            }
        }
        val removed = prunedRecord ?: return false
        deleteBackedMedia(removed.localUri)
        removed.localVideoUri?.let(::deleteBackedMedia)
        removed.localVideoAudioUri?.let(::deleteBackedMedia)
        return true
    }

    fun isCollectionSynced(collectionId: String): Boolean {
        val normCol = normalizeCollectionOwnershipId(collectionId)
        if (normCol.isEmpty()) return false
        ensureLoaded()
        return normCol in _syncedCollectionIds.value
    }

    fun markCollectionSynced(collectionId: String) {
        val normCol = normalizeCollectionOwnershipId(collectionId)
        if (normCol.isEmpty()) return
        synchronized(indexLock) {
            ensureLoadedLocked()
            val next = _syncedCollectionIds.value + normCol
            if (next != _syncedCollectionIds.value) {
                persistSyncedCollectionsLocked(next)
            }
        }
    }

    fun unmarkCollectionSynced(collectionId: String) {
        val normCol = normalizeCollectionOwnershipId(collectionId)
        if (normCol.isEmpty()) return
        synchronized(indexLock) {
            ensureLoadedLocked()
            val next = _syncedCollectionIds.value - normCol
            if (next != _syncedCollectionIds.value) {
                persistSyncedCollectionsLocked(next)
            }
        }
    }

    /**
     * Detaches [collectionId] from every downloaded track and deletes local files/records for
     * tracks that have neither [DownloadedTrackRecord.manualDownload] nor another synced collection.
     */
    fun detachAllTracksFromCollectionAndPruneOrphans(collectionId: String): Int {
        val normCol = normalizeCollectionOwnershipId(collectionId)
        if (normCol.isEmpty()) return 0
        val prunedRecords = ArrayList<DownloadedTrackRecord>()
        synchronized(indexLock) {
            ensureLoadedLocked()
            val current = _downloads.value
            val remaining = ArrayList<DownloadedTrackRecord>(current.size)
            var changed = false
            for (rec in current) {
                val normalizedOwned = rec.syncedCollectionIds
                    .map(::normalizeCollectionOwnershipId)
                    .filter { it.isNotEmpty() }
                    .toSet()
                val hadLegacyMatch = rec.collectionId?.let(::normalizeCollectionOwnershipId) == normCol
                if (normCol !in normalizedOwned && !hadLegacyMatch) {
                    remaining.add(rec)
                    continue
                }
                changed = true
                val nextOwned = normalizedOwned - normCol
                if (!rec.manualDownload && nextOwned.isEmpty()) {
                    cancelDownload(rec.videoId)
                    prunedRecords.add(rec)
                } else {
                    remaining.add(
                        rec.copy(
                            collectionId = nextOwned.firstOrNull(),
                            syncedCollectionIds = nextOwned,
                        ),
                    )
                }
            }
            if (changed) {
                persistAndPublishLocked(remaining)
            }
        }
        prunedRecords.forEach { removed ->
            deleteBackedMedia(removed.localUri)
            removed.localVideoUri?.let(::deleteBackedMedia)
            removed.localVideoAudioUri?.let(::deleteBackedMedia)
        }
        return prunedRecords.size
    }

    fun getTrackIdsSyncedByCollection(collectionId: String): Set<String> {
        val normCol = normalizeCollectionOwnershipId(collectionId)
        if (normCol.isEmpty()) return emptySet()
        synchronized(indexLock) {
            ensureLoadedLocked()
            return _downloads.value
                .filter { rec ->
                    normCol in rec.syncedCollectionIds.map(::normalizeCollectionOwnershipId) ||
                        rec.collectionId?.let(::normalizeCollectionOwnershipId) == normCol
                }
                .mapTo(LinkedHashSet()) { it.videoId }
        }
    }

    fun clearAllDownloads() {
        cancelFlags.values.forEach { it.set(true) }
        cancelFlags.clear()
        _activeDownloads.value = emptyMap()
        val previous = synchronized(indexLock) {
            ensureLoadedLocked()
            val snapshot = _downloads.value
            persistAndPublishLocked(emptyList())
            persistSyncedCollectionsLocked(emptySet())
            snapshot
        }
        previous.forEach {
            deleteBackedMedia(it.localUri)
            it.localVideoUri?.let(::deleteBackedMedia)
            it.localVideoAudioUri?.let(::deleteBackedMedia)
        }
        privateVideoDownloadsDir().listFiles()?.forEach { file ->
            dev.sonata.android.data.runCatchingUnit { file.delete() }
        }
        privateDownloadsDir().listFiles()?.forEach { file ->
            if (file.isFile) dev.sonata.android.data.runCatchingUnit { file.delete() }
        }
    }

    suspend fun downloadTrack(
        track: DownloadedTrackInput,
        streamUrl: String,
        exportToMusic: Boolean,
        exportFolderRelativePath: String = DEFAULT_EXPORT_PATH,
        exportTreeUri: String? = null,
        collectionId: String? = null,
        wifiOnly: Boolean = false,
        headers: Map<String, String> = emptyMap(),
        verifySelectedCodec: Boolean = false,
    ): Result<DownloadedTrackRecord> = withContext(Dispatchers.IO) {
        ensureLoaded()
        val isSmbStream = streamUrl.startsWith("${SmbClient.STREAM_SCHEME}://", ignoreCase = true)
        val isLocalFile = !isSmbStream && !streamUrl.startsWith("http", ignoreCase = true)
        if (wifiOnly && !isLocalFile && isOnMeteredNetwork()) {
            return@withContext Result.failure(WifiOnlyNetworkException())
        }
        val slotKey = "audio:${track.videoId}"
        if (!tryAcquireDownloadSlot(slotKey)) {
            return@withContext Result.failure(DownloadAlreadyInProgressException(track.videoId))
        }
        val cancelFlag = AtomicBoolean(false)
        try {
            val resolvedCoverUrl = resolveCoverUrl(track.videoId, track.coverUrl)
            val effectiveTrack = if (resolvedCoverUrl == track.coverUrl) {
                track
            } else {
                track.copy(coverUrl = resolvedCoverUrl)
            }
            cancelFlags[slotKey] = cancelFlag

            var lastEmittedProgress = -1f
            var lastEmitAtMs = 0L
            var lastStatus = ""

            fun publishProgress(progress: Float, status: String) {
                val clamped = progress.coerceIn(0f, 1f)
                val now = SystemClock.elapsedRealtime()
                val isEdge = clamped <= 0f || clamped >= 1f || status != lastStatus
                val deltaOk = kotlin.math.abs(clamped - lastEmittedProgress) >= PROGRESS_MIN_DELTA ||
                    (now - lastEmitAtMs) >= PROGRESS_MIN_INTERVAL_MS
                if (!isEdge && !deltaOk) return
                lastEmittedProgress = clamped
                lastEmitAtMs = now
                lastStatus = status
                _activeDownloads.update { current ->
                    current + (
                        effectiveTrack.videoId to ActiveDownload(
                            videoId = effectiveTrack.videoId,
                            title = effectiveTrack.title,
                            artist = effectiveTrack.artist,
                            coverUrl = effectiveTrack.coverUrl,
                            progress = clamped,
                            status = status,
                        )
                    )
                }
            }

            publishProgress(0f, currentStrings().downloadStageStarting)

            val parsedUri = Uri.parse(streamUrl)
            val mimeType = inferMimeType(parsedUri, effectiveTrack.codec)
            val extension = extensionForMime(mimeType)
            val totalLength = when {
                isLocalFile -> resolveContainedLocalFile(streamUrl).takeIf { it.isFile }?.length()
                isSmbStream -> null
                else -> parsedUri.getQueryParameter("clen")?.toLongOrNull()
                    ?: probeContentLength(streamUrl, parsedUri, headers)
            }

            val cleanTreeUri = exportTreeUri?.trim().orEmpty()
            val resultRecord = if (exportToMusic) {
                if (cleanTreeUri.isNotEmpty() && hasValidTreePermission(cleanTreeUri)) {
                    downloadToSafTree(
                        track = effectiveTrack,
                        streamUrl = streamUrl,
                        parsedUri = parsedUri,
                        mimeType = mimeType,
                        extension = extension,
                        treeUriString = cleanTreeUri,
                        knownTotal = totalLength,
                        collectionId = collectionId,
                        wifiOnly = wifiOnly,
                        headers = headers,
                        cancelFlag = cancelFlag,
                        onProgress = ::publishProgress,
                        verifySelectedCodec = verifySelectedCodec,
                    )
                } else {
                    downloadToMediaStore(
                        track = effectiveTrack,
                        streamUrl = streamUrl,
                        parsedUri = parsedUri,
                        mimeType = mimeType,
                        extension = extension,
                        exportFolderRelativePath = exportFolderRelativePath,
                        knownTotal = totalLength,
                        collectionId = collectionId,
                        wifiOnly = wifiOnly,
                        headers = headers,
                        cancelFlag = cancelFlag,
                        onProgress = ::publishProgress,
                        verifySelectedCodec = verifySelectedCodec,
                    )
                }
            } else {
                downloadToPrivateStorage(
                    track = effectiveTrack,
                    streamUrl = streamUrl,
                    parsedUri = parsedUri,
                    extension = extension,
                    exportFolderRelativePath = exportFolderRelativePath,
                    knownTotal = totalLength,
                    collectionId = collectionId,
                    wifiOnly = wifiOnly,
                    headers = headers,
                    cancelFlag = cancelFlag,
                    onProgress = ::publishProgress,
                    verifySelectedCodec = verifySelectedCodec,
                )
            }

            var supersededAudioUri: String? = null
            val mergedRecord = synchronized(indexLock) {
                val existing = _downloads.value.firstOrNull { it.videoId == effectiveTrack.videoId }
                if (existing != null && existing.localUri != resultRecord.localUri) {
                    supersededAudioUri = existing.localUri
                }
                val merged = mergeDownloadedTrackRecord(existing, resultRecord)
                val updated = listOf(merged) + _downloads.value.filterNot { it.videoId == effectiveTrack.videoId }
                persistAndPublishLocked(updated, durable = true)
                merged
            }
            supersededAudioUri?.let(::deleteBackedMedia)

            Result.success(mergedRecord)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        } finally {
            cancelFlags.remove(slotKey)
            releaseDownloadSlot(slotKey)
            _activeDownloads.update { it - track.videoId }
        }
    }

    suspend fun downloadCompanionVideo(
        track: DownloadedTrackInput,
        videoUrl: String,
        videoMimeHint: String?,
        audioUrl: String?,
        qualityLabel: String,
        qualityHeight: Int,
        syncSegments: List<AndroidMusicVideoSyncSegment> = emptyList(),
        wifiOnly: Boolean = false,
    ): Result<OfflineVideoMedia> = withContext(Dispatchers.IO) {
        ensureLoaded()
        if (wifiOnly && isOnMeteredNetwork()) {
            return@withContext Result.failure(WifiOnlyNetworkException())
        }
        val slotKey = "video:${track.videoId}"
        if (!tryAcquireDownloadSlot(slotKey)) {
            return@withContext Result.failure(DownloadAlreadyInProgressException(track.videoId))
        }
        val cancelFlag = AtomicBoolean(false)
        var partVideoFile: File? = null
        var finalVideoFile: File? = null
        var finalVideoAudioFile: File? = null
        var partVideoAudioFile: File? = null
        try {
            cancelFlags[slotKey] = cancelFlag

            var lastEmittedProgress = -1f
            var lastEmitAtMs = 0L
            var lastStatus = ""

            fun publishProgress(progress: Float, status: String) {
                val clamped = progress.coerceIn(0f, 1f)
                val now = SystemClock.elapsedRealtime()
                val isEdge = clamped <= 0f || clamped >= 1f || status != lastStatus
                val deltaOk = kotlin.math.abs(clamped - lastEmittedProgress) >= PROGRESS_MIN_DELTA ||
                    (now - lastEmitAtMs) >= PROGRESS_MIN_INTERVAL_MS
                if (!isEdge && !deltaOk) return
                lastEmittedProgress = clamped
                lastEmitAtMs = now
                lastStatus = status
                _activeDownloads.update { current ->
                    current + (
                        track.videoId to ActiveDownload(
                            videoId = track.videoId,
                            title = track.title,
                            artist = track.artist,
                            coverUrl = resolveCoverUrl(track.videoId, track.coverUrl),
                            progress = clamped,
                            status = status,
                        )
                    )
                }
            }

            val dir = privateVideoDownloadsDir()
            val safeId = sanitizeId(track.videoId)
            val parsedVideoUri = Uri.parse(videoUrl)
            val videoMime = inferVideoMimeType(parsedVideoUri, videoMimeHint)
            val videoExt = extensionForVideoMime(videoMime)
            val targetVideoFile = File(dir, "${safeId}_video.$videoExt")
            val tempVideoFile = File(dir, "${safeId}_video.$videoExt.part")
            finalVideoFile = targetVideoFile
            partVideoFile = tempVideoFile

            val videoStage = currentStrings().downloadStageDownloadingVideo
            publishProgress(0f, videoStage)

            if (tempVideoFile.exists()) tempVideoFile.delete()
            val videoTotal = parsedVideoUri.getQueryParameter("clen")?.toLongOrNull()
                ?: probeContentLength(videoUrl, parsedVideoUri)
            val videoWritten = BufferedOutputStream(FileOutputStream(tempVideoFile), IO_BUFFER_BYTES).use { out ->
                streamIntoOutput(
                    streamUrl = videoUrl,
                    parsedUri = parsedVideoUri,
                    knownTotal = videoTotal,
                    output = out,
                    wifiOnly = wifiOnly,
                    cancelFlag = cancelFlag,
                    onProgress = { p, _ ->
                        val scaled = if (!audioUrl.isNullOrBlank()) p * 0.85f else p
                        publishProgress(scaled, videoStage)
                    },
                )
            }
            if (videoWritten <= 0L) throw IOException("Downloaded video file is empty")
            if (targetVideoFile.exists()) targetVideoFile.delete()
            if (!tempVideoFile.renameTo(targetVideoFile)) {
                tempVideoFile.copyTo(targetVideoFile, overwrite = true)
                tempVideoFile.delete()
            }

            var audioWritten = 0L
            var localAudioUriString: String? = null
            if (!audioUrl.isNullOrBlank()) {
                val parsedAudioUri = Uri.parse(audioUrl)
                val audioMime = inferMimeType(parsedAudioUri, null)
                val audioExt = extensionForMime(audioMime)
                val targetAudioFile = File(dir, "${safeId}_vaudio.$audioExt")
                val tempAudioFile = File(dir, "${safeId}_vaudio.$audioExt.part")
                finalVideoAudioFile = targetAudioFile
                partVideoAudioFile = tempAudioFile
                if (tempAudioFile.exists()) tempAudioFile.delete()
                val audioTotal = parsedAudioUri.getQueryParameter("clen")?.toLongOrNull()
                    ?: probeContentLength(audioUrl, parsedAudioUri)
                audioWritten = BufferedOutputStream(FileOutputStream(tempAudioFile), IO_BUFFER_BYTES).use { out ->
                    streamIntoOutput(
                        streamUrl = audioUrl,
                        parsedUri = parsedAudioUri,
                        knownTotal = audioTotal,
                        output = out,
                        wifiOnly = wifiOnly,
                        cancelFlag = cancelFlag,
                        onProgress = { p, _ ->
                            publishProgress(0.85f + p * 0.15f, videoStage)
                        },
                    )
                }
                if (audioWritten <= 0L) throw IOException("Downloaded companion audio file is empty")
                if (targetAudioFile.exists()) targetAudioFile.delete()
                if (!tempAudioFile.renameTo(targetAudioFile)) {
                    tempAudioFile.copyTo(targetAudioFile, overwrite = true)
                    tempAudioFile.delete()
                }
                localAudioUriString = Uri.fromFile(targetAudioFile).toString()
            }

            val localVideoUriString = Uri.fromFile(targetVideoFile).toString()
            val totalVideoBytes = (targetVideoFile.length().takeIf { it > 0L } ?: videoWritten) +
                (finalVideoAudioFile?.length()?.takeIf { it > 0L } ?: audioWritten)

            var supersededVideoUri: String? = null
            var supersededAudioUri: String? = null
            synchronized(indexLock) {
                ensureLoadedLocked()
                val current = _downloads.value
                val existing = current.firstOrNull { it.videoId == track.videoId }
                    ?: throw IOException("Audio download record missing for ${track.videoId}")
                if (existing.localVideoUri != null && existing.localVideoUri != localVideoUriString) {
                    supersededVideoUri = existing.localVideoUri
                }
                if (existing.localVideoAudioUri != null && existing.localVideoAudioUri != localAudioUriString) {
                    supersededAudioUri = existing.localVideoAudioUri
                }
                val updatedRecord = existing.copy(
                    localVideoUri = localVideoUriString,
                    localVideoAudioUri = localAudioUriString,
                    videoQualityLabel = qualityLabel.ifBlank { "${qualityHeight}p" },
                    videoQualityHeight = qualityHeight,
                    videoFileSizeBytes = totalVideoBytes,
                    videoSyncSegments = syncSegments,
                )
                val updatedList = current.map { if (it.videoId == track.videoId) updatedRecord else it }
                persistAndPublishLocked(updatedList)
            }
            supersededVideoUri?.let(::deleteBackedMedia)
            supersededAudioUri?.let(::deleteBackedMedia)

            Result.success(
                OfflineVideoMedia(
                    videoUri = localVideoUriString,
                    audioUri = localAudioUriString,
                    qualityLabel = qualityLabel.ifBlank { "${qualityHeight}p" },
                    qualityHeight = qualityHeight,
                    syncSegments = syncSegments,
                ),
            )
        } catch (ce: CancellationException) {
            dev.sonata.android.data.runCatchingUnit { partVideoFile?.delete() }
            dev.sonata.android.data.runCatchingUnit { finalVideoFile?.delete() }
            dev.sonata.android.data.runCatchingUnit { partVideoAudioFile?.delete() }
            dev.sonata.android.data.runCatchingUnit { finalVideoAudioFile?.delete() }
            throw ce
        } catch (t: Throwable) {
            dev.sonata.android.data.runCatchingUnit { partVideoFile?.delete() }
            dev.sonata.android.data.runCatchingUnit { finalVideoFile?.delete() }
            dev.sonata.android.data.runCatchingUnit { partVideoAudioFile?.delete() }
            dev.sonata.android.data.runCatchingUnit { finalVideoAudioFile?.delete() }
            Result.failure(t)
        } finally {
            cancelFlags.remove(slotKey)
            releaseDownloadSlot(slotKey)
            _activeDownloads.update { it - track.videoId }
        }
    }

    private suspend fun downloadToPrivateStorage(
        track: DownloadedTrackInput,
        streamUrl: String,
        parsedUri: Uri,
        extension: String,
        exportFolderRelativePath: String,
        knownTotal: Long?,
        collectionId: String?,
        wifiOnly: Boolean = false,
        headers: Map<String, String> = emptyMap(),
        cancelFlag: AtomicBoolean,
        onProgress: (Float, String) -> Unit,
        verifySelectedCodec: Boolean = false,
    ): DownloadedTrackRecord {
        val dir = File(privateDownloadsDir(), trackRelativeDirectory(track, exportFolderRelativePath))
        if (!dir.exists() && !dir.mkdirs()) throw IOException("Could not create download folder")
        val safeId = sanitizeId(track.videoId)
        val titleStem = safeFolderSegment(track.title, "track")
        val stem = if (_downloads.value.any { it.videoId == track.videoId }) {
            "$titleStem-${safeId}-${java.util.UUID.randomUUID()}"
        } else "$titleStem-$safeId"
        var finalFile = File(dir, "$stem.$extension")
        val partFile = File(dir, "$stem.$extension.part")
        if (partFile.exists()) partFile.delete()

        try {
            val written = BufferedOutputStream(FileOutputStream(partFile), IO_BUFFER_BYTES).use { out ->
                streamIntoOutput(
                    streamUrl = streamUrl,
                    parsedUri = parsedUri,
                    knownTotal = knownTotal,
                    output = out,
                    wifiOnly = wifiOnly,
                    headers = headers,
                    cancelFlag = cancelFlag,
                    onProgress = onProgress,
                )
            }
            if (written <= 0L) throw IOException("Downloaded file is empty")
            FileOutputStream(partFile, true).use { it.fd.sync() }
            if (verifySelectedCodec) {
                verifyDownloadedAudio(
                    Uri.fromFile(partFile),
                    expectLossless = DownloadQualityPolicy.isLossless(track.codec),
                )
            }
            val detectedMime = detectAudioContainer(Uri.fromFile(partFile))
            if (detectedMime != null) finalFile = File(dir, "$stem.${extensionForMime(detectedMime)}")
            if (finalFile.exists()) finalFile.delete()
            if (!partFile.renameTo(finalFile)) {
                partFile.copyTo(finalFile, overwrite = true)
                partFile.delete()
            }
            val normalizedCollection = collectionId?.takeIf { it.isNotBlank() }?.let(::normalizeCollectionOwnershipId)
            val nowMs = System.currentTimeMillis()
            val fellBackFromLossless = verifySelectedCodec && !DownloadQualityPolicy.isLossless(track.codec)
            return DownloadedTrackRecord(
                videoId = track.videoId,
                title = track.title,
                artist = track.artist,
                album = track.album,
                durationSecs = track.durationSecs,
                coverUrl = track.coverUrl,
                localUri = Uri.fromFile(finalFile).toString(),
                fileSizeBytes = finalFile.length().takeIf { it > 0L } ?: written,
                downloadedAtMs = nowMs,
                codec = track.codec ?: extension.uppercase(Locale.ROOT),
                collectionId = normalizedCollection,
                manualDownload = normalizedCollection == null,
                syncedCollectionIds = normalizedCollection?.let { setOf(it) } ?: emptySet(),
                losslessMissCount = if (fellBackFromLossless) 1 else 0,
                lastLosslessCheckAtMs = if (fellBackFromLossless) nowMs else 0L,
            )
        } catch (t: Throwable) {
            if (partFile.exists()) partFile.delete()
            throw t
        }
    }

    private suspend fun downloadToSafTree(
        track: DownloadedTrackInput,
        streamUrl: String,
        parsedUri: Uri,
        mimeType: String,
        extension: String,
        treeUriString: String,
        knownTotal: Long?,
        collectionId: String?,
        wifiOnly: Boolean = false,
        headers: Map<String, String> = emptyMap(),
        cancelFlag: AtomicBoolean,
        onProgress: (Float, String) -> Unit,
        verifySelectedCodec: Boolean = false,
    ): DownloadedTrackRecord {
        val resolver = appContext.contentResolver
        val treeUri = Uri.parse(treeUriString)
        val initialName = buildTrackFileName(track.title, track.videoId, extension)
        val docUri = createOrReplaceTreeAudioDocument(
            treeUri = treeUri,
            artist = track.artist,
            album = track.album,
            displayName = initialName,
            mimeType = mimeType,
        )
        try {
            val written = resolver.openOutputStream(docUri, "w")?.let { rawOut ->
                BufferedOutputStream(rawOut, IO_BUFFER_BYTES).use { out ->
                    streamIntoOutput(
                        streamUrl = streamUrl,
                        parsedUri = parsedUri,
                        knownTotal = knownTotal,
                        output = out,
                        wifiOnly = wifiOnly,
                        headers = headers,
                        cancelFlag = cancelFlag,
                        onProgress = onProgress,
                    )
                }
            } ?: throw IOException("Could not open selected folder output stream")

            if (written <= 0L) throw IOException("Downloaded audio is empty")
            if (verifySelectedCodec) {
                verifyDownloadedAudio(
                    docUri,
                    expectLossless = DownloadQualityPolicy.isLossless(track.codec),
                )
            }

            var finalDocUri = docUri
            val detected = detectAudioContainer(docUri)
            if (detected != null) {
                val fixedName = buildTrackFileName(track.title, track.videoId, extensionForMime(detected))
                if (fixedName != initialName) {
                    runCatching {
                        DocumentsContract.renameDocument(resolver, docUri, fixedName)
                    }.getOrNull()?.let { renamed -> finalDocUri = renamed }
                }
            }

            val normalizedCollection = collectionId?.takeIf { it.isNotBlank() }?.let(::normalizeCollectionOwnershipId)
            val nowMs = System.currentTimeMillis()
            val fellBackFromLossless = verifySelectedCodec && !DownloadQualityPolicy.isLossless(track.codec)
            return DownloadedTrackRecord(
                videoId = track.videoId,
                title = track.title,
                artist = track.artist,
                album = track.album,
                durationSecs = track.durationSecs,
                coverUrl = track.coverUrl,
                localUri = finalDocUri.toString(),
                fileSizeBytes = written,
                downloadedAtMs = nowMs,
                codec = track.codec ?: extension.uppercase(Locale.ROOT),
                collectionId = normalizedCollection,
                manualDownload = normalizedCollection == null,
                syncedCollectionIds = normalizedCollection?.let { setOf(it) } ?: emptySet(),
                losslessMissCount = if (fellBackFromLossless) 1 else 0,
                lastLosslessCheckAtMs = if (fellBackFromLossless) nowMs else 0L,
            )
        } catch (t: Throwable) {
            runCatchingUnit { DocumentsContract.deleteDocument(resolver, docUri) }
            throw t
        }
    }

    /** Summary of migrating existing downloaded tracks to a newly chosen storage location. */
    @Immutable
    data class MigrationResult(
        val movedCount: Int,
        val skippedCount: Int,
        val failedCount: Int,
    )

    /**
     * Safely moves already-downloaded tracks to the selected destination (SAF folder tree,
     * MediaStore `Music/...`, or app-private internal storage). The index is durably updated
     * before deleting each old file so a failure never loses an existing track.
     */
    suspend fun migrateDownloadsToFolder(
        exportToMusic: Boolean,
        exportFolderRelativePath: String,
        exportTreeUri: String? = null,
        onProgress: (moved: Int, total: Int) -> Unit = { _, _ -> },
    ): MigrationResult = withContext(Dispatchers.IO) {
        ensureLoaded()
        val snapshot = _downloads.value
        if (snapshot.isEmpty()) return@withContext MigrationResult(0, 0, 0)

        val cleanTreeUri = exportTreeUri?.trim().orEmpty()
        val useSafTree = exportToMusic && cleanTreeUri.isNotEmpty() && hasValidTreePermission(cleanTreeUri)
        val normalizedRelativeRoot = normalizeExportFolder(exportFolderRelativePath)
        val resolver = appContext.contentResolver
        val privateRoot = runCatching { privateDownloadsDir().canonicalPath }.getOrNull()

        var moved = 0
        var skipped = 0
        var failed = 0
        val total = snapshot.size

        for ((index, record) in snapshot.withIndex()) {
            currentCoroutineContext().ensureActive()
            onProgress(index, total)
            if (!uriExists(record.localUri)) {
                skipped++
                continue
            }
            val alreadyAtTarget = when {
                useSafTree -> isUriInsideTree(record.localUri, cleanTreeUri)
                !exportToMusic -> {
                    val uri = Uri.parse(record.localUri)
                    if (uri.scheme == "file" && privateRoot != null) {
                        val path = uri.path?.let { runCatching { File(it).canonicalPath }.getOrNull() }
                        path != null && path.startsWith(privateRoot)
                    } else {
                        false
                    }
                }
                else -> isUriInMediaStorePath(record.localUri, normalizedRelativeRoot)
            }
            if (alreadyAtTarget) {
                skipped++
                continue
            }

            val sourceUri = Uri.parse(record.localUri)
            val mimeType = detectAudioContainer(sourceUri) ?: inferMimeType(sourceUri, record.codec)
            val ext = extensionForMime(mimeType)
            val displayName = buildTrackFileName(record.title, record.videoId, ext)

            var createdUri: Uri? = null
            var createdFile: File? = null
            try {
                val (destUri, writtenBytes) = when {
                    useSafTree -> {
                        val targetDoc = createOrReplaceTreeAudioDocument(
                            treeUri = Uri.parse(cleanTreeUri),
                            artist = record.artist,
                            album = record.album,
                            displayName = displayName,
                            mimeType = mimeType,
                        )
                        createdUri = targetDoc
                        val bytes = resolver.openInputStream(sourceUri)?.use { input ->
                            resolver.openOutputStream(targetDoc, "w")?.let { rawOut ->
                                BufferedOutputStream(rawOut, IO_BUFFER_BYTES).use { out ->
                                    input.copyTo(out, IO_BUFFER_BYTES)
                                }
                            } ?: throw IOException("Could not open SAF target output stream")
                        } ?: throw IOException("Could not open source audio stream")
                        targetDoc.toString() to bytes
                    }
                    exportToMusic -> {
                        val relativePath = listOf(
                            normalizedRelativeRoot,
                            safeFolderSegment(record.artist, "Unknown Artist"),
                            safeFolderSegment(record.album.orEmpty(), "Singles"),
                        ).joinToString("/") + "/"
                        val values = ContentValues().apply {
                            put(MediaStore.Audio.Media.DISPLAY_NAME, displayName)
                            put(MediaStore.Audio.Media.MIME_TYPE, mimeType)
                            put(MediaStore.Audio.Media.TITLE, record.title)
                            put(MediaStore.Audio.Media.ARTIST, record.artist)
                            if (!record.album.isNullOrBlank()) {
                                put(MediaStore.Audio.Media.ALBUM, record.album)
                            }
                            put(MediaStore.Audio.Media.RELATIVE_PATH, relativePath)
                            put(MediaStore.Audio.Media.IS_PENDING, 1)
                        }
                        val targetItem = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
                            ?: throw IOException("Could not create MediaStore entry")
                        createdUri = targetItem
                        val bytes = resolver.openInputStream(sourceUri)?.use { input ->
                            resolver.openOutputStream(targetItem, "w")?.let { rawOut ->
                                BufferedOutputStream(rawOut, IO_BUFFER_BYTES).use { out ->
                                    input.copyTo(out, IO_BUFFER_BYTES)
                                }
                            } ?: throw IOException("Could not open MediaStore target stream")
                        } ?: throw IOException("Could not open source audio stream")
                        resolver.update(
                            targetItem,
                            ContentValues().apply { put(MediaStore.Audio.Media.IS_PENDING, 0) },
                            null,
                            null,
                        )
                        targetItem.toString() to bytes
                    }
                    else -> {
                        val trackInput = DownloadedTrackInput(
                            videoId = record.videoId,
                            title = record.title,
                            artist = record.artist,
                            album = record.album,
                            durationSecs = record.durationSecs,
                            coverUrl = record.coverUrl,
                            codec = record.codec,
                        )
                        val dir = File(privateDownloadsDir(), trackRelativeDirectory(trackInput, DEFAULT_EXPORT_PATH))
                        if (!dir.exists() && !dir.mkdirs()) {
                            throw IOException("Could not create internal download folder")
                        }
                        val targetFile = File(dir, displayName)
                        val partFile = File(dir, "$displayName.part")
                        createdFile = partFile
                        val bytes = resolver.openInputStream(sourceUri)?.use { input ->
                            BufferedOutputStream(FileOutputStream(partFile), IO_BUFFER_BYTES).use { out ->
                                input.copyTo(out, IO_BUFFER_BYTES)
                            }
                        } ?: throw IOException("Could not open source audio stream")
                        if (bytes <= 0L) throw IOException("Copied audio is empty")
                        if (targetFile.exists()) targetFile.delete()
                        if (!partFile.renameTo(targetFile)) {
                            partFile.copyTo(targetFile, overwrite = true)
                            partFile.delete()
                        }
                        createdFile = targetFile
                        Uri.fromFile(targetFile).toString() to (targetFile.length().takeIf { it > 0L } ?: bytes)
                    }
                }

                if (writtenBytes <= 0L) {
                    throw IOException("Moved audio file is empty")
                }

                val oldUri = record.localUri
                synchronized(indexLock) {
                    ensureLoadedLocked()
                    val updated = _downloads.value.map { current ->
                        if (current.videoId == record.videoId) {
                            current.copy(localUri = destUri, fileSizeBytes = writtenBytes)
                        } else {
                            current
                        }
                    }
                    persistAndPublishLocked(updated, durable = true)
                }
                if (oldUri != destUri) {
                    deleteBackedMedia(oldUri)
                }
                moved++
            } catch (ce: CancellationException) {
                createdUri?.let { runCatchingUnit { resolver.delete(it, null, null) } }
                createdFile?.let { runCatchingUnit { it.delete() } }
                throw ce
            } catch (_: Throwable) {
                createdUri?.let { runCatchingUnit { resolver.delete(it, null, null) } }
                createdFile?.let { runCatchingUnit { it.delete() } }
                failed++
            }
        }

        onProgress(total, total)
        MigrationResult(movedCount = moved, skippedCount = skipped, failedCount = failed)
    }

    private fun hasValidTreePermission(treeUriString: String): Boolean {
        val treeUri = runCatching { Uri.parse(treeUriString) }.getOrNull() ?: return false
        return appContext.contentResolver.persistedUriPermissions.any { perm ->
            perm.uri == treeUri && perm.isReadPermission && perm.isWritePermission
        }
    }

    private fun isUriInsideTree(uriString: String, treeUriString: String): Boolean {
        if (!uriString.startsWith("content://", ignoreCase = true)) return false
        return runCatching {
            val itemUri = Uri.parse(uriString)
            val treeUri = Uri.parse(treeUriString)
            itemUri.authority == treeUri.authority &&
                DocumentsContract.getTreeDocumentId(itemUri) == DocumentsContract.getTreeDocumentId(treeUri)
        }.getOrDefault(false)
    }

    private fun isUriInMediaStorePath(uriString: String, normalizedRoot: String): Boolean {
        if (!uriString.startsWith("content://media/", ignoreCase = true)) return false
        val uri = Uri.parse(uriString)
        return runCatching {
            appContext.contentResolver.query(
                uri,
                arrayOf(MediaStore.Audio.Media.RELATIVE_PATH),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val rel = cursor.getString(0).orEmpty().trim('/')
                    rel == normalizedRoot || rel.startsWith("$normalizedRoot/")
                } else {
                    false
                }
            } ?: false
        }.getOrDefault(false)
    }

    private fun findChildDocument(
        treeUri: Uri,
        parentDocId: String,
        displayName: String,
        directoryOnly: Boolean = false,
    ): Pair<String, Uri>? {
        val resolver = appContext.contentResolver
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
        )
        return runCatching {
            resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                while (cursor.moveToNext()) {
                    val id = if (idIdx >= 0) cursor.getString(idIdx) else null
                    val name = if (nameIdx >= 0) cursor.getString(nameIdx) else null
                    val mime = if (mimeIdx >= 0) cursor.getString(mimeIdx) else null
                    if (id.isNullOrBlank() || name != displayName) continue
                    val isDir = mime == DocumentsContract.Document.MIME_TYPE_DIR
                    if (directoryOnly && !isDir) continue
                    if (!directoryOnly && isDir) continue
                    return@use id to DocumentsContract.buildDocumentUriUsingTree(treeUri, id)
                }
                null
            }
        }.getOrNull()
    }

    private fun ensureTreeSubdirectory(treeUri: Uri, segments: List<String>): Uri {
        val resolver = appContext.contentResolver
        var currentDocId = DocumentsContract.getTreeDocumentId(treeUri)
        var currentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, currentDocId)
        for (segment in segments) {
            val clean = safeFolderSegment(segment, "Other")
            val existing = findChildDocument(treeUri, currentDocId, clean, directoryOnly = true)
            if (existing != null) {
                currentDocId = existing.first
                currentUri = existing.second
            } else {
                val created = DocumentsContract.createDocument(
                    resolver,
                    currentUri,
                    DocumentsContract.Document.MIME_TYPE_DIR,
                    clean,
                ) ?: throw IOException("Could not create folder $clean")
                currentDocId = DocumentsContract.getDocumentId(created)
                currentUri = created
            }
        }
        return currentUri
    }

    private fun createOrReplaceTreeAudioDocument(
        treeUri: Uri,
        artist: String,
        album: String?,
        displayName: String,
        mimeType: String,
    ): Uri {
        val resolver = appContext.contentResolver
        val parentUri = ensureTreeSubdirectory(
            treeUri,
            listOf(
                safeFolderSegment(artist, "Unknown Artist"),
                safeFolderSegment(album.orEmpty(), "Singles"),
            ),
        )
        val parentDocId = DocumentsContract.getDocumentId(parentUri)
        findChildDocument(treeUri, parentDocId, displayName, directoryOnly = false)?.let { (_, existingUri) ->
            runCatchingUnit { DocumentsContract.deleteDocument(resolver, existingUri) }
        }
        return DocumentsContract.createDocument(resolver, parentUri, mimeType, displayName)
            ?: throw IOException("Could not create file $displayName in selected folder")
    }

    private suspend fun downloadToMediaStore(
        track: DownloadedTrackInput,
        streamUrl: String,
        parsedUri: Uri,
        mimeType: String,
        extension: String,
        exportFolderRelativePath: String,
        knownTotal: Long?,
        collectionId: String?,
        wifiOnly: Boolean = false,
        headers: Map<String, String> = emptyMap(),
        cancelFlag: AtomicBoolean,
        onProgress: (Float, String) -> Unit,
        verifySelectedCodec: Boolean = false,
    ): DownloadedTrackRecord {
        val resolver = appContext.contentResolver
        val displayName = buildTrackFileName(track.title, track.videoId, extension)
        val relativePath = listOf(
            normalizeExportFolder(exportFolderRelativePath),
            safeFolderSegment(track.artist, "Unknown Artist"),
            safeFolderSegment(track.album.orEmpty(), "Singles"),
        ).joinToString("/") + "/"
        val values = ContentValues().apply {
            put(MediaStore.Audio.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Audio.Media.MIME_TYPE, mimeType)
            put(MediaStore.Audio.Media.TITLE, track.title)
            put(MediaStore.Audio.Media.ARTIST, track.artist)
            if (!track.album.isNullOrBlank()) {
                put(MediaStore.Audio.Media.ALBUM, track.album)
            }
            put(MediaStore.Audio.Media.RELATIVE_PATH, relativePath)
            put(MediaStore.Audio.Media.IS_PENDING, 1)
        }

        val itemUri = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Could not create MediaStore entry")

        try {
            val written = resolver.openOutputStream(itemUri, "w")?.let { rawOut ->
                BufferedOutputStream(rawOut, IO_BUFFER_BYTES).use { out ->
                    streamIntoOutput(
                        streamUrl = streamUrl,
                        parsedUri = parsedUri,
                        knownTotal = knownTotal,
                        output = out,
                        wifiOnly = wifiOnly,
                        headers = headers,
                        cancelFlag = cancelFlag,
                        onProgress = onProgress,
                    )
                }
            } ?: throw IOException("Could not open MediaStore output stream")

            if (written <= 0L) throw IOException("Downloaded audio is empty")
            if (verifySelectedCodec) {
                verifyDownloadedAudio(
                    itemUri,
                    expectLossless = DownloadQualityPolicy.isLossless(track.codec),
                )
            }

            val finalizeValues = ContentValues().apply {
                put(MediaStore.Audio.Media.IS_PENDING, 0)
                detectAudioContainer(itemUri)?.let { detected ->
                    put(MediaStore.Audio.Media.MIME_TYPE, detected)
                    put(MediaStore.Audio.Media.DISPLAY_NAME,
                        buildTrackFileName(track.title, track.videoId, extensionForMime(detected)))
                }
            }
            resolver.update(itemUri, finalizeValues, null, null)

            val normalizedCollection = collectionId?.takeIf { it.isNotBlank() }?.let(::normalizeCollectionOwnershipId)
            val nowMs = System.currentTimeMillis()
            val fellBackFromLossless = verifySelectedCodec && !DownloadQualityPolicy.isLossless(track.codec)
            return DownloadedTrackRecord(
                videoId = track.videoId,
                title = track.title,
                artist = track.artist,
                album = track.album,
                durationSecs = track.durationSecs,
                coverUrl = track.coverUrl,
                localUri = itemUri.toString(),
                fileSizeBytes = written,
                downloadedAtMs = nowMs,
                codec = track.codec ?: extension.uppercase(Locale.ROOT),
                collectionId = normalizedCollection,
                manualDownload = normalizedCollection == null,
                syncedCollectionIds = normalizedCollection?.let { setOf(it) } ?: emptySet(),
                losslessMissCount = if (fellBackFromLossless) 1 else 0,
                lastLosslessCheckAtMs = if (fellBackFromLossless) nowMs else 0L,
            )
        } catch (t: Throwable) {
            dev.sonata.android.data.runCatchingUnit { resolver.delete(itemUri, null, null) }
            throw t
        }
    }

    private suspend fun streamIntoOutput(
        streamUrl: String,
        parsedUri: Uri,
        knownTotal: Long?,
        output: OutputStream,
        wifiOnly: Boolean = false,
        headers: Map<String, String> = emptyMap(),
        cancelFlag: AtomicBoolean,
        onProgress: (Float, String) -> Unit,
    ): Long {
        val isSmbStream = streamUrl.startsWith("${SmbClient.STREAM_SCHEME}://", ignoreCase = true)
        val isLocalFile = !isSmbStream && !streamUrl.startsWith("http", ignoreCase = true)
        val buffer = ByteArray(IO_BUFFER_BYTES)
        val strings = currentStrings()
        val downloadingStage = strings.downloadStageDownloading
        val savingStage = strings.downloadStageSaving
        if (isSmbStream) {
            val (serverId, relPath) = SmbClient.parseStreamUri(parsedUri)
                ?: throw IOException("Invalid SMB stream URI: $streamUrl")
            val profile = SmbProfileRegistry.get(serverId)
                ?: throw IOException("SMB server '$serverId' is not configured")
            var written = 0L
            SmbClient.openReadSession(profile, relPath).use { handle ->
                val total = handle.length.takeIf { it > 0L }
                while (total == null || written < total) {
                    checkCancelled(cancelFlag)
                    val read = handle.file.read(buffer, written, 0, buffer.size)
                    if (read <= 0) break
                    output.write(buffer, 0, read)
                    written += read
                    val fraction = if (total != null) written.toFloat() / total.toFloat() else 0f
                    onProgress(fraction, downloadingStage)
                }
                if (total != null && written < total) {
                    throw IOException("Incomplete SMB read: $written of $total bytes")
                }
            }
            output.flush()
            return written
        }
        if (isLocalFile) {
            val sourceFile = resolveContainedLocalFile(streamUrl)
            if (!sourceFile.isFile) throw IOException("Cached audio source missing")
            val total = sourceFile.length().coerceAtLeast(1L)
            var written = 0L
            sourceFile.inputStream().use { input ->
                while (true) {
                    checkCancelled(cancelFlag)
                    val read = input.read(buffer)
                    if (read <= 0) break
                    output.write(buffer, 0, read)
                    written += read
                    onProgress(written.toFloat() / total.toFloat(), savingStage)
                }
            }
            output.flush()
            return written
        }

        val isGooglevideo = parsedUri.host?.lowercase(Locale.ROOT)?.endsWith("googlevideo.com") == true

        if (isGooglevideo && knownTotal != null && knownTotal > 0L) {
            val client = parsedUri.getQueryParameter("c")?.uppercase(Locale.ROOT).orEmpty()
            val chunkSize = if (client == "ANDROID_VR" || client.startsWith("TVHTML5_SIMPLY")) {
                NARROW_CHUNK_BYTES
            } else {
                CHUNK_BYTES
            }
            return streamChunkedHttpRanges(
                streamUrl = streamUrl,
                parsedUri = parsedUri,
                knownTotal = knownTotal,
                chunkSize = chunkSize,
                output = output,
                wifiOnly = wifiOnly,
                headers = headers,
                buffer = buffer,
                cancelFlag = cancelFlag,
                onProgress = onProgress,
            )
        }

        // Direct single-request stream for non-googlevideo or unknown-length URLs.
        val response = openConnection(streamUrl, parsedUri, rangeHeader = null, extraHeaders = headers)
        return response.use { active ->
            val code = active.code
            if (code !in 200..299) {
                throw IOException("Download failed with HTTP $code")
            }
            val total = active.body.contentLength().takeIf { it > 0L } ?: knownTotal
            var written = 0L
            var bytesSinceWifiCheck = 0L
            active.body.byteStream().use { input ->
                while (true) {
                    checkCancelled(cancelFlag)
                    val read = input.read(buffer)
                    if (read <= 0) break
                    output.write(buffer, 0, read)
                    written += read
                    bytesSinceWifiCheck += read
                    if (wifiOnly && bytesSinceWifiCheck >= 262_144L) {
                        bytesSinceWifiCheck = 0L
                        if (isOnMeteredNetwork()) {
                            throw WifiOnlyNetworkException()
                        }
                    }
                    if (written > MAX_DOWNLOAD_AUDIO_BYTES) {
                        throw IOException("Download exceeds maximum allowed size ($MAX_DOWNLOAD_AUDIO_BYTES bytes)")
                    }
                    val fraction = if (total != null && total > 0L) {
                        written.toFloat() / total.toFloat()
                    } else {
                        0f
                    }
                    onProgress(fraction, downloadingStage)
                }
            }
            output.flush()
            written
        }
    }

    internal suspend fun streamChunkedHttpRanges(
        streamUrl: String,
        parsedUri: Uri?,
        knownTotal: Long,
        chunkSize: Long,
        output: OutputStream,
        wifiOnly: Boolean = false,
        headers: Map<String, String>,
        buffer: ByteArray = ByteArray(IO_BUFFER_BYTES),
        cancelFlag: AtomicBoolean,
        onProgress: (Float, String) -> Unit,
    ): Long {
        val downloadingStage = currentStrings().downloadStageDownloading
        var position = 0L
        while (position < knownTotal) {
            checkCancelled(cancelFlag)
            if (wifiOnly && isOnMeteredNetwork()) {
                throw WifiOnlyNetworkException()
            }
            val endInclusive = minOf(knownTotal - 1L, position + chunkSize - 1L)
            var attempt = 0
            while (position <= endInclusive) {
                checkCancelled(cancelFlag)
                val response = openConnection(
                    streamUrl = streamUrl,
                    parsedUri = parsedUri,
                    rangeHeader = "bytes=$position-$endInclusive",
                    extraHeaders = headers,
                )
                try {
                    response.use { active ->
                        val code = active.code
                        if (position > 0L && code != 206) {
                            throw IOException(
                                "Expected HTTP 206 Partial Content for range $position-$endInclusive, got HTTP $code",
                            )
                        }
                        if (code !in 200..299) {
                            throw IOException("HTTP $code while fetching range $position-$endInclusive")
                        }
                        if (code == 206) {
                            val contentRange = active.header("Content-Range")?.trim()
                            if (!contentRange.isNullOrEmpty() &&
                                contentRange.startsWith("bytes ", ignoreCase = true)
                            ) {
                                val rangeStart = contentRange
                                    .substringAfter(' ')
                                    .substringBefore('-')
                                    .trim()
                                    .toLongOrNull()
                                if (rangeStart != null && rangeStart != position) {
                                    throw IOException(
                                        "Unexpected Content-Range start $rangeStart (expected $position) for range $position-$endInclusive",
                                    )
                                }
                            }
                        }
                        var bytesInChunk = 0L
                        active.body.byteStream().use { input ->
                            while (true) {
                                checkCancelled(cancelFlag)
                                val read = input.read(buffer)
                                if (read <= 0) break
                                output.write(buffer, 0, read)
                                bytesInChunk += read
                                position += read
                                if (position > MAX_DOWNLOAD_AUDIO_BYTES) {
                                    throw IOException("Download exceeds maximum allowed size ($MAX_DOWNLOAD_AUDIO_BYTES bytes)")
                                }
                                onProgress(position.toFloat() / knownTotal.toFloat(), downloadingStage)
                            }
                        }
                        if (bytesInChunk <= 0L) {
                            throw IOException("Unexpected 0-byte EOF while fetching range $position-$endInclusive")
                        }
                    }
                    break
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: IOException) {
                    if (attempt >= 2) throw e
                    attempt++
                    kotlinx.coroutines.delay(attempt * 250L)
                }
            }
        }
        output.flush()
        return position
    }

    internal fun mergeDownloadedTrackRecord(
        existing: DownloadedTrackRecord?,
        incoming: DownloadedTrackRecord,
    ): DownloadedTrackRecord {
        if (existing == null) {
            return incoming
        }
        val mergedManual = existing.manualDownload || incoming.manualDownload
        val mergedCollections = (existing.syncedCollectionIds + incoming.syncedCollectionIds)
            .map(::normalizeCollectionOwnershipId)
            .filter { it.isNotEmpty() }
            .toSet()
        val mergedCollectionId = incoming.collectionId?.let(::normalizeCollectionOwnershipId)
            ?: existing.collectionId?.let(::normalizeCollectionOwnershipId)
            ?: mergedCollections.firstOrNull()
        val withOwnership = incoming.copy(
            collectionId = mergedCollectionId,
            manualDownload = mergedManual,
            syncedCollectionIds = mergedCollections,
        )
        if (existing.localVideoUri.isNullOrBlank()) {
            return withOwnership
        }
        return withOwnership.copy(
            localVideoUri = existing.localVideoUri,
            localVideoAudioUri = existing.localVideoAudioUri,
            videoQualityLabel = existing.videoQualityLabel,
            videoQualityHeight = existing.videoQualityHeight,
            videoFileSizeBytes = existing.videoFileSizeBytes,
            videoSyncSegments = existing.videoSyncSegments,
        )
    }

    private suspend fun checkCancelled(cancelFlag: AtomicBoolean) {
        currentCoroutineContext().ensureActive()
        if (cancelFlag.get()) {
            throw CancellationException("Download cancelled")
        }
    }

    private val downloadHttpClient by lazy {
        SonataHttpClient.derived(httpsOnly = false) {
            followRedirects(false)
            followSslRedirects(false)
            connectTimeout(CONNECT_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
            readTimeout(READ_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
        }
    }

    private fun probeContentLength(
        streamUrl: String,
        parsedUri: Uri,
        extraHeaders: Map<String, String> = emptyMap(),
    ): Long? {
        val response = openConnection(streamUrl, parsedUri, rangeHeader = "bytes=0-0", extraHeaders = extraHeaders)
        return try {
            response.use { active ->
                val code = active.code
                if (code == 206) {
                    val contentRange = active.header("Content-Range")
                    contentRange?.substringAfterLast('/')?.toLongOrNull()
                } else if (code in 200..299) {
                    active.body.contentLength().takeIf { it > 0L }
                } else {
                    null
                }
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun openConnection(
        streamUrl: String,
        parsedUri: Uri?,
        rangeHeader: String?,
        extraHeaders: Map<String, String> = emptyMap(),
    ): Response {
        val initialUrl = URL(streamUrl)
        var currentUrl = initialUrl
        var currentUri = parsedUri
        var currentExtraHeaders = extraHeaders
        var redirects = 0
        while (true) {
            val scheme = currentUrl.protocol.lowercase(Locale.ROOT)
            if (scheme != "http" && scheme != "https") {
                throw IOException("Unsupported stream protocol: $scheme")
            }
            val reqBuilder = Request.Builder().url(currentUrl.toString())
            val baseHeaders = currentUri?.let(::headersForUri) ?: mapOf("User-Agent" to DEFAULT_MOBILE_UA)
            baseHeaders.forEach { (key, value) -> reqBuilder.header(key, value) }
            currentExtraHeaders.forEach { (key, value) ->
                if (key.isNotBlank() && value.isNotBlank()) {
                    reqBuilder.header(key, value)
                }
            }
            if (rangeHeader != null) {
                reqBuilder.header("Range", rangeHeader)
            }
            val response = downloadHttpClient.newCall(reqBuilder.build()).execute()
            val code = response.code
            if (code in 300..399) {
                val location = response.header("Location")
                response.close()
                if (location.isNullOrBlank() || redirects >= MAX_REDIRECT_HOPS) {
                    throw IOException("Too many or invalid redirects while downloading ($code)")
                }
                val nextUrl = URL(currentUrl, location)
                val nextScheme = nextUrl.protocol.lowercase(Locale.ROOT)
                if (nextScheme != "http" && nextScheme != "https") {
                    throw IOException("Unsupported redirect protocol: $nextScheme")
                }
                if (currentUrl.protocol.equals("https", ignoreCase = true) &&
                    nextScheme == "http" &&
                    hasSensitiveAuthHeaders(currentExtraHeaders)
                ) {
                    throw IOException("Refusing HTTPS to HTTP downgrade redirect with credentials")
                }
                currentExtraHeaders = stripSensitiveHeadersOnCrossOriginRedirect(
                    initialUrl = initialUrl,
                    targetUrl = nextUrl,
                    headers = currentExtraHeaders,
                )
                currentUrl = nextUrl
                currentUri = Uri.parse(nextUrl.toString())
                redirects++
                continue
            }
            return response
        }
    }

    private fun headersForUri(uri: Uri): Map<String, String> {
        val host = uri.host?.lowercase(Locale.ROOT).orEmpty()
        if (!host.endsWith("googlevideo.com")) {
            return mapOf("User-Agent" to DEFAULT_MOBILE_UA)
        }
        val client = uri.getQueryParameter("c")?.uppercase(Locale.ROOT).orEmpty()
        val cver = uri.getQueryParameter("cver")
        return when {
            client == "VISIONOS" -> mapOf("User-Agent" to VISIONOS_UA)
            client.startsWith("IOS") -> mapOf(
                "User-Agent" to "com.google.ios.youtube/${cver ?: "20.10.4"} (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X)"
            )
            client == "ANDROID_VR" -> mapOf(
                "User-Agent" to "com.google.android.apps.youtube.vr.oculus/${cver ?: "1.65.10"} (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip"
            )
            client == "ANDROID_MUSIC" -> mapOf(
                "User-Agent" to "com.google.android.apps.youtube.music/${cver ?: "8.39.42"} (Linux; U; Android 15; en_US; Pixel 9 Pro; Build/AP4A.250205.002) gzip"
            )
            client.startsWith("ANDROID") -> mapOf(
                "User-Agent" to "com.google.android.youtube/${cver ?: "21.26.364"} (Linux; U; Android 15; en_US; Pixel 9 Pro; Build/AP4A.250205.002; Cronet/132.0.6834.79) gzip"
            )
            client == "WEB_REMIX" -> mapOf(
                "User-Agent" to WEB_UA,
                "Origin" to "https://music.youtube.com",
                "Referer" to "https://music.youtube.com/",
            )
            client.startsWith("TVHTML5") -> mapOf(
                "User-Agent" to TVHTML5_UA,
                "Origin" to "https://www.youtube.com",
                "Referer" to "https://www.youtube.com/",
            )
            client.startsWith("WEB") || client == "MWEB" -> mapOf(
                "User-Agent" to WEB_UA,
                "Origin" to "https://www.youtube.com",
                "Referer" to "https://www.youtube.com/",
            )
            else -> mapOf(
                "User-Agent" to "com.google.ios.youtube/${cver ?: "20.10.4"} (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X)"
            )
        }
    }

    private fun uriExists(uriString: String): Boolean {
        val uri = Uri.parse(uriString)
        return when (uri.scheme) {
            "file" -> uri.path?.let { File(it).isFile } == true
            "content" -> runCatching {
                appContext.contentResolver.openAssetFileDescriptor(uri, "r")?.use { true } ?: false
            }.getOrDefault(false)
            else -> File(uriString).isFile
        }
    }

    private fun deleteBackedMedia(uriString: String) {
        dev.sonata.android.data.runCatchingUnit {
            val trimmed = uriString.trim()
            if (trimmed.startsWith("/")) {
                File(trimmed).delete()
                return
            }
            if (trimmed.startsWith("file://", ignoreCase = true)) {
                val path = runCatching { java.net.URI(trimmed).path }.getOrNull()
                    ?: trimmed.removePrefix("file://")
                File(path).delete()
                return
            }
            val uri = Uri.parse(trimmed) ?: return
            when (uri.scheme) {
                "file" -> uri.path?.let { File(it).delete() }
                "content" -> appContext.contentResolver.delete(uri, null, null)
                else -> File(trimmed).delete()
            }
        }
    }

    private fun pruneMissingRecord(videoId: String) {
        synchronized(indexLock) {
            val target = _downloads.value.firstOrNull { it.videoId == videoId }
            val updated = _downloads.value.filterNot { it.videoId == videoId }
            if (updated.size != _downloads.value.size) {
                persistAndPublishLocked(updated)
                target?.localVideoUri?.let(::deleteBackedMedia)
                target?.localVideoAudioUri?.let(::deleteBackedMedia)
            }
        }
    }

    private fun pruneMissingVideo(videoId: String) {
        var clearedVideo: String? = null
        var clearedAudio: String? = null
        synchronized(indexLock) {
            val current = _downloads.value
            val existing = current.firstOrNull { it.videoId == videoId } ?: return
            clearedVideo = existing.localVideoUri
            clearedAudio = existing.localVideoAudioUri
            val updated = current.map { rec ->
                if (rec.videoId == videoId) {
                    rec.copy(
                        localVideoUri = null,
                        localVideoAudioUri = null,
                        videoQualityLabel = null,
                        videoQualityHeight = 0,
                        videoFileSizeBytes = 0L,
                        videoSyncSegments = emptyList(),
                    )
                } else {
                    rec
                }
            }
            persistAndPublishLocked(updated)
        }
        clearedVideo?.let(::deleteBackedMedia)
        clearedAudio?.let(::deleteBackedMedia)
    }

    private fun privateDownloadsDir(): File =
        File(appContext.filesDir, "downloads").apply { mkdirs() }

    private fun privateVideoDownloadsDir(): File =
        File(privateDownloadsDir(), "videos").apply { mkdirs() }

    private fun allowedLocalSourceRoots(): List<File> = listOfNotNull(
        appContext.cacheDir,
        appContext.filesDir,
        privateDownloadsDir(),
        appContext.externalCacheDir,
        appContext.getExternalFilesDir(Environment.DIRECTORY_MUSIC),
    )

    private fun resolveContainedLocalFile(streamUrl: String): File {
        val rawPath = if (streamUrl.startsWith("file://", ignoreCase = true)) {
            runCatching { java.net.URI(streamUrl).path }.getOrNull()
                ?: streamUrl.removePrefix("file://")
        } else {
            streamUrl
        }
        val candidate = File(rawPath)
        if (!isCanonicalFileWithinAllowedRoots(candidate, allowedLocalSourceRoots())) {
            throw SecurityException("Refusing local file outside Sonata's allowed directories")
        }
        return candidate.canonicalFile
    }

    private fun persistAndPublishLocked(records: List<DownloadedTrackRecord>, durable: Boolean = false) {
        val array = JSONArray()
        records.forEach { rec ->
            array.put(
                JSONObject().apply {
                    put("videoId", rec.videoId)
                    put("title", rec.title)
                    put("artist", rec.artist)
                    if (rec.album != null) put("album", rec.album)
                    put("durationSecs", rec.durationSecs)
                    if (rec.coverUrl != null) put("coverUrl", rec.coverUrl)
                    put("localUri", rec.localUri)
                    put("fileSizeBytes", rec.fileSizeBytes)
                    put("downloadedAtMs", rec.downloadedAtMs)
                    if (rec.codec != null) put("codec", rec.codec)
                    if (rec.collectionId != null) put("collectionId", rec.collectionId)
                    put("manualDownload", rec.manualDownload)
                    if (rec.syncedCollectionIds.isNotEmpty()) {
                        put("syncedCollectionIds", JSONArray(rec.syncedCollectionIds.sorted()))
                    }
                    if (rec.localVideoUri != null) put("localVideoUri", rec.localVideoUri)
                    if (rec.localVideoAudioUri != null) put("localVideoAudioUri", rec.localVideoAudioUri)
                    if (rec.videoQualityLabel != null) put("videoQualityLabel", rec.videoQualityLabel)
                    if (rec.videoQualityHeight > 0) put("videoQualityHeight", rec.videoQualityHeight)
                    if (rec.videoFileSizeBytes > 0L) put("videoFileSizeBytes", rec.videoFileSizeBytes)
                    if (rec.losslessMissCount > 0) put("losslessMissCount", rec.losslessMissCount)
                    if (rec.lastLosslessCheckAtMs > 0L) put("lastLosslessCheckAtMs", rec.lastLosslessCheckAtMs)
                    if (rec.videoSyncSegments.isNotEmpty()) {
                        put(
                            "videoSyncSegments",
                            JSONArray().apply {
                                rec.videoSyncSegments.forEach { seg ->
                                    put(
                                        JSONObject().apply {
                                            put("m", seg.musicStartMs.toLong())
                                            put("v", seg.videoStartMs.toLong())
                                            put("d", seg.durationMs.toLong())
                                        }
                                    )
                                }
                            }
                        )
                    }
                }
            )
        }
        val edit = prefs.edit().putString(KEY_RECORDS_JSON, array.toString())
        if (durable) {
            if (!edit.commit()) throw IOException("DOWNLOAD_INDEX_WRITE_FAILED")
        } else edit.apply()
        _downloads.value = records
        _totalBytes.value = records.sumOf { it.totalSizeBytes }
    }

    private fun persistSyncedCollectionsLocked(ids: Set<String>) {
        val normalized = ids.map(::normalizeCollectionOwnershipId).filter { it.isNotEmpty() }.toSortedSet()
        val array = JSONArray()
        normalized.forEach { array.put(it) }
        prefs.edit().putString(KEY_SYNCED_COLLECTIONS_JSON, array.toString()).apply()
        _syncedCollectionIds.value = normalized
    }

    private fun parsePersistedSyncedCollections(records: List<DownloadedTrackRecord>): Pair<Set<String>, Boolean> {
        val raw = prefs.getString(KEY_SYNCED_COLLECTIONS_JSON, null)
        if (raw == null) {
            val seeded = records.flatMapTo(LinkedHashSet()) { rec ->
                rec.syncedCollectionIds.map(::normalizeCollectionOwnershipId).filter { it.isNotEmpty() }
            }
            return seeded to seeded.isNotEmpty()
        }
        val parsed = runCatching {
            val array = JSONArray(raw)
            buildSet {
                for (i in 0 until array.length()) {
                    val norm = array.optString(i).takeIf { it.isNotBlank() }?.let(::normalizeCollectionOwnershipId)
                    if (!norm.isNullOrEmpty()) add(norm)
                }
            }
        }.getOrDefault(emptySet())
        return parsed to false
    }

    private fun loadPersistedSyncedCollectionsLocked(records: List<DownloadedTrackRecord>): Set<String> {
        val (ids, needsSeedPersist) = parsePersistedSyncedCollections(records)
        if (needsSeedPersist && ids.isNotEmpty()) {
            persistSyncedCollectionsLocked(ids)
        }
        return ids
    }

    private fun loadPersistedRecords(): List<DownloadedTrackRecord> {
        val raw = prefs.getString(KEY_RECORDS_JSON, null) ?: return emptyList()
        val fallbackStrings = currentStrings()
        return runCatching {
            val array = JSONArray(raw)
            buildList(array.length()) {
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i) ?: continue
                    val videoId = obj.optString("videoId").takeIf { it.isNotBlank() } ?: continue
                    val localUri = obj.optString("localUri").takeIf { it.isNotBlank() } ?: continue
                    val parsedSyncSegments = obj.optJSONArray("videoSyncSegments")?.let { segArr ->
                        buildList(segArr.length()) {
                            for (j in 0 until segArr.length()) {
                                val sObj = segArr.optJSONObject(j) ?: continue
                                val dur = sObj.optLong("d", 0L)
                                if (dur <= 0L) continue
                                add(
                                    AndroidMusicVideoSyncSegment(
                                        musicStartMs = sObj.optLong("m", 0L).coerceAtLeast(0L).toULong(),
                                        videoStartMs = sObj.optLong("v", 0L).coerceAtLeast(0L).toULong(),
                                        durationMs = dur.toULong(),
                                    )
                                )
                            }
                        }
                    }.orEmpty()
                    val legacyCollectionId = obj.optString("collectionId")
                        .takeIf { it.isNotBlank() }
                        ?.let(::normalizeCollectionOwnershipId)
                    val parsedManualDownload = if (obj.has("manualDownload")) {
                        obj.optBoolean("manualDownload", false)
                    } else {
                        legacyCollectionId == null
                    }
                    val parsedSyncedCollections = if (obj.has("syncedCollectionIds")) {
                        obj.optJSONArray("syncedCollectionIds")?.let { arr ->
                            buildSet {
                                for (j in 0 until arr.length()) {
                                    val cid = arr.optString(j).takeIf { it.isNotBlank() }
                                        ?.let(::normalizeCollectionOwnershipId)
                                    if (!cid.isNullOrEmpty()) add(cid)
                                }
                            }
                        } ?: emptySet()
                    } else {
                        legacyCollectionId?.let { setOf(it) } ?: emptySet()
                    }
                    add(
                        DownloadedTrackRecord(
                            videoId = videoId,
                            title = obj.optString("title").ifBlank { fallbackStrings.unknownTrack },
                            artist = obj.optString("artist").ifBlank { fallbackStrings.unknownArtist },
                            album = obj.optString("album").takeIf { it.isNotBlank() },
                            durationSecs = obj.optLong("durationSecs", 0L),
                            coverUrl = resolveCoverUrl(
                                videoId,
                                obj.optString("coverUrl").takeIf { it.isNotBlank() },
                            ),
                            localUri = localUri,
                            fileSizeBytes = obj.optLong("fileSizeBytes", 0L),
                            downloadedAtMs = obj.optLong("downloadedAtMs", 0L),
                            codec = obj.optString("codec").takeIf { it.isNotBlank() },
                            collectionId = legacyCollectionId ?: parsedSyncedCollections.firstOrNull(),
                            manualDownload = parsedManualDownload,
                            syncedCollectionIds = parsedSyncedCollections,
                            localVideoUri = obj.optString("localVideoUri").takeIf { it.isNotBlank() },
                            localVideoAudioUri = obj.optString("localVideoAudioUri").takeIf { it.isNotBlank() },
                            videoQualityLabel = obj.optString("videoQualityLabel").takeIf { it.isNotBlank() },
                            videoQualityHeight = obj.optInt("videoQualityHeight", 0),
                            videoFileSizeBytes = obj.optLong("videoFileSizeBytes", 0L),
                            videoSyncSegments = parsedSyncSegments,
                            losslessMissCount = obj.optInt("losslessMissCount", 0).coerceAtLeast(0),
                            lastLosslessCheckAtMs = obj.optLong("lastLosslessCheckAtMs", 0L).coerceAtLeast(0L),
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun detectAudioContainer(uri: Uri): String? {
        val prefix = appContext.contentResolver.openInputStream(uri)?.use { input ->
            val bytes = ByteArray(12)
            var count = 0
            while (count < bytes.size) {
                val read = input.read(bytes, count, bytes.size - count)
                if (read < 0) break
                count += read
            }
            bytes.copyOf(count)
        } ?: return null
        return when {
            prefix.size >= 4 && String(prefix, 0, 4, Charsets.US_ASCII) == "fLaC" -> "audio/flac"
            prefix.size >= 8 && String(prefix, 4, 4, Charsets.US_ASCII) == "ftyp" -> "audio/mp4"
            prefix.size >= 4 && String(prefix, 0, 4, Charsets.US_ASCII) == "OggS" -> "audio/ogg"
            prefix.size >= 4 && prefix.take(4) == listOf(0x1a.toByte(), 0x45.toByte(), 0xdf.toByte(), 0xa3.toByte()) -> "audio/webm"
            else -> null
        }
    }

    private fun verifyDownloadedAudio(uri: Uri, expectLossless: Boolean = true) {
        val extractor = android.media.MediaExtractor()
        try {
            extractor.setDataSource(appContext, uri, null)
            val valid = (0 until extractor.trackCount).any { index ->
                val mime = extractor.getTrackFormat(index).getString(android.media.MediaFormat.KEY_MIME)
                if (expectLossless) {
                    mime == "audio/flac" || mime == "audio/alac"
                } else {
                    mime?.startsWith("audio/") == true
                }
            }
            if (!valid) throw IOException(if (expectLossless) "LOSSLESS_REQUIRED" else "AUDIO_REQUIRED")
        } finally {
            extractor.release()
        }
    }

    private fun inferMimeType(uri: Uri, codecHint: String?): String {
        val mimeParam = uri.getQueryParameter("mime")?.lowercase(Locale.ROOT).orEmpty()
        if (mimeParam.startsWith("audio/")) return mimeParam
        val path = uri.path.orEmpty().lowercase(Locale.ROOT)
        if (path.endsWith(".m4a") || path.endsWith(".mp4")) return "audio/mp4"
        val hint = codecHint?.lowercase(Locale.ROOT).orEmpty()
        return when {
            "flac" in hint -> "audio/flac"
            "opus" in hint || "webm" in hint -> "audio/webm"
            "mp3" in hint -> "audio/mpeg"
            else -> "audio/mp4"
        }
    }

    private fun extensionForMime(mimeType: String): String = when {
        mimeType.contains("flac") -> "flac"
        mimeType.contains("webm") || mimeType.contains("opus") -> "webm"
        mimeType.contains("mpeg") || mimeType.contains("mp3") -> "mp3"
        mimeType.contains("ogg") -> "ogg"
        else -> "m4a"
    }

    private fun inferVideoMimeType(uri: Uri, mimeHint: String?): String {
        val hint = mimeHint?.lowercase(Locale.ROOT).orEmpty()
        if (hint.startsWith("video/")) return hint
        val mimeParam = uri.getQueryParameter("mime")?.lowercase(Locale.ROOT).orEmpty()
        if (mimeParam.startsWith("video/")) return mimeParam
        return if ("webm" in hint || "vp9" in hint) "video/webm" else "video/mp4"
    }

    private fun extensionForVideoMime(mimeType: String): String =
        if (mimeType.contains("webm")) "webm" else "mp4"

    /** Snapshot of offline download usage and free space on the selected storage target. */
    @Immutable
    data class DownloadStorageStats(
        val trackCount: Int,
        val downloadedBytes: Long,
        val availableBytes: Long,
        val totalBytes: Long,
        val locationLabel: String,
    )

    fun queryStorageStats(
        location: DownloadStorageLocation,
        relativePath: String? = null,
    ): DownloadStorageStats {
        val records = _downloads.value
        val used = _totalBytes.value
        val targetDir = when (location) {
            DownloadStorageLocation.INTERNAL -> appContext.filesDir
            DownloadStorageLocation.EXTERNAL -> appContext.getExternalFilesDir(Environment.DIRECTORY_MUSIC)
                ?: Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC)
                ?: appContext.filesDir
        }
        val (avail, total) = runCatching {
            val stat = StatFs(targetDir.absolutePath)
            stat.availableBytes to stat.totalBytes
        }.getOrDefault(0L to 0L)
        // Keep canonical English labels so UI callers matching "External" localize cleanly in all languages.
        val label = when (location) {
            DownloadStorageLocation.INTERNAL -> EnglishSonataStrings.storageInternalLabel
            DownloadStorageLocation.EXTERNAL -> {
                val clean = relativePath?.trim()?.takeIf { it.isNotEmpty() }
                if (clean != null) "External · $clean" else EnglishSonataStrings.storageExternalLabel
            }
        }
        return DownloadStorageStats(
            trackCount = records.size,
            downloadedBytes = used,
            availableBytes = avail,
            totalBytes = total,
            locationLabel = label,
        )
    }

    internal fun resolveCoverUrl(videoId: String, coverUrl: String?): String? =
        coverUrl?.takeIf { it.isNotBlank() }
            ?: resolveYtmFallbackCoverUrl(videoId)

    private fun sanitizeId(id: String): String =
        id.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "track" }

    private fun safeFolderSegment(value: String, fallback: String): String =
        value.trim()
            .replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_")
            .trim('.', ' ')
            .take(96)
            .ifBlank { fallback }

    private fun normalizeExportFolder(value: String): String {
        val segments = value.split('/', '\\')
            .map { safeFolderSegment(it, "") }
            .filter { it.isNotBlank() && it != "." && it != ".." }
        return if (segments.isEmpty()) DEFAULT_EXPORT_PATH else segments.joinToString("/")
    }

    private fun trackRelativeDirectory(track: DownloadedTrackInput, root: String): String =
        listOf(
            normalizeExportFolder(root),
            safeFolderSegment(track.artist, "Unknown Artist"),
            safeFolderSegment(track.album.orEmpty(), "Singles"),
        ).joinToString(File.separator)

    private fun buildTrackFileName(title: String, videoId: String, extension: String): String =
        "${safeFolderSegment(title, "track")}-${sanitizeId(videoId)}.$extension"

    private fun buildDisplayName(artist: String, title: String, videoId: String, ext: String): String {
        val cleanArtist = artist.replace(Regex("[\\\\/:*?\"<>|]"), "").trim()
        val cleanTitle = title.replace(Regex("[\\\\/:*?\"<>|]"), "").trim()
        val stem = when {
            cleanArtist.isNotEmpty() && cleanTitle.isNotEmpty() -> "$cleanArtist - $cleanTitle"
            cleanTitle.isNotEmpty() -> cleanTitle
            else -> sanitizeId(videoId)
        }.take(96).trimEnd('.', ' ')
        return "$stem.$ext"
    }

    companion object {
        const val LIKED_MUSIC_COLLECTION_ID = "VLLM"

        internal fun normalizeCollectionOwnershipId(collectionId: String): String {
            val trimmed = collectionId.trim()
            if (trimmed.isEmpty()) return ""
            if (trimmed.equals("LM", ignoreCase = true) ||
                trimmed.equals(LIKED_MUSIC_COLLECTION_ID, ignoreCase = true)
            ) {
                return LIKED_MUSIC_COLLECTION_ID
            }
            if (trimmed.startsWith("VL") && trimmed.length > 2 && !trimmed.contains(' ')) {
                val stripped = trimmed.substring(2)
                return if (stripped.equals("LM", ignoreCase = true)) {
                    LIKED_MUSIC_COLLECTION_ID
                } else {
                    stripped
                }
            }
            return trimmed
        }

        internal fun isCanonicalFileWithinAllowedRoots(
            candidate: File,
            allowedRoots: List<File>,
        ): Boolean {
            val canonicalCandidate = runCatching { candidate.canonicalFile }.getOrNull() ?: return false
            val candidateName = canonicalCandidate.name.lowercase(Locale.ROOT)
            if (candidateName.endsWith(".cookie") || candidateName.endsWith(".key") || candidateName.contains(".db")) {
                return false
            }
            val candidatePath = canonicalCandidate.toPath()
            return allowedRoots.any { root ->
                val canonicalRoot = runCatching { root.canonicalFile.toPath() }.getOrNull()
                    ?: return@any false
                candidatePath.startsWith(canonicalRoot)
            }
        }

        private const val PREFS_NAME = "sonata_downloads"
        private const val KEY_RECORDS_JSON = "downloaded_records_v1"
        private const val KEY_SYNCED_COLLECTIONS_JSON = "synced_collections_v1"
        private const val DEFAULT_EXPORT_PATH = "Music/Sonata"
        private const val CHUNK_BYTES = 1024L * 1024L
        private const val NARROW_CHUNK_BYTES = 512L * 1024L
        private const val PROGRESS_MIN_DELTA = 0.02f
        private const val PROGRESS_MIN_INTERVAL_MS = 120L
        private const val MAX_REDIRECT_HOPS = 5
        private const val MAX_DOWNLOAD_AUDIO_BYTES = 512L * 1024L * 1024L

        private val SENSITIVE_HEADER_NAMES = setOf(
            "authorization",
            "cookie",
            "x-emby-token",
            "x-mediabrowser-token",
        )

        internal fun isSameOriginUrl(a: URL, b: URL): Boolean {
            if (!a.protocol.equals(b.protocol, ignoreCase = true)) return false
            if (!a.host.equals(b.host, ignoreCase = true)) return false
            val portA = if (a.port != -1) a.port else a.defaultPort
            val portB = if (b.port != -1) b.port else b.defaultPort
            return portA == portB
        }

        internal fun hasSensitiveAuthHeaders(headers: Map<String, String>): Boolean =
            headers.keys.any { it.lowercase(Locale.ROOT) in SENSITIVE_HEADER_NAMES }

        internal fun stripSensitiveHeadersOnCrossOriginRedirect(
            initialUrl: URL,
            targetUrl: URL,
            headers: Map<String, String>,
        ): Map<String, String> {
            if (headers.isEmpty() || isSameOriginUrl(initialUrl, targetUrl)) {
                return headers
            }
            return headers.filterKeys { key ->
                key.lowercase(Locale.ROOT) !in SENSITIVE_HEADER_NAMES
            }
        }
        private const val IO_BUFFER_BYTES = 64 * 1024
        private const val CONNECT_TIMEOUT_MS = 30_000
        private const val READ_TIMEOUT_MS = 180_000

        private const val VISIONOS_UA =
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 " +
                "(KHTML, like Gecko) Version/26.0 Safari/605.1.15"
        private const val WEB_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/141.0.0.0 Safari/537.36"
        private const val TVHTML5_UA =
            "Mozilla/5.0 (SMART-TV; Linux; Tizen 2.4.0) AppleWebKit/538.1 " +
                "(KHTML, like Gecko) Version/2.4.0 TV Safari/538.1"
        private const val DEFAULT_MOBILE_UA =
            "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 Chrome/131.0.0.0 Mobile Safari/537.36"
    }
}
