package dev.sonata.android.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.RectF
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.util.SizeF
import android.util.TypedValue
import android.view.View
import android.widget.RemoteViews
import androidx.core.os.BundleCompat
import androidx.media3.common.Player
import dev.sonata.android.MainActivity
import dev.sonata.android.PlaybackQueueBridge
import dev.sonata.android.R
import dev.sonata.android.data.WidgetTheme
import dev.sonata.android.trackShareChooser
import dev.sonata.android.ui.i18n.resolveAppSonataStrings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Publishes playback snapshots and renders the three widget faces off the player thread. */
object SonataWidgetUpdater {
    private val providers = listOf(
        SonataAppleControlWidgetProvider::class.java to WidgetStyle.APPLE_CONTROL,
        SonataPortraitCoverWidgetProvider::class.java to WidgetStyle.PORTRAIT_COVER,
        SonataStackedAmberWidgetProvider::class.java to WidgetStyle.STACKED_AMBER,
    )
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private val renderLock = Mutex()
    private val refreshes = Channel<Context>(Channel.CONFLATED)
    private val lastRenderedKeys = mutableMapOf<Int, WidgetRenderKey>()
    private var progressJob: Job? = null

    @Volatile
    private var lyrics: WidgetLyrics? = null
    private var cachedArtwork: Pair<String, Bitmap>? = null
    private var usingAppClock = false
    private var previousAppSeek: Long? = null

    private data class WidgetRenderKey(
        val config: WidgetInstanceConfig,
        val dark: Boolean,
        val fontScale: Float,
        val locale: String,
        val sizesKey: List<Pair<Float, Float>>,
        val trackId: String,
        val title: String,
        val artist: String,
        val artworkUrl: String?,
        val hasArtwork: Boolean,
        val isPlaying: Boolean,
        val positionSec: Long,
        val durationSec: Long,
        val isLiked: Boolean,
        val shuffleEnabled: Boolean,
        val repeatMode: Int,
        val hasNext: Boolean,
        val hasPrevious: Boolean,
        val previousLyric: String,
        val lyricLine: String,
        val nextLyric: String,
        val waveformStep: Int,
    )

    init {
        scope.launch {
            for (context in refreshes) {
                try {
                    updateAllWidgetsNow(context)
                } catch (error: RuntimeException) {
                    if (error is kotlinx.coroutines.CancellationException) throw error
                    Log.w("SonataWidget", "Widget refresh failed (${error.javaClass.simpleName})")
                }
            }
        }
    }

    private fun activeGroups(context: Context, manager: AppWidgetManager) = providers.mapNotNull { (provider, style) ->
        manager.getAppWidgetIds(ComponentName(context, provider))
            .takeIf { it.isNotEmpty() }?.let { style to it }
    }

    fun hasActiveWidgets(context: Context): Boolean = runCatching {
        activeGroups(context, AppWidgetManager.getInstance(context)).isNotEmpty()
    }.getOrDefault(false)

    internal suspend fun onWidgetsDeleted(appWidgetIds: IntArray) = renderLock.withLock {
        for (id in appWidgetIds) {
            lastRenderedKeys.remove(id)
        }
    }

    fun onPlaybackStateChanged(
        context: Context, snapshot: WidgetPlaybackSnapshot, useAppClock: Boolean, appSeek: Long?,
    ) {
        val app = context.applicationContext
        scope.launch {
            val current = SonataWidgetStateStore.readSnapshot(app)
            val changedClockSource = usingAppClock != useAppClock
            val projectedPositionMs = current.atTime(snapshot.sampledAtElapsedMs).positionMs
            val movedRemotePosition = useAppClock && snapshot.positionMs < projectedPositionMs - 1_500L
            val reset = changedClockSource || appSeek != previousAppSeek || movedRemotePosition
            usingAppClock = useAppClock
            previousAppSeek = appSeek
            val merged = if (useAppClock || current.trackId != snapshot.trackId) {
                snapshot
            } else {
                snapshot.copy(
                    positionMs = current.positionMs,
                    durationMs = current.durationMs.takeIf { it > 0 } ?: snapshot.durationMs,
                    sampledAtElapsedMs = current.sampledAtElapsedMs,
                    speed = current.speed,
                    isPlaying = current.isPlaying,
                )
            }
            publish(app, if (useAppClock) merged.reconcileClock(current, reset) else merged)
        }
    }

    internal fun onLyricsChanged(context: Context, timeline: WidgetLyrics) {
        val app = context.applicationContext
        scope.launch {
            if (lyrics == timeline) return@launch
            lyrics = timeline
            if (SonataWidgetStateStore.readSnapshot(app).trackId == timeline.trackId) requestUpdateAll(app)
        }
    }

