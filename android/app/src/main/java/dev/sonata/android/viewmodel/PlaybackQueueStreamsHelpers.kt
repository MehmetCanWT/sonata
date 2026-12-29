/*
 * Domain controller owning PlaybackUiState, LyricsUiState, MediaController lifecycle,
 * playback generation/recovery/atomic-swap contracts, crossfade/automix staging,
 * lyrics & canvas resolution, sleep timer, and position polling.
 */
package dev.sonata.android.viewmodel

import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import dev.sonata.android.SonataViewModel
import dev.sonata.android.data.AudioQualityTier
import dev.sonata.android.data.MediaStreamGateway
import dev.sonata.android.data.SonataSettingsState
import dev.sonata.android.data.isPersonalTrackId
import dev.sonata.android.data.runSuspendCatching
import dev.sonata.android.playback.PlaybackEligibility
import dev.sonata.android.playback.PlaybackQueueShuffler
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.sonata_android.AndroidResolvedStream
import uniffi.sonata_android.AndroidTrack
import java.io.File

internal fun PlaybackQueueController.startPositionPoller() {
        scope.launch {
            _playbackState
                .map { it.isPlaying && !it.isBuffering && it.activeTrack != null }
                .distinctUntilChanged()
                .collectLatest { activelyPlaying ->
                    if (!activelyPlaying) return@collectLatest
                    var lastTickMs = SystemClock.elapsedRealtime()
                    while (isActive) {
                        val nowMs = SystemClock.elapsedRealtime()
                        val deltaMs = (nowMs - lastTickMs).coerceAtLeast(0L)
                        lastTickMs = nowMs
                        val ctrl = controller
                        val activeTrack = _playbackState.value.activeTrack
                        val activeId = activeTrack?.id
                        if (ctrl != null &&
                            activeTrack != null &&
                            activeId != null &&
                            ctrl.currentMediaItem?.mediaId == activeId &&
                            ctrl.playbackState == Player.STATE_READY &&
                            ctrl.isPlaying
                        ) {
                            // During projection the phone and car must sample the same player clock.
                            val positionMs = audioCoordinator.carPlaybackPositionMs(activeId)
                                ?: ctrl.currentPosition.coerceAtLeast(0L)
                            playbackClock.sync(
                                positionMs = positionMs,
                                durationMs = ctrl.duration.coerceAtLeast(0L),
                            )
                            audioCoordinator.refreshDynamicNormalizationGainDb()
                            val gen = playbackGeneration.current
                            scrobbleAndStatsTracker.consumeNowPlaying(gen)?.let { startedTrack ->
                                onDispatchScrobbleNowPlaying(startedTrack)
                            }
                            val outcome = scrobbleAndStatsTracker.advance(gen, deltaMs)
                            val scrobbleTs = outcome.scrobbleTriggerTimestampUnix
                            val triggeredTrack = outcome.track
                            if (triggeredTrack != null && scrobbleTs != null) {
                                onDispatchScrobbleSubmit(triggeredTrack, scrobbleTs.toULong())
                            }
                            // Only finalize stats early when the track crosses 80% completion;
                            // partial listens and early skips are finalized with exact played seconds on track switch.
                            val activeTrackRef = _playbackState.value.activeTrack
                            val durSecs = activeTrackRef?.durationSecs?.toLong()?.takeIf { it > 0L }
                                ?: triggeredTrack?.durationSecs?.toLong()?.takeIf { it > 0L }
                                ?: (ctrl.duration / 1_000L).takeIf { it > 0L }
                            if (activeTrackRef != null && durSecs != null) {
                                val posSecs = positionMs / 1_000L
                                if (posSecs * 100L >= durSecs * 80L) {
                                    scrobbleAndStatsTracker.finalizeActiveOutcome()?.let { fin ->
                                        dispatchFinalizedOutcome(fin)
                                    }
                                }
                            }
                            maybePersistPositionTick(activeId, positionMs, nowMs)
                        }
                        delay(200L)
                    }
                }
        }
    }

