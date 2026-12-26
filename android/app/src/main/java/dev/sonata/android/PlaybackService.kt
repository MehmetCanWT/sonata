@file:Suppress("DEPRECATION") // Preserve stable Compose/Media3/Android API signatures

package dev.sonata.android

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.TextureView
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Metadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.cache.CacheDataSink
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.DefaultAudioTrackBufferSizeProvider
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.session.CommandButton
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import dev.sonata.android.data.CarSessionButton
import dev.sonata.android.data.NormalizationMode
import dev.sonata.android.data.SmbAwareDataSourceFactory
import dev.sonata.android.data.SmbDataSourceFactory
import dev.sonata.android.data.SonataPreferences
import dev.sonata.android.playback.AudioOutputDeviceRouter
import dev.sonata.android.playback.AudioPipelineCoordinator
import dev.sonata.android.playback.AudioPipelineEvent
import dev.sonata.android.playback.AudioServicePort
import dev.sonata.android.playback.CarHoldSeek
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelProvider
import dev.sonata.android.playback.VoiceSearchOutcome
import dev.sonata.android.playback.CarLyricsConfig
import dev.sonata.android.playback.CarLyricsDriver
import dev.sonata.android.playback.ChunkedDataSource
import dev.sonata.android.playback.ClientAwareHttpDataSourceFactory
import dev.sonata.android.playback.DeckHandle
import dev.sonata.android.playback.DeckPort
import dev.sonata.android.playback.DualDeckCrossfadeController
import dev.sonata.android.playback.EndedStateTransitionGuard
import dev.sonata.android.playback.EqualizerState
import dev.sonata.android.playback.MediaPipelineStore
import dev.sonata.android.playback.MediaPipelineTelemetry
import dev.sonata.android.playback.ParsedReplayGainTags
import dev.sonata.android.playback.PlaybackServices
import dev.sonata.android.playback.PlaybackSessionStore
import dev.sonata.android.playback.QueueAwarePlayer
import dev.sonata.android.playback.SonataCoilBitmapLoader
import dev.sonata.android.playback.SonataDspAudioProcessor
import dev.sonata.android.playback.SonataMediaSessionController
import dev.sonata.android.playback.UsbBitPerfectController
import dev.sonata.android.playback.UsbBitPerfectTelemetry
import dev.sonata.android.playback.extractReplayGainFromMedia3Metadata
import dev.sonata.android.ui.i18n.SonataStrings
import dev.sonata.android.ui.i18n.SonataStringsResolver
import dev.sonata.android.ui.i18n.ecosystemStrings
import dev.sonata.android.ui.i18n.resolveAppSonataStrings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference

typealias MixingVisualState = dev.sonata.android.playback.MixingVisualState
typealias StagedCrossfadeNext = dev.sonata.android.playback.StagedCrossfadeNext
typealias CrossfadePhase = dev.sonata.android.playback.CrossfadePhase
typealias OutputDeviceKind = dev.sonata.android.playback.OutputDeviceKind
typealias RawOutputDevice = dev.sonata.android.playback.RawOutputDevice
typealias AudioOutputDeviceInfo = dev.sonata.android.playback.AudioOutputDeviceInfo

fun computeRaisedCosineTempoRatio(
    startRatio: Float,
    endRatio: Float,
    progress: Float,
): Float = dev.sonata.android.playback.computeRaisedCosineTempoRatio(startRatio, endRatio, progress)

fun clampCrossfadeSeconds(seconds: Int): Int =
    dev.sonata.android.playback.clampCrossfadeSeconds(seconds)

fun computeCrossfadeGain(
    phase: CrossfadePhase,
    elapsedMs: Long,
    durationMs: Long,
    videoModeActive: Boolean = false,
): Float = dev.sonata.android.playback.computeCrossfadeGain(phase, elapsedMs, durationMs, videoModeActive)

fun computeReplayGainLinearGain(
    mode: NormalizationMode,
    trackGainDb: Float?,
    albumGainDb: Float?,
    trackPeak: Float?,
    albumPeak: Float?,
): Float = dev.sonata.android.playback.computeReplayGainLinearGain(mode, trackGainDb, albumGainDb, trackPeak, albumPeak)

internal fun extractReplayGainFromTagPairs(
    pairs: Iterable<Pair<String, String>>,
) = dev.sonata.android.playback.extractReplayGainFromTagPairs(pairs)

fun classifyActiveOutputDevice(
    devices: List<RawOutputDevice>,
    strings: SonataStrings = SonataStringsResolver.current(),
): AudioOutputDeviceInfo = dev.sonata.android.playback.classifyActiveOutputDevice(devices, strings)

internal fun isTrustedMediaController(
    controllerPackage: String,
    controllerUid: Int,
    ownPackage: String,
    ownUid: Int,
    isNotificationController: Boolean,
    isAutomotiveController: Boolean,
    isAutoCompanionController: Boolean,
    isSystemTrustedForMediaControl: Boolean,
): Boolean = dev.sonata.android.playback.isTrustedMediaController(
    controllerPackage = controllerPackage,
    controllerUid = controllerUid,
    ownPackage = ownPackage,
    ownUid = ownUid,
    isNotificationController = isNotificationController,
    isAutomotiveController = isAutomotiveController,
    isAutoCompanionController = isAutoCompanionController,
    isSystemTrustedForMediaControl = isSystemTrustedForMediaControl,
)

@OptIn(UnstableApi::class)
open class PlaybackService : MediaLibraryService(), AudioServicePort {
    private val coordinator: AudioPipelineCoordinator = AudioPipelineCoordinator.shared
    private var mediaSession: MediaLibrarySession? = null
    private var activeSessionPlayer: QueueAwarePlayer? = null
    private var exoPlayerInstance: ExoPlayer? = null
    private var videoSourceFactory: ProgressiveMediaSource.Factory? = null
    private var cachedSimpleCache: SimpleCache? = null
    private var sharedMediaDataSourceFactory: DataSource.Factory? = null
    private var attachedTextureView: TextureView? = null
    private var playerHandler: Handler? = null
    private var dspProcessor: SonataDspAudioProcessor? = null
    private var outputDeviceRouter: AudioOutputDeviceRouter? = null
    private var usbBitPerfectController: UsbBitPerfectController? = null
    private var activeUsbAudioDevice: android.media.AudioDeviceInfo? = null
    @OptIn(UnstableApi::class)
    private var pipelineTelemetry: MediaPipelineTelemetry? = null
    @OptIn(UnstableApi::class)
    private var crossfadeController: DualDeckCrossfadeController? = null
    private var servicePrefs: SonataPreferences? = null
    private val carPrefs get() = coordinator.queueCallbacks.carPreferences ?: servicePrefs
    private val carSessionStore = ViewModelStore()
    private var carLyricsDriver: CarLyricsDriver? = null
    private val carHoldSeek = CarHoldSeek()
    @Volatile
    private var heldTracks: Boolean = false
    @Volatile
    private var carQuietPrepare: Boolean = false
    @Volatile
    private var carSeedJob: kotlinx.coroutines.Job? = null

    private val musicAudioAttributes: AudioAttributes = AudioAttributes.Builder()
        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
        .setUsage(C.USAGE_MEDIA)
        .build()

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val endedTransitionGuard = EndedStateTransitionGuard()

    @Volatile
    private var isServiceDestroyed: Boolean = false

    @OptIn(UnstableApi::class)
    override fun onCreate() {
        super.onCreate()
        isServiceDestroyed = false
        activeInstance = WeakReference(this)
        PlaybackServices.running = javaClass
        val prefs = SonataPreferences(applicationContext).also { servicePrefs = it }
        SonataStringsResolver.registerProvider { resolveAppSonataStrings(applicationContext) }
        pipelineTelemetry = MediaPipelineTelemetry(applicationContext, serviceScope, coordinator)

        val chunkedHttpFactory = ChunkedDataSource.Factory(
            upstream = ClientAwareHttpDataSourceFactory(
                headersProvider = coordinator::headersForStreamUrl,
                onContentBytesMeasured = ::onStreamContentBytesMeasured,
            ),
        )
        val upstreamFactory = DefaultDataSource.Factory(this, chunkedHttpFactory)
        videoSourceFactory = ProgressiveMediaSource.Factory(upstreamFactory)
        val simpleCache = getOrCreateCache(this)
        cachedSimpleCache = simpleCache
        val cacheDataSourceFactory = CacheDataSource.Factory()
            .setCache(simpleCache)
            .setUpstreamDataSourceFactory(upstreamFactory)
            .setCacheWriteDataSinkFactory(
                CacheDataSink.Factory().setCache(simpleCache),
            )
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)