    internal fun displaySnapshot(context: Context): WidgetPlaybackSnapshot =
        displaySnapshot(SonataWidgetStateStore.readSnapshot(context))

    private fun displaySnapshot(source: WidgetPlaybackSnapshot): WidgetPlaybackSnapshot {
        val snapshot = source.atTime(SystemClock.elapsedRealtime())
        val frame = lyricsFor(snapshot)?.frame(snapshot.positionMs) ?: return snapshot
        return snapshot.copy(previousLyric = frame.previous, lyricLine = frame.current, nextLyric = frame.next)
    }

    private fun lyricsFor(snapshot: WidgetPlaybackSnapshot): WidgetLyrics? =
        lyrics?.takeIf { it.trackId == snapshot.trackId }

    /** Reads Media3 values synchronously on its application looper, then persists off-thread. */
    fun onServicePlaybackChanged(context: Context, player: Player?, movedPosition: Boolean = false) {
        val app = context.applicationContext
        val item = player?.currentMediaItem
        val metadata = item?.mediaMetadata
        val position = player?.currentPosition?.coerceAtLeast(0) ?: 0L
        val duration = player?.duration?.coerceAtLeast(0) ?: 0L
        val isPlaying = player?.isPlaying == true
        val speed = player?.playbackParameters?.speed ?: 1f
        val now = SystemClock.elapsedRealtime()
        val hasNext = PlaybackQueueBridge.canSkipNext()
        val hasPrevious = PlaybackQueueBridge.canSkipPrevious()
        scope.launch {
            val current = SonataWidgetStateStore.readSnapshot(app)
            if (usingAppClock) return@launch
            val next = if (item == null || item.mediaId.isBlank()) {
                current.atTime(now).copy(isPlaying = false, sampledAtElapsedMs = 0L)
            } else {
                val base = if (current.trackId == item.mediaId) current else WidgetPlaybackSnapshot(trackId = item.mediaId)
                base.copy(
                    title = metadata?.title?.toString().orEmpty().ifBlank { base.title },
                    artist = metadata?.artist?.toString().orEmpty().ifBlank { base.artist },
                    album = metadata?.albumTitle?.toString().orEmpty().ifBlank { base.album },
                    artworkUrl = metadata?.artworkUri?.toString() ?: base.artworkUrl,
                    positionMs = position,
                    durationMs = duration.takeIf { it > 0 } ?: base.durationMs,
                    sampledAtElapsedMs = now,
                    speed = speed,
                    isPlaying = isPlaying,
                    hasNext = hasNext,
                    hasPrevious = hasPrevious,
                )
            }
            publish(app, next.reconcileClock(current, movedPosition))
        }
    }

    private fun publish(context: Context, snapshot: WidgetPlaybackSnapshot) {
        if (SonataWidgetStateStore.writeSnapshotIfChanged(context, snapshot)) requestUpdateAll(context)
    }

    fun requestUpdateAll(context: Context) {
        refreshes.trySend(context.applicationContext)
    }

    suspend fun updateAllWidgetsNow(context: Context) = renderLock.withLock {
        val app = context.applicationContext
        val manager = AppWidgetManager.getInstance(app)
        val active = activeGroups(app, manager)
        if (active.isEmpty()) return@withLock
        var renderedSnapshot: WidgetPlaybackSnapshot? = null
        withArtwork(app) { snapshot, artwork ->
            renderedSnapshot = snapshot
            for ((style, ids) in active) {
                updateIdGroup(app, manager, ids, WidgetTheme.LIQUID_GLASS, style, snapshot, artwork, force = false)
            }
        }
        val rendered = renderedSnapshot ?: return@withLock
        val now = SystemClock.elapsedRealtime()
        val nowSnapshot = displaySnapshot(app)
        progressJob?.cancel()
        progressJob = if (nowSnapshot.isPlaying) {
            val hasWide = active.any { it.first == WidgetStyle.APPLE_CONTROL }
            val lyricsChangedDuringRender = hasWide && (
                nowSnapshot.previousLyric != rendered.previousLyric ||
                    nowSnapshot.lyricLine != rendered.lyricLine ||
                    nowSnapshot.nextLyric != rendered.nextLyric
                )
            val nextDelayMs = if (lyricsChangedDuringRender) {
                80L
            } else {
                val holdRemainingMs = (nowSnapshot.sampledAtElapsedMs - now).coerceAtLeast(0L)
                val lyricDelay = if (hasWide) {
                    lyricsFor(nowSnapshot)?.delayUntilNextLine(nowSnapshot.positionMs, nowSnapshot.speed)
                        ?.let { it + holdRemainingMs }
                } else null
                (lyricDelay ?: 2_000L).coerceIn(80L, 2_000L)
            }
            scope.launch {
                delay(nextDelayMs)
                requestUpdateAll(app)
            }
        } else null
    }