internal suspend fun PlaybackQueueController.resolveOrAwaitTrackStream(
        media: MediaStreamGateway,
        track: AndroidTrack,
    ): AndroidResolvedStream? {
        getCachedStream(track.id)?.let { return it }
        if (isPersonalTrackId(track.id)) return null
        val newDeferred = CompletableDeferred<AndroidResolvedStream?>()
        val existing = inFlightStreamResolutions.putIfAbsent(track.id, newDeferred)
        if (existing != null) {
            return existing.await()
        }
        return try {
            val resolved = if (track.id.startsWith("jiosaavn:")) {
                runSuspendCatching {
                    val js = media.resolveJiosaavnById(track.id) ?: error("JioSaavn stream unavailable")
                    AndroidResolvedStream(url = js.url, badge = js.badge, headers = emptyList())
                }.getOrNull()
            } else {
                val res = runSuspendCatching { media.resolveStream(track) }
                res.onFailure { err ->
                    Log.w("SonataExtPlay", "resolveStream failed id=${track.id}: ${err.message}", err)
                    val msg = err.message.orEmpty().lowercase()
                    if (msg.contains("verify_required") || msg.contains("verification_required") || msg.contains("verification required")) {
                        val pending = extensionsProvider()?.let { ext ->
                            runSuspendCatching { ext.extensionsPendingVerification(null) }.getOrNull()
                        }
                        val extId = pending?.extensionId.orEmpty()
                        val authUrl = pending?.authUrl.orEmpty()
                        if (extId.isNotBlank() && authUrl.isNotBlank()) {
                            onExtensionVerificationRequired(extId, authUrl, track)
                        }
                    }
                }
                res.getOrNull()
            }
            if (resolved != null) {
                putCachedStream(track.id, resolved)
            }
            newDeferred.complete(resolved)
            resolved
        } catch (t: Throwable) {
            newDeferred.complete(null)
            throw t
        } finally {
            inFlightStreamResolutions.remove(track.id, newDeferred)
        }
    }

internal fun PlaybackQueueController.qualityUpgradeSignature(settings: SonataSettingsState): String =
        "${settings.audioQuality.name}|${settings.preferHighQuality}|${settings.effectiveJioSaavnEnabled()}"

internal fun PlaybackQueueController.selectPrecacheTracks(
        queue: List<AndroidTrack>,
        currentIndex: Int,
        repeatMode: Int,
        shuffleEnabled: Boolean,
    ): List<AndroidTrack> {
        if (queue.isEmpty() || currentIndex !in queue.indices) return emptyList()
        val adjacent = PlaybackEligibility.selectAdjacentPrecacheCandidates(
            queue = queue,
            currentIndex = currentIndex,
            lookaheadCount = 2,
            includePrevious = true,
            repeatMode = repeatMode,
        )
        val wrappingShuffledRepeatAll = shuffleEnabled &&
            repeatMode == Player.REPEAT_MODE_ALL &&
            queue.size > 1 &&
            currentIndex == queue.lastIndex
        if (!wrappingShuffledRepeatAll) return adjacent
        val nextCycleFirst = resolveOrPrepareRepeatReshuffle(queue, queue.getOrNull(currentIndex)).firstOrNull()
        return buildList {
            if (nextCycleFirst != null && nextCycleFirst.id != queue[currentIndex].id) add(nextCycleFirst)
            adjacent.forEach(::add)
        }.distinctBy { it.id }
    }

