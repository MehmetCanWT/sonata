package dev.sonata.android.widget

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import dev.sonata.android.data.WidgetTheme
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

/**
 * Thread-safe persistence for widget playback state, per-widget appearance config,
 * and bounded on-disk album artwork cache (`cacheDir/widget_art`).
 *
 * All calls perform disk I/O and must run off the main thread.
 */
internal object SonataWidgetStateStore {

    private const val PREFS_NAME = "sonata_widget_state"
    private const val ART_CACHE_DIR = "widget_art"
    private const val MAX_CACHED_ART_FILES = 8

    private const val KEY_TRACK_ID = "track_id"
    private const val KEY_TITLE = "title"
    private const val KEY_ARTIST = "artist"
    private const val KEY_ALBUM = "album"
    private const val KEY_ARTWORK_URL = "artwork_url"
    private const val KEY_HAS_NEXT = "has_next"
    private const val KEY_HAS_PREVIOUS = "has_previous"
    private const val KEY_LYRIC_LINE = "lyric_line"

    private const val KEY_PREVIOUS_LYRIC = "previous_lyric"
    private const val KEY_NEXT_LYRIC = "next_lyric"
    private const val KEY_POSITION_MS = "position_ms"
    private const val KEY_DURATION_MS = "duration_ms"
    private const val KEY_IS_LIKED = "is_liked"
    private const val KEY_SHUFFLE_ENABLED = "shuffle_enabled"
    private const val KEY_REPEAT_MODE = "repeat_mode"

    private const val PREFIX_THEME = "cfg_theme_"
    private const val PREFIX_STYLE = "cfg_style_"
    private const val PREFIX_APPEARANCE = "cfg_appearance_"
    private const val PREFIX_TINT = "cfg_tint_"

    private val lock = Any()

    @Volatile
    private var liveSnapshot: WidgetPlaybackSnapshot? = null

    fun readSnapshot(context: Context): WidgetPlaybackSnapshot {
        liveSnapshot?.let { return it }
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return WidgetPlaybackSnapshot(
            trackId = prefs.getString(KEY_TRACK_ID, null).orEmpty(),
            title = prefs.getString(KEY_TITLE, null).orEmpty(),
            artist = prefs.getString(KEY_ARTIST, null).orEmpty(),
            album = prefs.getString(KEY_ALBUM, null).orEmpty(),
            artworkUrl = prefs.getString(KEY_ARTWORK_URL, null)?.takeIf { it.isNotBlank() },
            hasNext = prefs.getBoolean(KEY_HAS_NEXT, false),
            hasPrevious = prefs.getBoolean(KEY_HAS_PREVIOUS, false),
            lyricLine = prefs.getString(KEY_LYRIC_LINE, null).orEmpty(),
            previousLyric = prefs.getString(KEY_PREVIOUS_LYRIC, null).orEmpty(),
            nextLyric = prefs.getString(KEY_NEXT_LYRIC, null).orEmpty(),
            positionMs = prefs.getLong(KEY_POSITION_MS, 0L),
            durationMs = prefs.getLong(KEY_DURATION_MS, 0L),
            isLiked = prefs.getBoolean(KEY_IS_LIKED, false),
            shuffleEnabled = prefs.getBoolean(KEY_SHUFFLE_ENABLED, false),
            repeatMode = prefs.getInt(KEY_REPEAT_MODE, 0),
        )
    }