    suspend fun updateWidgetsNow(
        context: Context,
        appWidgetIds: IntArray,
        defaultTheme: WidgetTheme,
        defaultStyle: WidgetStyle = WidgetStyle.APPLE_CONTROL,
    ) = renderLock.withLock {
        if (appWidgetIds.isEmpty()) return@withLock
        val app = context.applicationContext
        val manager = AppWidgetManager.getInstance(app)
        withArtwork(app) { snapshot, artwork ->
            updateIdGroup(app, manager, appWidgetIds, defaultTheme, defaultStyle, snapshot, artwork, force = true)
        }
        if (SonataWidgetStateStore.readSnapshot(app).isPlaying) requestUpdateAll(app)
    }

    private suspend fun withArtwork(context: Context, render: (WidgetPlaybackSnapshot, Bitmap?) -> Unit) {
        val original = SonataWidgetStateStore.readSnapshot(context)
        val url = original.artworkUrl
        val artwork = if (url == null) null else {
            cachedArtwork?.takeIf { it.first == url }?.second
                ?: kotlinx.coroutines.withTimeoutOrNull(3_500) {
                    WidgetArtworkAndSurfaceRenderer.loadArtworkBitmap(context, url)
                }
        }
        cachedArtwork = if (url != null && artwork != null) url to artwork else null
        val current = SonataWidgetStateStore.readSnapshot(context)
        if (current.artworkUrl != original.artworkUrl) {
            requestUpdateAll(context)
            return
        }
        render(displaySnapshot(current), artwork)
    }

    private fun updateIdGroup(
        context: Context,
        manager: AppWidgetManager,
        ids: IntArray,
        defaultTheme: WidgetTheme,
        defaultStyle: WidgetStyle,
        snapshot: WidgetPlaybackSnapshot,
        artwork: Bitmap?,
        force: Boolean,
    ) {
        val systemDark = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
            Configuration.UI_MODE_NIGHT_YES
        val fontScale = context.resources.configuration.fontScale.coerceIn(1f, 1.2f)
        val locale = context.resources.configuration.locales[0].toLanguageTag()
        for (id in ids) {
            runCatching {
                val options = manager.getAppWidgetOptions(id)
                val config = SonataWidgetStateStore.readWidgetConfig(context, id, defaultTheme, defaultStyle)
                val face = WidgetFace.forStyle(config.style)
                val sizesKey = resolveRenderSizes(options, face).map { it.width to it.height }
                val isWide = config.style == WidgetStyle.APPLE_CONTROL
                val waveformStep = if (isWide && snapshot.durationMs > 0) {
                    ((snapshot.positionMs * 48L) / snapshot.durationMs).toInt().coerceIn(0, 48)
                } else 0
                val key = WidgetRenderKey(
                    config = config,
                    dark = resolveWidgetIsDark(config.appearanceMode, systemDark),
                    fontScale = fontScale,
                    locale = locale,
                    sizesKey = sizesKey,
                    trackId = snapshot.trackId,
                    title = snapshot.title,
                    artist = snapshot.artist,
                    artworkUrl = snapshot.artworkUrl,
                    hasArtwork = artwork != null,
                    isPlaying = snapshot.isPlaying,
                    positionSec = snapshot.positionMs / 1_000L,
                    durationSec = snapshot.durationMs / 1_000L,
                    isLiked = snapshot.isLiked,
                    shuffleEnabled = snapshot.shuffleEnabled,
                    repeatMode = snapshot.repeatMode,
                    hasNext = snapshot.hasNext,
                    hasPrevious = snapshot.hasPrevious,
                    previousLyric = if (isWide) snapshot.previousLyric else "",
                    lyricLine = if (isWide) snapshot.lyricLine else "",
                    nextLyric = if (isWide) snapshot.nextLyric else "",
                    waveformStep = waveformStep,
                )
                if (!force && lastRenderedKeys[id] == key) return@runCatching
                manager.updateAppWidget(id, buildRemoteViews(context, id, options, config, snapshot, artwork))
                lastRenderedKeys[id] = key
            }.onFailure { Log.w("SonataWidget", "Widget update failed for ID $id (${it.javaClass.simpleName})") }
        }
    }