internal suspend fun PlaybackQueueController.resolveQualityUpgradeForTrack(
        engine: MediaStreamGateway,
        track: AndroidTrack,
        currentStream: AndroidResolvedStream,
        settings: SonataSettingsState,
    ): AndroidResolvedStream? {
        if (settings.personalOnlyMode || isPersonalTrackId(track.id)) return null
        val qualityTier = settings.audioQuality
        if (!settings.preferHighQuality || qualityTier == AudioQualityTier.LOW) return null

        val lowerBadge = currentStream.badge.lowercase()
        val initialIsLossless = lowerBadge.contains("flac") ||
            lowerBadge.contains("lossless") ||
            lowerBadge.contains("alac")
        if (initialIsLossless) return null

        if (dev.sonata.android.data.isExtensionTrackId(track.id)) {
            if (qualityTier != AudioQualityTier.LOSSLESS) return null
            return runSuspendCatching { engine.resolveHifiUpgrade(track, currentStream) }
                .getOrNull()?.takeIf { isLosslessBadge(it.badge) }
        }

        val isOfflinePlayback = currentStream.url.startsWith("file:") || currentStream.url.startsWith("content:") ||
            lowerBadge.startsWith("offline")
        val rawKbps = SonataViewModel.parseBitrateKbps(currentStream.badge)
        val baselineKbps = if (rawKbps > 0) rawKbps else if (isOfflinePlayback) 160 else 0
        val ceilingKbps = when (qualityTier) {
            AudioQualityTier.LOW -> 96
            AudioQualityTier.MEDIUM -> 160
            AudioQualityTier.HIGH -> 320
            AudioQualityTier.LOSSLESS -> Int.MAX_VALUE
        }
        if (baselineKbps >= ceilingKbps) return null

        val signedIn = signedInProvider()
        val allowYtmUpgrade = !track.id.startsWith("jiosaavn:") && when (qualityTier) {
            AudioQualityTier.LOW -> false
            AudioQualityTier.MEDIUM -> baselineKbps in 1..135
            AudioQualityTier.HIGH -> baselineKbps < 240 || (!isOfflinePlayback && SonataViewModel.shouldUpgradeStreamBadge(currentStream.badge, signedIn))
            AudioQualityTier.LOSSLESS -> true
        }
        val allowJioSaavnUpgrade = settings.effectiveJioSaavnEnabled() &&
            !track.id.startsWith("jiosaavn:") &&
            (qualityTier == AudioQualityTier.HIGH || qualityTier == AudioQualityTier.LOSSLESS) &&
            baselineKbps < 320
        if (!allowYtmUpgrade && !allowJioSaavnUpgrade) return null

        var upgraded: AndroidResolvedStream? = if (allowYtmUpgrade) {
            val probeStream = if (isOfflinePlayback) {
                currentStream.copy(url = "https://offline.local", badge = "AAC ${baselineKbps}kbps · Cached")
            } else {
                currentStream
            }
            runSuspendCatching { engine.resolveHifiUpgrade(track, probeStream) }
                .getOrNull()
                ?.takeIf { cand ->
                    val candKbps = SonataViewModel.parseBitrateKbps(cand.badge)
                    val candLossless = isLosslessBadge(cand.badge)
                    val fitsTier = qualityTier == AudioQualityTier.LOSSLESS || (!candLossless && (candKbps == 0 || candKbps <= ceilingKbps))
                    val improves = (candLossless && qualityTier == AudioQualityTier.LOSSLESS) || candKbps > baselineKbps
                    fitsTier && improves
                }
        } else {
            null
        }

        if (allowJioSaavnUpgrade) {
            val bestSoFar = upgraded ?: currentStream
            val bestIsLossless = bestSoFar.badge.contains("FLAC", ignoreCase = true) ||
                bestSoFar.badge.contains("Lossless", ignoreCase = true)
            val bestKbps = SonataViewModel.parseBitrateKbps(bestSoFar.badge).let { if (it > 0) it else baselineKbps }
            if (!bestIsLossless && bestKbps < 320) {
                val jioMatch = runSuspendCatching {
                    engine.findJiosaavnUpgrade(track, bestKbps.coerceAtLeast(0).toUInt())
                }.getOrNull()
                val jioKbps = jioMatch?.bitrateKbps?.toInt() ?: 0
                if (jioMatch != null && jioKbps > bestKbps && jioKbps <= ceilingKbps) {
                    Log.i(
                        "SonataStream",
                        "JioSaavn quality upgrade for '${track.title}': ${bestKbps}kbps -> ${jioKbps}kbps",
                    )
                    upgraded = AndroidResolvedStream(
                        url = jioMatch.url,
                        badge = jioMatch.badge,
                        headers = emptyList(),
                    )
                }
            }
        }
        return upgraded
    }