        sharedMediaDataSourceFactory = SmbAwareDataSourceFactory(
            smbFactory = SmbDataSourceFactory(),
            fallbackFactory = cacheDataSourceFactory,
        )

        crossfadeController = DualDeckCrossfadeController(
            deckPort = deckPort,
            coordinator = coordinator,
            findSelectedAudioFormat = { tracks ->
                pipelineTelemetry?.findSelectedAudioFormat(tracks)
            },
        )

        val (exoPlayer, processor) = buildDeckPlayer(handleAudioFocus = true)
        dspProcessor = processor
        exoPlayerInstance = exoPlayer
        playerHandler = Handler(exoPlayer.applicationLooper)

        usbBitPerfectController = UsbBitPerfectController(
            context = applicationContext,
            onTelemetryChanged = ::onUsbBitPerfectTelemetryChanged,
        ).also { controller ->
            controller.register(playerHandler)
        }

        outputDeviceRouter = AudioOutputDeviceRouter(
            context = applicationContext,
            onDeviceChanged = coordinator::updateOutputDevice,
            onUsbDeviceChanged = ::onUsbAudioDeviceChanged,
        ).also { router ->
            router.register(playerHandler)
        }

        coordinator.attachService(this)
        publishPipelineDiagnostics()

        setMediaNotificationProvider(
            DefaultMediaNotificationProvider.Builder(this)
                .build()
                .apply { setSmallIcon(NOTIFICATION_SMALL_ICON_RES) },
        )

        val carLyrics = CarLyricsDriver(
            context = applicationContext,
            scope = CoroutineScope(serviceScope.coroutineContext + Dispatchers.Main.immediate),
            configProvider = {
                val s = carPrefs?.state?.value ?: prefs.state.value
                CarLyricsConfig(
                    inCarEnabled = s.carLyricsEnabled,
                    onPhoneEnabled = s.carLyricsOnPhoneEnabled,
                    style = s.carLyricsStyle,
                    keepTitle = s.carLyricsKeepTitle,
                    linesMode = s.carLyricsLines,
                    translationEnabled = s.lyricsTranslationEnabled && s.carLyricsTranslationEnabled,
                    translationLang = s.effectiveLyricsTranslationLang(),
                    offsetMs = coordinator.queueCallbacks.activeTrack()?.let { coordinator.queueCallbacks.lyricOffsetMs(it.id) } ?: s.lyricsOffsetMs,
                )
            },
            activeTrackProvider = {
                val activeId = exoPlayerInstance?.currentMediaItem?.mediaId ?: return@CarLyricsDriver null
                coordinator.queueCallbacks.activeTrack()?.takeIf { it.id == activeId }
            },
            lyricsProvider = { track -> coordinator.queueCallbacks.currentLyrics(track.id) },
            positionMsProvider = { exoPlayerInstance?.currentPosition?.coerceAtLeast(0L) ?: 0L },
            isPlayingProvider = { exoPlayerInstance?.isPlaying == true },
            onOverlayChanged = { overlay ->
                postOnPlayer { activeSessionPlayer?.setCarLyricOverlay(overlay) }
            },
            onPlaceChanged = {
                postOnPlayer { updateCarSessionButtons() }
            },
            onToggleSettings = { carEnabled, phoneEnabled ->
                coordinator.queueCallbacks.onToggleCarLyrics?.invoke(carEnabled, phoneEnabled)
                    ?: prefs.update {
                        it.copy(
                            carLyricsEnabled = carEnabled,
                            carLyricsOnPhoneEnabled = phoneEnabled,
                            carLyricsStyle = if (carEnabled && it.carLyricsStyle == dev.sonata.android.data.CarLyricsStyle.OFF) {
                                dev.sonata.android.data.CarLyricsStyle.TEXT
                            } else {
                                it.carLyricsStyle
                            },
                        )
                    }
            },
        ).also {
            carLyricsDriver = it
            it.start()
        }

