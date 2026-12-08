package dev.sonata.android.playback

import android.os.Process
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.DeviceInfo
import androidx.media3.common.FlagSet
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.HeartRating
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Metadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.common.Rating
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import java.util.concurrent.ConcurrentHashMap

/**
 * Pure trust predicate controlling which external media controllers may bind to Sonata's
 * `MediaLibrarySession`.
 */
fun isTrustedMediaController(
    controllerPackage: String,
    controllerUid: Int,
    ownPackage: String,
    ownUid: Int,
    isNotificationController: Boolean,
    isAutomotiveController: Boolean,
    isAutoCompanionController: Boolean,
    isSystemTrustedForMediaControl: Boolean,
): Boolean {
    val cleanPkg = controllerPackage.trim()
    if (cleanPkg.isEmpty()) return false
    if (cleanPkg == ownPackage && controllerUid == ownUid) return true
    if (controllerUid == Process.SYSTEM_UID) return true
    return isNotificationController ||
        isAutomotiveController ||
        isAutoCompanionController ||
        isSystemTrustedForMediaControl
}

/**
 * [ForwardingPlayer] exposed to Media3 [MediaLibraryService.MediaLibrarySession] that preserves
 * [EndedStateTransitionGuard] contracts and delegates queue navigation/empty-play/overlap hooks.
 */