internal suspend fun PlaybackQueueController.resolvePrefetchList(
        engine: MediaStreamGateway,
        candidates: List<AndroidTrack>,
        expectedGeneration: Long? = null,
    ) {
        val currentSettings = preferences.state.value
        val qualitySig = qualityUpgradeSignature(currentSettings)
        for (track in candidates) {
            kotlin.coroutines.coroutineContext.ensureActive()
            if (expectedGeneration != null && !playbackGeneration.isCurrent(expectedGeneration)) return
            if (isPersonalTrackId(track.id)) continue
            val existingCached = getCachedStream(track.id)
            val baseStream = existingCached ?: resolveOrAwaitTrackStream(engine, track)
            if (baseStream != null && existingCached == null) {
                val itagMatch = PlaybackQueueController.ITAG_REGEX.find(baseStream.url)?.groupValues?.getOrNull(1) ?: "local"
                Log.i(
                    "SonataStream",
                    "prefetched track=${track.id} title=\"${track.title}\" itag=$itagMatch badge=\"${baseStream.badge}\"",
                )
                val generationStillValid = expectedGeneration == null || playbackGeneration.isCurrent(expectedGeneration)
                if (generationStillValid &&
                    _playbackState.value.activeTrack?.id == track.id &&
                    !_playbackState.value.isPlaying
                ) {
                    setBaseStreamBadge(track.id, baseStream.badge)
                    val compactBadge = dev.sonata.android.data.formatCompactQualityBadge(baseStream.badge)
                    saveActiveTrackToPrefs(track, compactBadge)
                    _playbackState.update { it.copy(streamBadge = compactBadge) }
                }
                stageCrossfadeNextIfEligible()
            }
            if (baseStream != null && upgradedStreamQualityByTrackId[track.id] != qualitySig) {
                kotlin.coroutines.coroutineContext.ensureActive()
                if (expectedGeneration != null && !playbackGeneration.isCurrent(expectedGeneration)) return
                val upgraded = resolveQualityUpgradeForTrack(engine, track, baseStream, currentSettings)
                if (upgraded != null) {
                    upgradedStreamQualityByTrackId[track.id] = qualitySig
                    putCachedStream(track.id, upgraded)
                    Log.i(
                        "SonataStream",
                        "pre-upgraded cached track=${track.id} title=\"${track.title}\" badge=\"${upgraded.badge}\"",
                    )
                    stageCrossfadeNextIfEligible()
                }
            }
            val bestStream = getCachedStream(track.id) ?: baseStream
            if (bestStream != null && bestStream.url.startsWith("http", ignoreCase = true)) {
                val headersMap = bestStream.headers.associate { it.name to it.value }
                val cacheKey = dev.sonata.android.playback.MediaPipelineStore.stableStreamCacheKey(track.id, bestStream.badge)
                dev.sonata.android.playback.MediaPipelineStore.prewarmStreamCache(
                    context = application,
                    url = bestStream.url,
                    cacheKey = cacheKey,
                    headers = headersMap,
                    maxBytes = dev.sonata.android.playback.MediaPipelineStore.prewarmMaxBytesForBadge(bestStream.badge),
                )
            }
        }
    }

internal fun PlaybackQueueController.isLosslessBadge(badge: String): Boolean {
        val lower = badge.lowercase()
        return lower.contains("flac") ||
            lower.contains("lossless") ||
            lower.contains("hi-res") ||
            lower.contains("hires") ||
            lower.contains("24-bit") ||
            lower.contains("alac")
    }

internal fun PlaybackQueueController.maybeAutoDownloadPlayedFlac(track: AndroidTrack, badge: String) {
        if (!preferences.state.value.autoDownloadPlayedFlac) return
        if (dev.sonata.android.data.isLocalTrackId(track.id) || track.id.isBlank()) return
        if (!isLosslessBadge(badge)) return
        if (downloadManager.isDownloaded(track.id)) return
        onAutoDownloadFlacTrack(track)
    }

internal fun PlaybackQueueController.resolvePlaybackPlaylistId(
        track: AndroidTrack,
        queueList: List<AndroidTrack>?,
    ): String? {
        val activeCollection = collectionBrowseIdProvider()?.takeIf {
            !it.startsWith(SonataViewModel.LOCAL_PLAYLIST_PREFIX) && it != SonataViewModel.DOWNLOADS_PLAYLIST_ID
        }
        if (activeCollection != null && collectionTracksProvider().any { it.id == track.id }) {
            return activeCollection
        }
        if (queueList != null) {
            libraryActionsPort.clearTrackCollectionContext(track.id)
            return null
        }
        return libraryActionsPort.resolveTrackCollectionContext(track.id)
    }