    private fun resolveRenderSizes(options: Bundle, face: WidgetFace): List<SizeF> {
        val explicit = BundleCompat.getParcelableArrayList(options, AppWidgetManager.OPTION_APPWIDGET_SIZES, SizeF::class.java)
            .orEmpty().filter { it.width > 0f && it.height > 0f }.distinct().take(16)
        if (explicit.isNotEmpty()) return explicit

        fun dimension(key: String, fallback: Int) =
            options.getInt(key, fallback).takeIf { it > 0 }?.toFloat() ?: fallback.toFloat()
        val minWidth = dimension(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, face.width)
        val minHeight = dimension(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, face.height)
        val maxWidth = dimension(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, minWidth.toInt())
        val maxHeight = dimension(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, minHeight.toInt())
        return listOf(SizeF(maxWidth, minHeight), SizeF(minWidth, maxHeight))
    }

    internal fun buildRemoteViews(
        context: Context,
        appWidgetId: Int,
        options: Bundle,
        config: WidgetInstanceConfig,
        snapshot: WidgetPlaybackSnapshot,
        artwork: Bitmap?,
    ): RemoteViews {
        val face = WidgetFace.forStyle(config.style)
        val systemDark = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
            Configuration.UI_MODE_NIGHT_YES
        val strings = resolveAppSonataStrings(context)
        val dark = resolveWidgetIsDark(config.appearanceMode, systemDark)
        val renderer = WidgetFaceRenderer(context, config, snapshot, artwork, dark, strings)
        val layoutRes = when (config.style) {
            WidgetStyle.APPLE_CONTROL -> R.layout.widget_music_apple_control
            WidgetStyle.PORTRAIT_COVER -> R.layout.widget_music_portrait_cover
            WidgetStyle.STACKED_AMBER -> R.layout.widget_music_stacked_amber
        }
        val descriptions = mapOf(
            WidgetControl.PREVIOUS to strings.widget.widgetCdPrevious,
            WidgetControl.NEXT to strings.widget.widgetCdNext,
            WidgetControl.PLAY to if (snapshot.isPlaying) strings.widget.widgetCdPause else strings.widget.widgetCdPlay,
            WidgetControl.LIKE to if (snapshot.isLiked) strings.saved else strings.like,
            WidgetControl.SHARE to strings.share,
            WidgetControl.SHUFFLE to strings.shuffle,
            WidgetControl.REPEAT to when (snapshot.repeatMode) {
                Player.REPEAT_MODE_ALL -> strings.repeatAll
                Player.REPEAT_MODE_ONE -> strings.repeatOne
                else -> strings.repeatOff
            },
        )
        val targets = face.centers.keys.filter { it in transportControls || !snapshot.isEmpty }
            .associateWith { control -> actionIntent(context, control, snapshot) }
        val summary = if (snapshot.isEmpty) strings.widget.widgetEmptyTitle else
            listOf(snapshot.title, snapshot.artist, snapshot.lyricLine).filter { it.isNotBlank() }.joinToString("\n")
        val openApp = PendingIntent.getActivity(
            context, appWidgetId,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(SonataWidgetActionReceiver.EXTRA_OPEN_NOW_PLAYING, true)
            }, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val frame = WidgetLyricFrame(snapshot.previousLyric, snapshot.lyricLine, snapshot.nextLyric)
        val fontScale = context.resources.configuration.fontScale.coerceIn(1f, 1.2f)
        fun viewsAt(size: SizeF, variantCount: Int): RemoteViews {
            val widgetLayout = face.layout(size.width, size.height)
            val scale = widgetLayout.scale
            val dp = TypedValue.COMPLEX_UNIT_DIP
            val artworkBitmap = renderer.render(
                includeLyricText = false,
                layout = widgetLayout,
                maxPixels = (1_200_000 / variantCount).coerceIn(180_000, 650_000),
            )
            return RemoteViews(context.packageName, layoutRes).apply {
                setViewLayoutWidth(R.id.widget_face, widgetLayout.width * scale, dp)
                setViewLayoutHeight(R.id.widget_face, widgetLayout.height * scale, dp)
                setImageViewBitmap(R.id.widget_artwork, artworkBitmap)
                placeTarget(R.id.widget_open_player, widgetLayout.coverBounds.toRectF(), scale)
                setContentDescription(R.id.widget_open_player, summary)
                setOnClickPendingIntent(R.id.widget_open_player, openApp)
                if (config.style == WidgetStyle.APPLE_CONTROL) {
                    setLyrics(frame, widgetLayout.lyricsBounds.toRectF(), scale, dark, fontScale)
                }
                for (control in WidgetControl.entries) {
                    val action = targets[control]
                    setViewVisibility(control.id, if (action != null) View.VISIBLE else View.GONE)
                    if (action == null) continue
                    placeTarget(control.id, widgetLayout.hitBounds(control).toRectF(), scale)
                    setContentDescription(control.id, descriptions.getValue(control))
                    setOnClickPendingIntent(control.id, action)
                }
            }
        }
        val explicitSizes = BundleCompat.getParcelableArrayList(options, AppWidgetManager.OPTION_APPWIDGET_SIZES, SizeF::class.java)
            .orEmpty().filter { it.width > 0f && it.height > 0f }.distinct().take(16)
        if (explicitSizes.isNotEmpty()) {
            return RemoteViews(explicitSizes.associateWith { viewsAt(it, explicitSizes.size) })
        }
        val fallbackSizes = resolveRenderSizes(options, face)
        return RemoteViews(viewsAt(fallbackSizes[0], 2), viewsAt(fallbackSizes[1], 2))
    }

