/*
 * Domain controller owning PlaybackUiState, LyricsUiState, MediaController lifecycle,
 * playback generation/recovery/atomic-swap contracts, crossfade/automix staging,
 * lyrics & canvas resolution, sleep timer, and position polling.
 */
package dev.sonata.android.viewmodel

import androidx.media3.session.MediaController
import dev.sonata.android.data.DownloadedTrackRecord
import dev.sonata.android.data.AutomixGateway
import dev.sonata.android.data.CatalogAuthGateway
import dev.sonata.android.data.ExtensionsGateway
import dev.sonata.android.data.MediaStreamGateway
import dev.sonata.android.playback.AndroidAutomixEngine
import dev.sonata.android.playback.SonataAutoBrowser
import dev.sonata.android.playback.ScrobbleAndStatsTracker
import dev.sonata.android.playback.SonataAudioSourceResolver
import dev.sonata.android.ui.i18n.SonataStrings
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import uniffi.sonata_android.AndroidHomeShelf
import uniffi.sonata_android.AndroidServerProfile
import uniffi.sonata_android.AndroidTrack

internal suspend fun PlaybackQueueController.catalogAuthProvider(): CatalogAuthGateway? = env.engineAccess.requireCatalogAuthOrNull()

internal suspend fun PlaybackQueueController.mediaProvider(): MediaStreamGateway? = env.engineAccess.requireMediaStreamOrNull()

internal suspend fun PlaybackQueueController.automixProvider(): AutomixGateway? = env.engineAccess.requireAutomixOrNull()

internal suspend fun PlaybackQueueController.extensionsProvider(): ExtensionsGateway? = env.engineAccess.requireExtensionsOrNull()

internal fun PlaybackQueueController.engineUnavailableMessage(): String = env.engineAccess.engineUnavailableMessage()

internal fun PlaybackQueueController.stringsProvider(): SonataStrings = env.stringsProvider()

internal fun PlaybackQueueController.statusEmitter(message: String) = env.emitStatus(message)

internal fun PlaybackQueueController.signedInProvider(): Boolean = slices.authState.value.signedIn

internal fun PlaybackQueueController.serversProvider(): List<AndroidServerProfile> = slices.serversState.value.servers

internal fun PlaybackQueueController.downloadsProvider(): List<DownloadedTrackRecord> = slices.downloads.value

internal fun PlaybackQueueController.collectionBrowseIdProvider(): String? = slices.detailState.value.collectionBrowseId

internal fun PlaybackQueueController.collectionTracksProvider(): List<AndroidTrack> = slices.detailState.value.collectionTracks

internal fun PlaybackQueueController.shelvesProvider(): List<AndroidHomeShelf> = slices.homeExploreState.value.shelves

internal fun PlaybackQueueController.likedTrackIdsProvider(): Set<String> = slices.libraryState.value.likedTrackIds

internal fun PlaybackQueueController.dislikedTrackIdsProvider(): Set<String> = slices.libraryState.value.dislikedTrackIds

internal fun PlaybackQueueController.dislikedTracksProvider(): List<AndroidTrack> = slices.libraryState.value.dislikedTracks

internal fun PlaybackQueueController.lastPlayedProvider(): List<AndroidTrack> = slices.lastPlayedTracks.value

internal fun PlaybackQueueController.resolveLocalContentUri(trackId: String): String? = sourcesPort.resolveLocalContentUri(trackId)

internal fun PlaybackQueueController.resolveLocalInitialBadge(trackId: String): String = sourcesPort.resolveLocalInitialBadge(trackId)

internal suspend fun PlaybackQueueController.resolveYtmVideoIdForTrack(catalogAuth: CatalogAuthGateway, track: AndroidTrack): String? =
        libraryActionsPort.resolveYtmVideoIdForTrack(catalogAuth, track)

internal fun PlaybackQueueController.onRecordLastPlayed(track: AndroidTrack) = libraryActionsPort.recordLastPlayed(track)

internal fun PlaybackQueueController.onMergeYtmHistory(history: List<AndroidTrack>) = libraryActionsPort.mergeYtmListeningHistory(history)

internal fun PlaybackQueueController.onRateLimitError(err: Throwable) = searchExplorePort.handleRateLimitIfNeeded(err)

internal fun PlaybackQueueController.onPlayAutoMediaId(mediaId: String) {
        if (!mediaId.startsWith(SonataAutoBrowser.ROW_PREFIX)) {
            ecosystemTelemetryPort.playAutoMediaId(mediaId)
            return
        }
        val selection = audioCoordinator.autoBrowser.resolveSelection(mediaId) ?: return
        scope.launch {
            playTrack(
                selection.tracks[selection.index],
                selection.tracks,
                preserveOrder = true,
                explicitQueueIndex = selection.index,
                originalQueueOverride = selection.tracks,
            )
        }
    }