internal fun PlaybackQueueController.reportTrackPlaybackToYtm(track: AndroidTrack, playlistId: String?) {
        val currentSettings = preferences.state.value
        if (currentSettings.personalOnlyMode || track.id.isBlank()) return
        val activeProvider = activeProviderKeyProvider()
        if (activeProvider == "deezer" && isDeezerTrackId(track.id)) {
            scope.launch(ioDispatcher) {
                val engine = catalogAuthProvider() ?: return@launch
                if (!runCatching { engine.isSignedIn() }.getOrDefault(false)) return@launch
                runSuspendCatching {
                    engine.reportPlayback(
                        videoId = track.id,
                        playlistId = playlistId,
                        durationSecs = track.durationSecs,
                    )
                }.onFailure { err ->
                    Log.w("SonataTelemetry", "Deezer playback report failed for '${track.id}': ${err.message}")
                }
                delay(3_500L)
                runSuspendCatching { engine.fetchListeningHistory() }
                    .onSuccess { history -> onMergeYtmHistory(history) }
            }
            return
        }
        // Hard isolation barrier: ONLY report to YouTube Music when YTM is active AND track is YTM-eligible.
        if (activeProvider != "ytm") return
        if (isTidalTrackId(track.id) || isQobuzTrackId(track.id) || isDeezerTrackId(track.id) || isExtensionTrackId(track.id)) {
            return
        }
        // Local and personal tracks always stay strictly local and are never sent to YouTube Music.
        if (isPersonalTrackId(track.id)) {
            return
        }
        scope.launch(ioDispatcher) {
            val engine = catalogAuthProvider() ?: return@launch
            if (!runCatching { engine.isSignedIn() }.getOrDefault(false)) return@launch
            val ytmVideoId = resolveYtmVideoIdForTrack(engine, track) ?: return@launch
            runSuspendCatching {
                engine.reportPlayback(
                    videoId = ytmVideoId,
                    playlistId = null,
                    durationSecs = track.durationSecs,
                )
            }.onFailure { err ->
                Log.w("SonataTelemetry", "YTM playback report failed for '$ytmVideoId': ${err.message}")
            }
            delay(3_500L)
            runSuspendCatching { engine.fetchListeningHistory() }
                .onSuccess { history -> onMergeYtmHistory(history) }
                .onFailure { onRateLimitError(it) }
        }
    }

    @OptIn(UnstableApi::class)
