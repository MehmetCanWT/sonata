@file:Suppress("DEPRECATION", "OVERRIDE_DEPRECATION") // Preserve stable Compose/Media3/Android API signatures

package dev.sonata.android.playback

import android.content.Intent
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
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
import androidx.media3.common.Rating
import androidx.media3.common.Timeline
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaConstants
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import dev.sonata.android.ui.i18n.EcosystemStrings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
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

    @Volatile
    private var carLyricOverlay: CarLyricOverlay? = null

    private val listenerMap = ConcurrentHashMap<Player.Listener, Player.Listener>()

    fun setCarLyricOverlay(overlay: CarLyricOverlay?) {
        if (overlay == null && carLyricOverlay == null) return
        carLyricOverlay = overlay
        val meta = mediaMetadata
        val events = Player.Events(
            FlagSet.Builder().add(Player.EVENT_MEDIA_METADATA_CHANGED).build(),
        )
        for (listener in listenerMap.keys) {
            listener.onMediaMetadataChanged(meta)
            listener.onEvents(this, events)
        }
    }

    override fun getMediaMetadata(): MediaMetadata {
        val base = super.getMediaMetadata()
        val overlay = carLyricOverlay ?: return base
        val currentId = super.getCurrentMediaItem()?.mediaId ?: return base
        if (currentId != overlay.mediaId) return base
        return base.buildUpon()
            .setTitle(overlay.title)
            .setDisplayTitle(overlay.title)
            .setArtist(overlay.artist)
            .apply {
                if (overlay.subtitle != null) setSubtitle(overlay.subtitle)
                if (overlay.artworkJpeg != null) {
                    setArtworkData(overlay.artworkJpeg, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                    setArtworkUri(null)
                }
            }
            .build()
    }

    override fun getCurrentTimeline(): Timeline {
        val base = super.getCurrentTimeline()
        if (!shuffleModeEnabled || base.windowCount <= 1) return base
        return PlayOrderTimeline.of(base) ?: base
    }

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
        val baseTimeline = super.getCurrentTimeline()
        val resolvedIndex = if (shuffleModeEnabled && baseTimeline.windowCount > 1) {
            PlayOrderTimeline.of(baseTimeline)?.realIndexOf(mediaItemIndex) ?: mediaItemIndex
        } else {
            mediaItemIndex
        }
        val clamped = positionMs.coerceAtLeast(0L)
        endedTransitionGuard.clear()
        super.seekTo(resolvedIndex, clamped)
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
    private val scope: CoroutineScope,
    private val onPlayMediaId: (String) -> Unit,
    private val onSetCurrentTrackLiked: (Boolean) -> Unit = {},
    private val onPlayActionItem: (mediaId: String, asDjSet: Boolean) -> Unit = { _, _ -> },
    private val onVoiceSearch: (suspend (VoiceRequest, String?) -> VoiceSearchOutcome)? = null,
    private val onCarConnectionChanged: (Boolean) -> Unit = {},
    private val onEnsureCarOwner: () -> Unit = {},
    private val onPlaybackResumption: (suspend (isForPlayback: Boolean) -> MediaSession.MediaItemsWithStartPosition?)? = null,
    private val onCarCustomCommand: (String) -> Unit = {},
    private val onCarHoldSeekCommand: (forward: Boolean, controllerKey: String) -> Boolean = { _, _ -> false },
    private val onCarHoldSeekKey: (key: KeyEvent, controllerKey: String) -> Boolean = { _, _ -> false },
    private val stringsProvider: () -> EcosystemStrings = { autoBrowser.stringsProvider() },
) {
    private val carControllers = ConcurrentHashMap.newKeySet<MediaSession.ControllerInfo>()

    private fun isCarController(session: MediaSession, controller: MediaSession.ControllerInfo): Boolean =
        controller.packageName == GEARHEAD_PACKAGE ||
            runCatching {
                session.isAutoCompanionController(controller) || session.isAutomotiveController(controller)
            }.getOrDefault(false)

    private fun controllerKey(controller: MediaSession.ControllerInfo): String =
        "${controller.packageName}/${controller.uid}"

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
                if (isCarController(session, controller)) {
                    carControllers += controller
                    onEnsureCarOwner()
                    onCarConnectionChanged(true)
                }
                val baseSessionCommands = if (session is MediaLibraryService.MediaLibrarySession) {
                    MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS
                } else {
                    MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS
                }
                val sessionCommands = baseSessionCommands.buildUpon().apply {
                    ALL_CUSTOM_COMMANDS.forEach { add(it) }
                }.build()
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

            override fun onDisconnected(
                session: MediaSession,
                controller: MediaSession.ControllerInfo,
            ) {
                if (carControllers.remove(controller)) {
                    onCarConnectionChanged(carControllers.isNotEmpty())
                }
            }

            override fun onPlayerCommandRequest(
                session: MediaSession,
                controller: MediaSession.ControllerInfo,
                playerCommand: Int,
            ): Int {
                if (controller.packageName != ownPackage && isCarController(session, controller)) {
                    val forward = when (playerCommand) {
                        Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> true
                        Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> false
                        else -> null
                    }
                    if (forward != null && onCarHoldSeekCommand(forward, controllerKey(controller))) {
                        return SessionError.INFO_CANCELLED
                    }
                }
                return super.onPlayerCommandRequest(session, controller, playerCommand)
            }

            override fun onMediaButtonEvent(
                session: MediaSession,
                controllerInfo: MediaSession.ControllerInfo,
                intent: Intent,
            ): Boolean {
                val isNotification = runCatching {
                    session.isMediaNotificationController(controllerInfo)
                }.getOrDefault(false)
                val key = runCatching {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT)
                }.getOrNull()
                if (key != null && !isNotification && controllerInfo.packageName != ownPackage) {
                    if (onCarHoldSeekKey(key, controllerKey(controllerInfo))) {
                        return true
                    }
                }
                return super.onMediaButtonEvent(session, controllerInfo, intent)
            }

            override fun onCustomCommand(
                session: MediaSession,
                controller: MediaSession.ControllerInfo,
                customCommand: SessionCommand,
                args: Bundle,
            ): ListenableFuture<SessionResult> {
                onCarCustomCommand(customCommand.customAction)
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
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
                val baseExtras = Bundle(params?.extras ?: Bundle.EMPTY).apply {
                    putBoolean(EXTRA_CONTENT_STYLE_SUPPORTED, true)
                    putBoolean(MediaConstants.EXTRAS_KEY_SLOT_RESERVATION_SEEK_TO_PREV, true)
                    putBoolean(MediaConstants.EXTRAS_KEY_SLOT_RESERVATION_SEEK_TO_NEXT, true)
                }
                if (params?.isRecent == true) {
                    val recentParams = MediaLibraryService.LibraryParams.Builder()
                        .setExtras(baseExtras)
                        .setRecent(true)
                        .setOffline(params.isOffline)
                        .setSuggested(params.isSuggested)
                        .build()
                    return Futures.immediateFuture(LibraryResult.ofItem(autoBrowser.getRecentRootItem(), recentParams))
                }
                val rootExtras = autoBrowser.getRootExtras()
                if (rootExtras != null) {
                    baseExtras.putAll(rootExtras)
                }
                val mergedParams = MediaLibraryService.LibraryParams.Builder()
                    .setExtras(baseExtras)
                    .setOffline(params?.isOffline == true)
                    .setSuggested(params?.isSuggested == true)
                    .build()
                return Futures.immediateFuture(LibraryResult.ofItem(autoBrowser.getRootItem(), mergedParams))
            }

            override fun onPlaybackResumption(
                mediaSession: MediaSession,
                controller: MediaSession.ControllerInfo,
                isForPlayback: Boolean,
            ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
                val trusted = isTrustedMediaController(
                    controllerPackage = controller.packageName,
                    controllerUid = controller.uid,
                    ownPackage = ownPackage,
                    ownUid = Process.myUid(),
                    isNotificationController = mediaSession.isMediaNotificationController(controller),
                    isAutomotiveController = mediaSession.isAutomotiveController(controller),
                    isAutoCompanionController = mediaSession.isAutoCompanionController(controller),
                    isSystemTrustedForMediaControl = controller.isTrusted,
                )
                if (!trusted) {
                    Log.w(
                        TAG,
                        "Rejected untrusted playback resumption controller: ${controller.packageName} (uid=${controller.uid})",
                    )
                    return Futures.immediateFuture(
                        MediaSession.MediaItemsWithStartPosition(emptyList(), 0, C.TIME_UNSET),
                    )
                }
                onEnsureCarOwner()
                val future = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
                scope.launch(Dispatchers.IO) {
                    try {
                        val result = kotlinx.coroutines.withTimeoutOrNull(15_000L) {
                            onPlaybackResumption?.invoke(isForPlayback)
                        }
                        if (result != null && result.mediaItems.isNotEmpty()) {
                            future.set(result)
                        } else {
                            future.set(MediaSession.MediaItemsWithStartPosition(emptyList(), 0, C.TIME_UNSET))
                        }
                    } catch (e: CancellationException) {
                        future.cancel(false)
                    } catch (t: Throwable) {
                        Log.w(TAG, "onPlaybackResumption failed", t)
                        future.set(MediaSession.MediaItemsWithStartPosition(emptyList(), 0, C.TIME_UNSET))
                    }
                }
                return future
            }

            override fun onGetChildren(
                session: MediaLibraryService.MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                parentId: String,
                page: Int,
                pageSize: Int,
                params: MediaLibraryService.LibraryParams?,
            ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
                val future = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()
                scope.launch(Dispatchers.IO) {
                    try {
                        val children = autoBrowser.loadChildren(parentId, page, pageSize)
                        if (children == null) {
                            future.set(LibraryResult.ofError(SessionError.ERROR_BAD_VALUE))
                        } else {
                            future.set(LibraryResult.ofItemList(children, params))
                        }
                    } catch (e: CancellationException) {
                        future.cancel(false)
                    } catch (t: Throwable) {
                        Log.w(TAG, "onGetChildren failed for $parentId", t)
                        future.set(LibraryResult.ofError(SessionError.ERROR_IO))
                    }
                }
                return future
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
                val future = SettableFuture.create<LibraryResult<Void>>()
                scope.launch(Dispatchers.IO) {
                    try {
                        val results = autoBrowser.search(query, page = 0, pageSize = Int.MAX_VALUE)
                        session.notifySearchResultChanged(browser, query, results.size, params)
                        future.set(LibraryResult.ofVoid())
                    } catch (e: CancellationException) {
                        future.cancel(false)
                    } catch (t: Throwable) {
                        Log.w(TAG, "onSearch failed for '$query'", t)
                        future.set(LibraryResult.ofError(SessionError.ERROR_IO))
                    }
                }
                return future
            }

            override fun onGetSearchResult(
                session: MediaLibraryService.MediaLibrarySession,
                browser: MediaSession.ControllerInfo,
                query: String,
                page: Int,
                pageSize: Int,
                params: MediaLibraryService.LibraryParams?,
            ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
                val future = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()
                scope.launch(Dispatchers.IO) {
                    try {
                        val results = autoBrowser.search(query, page, pageSize)
                        future.set(LibraryResult.ofItemList(results, params))
                    } catch (e: CancellationException) {
                        future.cancel(false)
                    } catch (t: Throwable) {
                        Log.w(TAG, "onGetSearchResult failed for '$query'", t)
                        future.set(LibraryResult.ofError(SessionError.ERROR_IO))
                    }
                }
                return future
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
                        dispatchPlayMediaId(firstMediaId)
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
                    dispatchPlayMediaId(resolved.first().mediaId)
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
                val single = mediaItems.singleOrNull()
                val voiceQuery = single?.requestMetadata?.searchQuery
                if (single != null && single.mediaId.isBlank() && voiceQuery != null && onVoiceSearch != null) {
                    val voiceExtras = single.requestMetadata.extras
                    val request = VoiceSearch.parse(voiceQuery, voiceExtras)
                    val future = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
                    scope.launch(Dispatchers.IO) {
                        val strings = stringsProvider()
                        try {
                            when (val outcome = onVoiceSearch.invoke(request, voiceQuery)) {
                                is VoiceSearchOutcome.Found, is VoiceSearchOutcome.Resumed -> {
                                    // PlaybackController already updated the active player; return empty to avoid clobbering.
                                    // A successful empty list clears ExoPlayer in Media3's legacy adapter.
                                    future.cancel(false)
                                }
                                is VoiceSearchOutcome.Offline -> {
                                    mediaSession.sendError(controller, SessionError(SessionError.ERROR_IO, strings.autoVoiceOffline))
                                    future.setException(VoiceNotFound(request))
                                }
                                is VoiceSearchOutcome.NotFound -> {
                                    mediaSession.sendError(
                                        controller,
                                        SessionError(SessionError.ERROR_BAD_VALUE, strings.autoVoiceNothingFound(outcome.queryLabel)),
                                    )
                                    future.setException(VoiceNotFound(request))
                                }
                            }
                        } catch (e: CancellationException) {
                            future.cancel(false)
                        } catch (t: Throwable) {
                            Log.w(TAG, "Voice search failed for '$voiceQuery'", t)
                            mediaSession.sendError(controller, SessionError(SessionError.ERROR_IO, strings.autoVoiceOffline))
                            future.setException(t)
                        }
                    }
                    return future
                }

                // The queue controller resolves the stream asynchronously. Cancel Media3's
                // automatic set/prepare/play sequence so it cannot replay the previous item.
                val isInternalController = controller.packageName == ownPackage
                if (!isInternalController) {
                    val target = mediaItems.getOrNull(startIndex.coerceAtLeast(0)) ?: mediaItems.firstOrNull()
                    val mediaId = target?.mediaId?.trim().orEmpty()
                    if (mediaId.isNotBlank()) {
                        dispatchPlayMediaId(mediaId)
                    } else if (mediaItems.any { it.localConfiguration != null }) {
                        Log.w(TAG, "Rejected untrusted external URI setMediaItems from ${controller.packageName}")
                    }
                    return Futures.immediateCancelledFuture()
                }
                val hasExternalUri = mediaItems.any { it.localConfiguration != null }
                if (!hasExternalUri && mediaItems.isNotEmpty()) {
                    val target = mediaItems.getOrNull(startIndex.coerceAtLeast(0)) ?: mediaItems.first()
                    if (target.mediaId.isNotBlank()) {
                        dispatchPlayMediaId(target.mediaId)
                        return Futures.immediateCancelledFuture()
                    }
                }
                return super.onSetMediaItems(mediaSession, controller, mediaItems, startIndex, startPositionMs)
            }
        }

    private fun dispatchPlayMediaId(mediaId: String) {
        when {
            mediaId.startsWith(SonataAutoBrowser.SHUFFLE_PREFIX) -> onPlayActionItem(mediaId, false)
            mediaId.startsWith(SonataAutoBrowser.DJ_PREFIX) -> onPlayActionItem(mediaId, true)
            else -> onPlayMediaId(mediaId)
        }
    }

    companion object {
        private const val TAG = "SonataPlayback"
        const val GEARHEAD_PACKAGE = "com.google.android.projection.gearhead"
        const val EXTRA_CONTENT_STYLE_SUPPORTED = "android.media.browse.CONTENT_STYLE_SUPPORTED"

        const val ACTION_LIKE = "dev.sonata.android.action.LIKE"
        const val ACTION_SHUFFLE = "dev.sonata.android.action.SHUFFLE"
        const val ACTION_REPEAT = "dev.sonata.android.action.REPEAT"
        const val ACTION_CAR_LYRICS = "dev.sonata.android.action.CAR_LYRICS"
        const val ACTION_RADIO = "dev.sonata.android.action.RADIO"
        const val ACTION_DISLIKE = "dev.sonata.android.action.DISLIKE"
        const val ACTION_BACK_10 = "dev.sonata.android.action.BACK_10"
        const val ACTION_AHEAD_30 = "dev.sonata.android.action.AHEAD_30"

        val CMD_LIKE = SessionCommand(ACTION_LIKE, Bundle.EMPTY)
        val CMD_SHUFFLE = SessionCommand(ACTION_SHUFFLE, Bundle.EMPTY)
        val CMD_REPEAT = SessionCommand(ACTION_REPEAT, Bundle.EMPTY)
        val CMD_CAR_LYRICS = SessionCommand(ACTION_CAR_LYRICS, Bundle.EMPTY)
        val CMD_RADIO = SessionCommand(ACTION_RADIO, Bundle.EMPTY)
        val CMD_DISLIKE = SessionCommand(ACTION_DISLIKE, Bundle.EMPTY)
        val CMD_BACK_10 = SessionCommand(ACTION_BACK_10, Bundle.EMPTY)
        val CMD_AHEAD_30 = SessionCommand(ACTION_AHEAD_30, Bundle.EMPTY)

        val ALL_CUSTOM_COMMANDS: List<SessionCommand> = listOf(
            CMD_LIKE,
            CMD_SHUFFLE,
            CMD_REPEAT,
            CMD_CAR_LYRICS,
            CMD_RADIO,
            CMD_DISLIKE,
            CMD_BACK_10,
            CMD_AHEAD_30,
        )
    }
}