internal fun PlaybackQueueController.onNotifyDiscordSeek() = ecosystemTelemetryPort.notifyDiscordSeek()

internal fun PlaybackQueueController.onDispatchScrobbleNowPlaying(track: AndroidTrack) = ecosystemTelemetryPort.dispatchScrobbleNowPlaying(track)

internal fun PlaybackQueueController.onDispatchScrobbleSubmit(track: AndroidTrack, ts: ULong) =
        ecosystemTelemetryPort.dispatchScrobbleSubmit(track, ts)

internal fun PlaybackQueueController.onDispatchRecordListeningStat(
        track: AndroidTrack,
        src: String,
        secs: ULong,
        at: ULong?,
        manualSelect: Boolean = false,
    ) {
        val outcomeHandler = onDispatchPlayOutcome
        if (outcomeHandler != null) {
            outcomeHandler(track, src, secs, at, manualSelect)
        } else {
            ecosystemTelemetryPort.dispatchRecordListeningStat(track, src, secs, at)
        }
    }

internal fun PlaybackQueueController.dispatchFinalizedOutcome(fin: ScrobbleAndStatsTracker.FinalizedPlayOutcome) {
        onDispatchRecordListeningStat(
            track = fin.track,
            src = fin.sourceTag,
            secs = fin.playedSecs.toULong(),
            at = fin.startedAtUnixSecs.toULong(),
            manualSelect = fin.manualSelect,
        )
    }

internal fun PlaybackQueueController.triggerBackgroundClapAnalysis(track: AndroidTrack, generation: Long) {
        if (!preferences.state.value.clapEnabled || track.id.isBlank()) return
        clapAnalysisJob?.cancel()
        clapAnalysisJob = scope.launch(ioDispatcher) {
            delay(2_500L)
            if (!isActive || !isGenerationActive(generation, track.id)) return@launch
            if (!preferences.state.value.clapEnabled) return@launch
            val automix = automixProvider() ?: return@launch
            val activeStream = currentOutgoingResolvedStream?.takeIf { it.first == track.id }?.second
            val cachedStream = getCachedStream(track.id)
            SonataAudioSourceResolver.resolve(
                context = application,
                trackId = track.id,
                offlineDownloadUri = downloadManager.localUriFor(track.id),
                localContentUri = resolveLocalContentUri(track.id),
                activeStream = activeStream,
                cachedStream = cachedStream,
                servers = serversProvider(),
            )?.use { source ->
                dev.sonata.android.playback.AndroidAutomixEngine(
                    gateway = automix,
                    onAnalysisSaved = onAnalysisSaved,
                ).analyzeTrackClapIfNeeded(
                    context = application,
                    track = track,
                    localUri = source.uri,
                    localPath = source.path,
                    streamUrl = source.path.takeIf { it.startsWith("http", ignoreCase = true) },
                    headers = source.headers,
                    clapEnabled = true,
                )
            }
        }
    }

internal fun PlaybackQueueController.videoModeEnabledProvider(): Boolean = slices.videoState.value.videoModeEnabled

internal fun PlaybackQueueController.videoCandidateNullProvider(): Boolean = slices.videoState.value.musicVideoCandidate == null

internal fun PlaybackQueueController.onClearVideoState() = videoModePort.clearVideoState()

internal fun PlaybackQueueController.onClearVideoCandidateOnPersonalOnly() = videoModePort.clearVideoCandidateOnPersonalOnly()

internal fun PlaybackQueueController.onProbeMusicVideoForTrack(track: AndroidTrack, gen: Long) =
        videoModePort.probeMusicVideoForTrack(track, gen)

internal fun PlaybackQueueController.onStartDirectVideoMode(track: AndroidTrack, gen: Long, onFallback: () -> Unit) =
        videoModePort.startDirectVideoMode(track, gen, onFallback)

internal fun PlaybackQueueController.onToggleLikeTrack(trackId: String) = libraryActionsPort.toggleStarTrack(trackId)

internal fun PlaybackQueueController.onExtensionVerificationRequired(extId: String, authUrl: String, retryTrack: AndroidTrack) {
        navigationPort.requestExtensionVerification(
            extensionId = extId,
            authUrl = authUrl,
            retryTrack = retryTrack.takeIf { _playbackState.value.activeTrack?.id == it.id },
            playbackGeneration = playbackGeneration.current,
        )
    }

internal fun PlaybackQueueController.onAutoDownloadFlacTrack(track: AndroidTrack) = downloadsPort.downloadTrack(track)

internal fun PlaybackQueueController.activeProviderKeyProvider(): String = slices.authState.value.activeProvider.toKey()