internal fun PlaybackQueueController.launchAudioPlaybackForTrack(
        track: AndroidTrack,
        generation: Long,
        updatedQueue: List<AndroidTrack>,
        updatedIndex: Int,
        scopedQueueList: List<AndroidTrack>?,
        isNewExplicitQueue: Boolean,
        initialPositionMs: Long = 0L,
    ) {
        val personalOnly = preferences.state.value.personalOnlyMode
        orchestrator.launchPlayWork {
            onRecordLastPlayed(track)
            val playbackPlaylistId = resolvePlaybackPlaylistId(track, scopedQueueList)
            pendingPlaybackPlaylistId = playbackPlaylistId
            if (isNewExplicitQueue) activeQueuePlaylistId = playbackPlaylistId
            if (!personalOnly) maybePrefetchEndlessAutoplay(updatedQueue, updatedIndex, generation)

            val localMediaUri = resolveLocalContentUri(track.id)
            val offlineUri = downloadManager.localUriFor(track.id) ?: localMediaUri
            if (offlineUri != null) {
                if (!isActive || !playbackGeneration.isCurrent(generation)) return@launchPlayWork
                val offlineRecord = if (localMediaUri == null) {
                    downloadsProvider().firstOrNull { it.videoId == track.id }
                } else {
                    null
                }
                val offlineBadge = if (localMediaUri != null) {
                    resolveLocalInitialBadge(track.id)
                } else {
                    val offlineLabel = stringsProvider().offlineLabel
                    val legacy = offlineRecord != null && downloadManager.isLegacyAmazonAudio(offlineRecord, Uri.parse(offlineUri))
                    if (legacy) offlineLabel else offlineRecord?.codec?.takeIf { it.isNotBlank() }
                        ?.let { "$offlineLabel · $it" } ?: offlineLabel
                }
                setBaseStreamBadge(track.id, offlineBadge)
                val compactOfflineBadge = dev.sonata.android.data.formatCompactQualityBadge(offlineBadge)
                saveActiveTrackToPrefs(track, compactOfflineBadge)
                withContext(mainDispatcher) {
                    if (playbackGeneration.isCurrent(generation)) dev.sonata.android.data.runCatchingUnit { controller?.pause() }
                }
                if (!isActive || !playbackGeneration.isCurrent(generation)) return@launchPlayWork
                _playbackState.update {
                    it.copy(
                        queue = updatedQueue,
                        queueIndex = updatedIndex,
                        activeTrack = track,
                        streamBadge = compactOfflineBadge,
                        isPlaying = false,
                        isBuffering = true,
                        isUpgradingQuality = false,
                    )
                }
                _lyricsState.update {
                    it.copy(
                        lyrics = emptyList(),
                        lyricsLoading = true,
                        lyricsUnavailable = false,
                        trackId = track.id,
                        lyricsProviders = emptyList(),
                        activeLyricsProviderId = null,
                        isLoadingLyricsProviders = true,
                    )
                }
                statusEmitter(stringsProvider().playingTrackOfflineStatus(track.title))
                lyricsFetchedForTrackId = null
                if ((track.durationSecs ?: 0uL) > 0uL) fetchLyricsInBackground(track, generation)

                currentOutgoingResolvedStream = null
                val offlineItem = buildOfflineMediaItem(track, offlineUri)
                withContext(mainDispatcher) {
                    if (!isActive || !isGenerationActive(generation, track.id)) return@withContext
                    controller?.apply {
                        setMediaItem(offlineItem, initialPositionMs.coerceAtLeast(0L))
                        prepare()
                        play()
                    }
                }
                resolveReplayGainForOfflineUri(track, offlineUri, generation)
                reportTrackPlaybackToYtm(track, playbackPlaylistId)
                stageCrossfadeNextIfEligible()
                if (localMediaUri == null) {
                    orchestrator.launchQualityUpgrade(
                        generation = generation,
                        track = track,
                        baseStream = AndroidResolvedStream(url = offlineUri, badge = offlineBadge, headers = emptyList()),
                    )
                }
                return@launchPlayWork
            }

            if (!isActive || !playbackGeneration.isCurrent(generation)) return@launchPlayWork
            val cachedStream = getCachedStream(track.id)
            val compactCachedBadge = cachedStream?.badge?.let {
                dev.sonata.android.data.formatCompactQualityBadge(it)
            }
            if (cachedStream != null) setBaseStreamBadge(track.id, cachedStream.badge)
            else baseStreamBadges.remove(track.id)
            saveActiveTrackToPrefs(track, compactCachedBadge.orEmpty())
            withContext(mainDispatcher) {
                if (playbackGeneration.isCurrent(generation)) controller?.pause()
            }
            if (!isActive || !playbackGeneration.isCurrent(generation)) return@launchPlayWork
            _playbackState.update {
                it.copy(
                    queue = updatedQueue,
                    queueIndex = updatedIndex,
                    activeTrack = track,
                    streamBadge = compactCachedBadge ?: stringsProvider().resolving,
                    isPlaying = false,
                    isBuffering = true,
                    isUpgradingQuality = false,
                )
            }
            _lyricsState.update {
                it.copy(
                    lyrics = emptyList(),
                    lyricsLoading = true,
                    lyricsUnavailable = false,
                    trackId = track.id,
                    lyricsProviders = emptyList(),
                    activeLyricsProviderId = null,
                    isLoadingLyricsProviders = true,
                )
            }
            statusEmitter(
                if (cachedStream != null) stringsProvider().playingTrackStatus(track.title)
                else stringsProvider().resolvingTrackStatus(track.title),
            )
            lyricsFetchedForTrackId = null
            if ((track.durationSecs ?: 0uL) > 0uL || track.id.startsWith("smb:") || track.id.startsWith("local:")) {
                fetchLyricsInBackground(track, generation)
            }

            orchestrator.executeOnlineStreamPlaybackSuspending(
                generation = generation,
                track = track,
                queue = updatedQueue,
                queueIndex = updatedIndex,
                cachedStream = cachedStream,
                initialPositionMs = initialPositionMs.coerceAtLeast(0L),
                attemptHifiUpgrade = true,
                onBeforeSwapSuccess = { effectiveTrack, stream ->
                    currentOutgoingResolvedStream = effectiveTrack.id to stream
                    val itag = PlaybackQueueController.ITAG_REGEX.find(stream.url)?.groupValues?.getOrNull(1) ?: "unknown"
                    Log.i(
                        "SonataStream",
                        "Playing track='${effectiveTrack.title}' artist='${effectiveTrack.artist}' gen=$generation explicit=${effectiveTrack.isExplicit} itag=$itag badge='${stream.badge}'",
                    )
                },
            )
        }
    }

internal fun PlaybackQueueController.resolveLocalFilePathForUri(uriString: String): String? {
        val trimmed = uriString.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("file://", ignoreCase = true)) {
            val path = Uri.parse(trimmed).path ?: return null
            return File(path).takeIf { it.isFile && it.canRead() }?.absolutePath
        }
        if (!trimmed.contains("://")) {
            return File(trimmed).takeIf { it.isFile && it.canRead() }?.absolutePath
        }
        if (trimmed.startsWith("content://", ignoreCase = true)) {
            val resolver = application.contentResolver
            val queried = runCatching {
                resolver.query(Uri.parse(trimmed), arrayOf("_data"), null, null, null)?.use { cursor ->
                    val col = cursor.getColumnIndex("_data")
                    if (col >= 0 && cursor.moveToFirst()) cursor.getString(col) else null
                }
            }.getOrNull()
            if (!queried.isNullOrBlank()) {
                return File(queried).takeIf { it.isFile && it.canRead() }?.absolutePath
            }
        }
        return null
    }