@UnstableApi
internal class QueueAwarePlayer(
    delegate: ExoPlayer,
    private val endedTransitionGuard: EndedStateTransitionGuard,
    private val canSkipNext: () -> Boolean,
    private val canSkipPrevious: () -> Boolean,
    private val onSkipNext: () -> Unit,
    private val onSkipPrevious: () -> Unit,
    private val onPlayFromEmpty: () -> Unit,
    initialRepeatMode: Int = Player.REPEAT_MODE_OFF,
    private val isSleepAtEndOfTrack: () -> Boolean = { false },
    private val onLogicalRepeatModeChanged: (Int) -> Unit = {},
    private val onPauseOverride: (() -> Unit)? = null,
    private val onPlayOverride: (() -> Unit)? = null,
    private val onCancelOverlapOverride: (() -> Unit)? = null,
    private val onSeekOverride: ((Long) -> Unit)? = null,
) : ForwardingPlayer(delegate) {

    @Volatile
    private var logicalRepeatMode: Int = sanitizeRepeatMode(initialRepeatMode)

    private val listenerMap = ConcurrentHashMap<Player.Listener, Player.Listener>()

    // Explicit forwarding avoids Kotlin `by` delegation skipping Java 8 default methods on Player.Listener.
    @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION")
    private class LogicalRepeatListener(
        private val downstream: Player.Listener,
    ) : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) = downstream.onEvents(player, events)
        override fun onTimelineChanged(timeline: Timeline, reason: Int) = downstream.onTimelineChanged(timeline, reason)
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) = downstream.onMediaItemTransition(mediaItem, reason)
        override fun onTracksChanged(tracks: Tracks) = downstream.onTracksChanged(tracks)
        override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) = downstream.onMediaMetadataChanged(mediaMetadata)
        override fun onPlaylistMetadataChanged(mediaMetadata: MediaMetadata) = downstream.onPlaylistMetadataChanged(mediaMetadata)
        override fun onIsLoadingChanged(isLoading: Boolean) = downstream.onIsLoadingChanged(isLoading)
        override fun onLoadingChanged(isLoading: Boolean) = downstream.onLoadingChanged(isLoading)
        override fun onAvailableCommandsChanged(availableCommands: Player.Commands) = downstream.onAvailableCommandsChanged(availableCommands)
        override fun onTrackSelectionParametersChanged(parameters: TrackSelectionParameters) = downstream.onTrackSelectionParametersChanged(parameters)
        override fun onPlayerStateChanged(playWhenReady: Boolean, playbackState: Int) = downstream.onPlayerStateChanged(playWhenReady, playbackState)
        override fun onPlaybackStateChanged(playbackState: Int) = downstream.onPlaybackStateChanged(playbackState)
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) = downstream.onPlayWhenReadyChanged(playWhenReady, reason)
        override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) = downstream.onPlaybackSuppressionReasonChanged(playbackSuppressionReason)
        override fun onIsPlayingChanged(isPlaying: Boolean) = downstream.onIsPlayingChanged(isPlaying)
        override fun onRepeatModeChanged(repeatMode: Int) {
            // Suppress underlying single-item ExoPlayer repeatMode (always OFF under REPEAT_MODE_ALL)
            // so MediaSession / MediaController observe logicalRepeatMode instead.
        }
        override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) = downstream.onShuffleModeEnabledChanged(shuffleModeEnabled)
        override fun onPlayerError(error: PlaybackException) = downstream.onPlayerError(error)
        override fun onPlayerErrorChanged(error: PlaybackException?) = downstream.onPlayerErrorChanged(error)
        override fun onPositionDiscontinuity(reason: Int) = downstream.onPositionDiscontinuity(reason)
        override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) =
            downstream.onPositionDiscontinuity(oldPosition, newPosition, reason)
        override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) = downstream.onPlaybackParametersChanged(playbackParameters)
        override fun onSeekBackIncrementChanged(seekBackIncrementMs: Long) = downstream.onSeekBackIncrementChanged(seekBackIncrementMs)
        override fun onSeekForwardIncrementChanged(seekForwardIncrementMs: Long) = downstream.onSeekForwardIncrementChanged(seekForwardIncrementMs)
        override fun onMaxSeekToPreviousPositionChanged(maxSeekToPreviousPositionMs: Long) = downstream.onMaxSeekToPreviousPositionChanged(maxSeekToPreviousPositionMs)
        override fun onAudioSessionIdChanged(audioSessionId: Int) = downstream.onAudioSessionIdChanged(audioSessionId)
        override fun onAudioAttributesChanged(audioAttributes: AudioAttributes) = downstream.onAudioAttributesChanged(audioAttributes)
        override fun onVolumeChanged(volume: Float) = downstream.onVolumeChanged(volume)
        override fun onSkipSilenceEnabledChanged(skipSilenceEnabled: Boolean) = downstream.onSkipSilenceEnabledChanged(skipSilenceEnabled)
        override fun onDeviceInfoChanged(deviceInfo: DeviceInfo) = downstream.onDeviceInfoChanged(deviceInfo)
        override fun onDeviceVolumeChanged(volume: Int, muted: Boolean) = downstream.onDeviceVolumeChanged(volume, muted)
        override fun onVideoSizeChanged(videoSize: VideoSize) = downstream.onVideoSizeChanged(videoSize)
        override fun onSurfaceSizeChanged(width: Int, height: Int) = downstream.onSurfaceSizeChanged(width, height)
        override fun onRenderedFirstFrame() = downstream.onRenderedFirstFrame()
        override fun onCues(cues: MutableList<Cue>) = downstream.onCues(cues)
        override fun onCues(cueGroup: CueGroup) = downstream.onCues(cueGroup)
        override fun onMetadata(metadata: Metadata) = downstream.onMetadata(metadata)
    }

    override fun addListener(listener: Player.Listener) {
        val wrapped = LogicalRepeatListener(listener)
        val existing = listenerMap.putIfAbsent(listener, wrapped)
        if (existing == null) {
            super.addListener(wrapped)
        }
    }

    override fun removeListener(listener: Player.Listener) {
        val wrapped = listenerMap.remove(listener)
        if (wrapped != null) {
            super.removeListener(wrapped)
        } else {
            super.removeListener(listener)
        }
    }

    override fun getRepeatMode(): Int = logicalRepeatMode

    override fun setRepeatMode(repeatMode: Int) {
        val mode = sanitizeRepeatMode(repeatMode)
        val previous = logicalRepeatMode
        logicalRepeatMode = mode
        val engineRepeat = resolveSingleItemEngineRepeatMode(mode, isSleepAtEndOfTrack())
        if (super.getRepeatMode() != engineRepeat) {
            super.setRepeatMode(engineRepeat)
        }
        if (previous != mode) {
            onLogicalRepeatModeChanged(mode)
            val events = Player.Events(
                FlagSet.Builder().add(Player.EVENT_REPEAT_MODE_CHANGED).build(),
            )
            for (listener in listenerMap.keys) {
                listener.onRepeatModeChanged(mode)
                listener.onEvents(this, events)
            }
        }
    }

    internal fun syncEngineRepeatMode() {
        val engineRepeat = resolveSingleItemEngineRepeatMode(logicalRepeatMode, isSleepAtEndOfTrack())
        if (super.getRepeatMode() != engineRepeat) {
            super.setRepeatMode(engineRepeat)
        }
    }

    override fun getPlaybackState(): Int =
        endedTransitionGuard.effectivePlaybackState(super.getPlaybackState())

    override fun getDuration(): Long {
        val underlying = super.getDuration()
        if (underlying != C.TIME_UNSET && underlying > 0L) return underlying
        return currentMediaItem?.mediaMetadata?.durationMs?.takeIf { it > 0L } ?: underlying
    }

    override fun isCurrentMediaItemSeekable(): Boolean =
        super.isCurrentMediaItemSeekable() || (mediaItemCount > 0 && duration > 0L)

    override fun seekTo(positionMs: Long) {
        val dur = duration
        val clamped = if (dur > 0L) positionMs.coerceIn(0L, dur) else positionMs.coerceAtLeast(0L)
        endedTransitionGuard.clear()
        super.seekTo(clamped)
        onSeekOverride?.invoke(clamped)
    }

    override fun seekTo(mediaItemIndex: Int, positionMs: Long) {
        val clamped = positionMs.coerceAtLeast(0L)
        endedTransitionGuard.clear()
        super.seekTo(mediaItemIndex, clamped)
        onSeekOverride?.invoke(clamped)
    }

    override fun pause() {
        endedTransitionGuard.clear()
        super.pause()
        onPauseOverride?.invoke()
    }

    override fun setPlayWhenReady(playWhenReady: Boolean) {
        super.setPlayWhenReady(playWhenReady)
        if (playWhenReady) {
            onPlayOverride?.invoke()
        } else {
            endedTransitionGuard.clear()
            onPauseOverride?.invoke()
        }
    }

    override fun stop() {
        endedTransitionGuard.clear()
        onCancelOverlapOverride?.invoke()
        super.stop()
    }

    override fun setMediaItem(mediaItem: MediaItem) {
        onCancelOverlapOverride?.invoke()
        super.setMediaItem(mediaItem)
    }

    override fun setMediaItem(mediaItem: MediaItem, startPositionMs: Long) {
        onCancelOverlapOverride?.invoke()
        super.setMediaItem(mediaItem, startPositionMs)
    }

    override fun setMediaItem(mediaItem: MediaItem, resetPosition: Boolean) {
        onCancelOverlapOverride?.invoke()
        super.setMediaItem(mediaItem, resetPosition)
    }

    override fun setMediaItems(mediaItems: MutableList<MediaItem>) {
        onCancelOverlapOverride?.invoke()
        super.setMediaItems(mediaItems)
    }

    override fun setMediaItems(mediaItems: MutableList<MediaItem>, resetPosition: Boolean) {
        onCancelOverlapOverride?.invoke()
        super.setMediaItems(mediaItems, resetPosition)
    }

    override fun setMediaItems(
        mediaItems: MutableList<MediaItem>,
        startIndex: Int,
        startPositionMs: Long,
    ) {
        onCancelOverlapOverride?.invoke()
        super.setMediaItems(mediaItems, startIndex, startPositionMs)
    }

    override fun clearMediaItems() {
        onCancelOverlapOverride?.invoke()
        super.clearMediaItems()
    }

    override fun getAvailableCommands(): Player.Commands {
        val builder = super.getAvailableCommands().buildUpon()
            // Keep Wear OS Media Controls & notifications focused on direct circular/timeline scrubbing
            // (ACTION_SEEK_TO) + Next/Previous rather than +/- skip increment buttons.
            .remove(COMMAND_SEEK_BACK)
            .remove(COMMAND_SEEK_FORWARD)
        if (mediaItemCount > 0) {
            builder.add(COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)
        }
        if (mediaItemCount > 0 || canSkipNext()) {
            builder.add(COMMAND_SEEK_TO_NEXT)
            builder.add(COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
        }
        if (mediaItemCount > 0 || canSkipPrevious()) {
            builder.add(COMMAND_SEEK_TO_PREVIOUS)
            builder.add(COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
        }
        return builder.build()
    }

    override fun isCommandAvailable(command: Int): Boolean {
        return when (command) {
            COMMAND_SEEK_BACK,
            COMMAND_SEEK_FORWARD -> false
            COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM ->
                super.isCommandAvailable(command) || mediaItemCount > 0
            COMMAND_SEEK_TO_NEXT,
            COMMAND_SEEK_TO_NEXT_MEDIA_ITEM ->
                super.isCommandAvailable(command) || canSkipNext()
            COMMAND_SEEK_TO_PREVIOUS,
            COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM ->
                super.isCommandAvailable(command) || canSkipPrevious()
            else -> super.isCommandAvailable(command)
        }
    }

    override fun hasNextMediaItem(): Boolean =
        (mediaItemCount > 1 && super.hasNextMediaItem()) || canSkipNext()

    override fun hasPreviousMediaItem(): Boolean =
        (mediaItemCount > 1 && super.hasPreviousMediaItem()) || canSkipPrevious()

    override fun seekToNext() {
        if (mediaItemCount > 1 && super.hasNextMediaItem()) {
            super.seekToNext()
        } else {
            onSkipNext()
        }
    }

    override fun seekToNextMediaItem() {
        if (mediaItemCount > 1 && super.hasNextMediaItem()) {
            super.seekToNextMediaItem()
        } else {
            onSkipNext()
        }
    }

    override fun seekToPrevious() {
        if (mediaItemCount > 1 && super.hasPreviousMediaItem()) {
            super.seekToPrevious()
        } else {
            onSkipPrevious()
        }
    }

    override fun seekToPreviousMediaItem() {
        if (mediaItemCount > 1 && super.hasPreviousMediaItem()) {
            super.seekToPreviousMediaItem()
        } else {
            onSkipPrevious()
        }
    }

    override fun play() {
        if (mediaItemCount == 0) {
            onPlayFromEmpty()
        } else {
            super.play()
            onPlayOverride?.invoke()
        }
    }
}

/**
 * Encapsulates Media3 [MediaLibraryService.MediaLibrarySession.Callback] handling:
 * controller trust enforcement, Android Auto browse/search delegation via [SonataAutoBrowser],
 * and external controller `onAddMediaItems`/`onSetMediaItems` URI filtering.
 */
@OptIn(UnstableApi::class)
internal class SonataMediaSessionController(
    private val ownPackage: String,
    private val autoBrowser: SonataAutoBrowser,
    private val onPlayMediaId: (String) -> Unit,
    private val onSetCurrentTrackLiked: (Boolean) -> Unit = {},
) {
    fun createCallback(): MediaLibraryService.MediaLibrarySession.Callback =
        object : MediaLibraryService.MediaLibrarySession.Callback {
            override fun onConnect(
                session: MediaSession,
                controller: MediaSession.ControllerInfo,
            ): MediaSession.ConnectionResult {
                val trusted = isTrustedMediaController(
                    controllerPackage = controller.packageName,
                    controllerUid = controller.uid,
                    ownPackage = ownPackage,
                    ownUid = Process.myUid(),
                    isNotificationController = session.isMediaNotificationController(controller),
                    isAutomotiveController = session.isAutomotiveController(controller),
                    isAutoCompanionController = session.isAutoCompanionController(controller),
                    isSystemTrustedForMediaControl = controller.isTrusted,
                )
                if (!trusted) {
                    Log.w(
                        TAG,
                        "Rejected untrusted media controller: ${controller.packageName} (uid=${controller.uid})",
                    )
                    return MediaSession.ConnectionResult.reject()
                }
                val sessionCommands = if (session is MediaLibraryService.MediaLibrarySession) {
                    MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS
                } else {
                    MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS
                }
                val playerCommands = MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS.buildUpon()
                    .remove(Player.COMMAND_SEEK_BACK)
                    .remove(Player.COMMAND_SEEK_FORWARD)
                    .add(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)
                    .build()
                return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                    .setAvailableSessionCommands(sessionCommands)
                    .setAvailablePlayerCommands(playerCommands)
                    .build()
            }

            override fun onSetRating(
                session: MediaSession,
                controller: MediaSession.ControllerInfo,
                rating: Rating,
            ): ListenableFuture<SessionResult> {
                if (rating is HeartRating) {
                    onSetCurrentTrackLiked(rating.isHeart)
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
                return super.onSetRating(session, controller, rating)
            }

            override fun onGetLibraryRoot(
                session: MediaLibraryService.MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                params: MediaLibraryService.LibraryParams?,
            ): ListenableFuture<LibraryResult<MediaItem>> {
                return Futures.immediateFuture(
                    LibraryResult.ofItem(autoBrowser.getRootItem(), params),
                )
            }

            override fun onGetChildren(
                session: MediaLibraryService.MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                parentId: String,
                page: Int,
                pageSize: Int,
                params: MediaLibraryService.LibraryParams?,
            ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
                val children = autoBrowser.getChildren(parentId, page, pageSize)
                    ?: return Futures.immediateFuture(
                        LibraryResult.ofError(SessionError.ERROR_BAD_VALUE),
                    )
                return Futures.immediateFuture(
                    LibraryResult.ofItemList(children, params),
                )
            }

            override fun onGetItem(
                session: MediaLibraryService.MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                mediaId: String,
            ): ListenableFuture<LibraryResult<MediaItem>> {
                val item = autoBrowser.getItem(mediaId)
                    ?: return Futures.immediateFuture(
                        LibraryResult.ofError(SessionError.ERROR_BAD_VALUE),
                    )
                return Futures.immediateFuture(LibraryResult.ofItem(item, null))
            }

            override fun onSearch(
                session: MediaLibraryService.MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                query: String,
                params: MediaLibraryService.LibraryParams?,
            ): ListenableFuture<LibraryResult<Void>> {
                val results = autoBrowser.search(query)
                session.notifySearchResultChanged(browser, query, results.size, params)
                return Futures.immediateFuture(LibraryResult.ofVoid())
            }

            override fun onGetSearchResult(
                session: MediaLibraryService.MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                query: String,
                page: Int,
                pageSize: Int,
                params: MediaLibraryService.LibraryParams?,
            ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
                val results = autoBrowser.search(query, page, pageSize)
                return Futures.immediateFuture(LibraryResult.ofItemList(results, params))
            }

            override fun onAddMediaItems(
                mediaSession: MediaSession,
                controller: MediaSession.ControllerInfo,
                mediaItems: MutableList<MediaItem>,
            ): ListenableFuture<MutableList<MediaItem>> {
                val isInternalController = controller.packageName == ownPackage
                if (!isInternalController) {
                    val firstMediaId = mediaItems.firstNotNullOfOrNull { item ->
                        item.mediaId.trim().takeIf { it.isNotEmpty() }
                    }
                    if (firstMediaId != null) {
                        onPlayMediaId(firstMediaId)
                    } else if (mediaItems.any { it.localConfiguration != null }) {
                        Log.w(TAG, "Rejected untrusted external URI addMediaItems from ${controller.packageName}")
                    }
                    return Futures.immediateFuture(mutableListOf())
                }
                val resolved = mediaItems.map { requested ->
                    if (requested.localConfiguration != null) {
                        requested
                    } else {
                        autoBrowser.getItem(requested.mediaId) ?: requested
                    }
                }.toMutableList()
                val firstNeedsResolution = resolved.firstOrNull()?.let {
                    it.localConfiguration == null && it.mediaId.isNotBlank()
                } == true
                if (firstNeedsResolution) {
                    onPlayMediaId(resolved.first().mediaId)
                }
                return Futures.immediateFuture(resolved)
            }

            override fun onSetMediaItems(
                mediaSession: MediaSession,
                controller: MediaSession.ControllerInfo,
                mediaItems: MutableList<MediaItem>,
                startIndex: Int,
                startPositionMs: Long,
            ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
                val isInternalController = controller.packageName == ownPackage
                if (!isInternalController) {
                    val target = mediaItems.getOrNull(startIndex.coerceAtLeast(0)) ?: mediaItems.firstOrNull()
                    val mediaId = target?.mediaId?.trim().orEmpty()
                    if (mediaId.isNotBlank()) {
                        onPlayMediaId(mediaId)
                    } else if (mediaItems.any { it.localConfiguration != null }) {
                        Log.w(TAG, "Rejected untrusted external URI setMediaItems from ${controller.packageName}")
                    }
                    return Futures.immediateFuture(
                        MediaSession.MediaItemsWithStartPosition(
                            emptyList(),
                            C.INDEX_UNSET,
                            C.TIME_UNSET,
                        ),
                    )
                }
                val hasExternalUri = mediaItems.any { it.localConfiguration != null }
                if (!hasExternalUri && mediaItems.isNotEmpty()) {
                    val target = mediaItems.getOrNull(startIndex.coerceAtLeast(0)) ?: mediaItems.first()
                    if (target.mediaId.isNotBlank()) {
                        onPlayMediaId(target.mediaId)
                        return Futures.immediateFuture(
                            MediaSession.MediaItemsWithStartPosition(
                                emptyList(),
                                C.INDEX_UNSET,
                                C.TIME_UNSET,
                            ),
                        )
                    }
                }
                return super.onSetMediaItems(mediaSession, controller, mediaItems, startIndex, startPositionMs)
            }
        }

    private companion object {
        const val TAG = "SonataPlayback"
    }
}