    private fun RemoteViews.setLyrics(
        frame: WidgetLyricFrame, bounds: RectF, scale: Float, dark: Boolean, fontScale: Float,
    ) {
        val id = R.id.widget_lyrics
        if (frame.previous.isBlank() && frame.current.isBlank() && frame.next.isBlank()) {
            setViewVisibility(id, View.GONE)
            return
        }
        placeTarget(id, bounds, scale)
        val unselectedColor = if (dark) 0xffbebeb9.toInt() else 0xff555551.toInt()
        val selectedColor = if (dark) android.graphics.Color.WHITE else 0xff171717.toInt()
        listOf(frame.previous, frame.current, frame.next).forEachIndexed { index, line ->
            val lineId = lyricRowIds[index]
            val selected = index == 1
            setTextViewText(lineId, line)
            setTextColor(lineId, if (selected) selectedColor else unselectedColor)
            setTextViewTextSize(
                lineId, TypedValue.COMPLEX_UNIT_DIP, (if (selected) 11f else 9f) * scale * fontScale,
            )
        }
    }

    private val lyricRowIds = listOf(R.id.widget_lyric_previous, R.id.widget_lyric_current, R.id.widget_lyric_next)

    private fun RemoteViews.placeTarget(id: Int, bounds: RectF, scale: Float) {
        val dp = TypedValue.COMPLEX_UNIT_DIP
        setViewVisibility(id, View.VISIBLE)
        setViewLayoutWidth(id, bounds.width() * scale, dp)
        setViewLayoutHeight(id, bounds.height() * scale, dp)
        setViewLayoutMargin(id, RemoteViews.MARGIN_START, bounds.left * scale, dp)
        setViewLayoutMargin(id, RemoteViews.MARGIN_TOP, bounds.top * scale, dp)
    }

    private val transportControls = setOf(WidgetControl.PREVIOUS, WidgetControl.PLAY, WidgetControl.NEXT)

    private fun actionIntent(context: Context, control: WidgetControl, snapshot: WidgetPlaybackSnapshot): PendingIntent {
        val request = 43_000 + control.ordinal
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        if (control == WidgetControl.SHARE) {
            val chooser = trackShareChooser(snapshot.trackId, snapshot.title, snapshot.artist)
                .setIdentifier(snapshot.trackId)
            return PendingIntent.getActivity(context, request, chooser, flags)
        }
        val action = when (control) {
            WidgetControl.PREVIOUS -> SonataWidgetActionReceiver.ACTION_PREVIOUS
            WidgetControl.PLAY -> SonataWidgetActionReceiver.ACTION_PLAY_PAUSE
            WidgetControl.NEXT -> SonataWidgetActionReceiver.ACTION_NEXT
            WidgetControl.LIKE -> SonataWidgetActionReceiver.ACTION_LIKE
            WidgetControl.SHUFFLE -> SonataWidgetActionReceiver.ACTION_SHUFFLE
            WidgetControl.REPEAT -> SonataWidgetActionReceiver.ACTION_REPEAT
            WidgetControl.SHARE -> error("Sharing uses the Android chooser")
        }
        val intent = Intent(context, SonataWidgetActionReceiver::class.java).setAction(action)
        if (control !in transportControls) {
            intent.data = Uri.fromParts("sonata-widget", snapshot.trackId, null)
            intent.putExtra(SonataWidgetActionReceiver.EXTRA_TRACK_ID, snapshot.trackId)
        }
        return PendingIntent.getBroadcast(context, request, intent, flags)
    }
}