internal fun PlaybackQueueController.queuesSharePrefix(candidate: List<AndroidTrack>, existing: List<AndroidTrack>): Boolean {
        if (existing.isEmpty() || candidate.size < existing.size) return false
        for (i in existing.indices) {
            if (candidate[i].id != existing[i].id) return false
        }
        return true
    }

internal fun PlaybackQueueController.repeatReshuffleCacheKey(queue: List<AndroidTrack>, lastTrack: AndroidTrack?): String =
        "${queue.size}|${queue.firstOrNull()?.id.orEmpty()}|${queue.lastOrNull()?.id.orEmpty()}|${lastTrack?.id.orEmpty()}"

internal fun PlaybackQueueController.clearPendingRepeatReshuffle() {
        pendingRepeatReshuffleKey = null
        pendingRepeatReshuffleQueue = null
    }

internal fun PlaybackQueueController.resolveOrPrepareRepeatReshuffle(
        activeQueue: List<AndroidTrack>,
        lastTrack: AndroidTrack?,
    ): List<AndroidTrack> {
        val key = repeatReshuffleCacheKey(activeQueue, lastTrack)
        val cached = pendingRepeatReshuffleQueue
        if (pendingRepeatReshuffleKey == key && cached != null && cached.size == activeQueue.size) {
            return cached
        }
        val reshuffled = PlaybackQueueShuffler.reshuffleForRepeatCycle(activeQueue, lastTrack = lastTrack)
        pendingRepeatReshuffleKey = key
        pendingRepeatReshuffleQueue = reshuffled
        return reshuffled
    }

internal fun PlaybackQueueController.buildEndlessSeeds(queue: List<AndroidTrack>, currentIndex: Int): List<String> {
        val out = ArrayList<String>(3)
        val seenArtists = HashSet<String>()
        val anchorTrack = queue.getOrNull(currentIndex.coerceIn(0, (queue.lastIndex).coerceAtLeast(0)))
        val targetOrigin = when {
            anchorTrack != null && isTidalTrackId(anchorTrack.id) -> "tidal"
            anchorTrack != null && isQobuzTrackId(anchorTrack.id) -> "qobuz"
            anchorTrack != null && isDeezerTrackId(anchorTrack.id) -> "deezer"
            anchorTrack != null && isYtmNativeTrackId(anchorTrack.id) -> "ytm"
            else -> "ytm"
        }
        fun isCompatibleSeed(t: AndroidTrack): Boolean = when (targetOrigin) {
            "tidal" -> isTidalTrackId(t.id)
            "qobuz" -> isQobuzTrackId(t.id)
            "deezer" -> isDeezerTrackId(t.id)
            else -> isYtmNativeTrackId(t.id)
        }
        fun tryAdd(track: AndroidTrack, requireDistinctArtist: Boolean) {
            if (out.size >= 3 || !isCompatibleSeed(track) || out.contains(track.id)) return
            val artist = track.artist.trim().lowercase()
            if (requireDistinctArtist && artist.isNotEmpty() && artist in seenArtists) return
            out.add(track.id)
            if (artist.isNotEmpty()) seenArtists.add(artist)
        }
        // Sonata sliding autoplay seed window: anchor on current + most recent tracks.
        if (queue.isNotEmpty()) {
            val anchor = currentIndex.coerceIn(0, queue.lastIndex)
            tryAdd(queue[anchor], requireDistinctArtist = false)
            for (i in (anchor - 1) downTo 0) {
                tryAdd(queue[i], requireDistinctArtist = true)
                if (out.size >= 3) break
            }
            if (out.size < 2) {
                for (i in (anchor - 1) downTo 0) {
                    tryAdd(queue[i], requireDistinctArtist = false)
                    if (out.size >= 2) break
                }
            }
        }
        if (out.isEmpty()) {
            lastPlayedProvider().firstOrNull(::isCompatibleSeed)?.let { out.add(it.id) }
        }
        return out
    }

internal fun PlaybackQueueController.buildExcludeIds(queue: List<AndroidTrack>): List<String> {
        val excludes = LinkedHashSet<String>()
        dislikedTrackIdsProvider().forEach { if (it.isNotBlank()) excludes.add(it) }
        queue.forEach { if (it.id.isNotBlank()) excludes.add(it.id) }
        excludes.addAll(playedTrackIdsInCurrentQueue)
        lastPlayedProvider().take(40).forEach { if (it.id.isNotBlank()) excludes.add(it.id) }
        return excludes.take(160)
    }