        val sessionController = SonataMediaSessionController(
            ownPackage = packageName,
            autoBrowser = coordinator.autoBrowser,
            scope = serviceScope,
            onPlayMediaId = { mediaId -> coordinator.queueCallbacks.onPlayMediaId(mediaId) },
            onSetCurrentTrackLiked = { liked -> coordinator.queueCallbacks.onSetCurrentTrackLiked(liked) },
            onPlayActionItem = { mediaId, asDj ->
                coordinator.queueCallbacks.onPlayAutoAction?.invoke(mediaId, asDj)
                    ?: coordinator.queueCallbacks.onPlayMediaId(mediaId)
            },
            onVoiceSearch = { request, query ->
                coordinator.queueCallbacks.onVoiceSearch?.invoke(request, query) ?: VoiceSearchOutcome.Offline
            },
            onCarConnectionChanged = { connected ->
                carLyrics.carConnected = connected
                if (connected) {
                    ensureCarSessionOwner()
                    postOnPlayer {
                        prepareForCar()
                        carLyrics.refresh()
                        updateCarSessionButtons()
                        updateCarSessionExtras()
                    }
                } else {
                    postOnPlayer {
                        if (exoPlayerInstance?.isPlaying != true) {
                            clearCarSessionStoreOnMain()
                        }
                    }
                }
            },
            onEnsureCarOwner = ::ensureCarSessionOwner,
            onPlaybackResumption = { isForPlayback ->
                resolveResumptionForCar(isForPlayback)
            },
            onCarCustomCommand = { action -> handleCarCustomCommand(action) },
            onCarHoldSeekCommand = { forward, key -> handleCarHoldCommand(forward, key) },
            onCarHoldSeekKey = { keyEvent, key -> handleCarHoldKey(keyEvent, key) },
            stringsProvider = { coordinator.autoBrowser.stringsProvider() },
        )
        val sessionPlayer = createSessionPlayer(exoPlayer)
        activeSessionPlayer = sessionPlayer
        sessionPlayer.syncEngineRepeatMode()
        val sessionActivityIntent = PendingIntent.getActivity(
            this,
            SESSION_ACTIVITY_REQUEST_CODE,
            buildSessionActivityIntent(this),
            SESSION_ACTIVITY_PENDING_INTENT_FLAGS,
        )
        mediaSession = MediaLibrarySession.Builder(this, sessionPlayer, sessionController.createCallback())
            .setId(PlaybackServices.sessionIdFor(javaClass))
            .setBitmapLoader(SonataCoilBitmapLoader.forSession(SonataCoilBitmapLoader(this, serviceScope)))
            .setSessionActivity(sessionActivityIntent)
            .build()
        setShowNotificationForIdlePlayer(SHOW_NOTIFICATION_FOR_IDLE_PLAYER_ALWAYS)
        coordinator.onNotifyAutoChildrenChanged = { parentId, count ->
            postOnPlayer { mediaSession?.notifyChildrenChanged(parentId, count, null) }
        }
        coordinator.onRefreshCarSessionButtons = {
            postOnPlayer { updateCarSessionButtons() }
        }
        coordinator.onRefreshCarSessionExtras = {
            postOnPlayer { updateCarSessionExtras() }
        }
        coordinator.onRefreshCarLyrics = {
            postOnPlayer { carLyrics.refresh() }
        }
        updateCarSessionButtons()
        updateCarSessionExtras()
    }

    private fun ensureCarSessionOwner() {
        val mainLooper = android.os.Looper.getMainLooper()
        if (android.os.Looper.myLooper() == mainLooper) {
            if (!isServiceDestroyed) {
                ViewModelProvider(carSessionStore, ViewModelProvider.AndroidViewModelFactory(application))
                    .get(SonataSessionOwner::class.java)
            }
        } else {
            Handler(mainLooper).post {
                if (!isServiceDestroyed) {
                    ViewModelProvider(carSessionStore, ViewModelProvider.AndroidViewModelFactory(application))
                        .get(SonataSessionOwner::class.java)
                }
            }
        }
    }

    private suspend fun ensureCarSessionOwnerAwait() {
        val mainLooper = android.os.Looper.getMainLooper()
        if (android.os.Looper.myLooper() == mainLooper) {
            if (!isServiceDestroyed) {
                ViewModelProvider(carSessionStore, ViewModelProvider.AndroidViewModelFactory(application))
                    .get(SonataSessionOwner::class.java)
            }
            return
        }
        val done = kotlinx.coroutines.CompletableDeferred<Unit>()
        Handler(mainLooper).post {
            try {
                if (!isServiceDestroyed) {
                    ViewModelProvider(carSessionStore, ViewModelProvider.AndroidViewModelFactory(application))
                        .get(SonataSessionOwner::class.java)
                }
                done.complete(Unit)
            } catch (t: Throwable) {
                done.completeExceptionally(t)
            }
        }
        done.await()
    }

    private fun clearCarSessionStoreOnMain() {
        val mainLooper = android.os.Looper.getMainLooper()
        if (android.os.Looper.myLooper() == mainLooper) {
            dev.sonata.android.data.runCatchingUnit { carSessionStore.clear() }
        } else {
            Handler(mainLooper).post { dev.sonata.android.data.runCatchingUnit { carSessionStore.clear() } }
        }
    }

    private fun updateCarSessionExtras() {
        val session = mediaSession ?: return
        val grid = carPrefs?.state?.value?.carGridEnabled ?: true
        val extras = android.os.Bundle().apply {
            putBoolean(androidx.media3.session.MediaConstants.EXTRAS_KEY_SLOT_RESERVATION_SEEK_TO_PREV, true)
            putBoolean(androidx.media3.session.MediaConstants.EXTRAS_KEY_SLOT_RESERVATION_SEEK_TO_NEXT, true)
            putBoolean("android.support.wearable.media.extra.RESERVE_SLOT_SKIP_TO_PREVIOUS", true)
            putBoolean("android.support.wearable.media.extra.RESERVE_SLOT_SKIP_TO_NEXT", true)
            putBoolean(SonataMediaSessionController.EXTRA_CONTENT_STYLE_SUPPORTED, true)
            putInt(
                androidx.media3.session.MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE,
                if (grid) androidx.media3.session.MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM
                else androidx.media3.session.MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM,
            )
            putInt(
                androidx.media3.session.MediaConstants.EXTRAS_KEY_CONTENT_STYLE_PLAYABLE,
                androidx.media3.session.MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM,
            )
        }
        dev.sonata.android.data.runCatchingUnit { session.setSessionExtras(extras) }
    }

    private suspend fun resolveResumptionForCar(
        isForPlayback: Boolean,
    ): MediaSession.MediaItemsWithStartPosition? {
        ensureCarSessionOwnerAwait()
        var cb = coordinator.queueCallbacks.onPlaybackResumption
        var attempts = 0
        while (cb == null && attempts < 10) {
            kotlinx.coroutines.delay(100L)
            cb = coordinator.queueCallbacks.onPlaybackResumption
            attempts++
        }
        if (cb != null) {
            return cb.invoke(isForPlayback)
        }
        val session = PlaybackSessionStore.load(
            PlaybackSessionStore.sessionFile(applicationContext.filesDir),
            personalOnly = false,
        )
        val track = session?.let { s -> s.queue.getOrNull(s.queueIndex) ?: s.queue.firstOrNull() }
        if (!isForPlayback && session != null && track != null) {
            val durMs = (track.durationSecs?.toLong() ?: 0L) * 1_000L
            val posMs = PlaybackSessionStore.sanitizeResumePositionMs(session.positionMs, durMs)
            val meta = androidx.media3.common.MediaMetadata.Builder()
                .setTitle(track.title)
                .setArtist(track.artist)
                .setSubtitle(track.artist)
                .setAlbumTitle(track.album)
                .setIsPlayable(true)
                .setMediaType(androidx.media3.common.MediaMetadata.MEDIA_TYPE_MUSIC)
                .apply {
                    if (durMs > 0L) setDurationMs(durMs)
                    dev.sonata.android.playback.SonataAutoBrowser.defaultArtworkUri(
                        dev.sonata.android.data.SonataThumbnailInterceptor.effectiveCoverUrl(track),
                        dev.sonata.android.playback.SonataAutoBrowser.ICON_PLAYLIST,
                    )?.let { setArtworkUri(it) }
                }
                .build()
            val item = MediaItem.Builder()
                .setMediaId(track.id)
                .setMediaMetadata(meta)
                .build()
            return MediaSession.MediaItemsWithStartPosition(listOf(item), 0, posMs)
        }
        return null
    }

    private fun prepareForCar() {
        val player = exoPlayerInstance ?: return
        if (player.mediaItemCount > 0) {
            if (player.playbackState != Player.STATE_IDLE || player.playerError != null) return
            if (player.playWhenReady) return
            carQuietPrepare = true
            dev.sonata.android.data.runCatchingUnit { player.prepare() }
            return
        }
        if (carSeedJob?.isActive == true) return
        carSeedJob = serviceScope.launch {
            val resumed = kotlinx.coroutines.withTimeoutOrNull(10_000L) {
                resolveResumptionForCar(isForPlayback = true)
            } ?: return@launch
            val item = resumed.mediaItems.getOrNull(resumed.startIndex.coerceAtLeast(0))
                ?: resumed.mediaItems.firstOrNull()
                ?: return@launch
            if (item.localConfiguration != null) {
                postOnPlayer {
                    val activePlayer = exoPlayerInstance ?: return@postOnPlayer
                    if (isServiceDestroyed || activePlayer.mediaItemCount > 0) return@postOnPlayer
                    carQuietPrepare = true
                    activePlayer.playWhenReady = false
                    activePlayer.setMediaItem(item, resumed.startPositionMs.coerceAtLeast(0L))
                    activePlayer.prepare()
                    carLyricsDriver?.refresh()
                    updateCarSessionButtons()
                }
            }
        }
    }

    private fun handleCarHoldCommand(forward: Boolean, controllerKey: String): Boolean {
        val settings = carPrefs?.state?.value ?: return false
        val press = carHoldSeek.command(
            from = controllerKey,
            forward = forward,
            nowMs = SystemClock.uptimeMillis(),
            on = settings.carHoldSeekEnabled,
            stepSeconds = settings.carHoldSeekSeconds,
        )
        val delta = press.seekMs ?: return false
        val player = exoPlayerInstance ?: return false
        val fallbackMs = (player.currentMediaItem?.mediaMetadata?.durationMs ?: 0L).coerceAtLeast(0L)
        val target = CarHoldSeek.target(
            positionMs = player.currentPosition.coerceAtLeast(0L),
            deltaMs = delta,
            durationMs = CarHoldSeek.lengthMs(player.duration, fallbackMs),
        )
        player.seekTo(target)
        return true
    }

    private fun handleCarHoldKey(key: KeyEvent, controllerKey: String): Boolean {
        val down = key.action == KeyEvent.ACTION_DOWN
        if (!down && key.action != KeyEvent.ACTION_UP) return false
        val settings = carPrefs?.state?.value ?: return false
        val press = carHoldSeek.key(
            from = controllerKey,
            keyCode = key.keyCode,
            down = down,
            repeatCount = key.repeatCount,
            nowMs = SystemClock.uptimeMillis(),
            on = settings.carHoldSeekEnabled,
            stepSeconds = settings.carHoldSeekSeconds,
        ) ?: return false
        val delta = press.seekMs ?: return false
        val player = exoPlayerInstance ?: return false
        val fallbackMs = (player.currentMediaItem?.mediaMetadata?.durationMs ?: 0L).coerceAtLeast(0L)
        val target = CarHoldSeek.target(
            positionMs = player.currentPosition.coerceAtLeast(0L),
            deltaMs = delta,
            durationMs = CarHoldSeek.lengthMs(player.duration, fallbackMs),
        )
        player.seekTo(target)
        return true
    }

    private fun handleCarCustomCommand(action: String) {
        val cb = coordinator.queueCallbacks
        when (action) {
            SonataMediaSessionController.ACTION_LIKE -> {
                val activeId = exoPlayerInstance?.currentMediaItem?.mediaId ?: return
                val liked = coordinator.autoBrowser.dataProvider.getLikedTracks().any { it.id == activeId }
                cb.onSetCurrentTrackLiked(!liked)
            }
            SonataMediaSessionController.ACTION_SHUFFLE -> cb.onToggleShuffle()
            SonataMediaSessionController.ACTION_REPEAT -> cb.onCycleRepeat()
            SonataMediaSessionController.ACTION_CAR_LYRICS -> carLyricsDriver?.toggle()
            SonataMediaSessionController.ACTION_RADIO -> cb.onStartRadio()
            SonataMediaSessionController.ACTION_DISLIKE -> cb.onDislikeCurrentTrack()
            SonataMediaSessionController.ACTION_BACK_10 -> postOnPlayer {
                exoPlayerInstance?.let { p -> p.seekTo((p.currentPosition - 10_000L).coerceAtLeast(0L)) }
            }
            SonataMediaSessionController.ACTION_AHEAD_30 -> postOnPlayer {
                exoPlayerInstance?.let { p ->
                    val dur = p.duration
                    val next = if (dur > 0L) (p.currentPosition + 30_000L).coerceAtMost((dur - 1_000L).coerceAtLeast(0L))
                    else p.currentPosition + 30_000L
                    p.seekTo(next.coerceAtLeast(0L))
                }
            }
        }
        postOnPlayer { updateCarSessionButtons() }
    }

    private fun updateCarSessionButtons() {
        val session = mediaSession ?: return
        val prefs = carPrefs?.state?.value ?: return
        val strings = ecosystemStrings(prefs.appLanguage)
        val activeId = exoPlayerInstance?.currentMediaItem?.mediaId
        val liked = activeId != null && coordinator.autoBrowser.dataProvider.getLikedTracks().any { it.id == activeId }
        val repeatMode = coordinator.queueCallbacks.currentRepeatMode()
        val shuffleOn = prefs.shuffleEnabled
        val lyricsShowing = carLyricsDriver?.buttonState?.showing == true

        fun btn(icon: Int, label: String, cmd: androidx.media3.session.SessionCommand): CommandButton =
            CommandButton.Builder(icon)
                .setDisplayName(label)
                .setSessionCommand(cmd)
                .setSlots(CommandButton.SLOT_OVERFLOW)
                .build()

        val configured = CarSessionButton.parseCsv(prefs.carSessionButtonsCsv).take(CarSessionButton.MAX_VISIBLE).map { button ->
            when (button) {
                CarSessionButton.LIKE -> btn(
                    if (liked) CommandButton.ICON_HEART_FILLED else CommandButton.ICON_HEART_UNFILLED,
                    if (liked) strings.autoUnlikeAction else strings.autoLikeAction,
                    SonataMediaSessionController.CMD_LIKE,
                )
                CarSessionButton.SHUFFLE -> btn(
                    if (shuffleOn) CommandButton.ICON_SHUFFLE_ON else CommandButton.ICON_SHUFFLE_OFF,
                    if (shuffleOn) strings.autoShuffleOffAction else strings.autoShuffleAction,
                    SonataMediaSessionController.CMD_SHUFFLE,
                )
                CarSessionButton.REPEAT -> when (repeatMode) {
                    Player.REPEAT_MODE_ALL -> btn(CommandButton.ICON_REPEAT_ALL, strings.autoRepeatOneAction, SonataMediaSessionController.CMD_REPEAT)
                    Player.REPEAT_MODE_ONE -> btn(CommandButton.ICON_REPEAT_ONE, strings.autoRepeatAllAction, SonataMediaSessionController.CMD_REPEAT)
                    else -> btn(CommandButton.ICON_REPEAT_OFF, strings.autoRepeatAction, SonataMediaSessionController.CMD_REPEAT)
                }
                CarSessionButton.CAR_LYRICS -> btn(
                    if (lyricsShowing) CommandButton.ICON_SUBTITLES else CommandButton.ICON_SUBTITLES_OFF,
                    if (lyricsShowing) strings.autoHideLyricsAction else strings.autoShowLyricsAction,
                    SonataMediaSessionController.CMD_CAR_LYRICS,
                )
                CarSessionButton.RADIO -> btn(CommandButton.ICON_RADIO, strings.autoStartRadioAction, SonataMediaSessionController.CMD_RADIO)
                CarSessionButton.DISLIKE -> btn(CommandButton.ICON_THUMB_DOWN_UNFILLED, strings.autoDislikeAction, SonataMediaSessionController.CMD_DISLIKE)
                CarSessionButton.BACK_10 -> btn(CommandButton.ICON_SKIP_BACK_10, strings.autoBack10Action, SonataMediaSessionController.CMD_BACK_10)
                CarSessionButton.AHEAD_30 -> btn(CommandButton.ICON_SKIP_FORWARD_30, strings.autoAhead30Action, SonataMediaSessionController.CMD_AHEAD_30)
            }
        }
        dev.sonata.android.data.runCatchingUnit { session.setMediaButtonPreferences(configured) }
    }

    @OptIn(UnstableApi::class)
    private val deckPort by lazy { createCrossfadePort() }

    /** Prepare off the active deck so a slow or unseekable source cannot rewind playback. */
    @OptIn(UnstableApi::class)
    override suspend fun upgradePlayingItem(item: MediaItem, stillCurrent: () -> Boolean): Long? {
        val old = exoPlayerInstance ?: return null
        val original = old.currentMediaItem ?: return null
        fun eligible() = !isServiceDestroyed && !coordinator.engineConfig.value.videoModeActive &&
            old === exoPlayerInstance && old.currentMediaItem == original &&
            original.mediaId == item.mediaId && old.playbackState != Player.STATE_ENDED &&
            !coordinator.mixingState.value.active && stillCurrent()
        if (!eligible()) return null

        val (next, processor) = buildDeckPlayer(handleAudioFocus = false)
        val prepared = kotlinx.coroutines.CompletableDeferred<Boolean>()
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY) prepared.complete(true)
                if (playbackState == Player.STATE_ENDED) prepared.complete(false)
            }

            override fun onPlayerError(error: PlaybackException) {
                prepared.complete(false)
            }
        }
        next.addListener(listener)
        try {
            val initialPos = old.currentPosition.coerceAtLeast(0L)
            next.setSeekParameters(androidx.media3.exoplayer.SeekParameters.EXACT)
            next.setMediaItem(item, initialPos)
            next.prepare()
            if (kotlinx.coroutines.withTimeoutOrNull(15_000L) { prepared.await() } != true ||
                !eligible() || next.playerError != null || !next.currentTracks.isTypeSelected(C.TRACK_TYPE_AUDIO)
            ) return null
            val position = old.currentPosition.coerceAtLeast(0L)
            if (position > 0 && !next.isCurrentMediaItemSeekable) return null
            if (next.duration != C.TIME_UNSET && position >= next.duration) return null

            // Sample again after buffering, including any user seek or pause during preparation,
            // and wait for the seek to land before promoting so FLAC never starts from 0:00.
            if (position > 0L && kotlin.math.abs(next.currentPosition - position) > 350L) {
                val seekReady = kotlinx.coroutines.CompletableDeferred<Boolean>()
                val seekListener = object : Player.Listener {
                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (playbackState == Player.STATE_READY) seekReady.complete(true)
                        if (playbackState == Player.STATE_ENDED) seekReady.complete(false)
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        seekReady.complete(false)
                    }
                }
                next.addListener(seekListener)
                try {
                    next.seekTo(position)
                    val settled = if (next.playbackState == Player.STATE_READY &&
                        kotlin.math.abs(next.currentPosition - position) <= 500L
                    ) {
                        true
                    } else {
                        kotlinx.coroutines.withTimeoutOrNull(8_000L) { seekReady.await() } == true
                    }
                    if (!settled || !eligible() || next.playerError != null) return null
                } finally {
                    next.removeListener(seekListener)
                }
            }

            val finalTarget = old.currentPosition.coerceAtLeast(0L)
            val landedPos = next.currentPosition.coerceAtLeast(0L)
            if (finalTarget > 2_500L && landedPos < finalTarget - 3_500L) {
                Log.w(
                    TAG,
                    "Skipping quality upgrade promotion to prevent rewind (target=${finalTarget}ms landed=${landedPos}ms seekable=${next.isCurrentMediaItemSeekable})",
                )
                return null
            }
            val committedPosition = if (finalTarget > 0L &&
                kotlin.math.abs(landedPos - finalTarget) in 1_201L..3_500L &&
                next.isCurrentMediaItemSeekable &&
                (next.duration == C.TIME_UNSET || finalTarget < next.duration)
            ) {
                next.seekTo(finalTarget)
                finalTarget
            } else {
                landedPos
            }

            val play = old.playWhenReady
            crossfadeController?.cancelActiveOverlap()
            val port = deckPort
            port.promoteActiveDeck(DeckHandle(next, processor), old)
            try {
                old.pause()
                crossfadeController?.onActiveMediaItemTransition(item)
                port.onPromotedMediaItem(next, item, false, null)
                next.playWhenReady = play
                crossfadeController?.onAfterPipelineTransition()
            } finally {
                old.release()
            }
            return committedPosition
        } finally {
            next.removeListener(listener)
            if (exoPlayerInstance !== next) next.release()
        }
    }

    @OptIn(UnstableApi::class)
    private fun createCrossfadePort(): DeckPort = object : DeckPort {
        override fun activeDeck(): DeckHandle? {
            if (isServiceDestroyed) return null
            val player = exoPlayerInstance ?: return null
            val dsp = dspProcessor ?: return null
            return DeckHandle(player, dsp)
        }

        override fun buildStandbyDeck(): DeckHandle {
            val (player, dsp) = buildDeckPlayer(handleAudioFocus = false)
            return DeckHandle(player, dsp)
        }

        override fun promoteActiveDeck(newDeck: DeckHandle, outgoingPlayer: ExoPlayer?) {
            dev.sonata.android.data.runCatchingUnit { outgoingPlayer?.setAudioAttributes(musicAudioAttributes, false) }
            dev.sonata.android.data.runCatchingUnit { newDeck.player.setAudioAttributes(musicAudioAttributes, true) }
            exoPlayerInstance = newDeck.player
            dspProcessor = newDeck.dsp
            endedTransitionGuard.clear()
            publishPipelineDiagnostics()
        }

        override fun onPromotedMediaItem(
            newPlayer: ExoPlayer,
            promotedItem: MediaItem,
            preserveActiveTempo: Boolean,
            cachedTags: ParsedReplayGainTags?,
        ) {
            val sessionPlayer = createSessionPlayer(newPlayer)
            activeSessionPlayer = sessionPlayer
            sessionPlayer.syncEngineRepeatMode()
            mediaSession?.setPlayer(sessionPlayer)
            coordinator.onMediaItemTransition(promotedItem)
            coordinator.syncAllTo(
                service = this@PlaybackService,
                preserveActiveTempo = preserveActiveTempo,
            )
            cachedSimpleCache?.let { cache ->
                pipelineTelemetry?.refreshFormatTelemetryIfPossible(newPlayer, cache)
            }
            val activeFormatTags = extractReplayGainFromMedia3Metadata(
                pipelineTelemetry?.findSelectedAudioFormat(newPlayer.currentTracks)?.metadata,
            )
            val effectiveTags = cachedTags ?: activeFormatTags
            if (effectiveTags != null) {
                coordinator.applyTrackReplayGain(
                    trackGainDb = effectiveTags.trackGainDb,
                    albumGainDb = effectiveTags.albumGainDb,
                    trackPeak = effectiveTags.trackPeak,
                    albumPeak = effectiveTags.albumPeak,
                    mediaId = promotedItem.mediaId,
                )
            }
            dev.sonata.android.widget.SonataWidgetUpdater.onServicePlaybackChanged(
                applicationContext,
                newPlayer,
                movedPosition = true,
            )
        }

        override fun onEndedTransitionTriggeredByFallback() {
            endedTransitionGuard.onUnderlyingPlaybackStateChanged(
                rawState = Player.STATE_ENDED,
                hasPendingNextTransition = true,
            )
        }

        override fun postOnPlayer(block: () -> Unit) = this@PlaybackService.postOnPlayer(block)

        override fun scheduleMonitor(runnable: Runnable, delayMs: Long?) {
            val handler = playerHandler ?: return
            if (delayMs == null) {
                handler.removeCallbacks(runnable)
            } else if (!isServiceDestroyed) {
                handler.postDelayed(runnable, delayMs)
            }
        }
    }

    @OptIn(UnstableApi::class)
    private fun createSessionPlayer(delegate: ExoPlayer): QueueAwarePlayer =
        QueueAwarePlayer(
            delegate = delegate,
            endedTransitionGuard = endedTransitionGuard,
            canSkipNext = { coordinator.queueCallbacks.canSkipNext() },
            canSkipPrevious = { coordinator.queueCallbacks.canSkipPrevious() },
            onSkipNext = { coordinator.queueCallbacks.onSkipNext() },
            onSkipPrevious = { coordinator.queueCallbacks.onSkipPrevious() },
            onPlayFromEmpty = { coordinator.queueCallbacks.onPlayFromEmpty() },
            initialRepeatMode = coordinator.queueCallbacks.currentRepeatMode(),
            isSleepAtEndOfTrack = { coordinator.queueCallbacks.isSleepAtEndOfTrack() },
            onLogicalRepeatModeChanged = { mode -> coordinator.queueCallbacks.onRepeatModeChangedExternally(mode) },
            onPauseOverride = { crossfadeController?.handleOverlapPause() },
            onPlayOverride = { crossfadeController?.handleOverlapPlay() },
            onCancelOverlapOverride = { crossfadeController?.cancelActiveOverlap() },
            onSeekOverride = { positionMs ->
                crossfadeController?.onSeekKeepStandby()
                coordinator.queueCallbacks.onExternalSeek(positionMs)
            },
        )

    @OptIn(UnstableApi::class)
    private fun createDeckLoadControl(): DefaultLoadControl =
        // Each ExoPlayer uses its own internal playback thread; Media3 forbids sharing a LoadControl across players.
        DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ 15_000,
                /* maxBufferMs = */ 50_000,
                /* bufferForPlaybackMs = */ 350,
                /* bufferForPlaybackAfterRebufferMs = */ 800,
            )
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()

    @OptIn(UnstableApi::class)
    private fun buildDeckPlayer(handleAudioFocus: Boolean): Pair<ExoPlayer, SonataDspAudioProcessor> {
        val cfg = coordinator.engineConfig.value
        val preferIntegerPcmForBitPerfect = cfg.usbBitPerfectEnabled && activeUsbAudioDevice != null
        val processor = SonataDspAudioProcessor().apply {
            setBitPerfectBypass(preferIntegerPcmForBitPerfect)
        }
        val renderersFactory = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean,
            ): AudioSink {
                val bufferSizeProvider = DefaultAudioTrackBufferSizeProvider.Builder()
                    .setMinPcmBufferDurationUs(300_000)
                    .setMaxPcmBufferDurationUs(750_000)
                    .setPcmBufferMultiplicationFactor(4)
                    .build()
                return DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(!preferIntegerPcmForBitPerfect)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    .setAudioTrackBufferSizeProvider(bufferSizeProvider)
                    .setAudioProcessors(arrayOf(processor))
                    .build()
            }
        }.setMediaCodecSelector { mimeType, requiresSecureDecoder, requiresTunnelingDecoder ->
            val codecs = MediaCodecSelector.DEFAULT.getDecoderInfos(
                mimeType,
                requiresSecureDecoder,
                requiresTunnelingDecoder,
            )
            if (mimeType.equals(MimeTypes.AUDIO_FLAC, ignoreCase = true) && codecs.size > 1) {
                codecs.sortedBy { info ->
                    when {
                        info.name.equals("c2.android.flac.decoder", ignoreCase = true) -> 0
                        info.name.startsWith("c2.android.", ignoreCase = true) -> 1
                        info.name.startsWith("OMX.google.", ignoreCase = true) -> 2
                        else -> 3
                    }
                }
            } else {
                codecs
            }
        }
        val simpleCache = cachedSimpleCache ?: getOrCreateCache(this).also { cachedSimpleCache = it }
        val dataSourceFactory = requireNotNull(sharedMediaDataSourceFactory)
        val extractorsFactory = androidx.media3.extractor.DefaultExtractorsFactory()
            .setConstantBitrateSeekingEnabled(true)
            .setConstantBitrateSeekingAlwaysEnabled(true)
        val loadControl = createDeckLoadControl()
        val exoPlayer = ExoPlayer.Builder(this, renderersFactory)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory, extractorsFactory))
            .setLoadControl(loadControl)
            .setAudioAttributes(musicAudioAttributes, handleAudioFocus)
            .setHandleAudioBecomingNoisy(true)
            .build()
        exoPlayer.repeatMode = Player.REPEAT_MODE_OFF
        exoPlayer.pauseAtEndOfMediaItems = !cfg.gaplessEnabled
        pipelineTelemetry?.let { telemetry ->
            exoPlayer.addAnalyticsListener(
                telemetry.createAnalyticsListener(
                    exoPlayer = exoPlayer,
                    simpleCache = simpleCache,
                    isActivePlayer = { exoPlayer === exoPlayerInstance },
                    onContentBytesMeasured = ::onStreamContentBytesMeasured,
                    onAudioInputFormatReady = ::renegotiateUsbBitPerfect,
                    onAudioSessionIdReady = { coordinator.syncAllTo(this@PlaybackService) },
                ),
            )
        }
        exoPlayer.addListener(createDeckPlayerListener(exoPlayer, simpleCache))
        return exoPlayer to processor
    }

    @OptIn(UnstableApi::class)
    private fun createDeckPlayerListener(
        exoPlayer: ExoPlayer,
        simpleCache: SimpleCache,
    ): Player.Listener = object : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            if (exoPlayer !== exoPlayerInstance) return
            if (mediaItem != null) heldTracks = true
            crossfadeController?.onActiveMediaItemTransition(mediaItem)
            coordinator.onMediaItemTransition(mediaItem)
            crossfadeController?.onAfterPipelineTransition()
            carLyricsDriver?.refresh()
            updateCarSessionButtons()
        }

        override fun onMetadata(metadata: Metadata) {
            val xf = crossfadeController
            if (xf?.isStandbyPlayer(exoPlayer) == true) {
                xf.onStandbyMetadata(metadata)
                return
            }
            if (exoPlayer !== exoPlayerInstance) return
            extractReplayGainFromMedia3Metadata(metadata)?.let { tags ->
                coordinator.applyTrackReplayGain(
                    trackGainDb = tags.trackGainDb,
                    albumGainDb = tags.albumGainDb,
                    trackPeak = tags.trackPeak,
                    albumPeak = tags.albumPeak,
                    mediaId = exoPlayer.currentMediaItem?.mediaId,
                )
            }
        }

        override fun onTracksChanged(tracks: Tracks) {
            val xf = crossfadeController
            if (xf?.isStandbyPlayer(exoPlayer) == true) {
                xf.onStandbyTracksChanged(tracks)
                return
            }
            if (exoPlayer !== exoPlayerInstance) return
            val activeFormat = pipelineTelemetry?.findSelectedAudioFormat(tracks)
            extractReplayGainFromMedia3Metadata(activeFormat?.metadata)?.let { tags ->
                coordinator.applyTrackReplayGain(
                    trackGainDb = tags.trackGainDb,
                    albumGainDb = tags.albumGainDb,
                    trackPeak = tags.trackPeak,
                    albumPeak = tags.albumPeak,
                    mediaId = exoPlayer.currentMediaItem?.mediaId,
                )
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            val xf = crossfadeController
            if (xf?.isStandbyPlayer(exoPlayer) == true) {
                xf.onStandbyPlaybackStateChanged(exoPlayer, playbackState)
                return
            }
            if (xf?.isOutgoingPlayer(exoPlayer) == true) {
                xf.onOutgoingPlaybackStateChanged(playbackState)
                return
            }
            if (exoPlayer !== exoPlayerInstance) return
            val pendingAutoAdvance = playbackState == Player.STATE_ENDED &&
                exoPlayer.repeatMode != Player.REPEAT_MODE_ONE &&
                coordinator.queueCallbacks.shouldAutoAdvanceOnEnd()
            val alreadyDispatchedByCrossfade = xf?.hasDispatchedCrossfadeAdvance() == true
            val suppressed = endedTransitionGuard.onUnderlyingPlaybackStateChanged(
                rawState = playbackState,
                hasPendingNextTransition = pendingAutoAdvance,
            )
            if (suppressed && !alreadyDispatchedByCrossfade) {
                Log.i(TAG, "STATE_ENDED with pending next track; keeping foreground service alive during transition")
                coordinator.queueCallbacks.onTrackEnded()
            }
            if (playbackState == Player.STATE_READY) {
                pipelineTelemetry?.refreshFormatTelemetryIfPossible(exoPlayer, simpleCache)
            }
            xf?.onActivePlaybackStateChanged(exoPlayer, playbackState)
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            val xf = crossfadeController
            if (xf?.isStandbyPlayer(exoPlayer) == true) {
                xf.onStandbyIsPlayingChanged(exoPlayer, isPlaying)
                return
            }
            if (exoPlayer !== exoPlayerInstance) return
            xf?.onActiveIsPlayingChanged(exoPlayer, isPlaying)
        }

        private var widgetPositionMoved = false

        override fun onEvents(player: Player, events: Player.Events) {
            if (exoPlayer !== exoPlayerInstance) return
            if (events.containsAny(
                    Player.EVENT_MEDIA_ITEM_TRANSITION,
                    Player.EVENT_MEDIA_METADATA_CHANGED,
                    Player.EVENT_IS_PLAYING_CHANGED,
                    Player.EVENT_TIMELINE_CHANGED,
                    Player.EVENT_POSITION_DISCONTINUITY,
                    Player.EVENT_PLAYBACK_PARAMETERS_CHANGED,
                )
            ) {
                dev.sonata.android.widget.SonataWidgetUpdater.onServicePlaybackChanged(
                    applicationContext, player, movedPosition = widgetPositionMoved,
                )
                widgetPositionMoved = false
            }
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (exoPlayer !== exoPlayerInstance) return
            endedTransitionGuard.onPlayWhenReadyChanged(playWhenReady)
            crossfadeController?.onActivePlayWhenReadyChanged(exoPlayer, playWhenReady)
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            if (exoPlayer !== exoPlayerInstance) return
            widgetPositionMoved = widgetPositionMoved ||
                reason == Player.DISCONTINUITY_REASON_SEEK ||
                reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT ||
                reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION
            if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                crossfadeController?.onActiveSeekDiscontinuity()
            }
        }

        override fun onRepeatModeChanged(repeatMode: Int) {
            if (exoPlayer !== exoPlayerInstance) return
            crossfadeController?.onActiveRepeatModeChanged(repeatMode)
        }

        override fun onPlayerError(error: PlaybackException) {
            val xf = crossfadeController
            if (xf?.isStandbyPlayer(exoPlayer) == true) {
                xf.onStandbyPlayerError(error)
                return
            }
            if (xf?.isOutgoingPlayer(exoPlayer) == true) {
                xf.onOutgoingPlayerError(error)
                return
            }
            if (exoPlayer !== exoPlayerInstance) return
            carQuietPrepare = false
            endedTransitionGuard.clear()
            xf?.resetCrossfadeState()
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            if (exoPlayer !== exoPlayerInstance) return
            if (videoSize.width > 0 && videoSize.height > 0) {
                val ratio = (videoSize.width.toFloat() * videoSize.pixelWidthHeightRatio) /
                    videoSize.height.toFloat()
                coordinator.updateVideoAspectRatio(ratio)
            }
        }
    }

    @OptIn(UnstableApi::class)
    override fun refreshBitrateIfMissing() {
        postOnPlayer {
            val player = exoPlayerInstance ?: return@postOnPlayer
            pipelineTelemetry?.refreshFormatTelemetryIfPossible(player, getOrCreateCache(this))
        }
    }

    @OptIn(UnstableApi::class)
    private fun onStreamContentBytesMeasured(uri: String, bytes: Long) {
        MediaPipelineStore.recordMeasuredContentBytes(
            uri = uri,
            bytes = bytes,
            currentBitrateKbps = coordinator.pipelineInfo.value.bitrateKbps,
        ) {
            refreshBitrateIfMissing()
        }
    }

    @OptIn(UnstableApi::class)
    override fun applyPlaybackSpeedInternal(speed: Float) {
        val clamped = speed.coerceIn(0.5f, 2.0f)
        postOnPlayer {
            dev.sonata.android.data.runCatchingUnit { exoPlayerInstance?.setPlaybackSpeed(clamped) }
            crossfadeController?.applyPlaybackSpeed(clamped)
        }
    }

    @OptIn(UnstableApi::class)
    override fun applySkipSilenceInternal(enabled: Boolean) {
        postOnPlayer {
            val effective = if (coordinator.engineConfig.value.videoModeActive) false else enabled
            dev.sonata.android.data.runCatchingUnit { exoPlayerInstance?.skipSilenceEnabled = effective }
            crossfadeController?.applySkipSilence(effective)
        }
    }

    @OptIn(UnstableApi::class)
    override fun setVideoModePlaybackInternal(active: Boolean) {
        postOnPlayer {
            val player = exoPlayerInstance ?: return@postOnPlayer
            dev.sonata.android.data.runCatchingUnit {
                player.skipSilenceEnabled = if (active) false else coordinator.engineConfig.value.skipSilenceEnabled
                if (!active) {
                    player.clearVideoSurface()
                }
                crossfadeController?.onVideoModeChanged(active)
            }
        }
    }

    @OptIn(UnstableApi::class)
    override fun applyGaplessInternal(enabled: Boolean) {
        postOnPlayer {
            dev.sonata.android.data.runCatchingUnit { exoPlayerInstance?.pauseAtEndOfMediaItems = !enabled }
            crossfadeController?.applyGapless(enabled)
        }
    }

    @OptIn(UnstableApi::class)
    override fun applyEqualizerInternal(state: EqualizerState) {
        dspProcessor?.updateEqualizer(state)
        crossfadeController?.applyEqualizer(state)
        publishPipelineDiagnostics()
    }

    @OptIn(UnstableApi::class)
    private fun setScrubbingModeEnabledInternal(enabled: Boolean) {
        postOnPlayer {
            if (isServiceDestroyed) return@postOnPlayer
            val player = exoPlayerInstance ?: return@postOnPlayer
            dev.sonata.android.data.runCatchingUnit {
                if (player.isScrubbingModeEnabled != enabled) {
                    player.isScrubbingModeEnabled = enabled
                }
            }
        }
    }

    private fun publishPipelineDiagnostics() {
        val activeProcessor = dspProcessor
        coordinator.updateDiagnostics(
            mixerCapabilityLabel = usbBitPerfectController?.capabilitySummary().orEmpty(),
            dspActiveBandCount = activeProcessor?.activeBandCount(),
            dspPreampDb = activeProcessor?.preampDb(),
        )
    }

    @OptIn(UnstableApi::class)
    override fun setEqSpectrumEnabledInternal(enabled: Boolean) {
        dspProcessor?.setSpectrumEnabled(enabled)
    }

    @OptIn(UnstableApi::class)
    override fun copyEqSpectrumInternal(outBands: FloatArray) {
        val proc = dspProcessor
        if (proc != null) {
            proc.copySpectrum(outBands)
        } else {
            outBands.fill(0f)
        }
    }

    override fun applyNormalizationInternal(mode: NormalizationMode, replayGainLinear: Float) {
        dspProcessor?.updateNormalization(mode, replayGainLinear)
    }

    override fun refreshOutputDeviceInternal() {
        outputDeviceRouter?.refreshCurrent()
    }

    @OptIn(UnstableApi::class)
    override fun applyUsbBitPerfectInternal(enabled: Boolean) {
        postOnPlayer {
            syncUsbBitPerfectPlayerState(activeUsbAudioDevice)
        }
    }

    @OptIn(UnstableApi::class)
    private fun onUsbAudioDeviceChanged(usbDevice: android.media.AudioDeviceInfo?) {
        val hadUsb = activeUsbAudioDevice != null
        activeUsbAudioDevice = usbDevice
        val player = exoPlayerInstance
        if (hadUsb && usbDevice == null && coordinator.engineConfig.value.usbBitPerfectEnabled && player?.isPlaying == true) {
            // Unplug safety: pause playback so headphone/DAC volume never blasts phone speakers.
            dev.sonata.android.data.runCatchingUnit { player.pause() }
        }
        syncUsbBitPerfectPlayerState(usbDevice)
    }

    @OptIn(UnstableApi::class)
    private fun syncUsbBitPerfectPlayerState(usbDev: android.media.AudioDeviceInfo?) {
        val cfg = coordinator.engineConfig.value
        val bypassDsp = cfg.usbBitPerfectEnabled && usbDev != null
        dspProcessor?.setBitPerfectBypass(bypassDsp)
        val player = exoPlayerInstance
        if (player != null) {
            dev.sonata.android.data.runCatchingUnit {
                player.setPreferredAudioDevice(if (cfg.usbBitPerfectEnabled) usbDev else null)
            }
            dev.sonata.android.data.runCatchingUnit {
                player.skipSilenceEnabled = if (bypassDsp) false else cfg.skipSilenceEnabled
                player.setPlaybackSpeed(if (bypassDsp) 1.0f else cfg.playbackSpeed)
            }
        }
        renegotiateUsbBitPerfect()
        publishPipelineDiagnostics()
    }

    private fun renegotiateUsbBitPerfect() {
        val controller = usbBitPerfectController ?: return
        val pipeline = coordinator.pipelineInfo.value
        controller.negotiate(
            usbDevice = activeUsbAudioDevice,
            enabled = coordinator.engineConfig.value.usbBitPerfectEnabled,
            sampleRateHz = pipeline.sampleRateHz,
            bitDepthBits = pipeline.bitDepthBits,
            channelCount = pipeline.channelCount,
        )
    }

    private fun onUsbBitPerfectTelemetryChanged(telemetry: UsbBitPerfectTelemetry) {
        coordinator.dispatch(AudioPipelineEvent.UsbBitPerfectTelemetryChanged(telemetry))
        publishPipelineDiagnostics()
    }

    override fun carPlaybackPositionMs(trackId: String): Long? {
        if (carLyricsDriver?.carConnected != true) return null
        val player = exoPlayerInstance ?: return null
        if (!player.applicationLooper.isCurrentThread || player.currentMediaItem?.mediaId != trackId) return null
        return player.currentPosition.coerceAtLeast(0L)
    }

    override fun currentNormalizationGainDb(): Float? = dspProcessor?.currentNormalizationGainDb()

    @OptIn(UnstableApi::class)
    override fun applyCrossfadeInternal(enabled: Boolean, seconds: Int) {
        crossfadeController?.applyCrossfade(enabled, seconds)
    }

    @OptIn(UnstableApi::class)
    override fun applySleepFadeMultiplierInternal(multiplier: Float) {
        dspProcessor?.setSleepFadeMultiplier(multiplier)
        crossfadeController?.applySleepFadeMultiplier(multiplier)
    }

    @OptIn(UnstableApi::class)
    override fun onStagedCrossfadeNextUpdated(next: StagedCrossfadeNext?) {
        crossfadeController?.onStagedCrossfadeNextUpdated(next)
    }

    @OptIn(UnstableApi::class)
    override fun cancelActiveCrossfadeInternal() {
        crossfadeController?.cancelActiveCrossfade()
    }

    @OptIn(UnstableApi::class)
    override fun clearEndedTransitionSuppressionInternal() {
        endedTransitionGuard.clear()
        crossfadeController?.clearEndedTransitionSuppression()
    }

    @OptIn(UnstableApi::class)
    override fun syncSingleItemRepeatModeInternal() {
        postOnPlayer {
            activeSessionPlayer?.syncEngineRepeatMode()
        }
    }

    override fun attachVideoTextureViewInternal(textureView: TextureView) {
        attachedTextureView = textureView
        postOnPlayer {
            exoPlayerInstance?.setVideoTextureView(textureView)
        }
    }

    override fun clearVideoTextureViewInternal(textureView: TextureView) {
        if (attachedTextureView === textureView) {
            attachedTextureView = null
        }
        postOnPlayer {
            exoPlayerInstance?.clearVideoTextureView(textureView)
        }
    }

    @OptIn(UnstableApi::class)
    override fun playVideoStreamInternal(
        videoUrl: String,
        audioUrl: String?,
        mediaItem: MediaItem,
        startPositionMs: Long,
        playWhenReady: Boolean,
    ): Boolean {
        val player = exoPlayerInstance ?: return false
        val factory = videoSourceFactory ?: return false
        postOnPlayer {
            crossfadeController?.resetCrossfadeState()
            player.skipSilenceEnabled = false
            val videoItem = mediaItem.buildUpon()
                .setUri(videoUrl)
                .build()
            val videoSource = factory.createMediaSource(videoItem)
            val combinedSource = if (!audioUrl.isNullOrBlank()) {
                val audioSource = factory.createMediaSource(MediaItem.fromUri(audioUrl))
                MergingMediaSource(true, videoSource, audioSource)
            } else {
                videoSource
            }
            attachedTextureView?.let { tv ->
                player.setVideoTextureView(tv)
            }
            player.setMediaSource(combinedSource, startPositionMs.coerceAtLeast(0L))
            player.prepare()
            player.playWhenReady = playWhenReady
        }
        return true
    }

    @OptIn(UnstableApi::class)
    override fun handleWidgetActionInternal(action: String): Boolean {
        if (isServiceDestroyed) return false
        val sessionPlayer = activeSessionPlayer ?: return false
        postOnPlayer {
            when (action) {
                dev.sonata.android.widget.SonataWidgetActionReceiver.ACTION_PLAY_PAUSE -> {
                    if (sessionPlayer.isPlaying) {
                        sessionPlayer.pause()
                    } else {
                        if (sessionPlayer.playbackState == Player.STATE_ENDED) {
                            sessionPlayer.seekTo(0L)
                        }
                        sessionPlayer.play()
                    }
                }
                dev.sonata.android.widget.SonataWidgetActionReceiver.ACTION_NEXT -> {
                    if (sessionPlayer.isCommandAvailable(Player.COMMAND_SEEK_TO_NEXT) ||
                        coordinator.queueCallbacks.canSkipNext()
                    ) {
                        sessionPlayer.seekToNext()
                    }
                }
                dev.sonata.android.widget.SonataWidgetActionReceiver.ACTION_PREVIOUS -> {
                    if (sessionPlayer.isCommandAvailable(Player.COMMAND_SEEK_TO_PREVIOUS) ||
                        coordinator.queueCallbacks.canSkipPrevious()
                    ) {
                        sessionPlayer.seekToPrevious()
                    }
                }
            }
        }
        return true
    }

    private fun postOnPlayer(block: () -> Unit) {
        if (isServiceDestroyed) return
        val handler = playerHandler ?: return
        if (handler.looper.isCurrentThread) {
            if (!isServiceDestroyed && exoPlayerInstance != null) {
                dev.sonata.android.data.runCatchingUnit { block() }
            }
        } else {
            handler.post {
                if (!isServiceDestroyed && exoPlayerInstance != null) {
                    dev.sonata.android.data.runCatchingUnit { block() }
                }
            }
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? {
        return mediaSession
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = mediaSession?.player
        val activeMediaId = player?.currentMediaItem?.mediaId.orEmpty()
        val positionMs = player?.currentPosition?.coerceAtLeast(0L) ?: 0L
        // Guard against an idle car-launched session overwriting the saved queue with empty state.
        if (activeMediaId.isNotBlank() && heldTracks) {
            val flush = coordinator.queueCallbacks.onFlushPlaybackSession
            if (flush != null) {
                flush(activeMediaId, positionMs)
            } else {
                val appFilesDir = applicationContext.filesDir
                CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                    PlaybackSessionStore.updateSavedPosition(
                        PlaybackSessionStore.sessionFile(appFilesDir),
                        activeMediaId,
                        positionMs,
                    )
                }
            }
        }
        if (coordinator.stopMusicOnClose) {
            dev.sonata.android.data.runCatchingUnit {
                player?.pause()
                player?.stop()
            }
            stopSelf()
            return
        }
        if (player == null || !player.playWhenReady || player.mediaItemCount == 0) {
            stopSelf()
        }
    }

    @OptIn(UnstableApi::class)
    override fun onDestroy() {
        clearCarSessionStoreOnMain()
        isServiceDestroyed = true
        if (activeInstance?.get() === this) {
            activeInstance = null
        }
        carSeedJob?.cancel()
        carSeedJob = null
        if (PlaybackServices.running == javaClass) {
            PlaybackServices.running = null
        }
        carLyricsDriver?.stop()
        carLyricsDriver = null
        coordinator.onNotifyAutoChildrenChanged = null
        coordinator.onRefreshCarSessionButtons = null
        coordinator.onRefreshCarSessionExtras = null
        coordinator.onRefreshCarLyrics = null
        endedTransitionGuard.clear()
        crossfadeController?.releaseOnDestroy()
        crossfadeController = null
        dspProcessor?.updateNormalization(NormalizationMode.OFF, 1.0f)
        dspProcessor?.setCrossfadeMultiplier(1f)
        dspProcessor?.setSleepFadeMultiplier(1f)
        dspProcessor = null
        serviceScope.cancel()
        coordinator.detachService(this)
        dev.sonata.android.widget.SonataWidgetUpdater.onServicePlaybackChanged(applicationContext, null)
        SonataStringsResolver.clearProvider()
        outputDeviceRouter?.unregister()
        outputDeviceRouter = null
        usbBitPerfectController?.release()
        usbBitPerfectController = null
        activeUsbAudioDevice = null
        pipelineTelemetry = null
        playerHandler?.removeCallbacksAndMessages(null)
        playerHandler = null
        val activePlayer = exoPlayerInstance
        exoPlayerInstance = null
        activeSessionPlayer = null
        mediaSession?.run {
            dev.sonata.android.data.runCatchingUnit { release() }
        }
        mediaSession = null
        dev.sonata.android.data.runCatchingUnit {
            activePlayer?.stop()
            activePlayer?.release()
        }
        super.onDestroy()
    }

    companion object {
        private const val TAG = "SonataPlayback"
        internal const val SESSION_ACTIVITY_REQUEST_CODE = 1001
        internal const val SESSION_ACTIVITY_INTENT_FLAGS =
            Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        internal const val SESSION_ACTIVITY_PENDING_INTENT_FLAGS =
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        internal val NOTIFICATION_SMALL_ICON_RES: Int = R.drawable.ic_sonata_moon

        internal fun buildSessionActivityIntent(context: Context): Intent =
            Intent(context, MainActivity::class.java).apply {
                action = Intent.ACTION_MAIN
                addCategory(Intent.CATEGORY_LAUNCHER)
                flags = SESSION_ACTIVITY_INTENT_FLAGS
            }

        internal fun recordMeasuredContentBytes(uri: String, bytes: Long) {
            val sharedCoordinator = AudioPipelineCoordinator.shared
            MediaPipelineStore.recordMeasuredContentBytes(
                uri = uri,
                bytes = bytes,
                currentBitrateKbps = sharedCoordinator.pipelineInfo.value.bitrateKbps,
            ) {
                sharedCoordinator.refreshBitrateIfMissing()
            }
        }

        internal fun resolvePipelineSourceLabel(mediaId: String, uriString: String): String =
            MediaPipelineStore.resolvePipelineSourceLabel(mediaId, uriString)

        @OptIn(UnstableApi::class)
        fun getOrCreateCache(context: Context): SimpleCache =
            MediaPipelineStore.getOrCreateCache(context)

        @OptIn(UnstableApi::class)
        fun evictCacheKey(cacheKey: String) {
            MediaPipelineStore.evictCacheKey(cacheKey)
        }

        @OptIn(UnstableApi::class)
        @Volatile
        private var activeInstance: WeakReference<PlaybackService>? = null

        @OptIn(UnstableApi::class)
        fun setScrubbingModeEnabled(enabled: Boolean) {
            activeInstance?.get()?.setScrubbingModeEnabledInternal(enabled)
        }

        fun clearMediaCache(context: Context) {
            MediaPipelineStore.clearMediaCache(context)
        }
    }
}