    /**
     * Persists [snapshot] if it differs from the currently stored snapshot.
     * Returns `true` when the persisted snapshot changed.
     */
    fun writeSnapshotIfChanged(context: Context, snapshot: WidgetPlaybackSnapshot): Boolean {
        synchronized(lock) {
            val current = readSnapshot(context)
            if (current == snapshot) return false
            liveSnapshot = snapshot
            if (current.copy(isPlaying = snapshot.isPlaying, sampledAtElapsedMs = snapshot.sampledAtElapsedMs,
                    speed = snapshot.speed) == snapshot) return true
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_TRACK_ID, snapshot.trackId)
                .putString(KEY_TITLE, snapshot.title)
                .putString(KEY_ARTIST, snapshot.artist)
                .putString(KEY_ALBUM, snapshot.album)
                .putString(KEY_ARTWORK_URL, snapshot.artworkUrl.orEmpty())
                .putBoolean(KEY_HAS_NEXT, snapshot.hasNext)
                .putBoolean(KEY_HAS_PREVIOUS, snapshot.hasPrevious)
                .putString(KEY_LYRIC_LINE, snapshot.lyricLine)
                .putString(KEY_PREVIOUS_LYRIC, snapshot.previousLyric)
                .putString(KEY_NEXT_LYRIC, snapshot.nextLyric)
                .putLong(KEY_POSITION_MS, snapshot.positionMs)
                .putLong(KEY_DURATION_MS, snapshot.durationMs)
                .putBoolean(KEY_IS_LIKED, snapshot.isLiked)
                .putBoolean(KEY_SHUFFLE_ENABLED, snapshot.shuffleEnabled)
                .putInt(KEY_REPEAT_MODE, snapshot.repeatMode)
                .apply()
            return true
        }
    }

    fun readWidgetConfig(
        context: Context,
        appWidgetId: Int,
        defaultTheme: WidgetTheme,
        defaultStyle: WidgetStyle = WidgetStyle.APPLE_CONTROL,
    ): WidgetInstanceConfig {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return WidgetInstanceConfig(
            theme = parseWidgetTheme(prefs.getString("$PREFIX_THEME$appWidgetId", null), defaultTheme),
            style = parseWidgetStyle(prefs.getString("$PREFIX_STYLE$appWidgetId", null), defaultStyle),
            appearanceMode = parseWidgetAppearanceMode(
                prefs.getString("$PREFIX_APPEARANCE$appWidgetId", null),
                WidgetAppearanceMode.SYSTEM,
            ),
            artworkTintEnabled = prefs.getBoolean("$PREFIX_TINT$appWidgetId", true),
        )
    }

    fun writeWidgetConfig(
        context: Context,
        appWidgetId: Int,
        config: WidgetInstanceConfig,
    ) {
        synchronized(lock) {
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString("$PREFIX_THEME$appWidgetId", config.theme.name)
                .putString("$PREFIX_STYLE$appWidgetId", config.style.name)
                .putString("$PREFIX_APPEARANCE$appWidgetId", config.appearanceMode.name)
                .putBoolean("$PREFIX_TINT$appWidgetId", config.artworkTintEnabled)
                .apply()
        }
    }

    fun removeWidgetConfig(context: Context, appWidgetId: Int) {
        synchronized(lock) {
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .remove("$PREFIX_THEME$appWidgetId")
                .remove("$PREFIX_STYLE$appWidgetId")
                .remove("$PREFIX_APPEARANCE$appWidgetId")
                .remove("$PREFIX_TINT$appWidgetId")
                .apply()
        }
    }

    fun readCachedArtwork(context: Context, normalizedUrl: String): Bitmap? {
        val file = artworkFile(context, normalizedUrl)
        if (!file.exists()) return null
        val opts = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return runCatching {
            BitmapFactory.decodeFile(file.absolutePath, opts)?.also {
                file.setLastModified(System.currentTimeMillis())
            }
        }.getOrNull()
    }

    fun writeCachedArtwork(context: Context, normalizedUrl: String, bitmap: Bitmap) {
        if (bitmap.isRecycled) return
        val dir = File(context.applicationContext.cacheDir, ART_CACHE_DIR)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        val target = artworkFile(context, normalizedUrl)
        dev.sonata.android.data.runCatchingUnit {
            val tmp = File.createTempFile("cover_", ".tmp", dir)
            try {
                val encoded = FileOutputStream(tmp).use { out ->
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                }
                if (encoded && tmp.renameTo(target)) pruneOldArtworkFiles(dir)
            } finally {
                tmp.delete()
            }
        }
    }

    private fun pruneOldArtworkFiles(dir: File) {
        val files = dir.listFiles()?.filter { it.isFile && it.name.endsWith(".png") } ?: return
        if (files.size <= MAX_CACHED_ART_FILES) return
        files.sortedBy { it.lastModified() }
            .take(files.size - MAX_CACHED_ART_FILES)
            .forEach { it.delete() }
    }

    private fun artworkFile(context: Context, normalizedUrl: String): File {
        val dir = File(context.applicationContext.cacheDir, ART_CACHE_DIR)
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(normalizedUrl.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return File(dir, "$digest.png")
    }
}