internal suspend fun PlaybackQueueController.fetchEndlessContinuation(
        queue: List<AndroidTrack>,
        currentIndex: Int,
    ): List<AndroidTrack> {
        if (preferences.state.value.personalOnlyMode) return emptyList()
        val seeds = buildEndlessSeeds(queue, currentIndex)
        if (seeds.isEmpty()) return emptyList()
        val existingIds = queue.mapTo(HashSet(queue.size)) { it.id }
        val seedKey = "${seeds.joinToString(",")}|${activeQueuePlaylistId.orEmpty()}"
        if (prefetchedAutoplaySeedKey == seedKey && prefetchedAutoplayTracks.isNotEmpty()) {
            val cached = prefetchedAutoplayTracks.filter { it.id !in existingIds }
            if (cached.isNotEmpty()) return cached
        }
        val engine = catalogAuthProvider() ?: return emptyList()
        val excludes = buildExcludeIds(queue)
        val preferredArtists = buildPreferredArtists()
        val dislikedIds = dislikedTrackIdsProvider()
        val fetched = runSuspendCatching {
            engine.fetchEndlessRadioQueue(
                seedVideoIds = seeds,
                playlistId = activeQueuePlaylistId,
                excludeVideoIds = excludes,
                preferredArtists = preferredArtists,
            )
        }.getOrDefault(emptyList()).ifEmpty {
            runSuspendCatching { engine.fetchRadioQueue(seeds.first()) }.getOrDefault(emptyList())
        }.filter { it.id !in existingIds && it.id !in dislikedIds }
        if (fetched.isNotEmpty()) {
            prefetchedAutoplaySeedKey = seedKey
            prefetchedAutoplayTracks = fetched
        }
        return fetched
    }

internal fun PlaybackQueueController.maybePrefetchEndlessAutoplay(
        queue: List<AndroidTrack>,
        currentIndex: Int,
        generation: Long,
    ) {
        if (preferences.state.value.personalOnlyMode ||
            !preferences.state.value.autoplayEnabled ||
            _playbackState.value.repeatMode != Player.REPEAT_MODE_OFF
        ) return
        if (queue.isEmpty()) return
        val remainingUnplayed = (queue.lastIndex - currentIndex).coerceAtLeast(0)
        if (remainingUnplayed > 2) return
        val seeds = buildEndlessSeeds(queue, currentIndex)
        if (seeds.isEmpty()) return
        val seedKey = "${seeds.joinToString(",")}|${activeQueuePlaylistId.orEmpty()}"
        if (prefetchedAutoplaySeedKey == seedKey && prefetchedAutoplayTracks.isNotEmpty()) return
        autoplayPrefetchJob?.cancel()
        autoplayPrefetchJob = scope.launch(ioDispatcher) {
            delay(1_200L)
            if (!isActive || !playbackGeneration.isCurrent(generation)) return@launch
            fetchEndlessContinuation(queue, currentIndex)
            if (isActive && playbackGeneration.isCurrent(generation)) stageCrossfadeNextIfEligible()
        }
    }

internal fun PlaybackQueueController.triggerEndlessContinuation(
        state: PlaybackUiState,
        expectedGeneration: Long,
        stopWhenEmpty: Boolean,
    ) {
        val seed = state.activeTrack ?: return
        autoplayJob?.cancel()
        autoplayJob = scope.launch(ioDispatcher) {
            val radio = fetchEndlessContinuation(state.queue, state.queueIndex)
            if (!isActive || !isGenerationActive(expectedGeneration, seed.id)) return@launch
            if (radio.isNotEmpty()) {
                val orderedRadio = if (state.shuffleEnabled) {
                    PlaybackQueueShuffler.smartShuffle(radio, leadOutTrack = seed)
                } else {
                    radio
                }
                val extended = state.queue + orderedRadio
                activeQueuePlaylistId = null
                prefetchedAutoplaySeedKey = null
                prefetchedAutoplayTracks = emptyList()
                playTrack(orderedRadio.first(), extended, preserveOrder = true, explicitQueueIndex = state.queue.size)
            } else if (stopWhenEmpty) {
                audioCoordinator.clearEndedTransitionSuppression()
                playbackClock.onSeek(0L)
                _playbackState.update { it.copy(isPlaying = false) }
            }
        }
    }
